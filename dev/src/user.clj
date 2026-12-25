(ns user
  (:require [clj-http.client :as http]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :refer [pprint]]
            [clojure.string :as str]
            [integrant.core :as ig]
            [integrant.repl :as ig-repl]
            [integrant.repl.state :as state]
            [muuntaja.core :as mtj]
            [pigeon-scoops-backend.auth :as auth0]
            [pigeon-scoops-backend.db-tasks]
            [pigeon-scoops-backend.db.datomic :as datomic]
            [pigeon-scoops-backend.db.postgres]
            [pigeon-scoops-backend.server]
            [pigeon-scoops-backend.utils :refer [init-system! load-config!]]
            [ring.mock.request :as mock])
  (:import (java.util UUID)
           (org.testcontainers.containers PostgreSQLContainer)))

(def users-config "dev/resources/repl-users.edn")
(def db-container (atom nil))
(def tokens (atom nil))
(def test-users (atom nil))

(defn get-token! [{:keys [test-client-id username password]}]
  (->> {:content-type  :json
        :cookie-policy :standard
        :body          (mtj/encode "application/json"
                                   {:client_id  test-client-id
                                    :audience   "https://pigeon-scoops.us.auth0.com/api/v2/"
                                    :grant_type "password"
                                    :username   username
                                    :password   password
                                    :scope      "openid profile email"})}
       (http/post "https://pigeon-scoops.us.auth0.com/oauth/token")
       (mtj/decode-response-body)
       :access_token))

(defn make-request!
  ([method uri]
   (make-request! method uri nil))
  ([method uri opts]
   (let [app      (-> state/system :server/routes)
         auth     (-> state/system :auth/auth0)
         response (app (-> (mock/request method uri)
                           (cond-> (:auth opts) (mock/header :authorization (str "Bearer " (or (first @tokens) (get-token! (conj auth (first @test-users))))))
                                   (:body opts) (mock/json-body (:body opts)))))
         response (update response :body #(try
                                            (mtj/decode "application/json" %)
                                            (catch Exception e
                                              (pprint {:body   (:body response)
                                                       :status (:status response)
                                                       :cause  (:cause e)})
                                              nil)))]

     response)))

(defn make-test-users! [n]
  (let [auth             (:auth/auth0 state/system)
        usernames        (repeatedly n #(str "repl-user" (UUID/randomUUID) "@pigeon-scoops.com"))
        passwords        (repeatedly n #(str (UUID/randomUUID)))
        create-responses (mapv #(auth0/create-user! auth
                                                    {:connection "Username-Password-Authentication"
                                                     :email      %1
                                                     :password   %2})
                               usernames passwords)]
    (reset! test-users (mapv (fn [u p c]
                               {:username u
                                :password p
                                :uid      (:user_id c)})
                             usernames passwords create-responses))
    (mapv #(auth0/update-roles! auth
                                (:uid %)
                                [:manage-orders :manage-recipes :manage-groceries :manage-menus :manage-production])
          @test-users)
    (reset! tokens (mapv #(get-token! (conj auth %)) @test-users))
    (loop [response (make-request! :post "/v1/account" {:auth true})
           attempts 0]
      (when (= (:status response) 401)
        (println "attempt" attempts "failed")
        (Thread/sleep 1000)
        (recur (make-request! :post "/v1/account" {:auth true})
               (inc attempts))))
    (spit users-config (with-out-str
                         (pprint @test-users)))))

(defn load-test-user! []
  (println "loading token")
  (->> users-config
       (slurp)
       (edn/read-string)
       (reset! test-users)
       (first)
       (conj (:auth/auth0 state/system))
       (get-token!)
       (vector)
       (reset! tokens))
  (println "tokens" @tokens)
  (loop [response (make-request! :post "/v1/account" {:auth true})
         attempts 0]
    (when (= (:status response) 401)
      (println "attempt" attempts "failed")
      (println (select-keys response [:body :status]))
      (Thread/sleep 1000)
      (recur (make-request! :post "/v1/account" {:auth true})
             (inc attempts)))))

(defn- entity-id [entity]
  (some (fn [[k v]] (when (= "id" (name k)) v)) entity))

(defn- load-entities!
  "POSTs each entity to route after swapping any old ids it references for new
  ones. Records old id -> new id in the ids atom and returns the entities with
  :new-id assoc'd."
  [ids route entities]
  (mapv (fn [entity]
          (let [new-id (-> (make-request! :post (str "/v1/" route)
                                          {:auth true :body (update-vals entity #(get @ids % %))})
                           :body
                           :id)]
            (swap! ids assoc (entity-id entity) new-id)
            (assoc entity :new-id new-id)))
        entities))

(defn- load-children!
  "Loads the child entities of an already loaded entity, recursively.
  children is a seq of [child-key route-suffix grandchildren]."
  [ids route entity children]
  (reduce (fn [entity [child-key suffix grandchildren]]
            (let [child-route (str route "/" (:new-id entity) "/" suffix)]
              (->> (child-key entity)
                   (load-entities! ids child-route)
                   (mapv #(load-children! ids child-route % grandchildren))
                   (assoc entity child-key))))
          entity
          children))

(def ^:private seed-plan
  "[seed-key route children], in dependency order."
  [[:grocery "groceries" [[:grocery/units "units"]]]
   [:recipe "recipes" [[:recipe/ingredients "ingredients"]]]
   [:menu "menus" [[:menu/items "items" [[:menu-item/sizes "sizes"]]]]]
   [:user-order "orders" [[:user-order/items "items"]]]])

(defn load-seed-data!
  "Loads the seed data through the API. Every top level entity is created
  before any children so references between them (e.g. recipe ingredients)
  resolve. Returns a map of seed id -> new id."
  []
  (let [seed   (-> "dev/resources/seed.edn" (slurp) (edn/read-string))
        ids    (atom {})
        loaded (into {} (for [[k route] seed-plan]
                          [k (load-entities! ids route (k seed))]))
        loaded (reduce (fn [acc [k route children]]
                         (update acc k (partial mapv #(load-children! ids route % children))))
                       loaded
                       seed-plan)]
    (doseq [order (:user-order loaded)
            item  (:user-order/items order)]
      (make-request! :patch (str "/v1/orders/" (:new-id order) "/items/" (:new-id item) "/status")
                     {:auth true :body {:order-item/status :status/complete}}))
    @ids))

(defn- seed-amount
  "Converts a seed amount/unit pair into a datomic [qty unit-keyword] tuple."
  [amount unit]
  (when (and (some? amount) (some? unit))
    [(double amount) (keyword unit)]))

(defn- remove-nils [m]
  (into {} (remove (comp nil? val)) m))

(defn- seed-grocery-unit->datomic [unit]
  (remove-nils
   {:grocery-unit/source      (:grocery-unit/source unit)
    :grocery-unit/unit-cost   (some-> (:grocery-unit/unit-cost unit) double)
    :grocery-unit/unit-common (seed-amount (:grocery-unit/unit-common unit)
                                           (:grocery-unit/unit-common-type unit))
    :grocery-unit/unit-mass   (seed-amount (:grocery-unit/unit-mass unit)
                                           (:grocery-unit/unit-mass-type unit))
    :grocery-unit/unit-volume (seed-amount (:grocery-unit/unit-volume unit)
                                           (:grocery-unit/unit-volume-type unit))}))

(defn- seed-inst [s]
  (some-> s (java.time.Instant/parse) (java.util.Date/from)))

(defn- seed-ref
  "Resolves a seed id to the entity id it was inserted as."
  [ids seed-id]
  (when (some? seed-id)
    (or (get ids seed-id)
        (throw (ex-info "Seed id referenced before it was inserted" {:seed-id seed-id})))))

(defn- seed-grocery->datomic [_ids grocery]
  (remove-nils
   {:grocery/name       (:grocery/name grocery)
    :grocery/department (some-> (:grocery/department grocery) keyword)
    :grocery/deleted?   (boolean (:grocery/deleted grocery))
    :grocery/units      (mapv seed-grocery-unit->datomic (:grocery/units grocery))}))

(defn- seed-ingredient->datomic [ids ingredient]
  {:ingredient/ingredient (seed-ref ids (or (:ingredient/ingredient-grocery-id ingredient)
                                            (:ingredient/ingredient-recipe-id ingredient)))
   :ingredient/amount     (seed-amount (:ingredient/amount ingredient)
                                       (:ingredient/amount-unit ingredient))})

(defn- seed-instructions->datomic [instructions]
  (into []
        (map-indexed (fn [i text]
                       {:instruction/ordinal i
                        :instruction/text    text}))
        instructions))

(defn- seed-recipe->datomic [ids recipe]
  (remove-nils
   {:recipe/name                (:recipe/name recipe)
    :recipe/description         (:recipe/description recipe)
    :recipe/mystery?            (boolean (:recipe/is-mystery recipe))
    :recipe/mystery-description (:recipe/mystery-description recipe)
    :recipe/amount              (seed-amount (:recipe/amount recipe)
                                             (:recipe/amount-unit recipe))
    :recipe/source              (:recipe/source recipe)
    :recipe/deleted?            (boolean (:recipe/deleted recipe))
    :recipe/instructions        (seed-instructions->datomic (:recipe/instructions recipe))
    :recipe/ingredients         (mapv (partial seed-ingredient->datomic ids) (:recipe/ingredients recipe))}))

(defn- seed-menu-item-size->datomic [size]
  (remove-nils
   {:menu-item-size/amount             (seed-amount (:menu-item-size/amount size)
                                                    (:menu-item-size/amount-unit size))
    :menu-item-size/available-quantity (some-> (:menu-item-size/available-quantity size) long)}))

(defn- seed-menu-item->datomic [ids item]
  {:menu-item/recipe (seed-ref ids (:menu-item/recipe-id item))
   :menu-item/sizes  (mapv seed-menu-item-size->datomic (:menu-item/sizes item))})

(defn- seed-menu->datomic [ids menu]
  (remove-nils
   {:menu/name     (:menu/name menu)
    :menu/repeats? (boolean (:menu/repeats menu))
    :menu/active?  (boolean (:menu/active menu))
    :menu/duration (when (and (:menu/duration menu) (:menu/duration-type menu))
                     [(long (:menu/duration menu)) (keyword (:menu/duration-type menu))])
    :menu/end-time (seed-inst (:menu/end-time menu))
    :menu/deleted? (boolean (:menu/deleted menu))
    :menu/items    (mapv (partial seed-menu-item->datomic ids) (:menu/items menu))}))

(defn- seed-order-item->datomic [ids item]
  (remove-nils
   {:order-item/recipe         (seed-ref ids (:order-item/recipe-id item))
    :order-item/status         (some-> (:order-item/status item) keyword)
    :order-item/amount         (seed-amount (:order-item/amount item)
                                            (:order-item/amount-unit item))
    :order-item/menu-item-size (seed-ref ids (:order-item/menu-item-size-id item))}))

(defn- seed-order->datomic
  "Orders are given to account-id, not the seed's user, which won't exist in
  this environment."
  [account-id ids order]
  (remove-nils
   {:user-order/note       (:user-order/note order)
    :user-order/user       account-id
    :user-order/created-at (seed-inst (:user-order/created-at order))
    :user-order/deleted?   (boolean (:user-order/deleted order))
    :user-order/items      (mapv (partial seed-order-item->datomic ids) (:user-order/items order))}))

(defn- recipe-dependency-order
  "Orders recipes so each one comes after the recipes it uses as ingredients."
  [recipes]
  (let [deps #(set (keep :ingredient/ingredient-recipe-id (:recipe/ingredients %)))]
    (loop [remaining recipes
           inserted  #{}
           ordered   []]
      (if (empty? remaining)
        ordered
        (let [{ready true blocked false} (group-by #(every? inserted (deps %)) remaining)]
          (when (empty? ready)
            (throw (ex-info "Recipe ingredients reference a cycle or a recipe not in the seed"
                            {:recipe-ids (map :recipe/id blocked)})))
          (recur blocked
                 (into inserted (map :recipe/id ready))
                 (into ordered ready)))))))

(defn- menu-size-ids
  "Maps the seed menu's size ids to the inserted menu's size ids. Component
  order isn't preserved, so sizes are matched on [recipe amount]."
  [ids seed-menu inserted-menu]
  (let [size-key (fn [recipe-id amount] [recipe-id amount])
        inserted (for [item (:menu/items inserted-menu)
                       size (:menu-item/sizes item)]
                   [(size-key (-> item :menu-item/recipe :recipe/id) (:menu-item-size/amount size))
                    (:menu-item-size/id size)])
        by-key   (into {} inserted)]
    (when (not= (count inserted) (count by-key))
      (throw (ex-info "Menu has sizes that can't be told apart by recipe and amount"
                      {:menu (:menu/name seed-menu)})))
    (into {} (for [item (:menu/items seed-menu)
                   size (:menu-item/sizes item)]
               [(:menu-item-size/id size)
                (by-key (size-key (seed-ref ids (:menu-item/recipe-id item))
                                  (seed-amount (:menu-item-size/amount size)
                                               (:menu-item-size/amount-unit size))))]))))

(defn- insert-seeds!
  "Inserts each seed through the entity service, in order, and records seed id
  -> entity id. on-insert can add more ids from the inserted entity."
  ([ids conn seed-id ->entity seeds]
   (insert-seeds! ids conn seed-id ->entity seeds (fn [ids _ _] ids)))
  ([ids conn seed-id ->entity seeds on-insert]
   (reduce (fn [ids seed]
             (let [inserted (datomic/insert-entity! conn (->entity ids seed))]
               (-> ids
                   (assoc (seed-id seed) (datomic/entity-id inserted))
                   (on-insert seed inserted))))
           ids
           seeds)))

(defn load-datomic-seed-data!
  "Loads the seed file through the datomic entity service. Entities are
  inserted after the entities they reference, and seed ids are swapped for the
  inserted entity ids. All orders belong to user, the test user loaded by app
  initialization; its account is created if it doesn't exist. Returns a map of
  seed id -> datomic entity id."
  ([]
   (load-datomic-seed-data! (-> state/system :db/datomic :conn)
                            (or (first @test-users)
                                (throw (ex-info "No test user loaded; run init-app! first" {})))))
  ([conn user]
   (let [{:keys [grocery recipe menu user-order]} (-> "dev/resources/seed.edn"
                                                      (slurp)
                                                      (edn/read-string))
         ;; auth-id is unique, so this returns the account if it already exists
         account                                  (datomic/insert-entity! conn {:account/auth-id (:uid user)
                                                                                :account/name    (:username user)})]
     (-> {}
         (insert-seeds! conn :grocery/id seed-grocery->datomic grocery)
         (insert-seeds! conn :recipe/id seed-recipe->datomic (recipe-dependency-order recipe))
         (insert-seeds! conn :menu/id seed-menu->datomic menu
                        (fn [ids seed-menu inserted-menu]
                          (merge ids (menu-size-ids ids seed-menu inserted-menu))))
         (insert-seeds! conn :user-order/id
                        (partial seed-order->datomic (datomic/entity-id account))
                        user-order)))))

(defn init-app! []
  (if (.exists (io/file users-config))
    (load-test-user!)
    (make-test-users! 1))
  (load-seed-data!))

(ig-repl/set-prep!
 (fn []
   (let [base-config    (load-config! "resources/server-config.edn")
         _              (pprint base-config)
         jdbc-url       (or (-> base-config :db/postgres :jdbc-url)
                            (do
                              (when (nil? @db-container)
                                (println "resetting db")
                                (reset! db-container (doto (PostgreSQLContainer. "postgres:latest")
                                                       (.withDatabaseName "test_db")
                                                       (.withUsername "user")
                                                       (.withPassword "password")
                                                       (.start))))
                              (str (.getJdbcUrl @db-container)
                                   "&user=" (.getUsername @db-container)
                                   "&password=" (.getPassword @db-container))))
         task-system    (-> "resources/db-task-config.edn"
                            (load-config!)
                            (assoc-in [:db/postgres :jdbc-url] jdbc-url)
                            (init-system!))
         migration-task (:db-tasks/migration task-system)]
     (println "JDBC-URI:" (str (.getJdbcUrl @db-container)
                               "&user=" (.getUsername @db-container)
                               "&password=" (.getPassword @db-container)))
     (migration-task)
     (ig/halt! task-system)
     (-> base-config
         (assoc-in [:db/postgres :jdbc-url] jdbc-url)
         (assoc-in [:db/datomic :delete-on-halt?] true)
         (ig/expand)))))

(defn go!
  ([]
   (go! true))
  ([init-db?]
   (ig-repl/go)
   (when init-db? (init-app!))))
(defn halt! []
  (ig-repl/halt))
(defn ig-reset! []
  (ig-repl/reset)
  (init-app!))
(defn ig-reset-all! []
  (ig-repl/reset-all)
  (init-app!))

(comment
  (load-datomic-seed-data!)
  (datomic/extract-components
   datomic/components
   (first
    (datomic/list-entities! (-> state/system :db/datomic :conn) :menu :index-key :menu/name)))
  (datomic/extract-components
   datomic/components
   (first
    (filter :recipe/instructions
            (datomic/list-entities! (-> state/system :db/datomic :conn) :recipe))))
  (let [recipe (first
                (filter :recipe/instructions
                        (datomic/list-entities! (-> state/system :db/datomic :conn) :recipe)))]
    (pprint recipe)
    (pprint (datomic/update-entity!
             (-> state/system :db/datomic :conn)
             (-> recipe
                 (update :recipe/instructions (fn [instruction] (map #(update % :instruction/text str/upper-case) instruction)))
                 (update :recipe/ingredients (partial take 2))
                 (assoc :recipe/description "DELICIOSO")))))
  (datomic/extract-components
   {:foo  [:foo/bar]
    :fizz [:fizz/buzz]}
   {:foo/bar {:fizz/buzz [{:a/b 1} {:a/b 2}]}})
  (map #(auth0/delete-user! (:auth/auth0 state/system) (:user_id %))
       (filter #(str/starts-with? (:email %) "integration-test")
               (auth0/get-users! (:auth/auth0 state/system))))
  (spit
   "dev/resources/seed.edn"
   (with-out-str
     (pprint
      (into
       {}
       (map
        (fn [[k v]]
          (->> (make-request! :get (str "/v1/" v) {:auth true})
               :body
               (map (keyword (name k) "id"))
               (map #(make-request! :get (str "/v1/" v "/" %) {:auth true}))
               (map :body)
               (vector k)))
        {:recipe     "recipes"
         :grocery    "groceries"
         :user-order "orders"})))))
  (println *e)
  (go!)
  (halt!)
  (ig-reset!)
  (ig-reset-all!))
