(ns user
  (:require [clj-http.client :as http]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :refer [pprint]]
            [clojure.string :as str]
            [clojure.walk :as w]
            [datomic.api :as d]
            [integrant.core :as ig]
            [integrant.repl :as ig-repl]
            [integrant.repl.state :as state]
            [malli.core :as m]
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

(defn- seed-grocery->datomic [grocery]
  (remove-nils
   {:db/id              (:grocery/id grocery)
    :grocery/name       (:grocery/name grocery)
    :grocery/department (some-> (:grocery/department grocery) keyword)
    :grocery/deleted?   (boolean (:grocery/deleted grocery))
    :grocery/units      (mapv seed-grocery-unit->datomic (:grocery/units grocery))}))

(defn- seed-inst [s]
  (some-> s (java.time.Instant/parse) (java.util.Date/from)))

(defn- seed-ingredient->datomic [ingredient]
  {:ingredient/ingredient (or (:ingredient/ingredient-grocery-id ingredient)
                              (:ingredient/ingredient-recipe-id ingredient))
   :ingredient/amount     (seed-amount (:ingredient/amount ingredient)
                                       (:ingredient/amount-unit ingredient))})

(defn- seed-instructions->datomic [instructions]
  (into []
        (map-indexed (fn [i text]
                       {:instruction/ordinal i
                        :instruction/text    text}))
        instructions))

(defn- seed-recipe->datomic [recipe]
  (remove-nils
   {:db/id                      (:recipe/id recipe)
    :recipe/name                (:recipe/name recipe)
    :recipe/description         (:recipe/description recipe)
    :recipe/mystery?            (boolean (:recipe/is-mystery recipe))
    :recipe/mystery-description (:recipe/mystery-description recipe)
    :recipe/amount              (seed-amount (:recipe/amount recipe)
                                             (:recipe/amount-unit recipe))
    :recipe/source              (:recipe/source recipe)
    :recipe/deleted?            (boolean (:recipe/deleted recipe))
    :recipe/instructions        (seed-instructions->datomic (:recipe/instructions recipe))
    :recipe/ingredients         (mapv seed-ingredient->datomic (:recipe/ingredients recipe))}))

(defn- seed-menu-item-size->datomic [size]
  (remove-nils
   {:db/id                             (:menu-item-size/id size)
    :menu-item-size/amount             (seed-amount (:menu-item-size/amount size)
                                                    (:menu-item-size/amount-unit size))
    :menu-item-size/available-quantity (some-> (:menu-item-size/available-quantity size) long)}))

(defn- seed-menu-item->datomic [item]
  {:menu-item/recipe (:menu-item/recipe-id item)
   :menu-item/sizes  (mapv seed-menu-item-size->datomic (:menu-item/sizes item))})

(defn- seed-menu->datomic [menu]
  (remove-nils
   {:db/id         (:menu/id menu)
    :menu/name     (:menu/name menu)
    :menu/repeats? (boolean (:menu/repeats menu))
    :menu/active?  (boolean (:menu/active menu))
    :menu/duration (when (and (:menu/duration menu) (:menu/duration-type menu))
                     [(long (:menu/duration menu)) (keyword (:menu/duration-type menu))])
    :menu/end-time (seed-inst (:menu/end-time menu))
    :menu/deleted? (boolean (:menu/deleted menu))
    :menu/items    (mapv seed-menu-item->datomic (:menu/items menu))}))

(defn- seed-account->datomic
  "The seed has no accounts, so one is made per user referenced by an order.
  auth-id is unique, so this upserts if the account already exists."
  [user-id]
  {:db/id           user-id
   :account/auth-id user-id})

(defn- seed-order-item->datomic [item]
  (remove-nils
   {:order-item/recipe         (:order-item/recipe-id item)
    :order-item/status         (some-> (:order-item/status item) keyword)
    :order-item/amount         (seed-amount (:order-item/amount item)
                                            (:order-item/amount-unit item))
    :order-item/menu-item-size (:order-item/menu-item-size-id item)}))

(defn- seed-order->datomic [order]
  (remove-nils
   {:db/id                 (:user-order/id order)
    :user-order/note       (:user-order/note order)
    :user-order/user       (:user-order/user-id order)
    :user-order/created-at (seed-inst (:user-order/created-at order))
    :user-order/deleted?   (boolean (:user-order/deleted order))
    :user-order/items      (mapv seed-order-item->datomic (:user-order/items order))}))

(defn load-datomic-seed-data!
  "Loads the seed file into datomic in a single transaction. The seed ids are
  used as tempids so entities can reference each other (ingredients ->
  groceries/recipes, menu items/order items -> recipes, order items -> menu
  item sizes, orders -> accounts). Returns a map of seed id -> datomic entity id."
  ([]
   (load-datomic-seed-data! (-> state/system :db/datomic :conn)))
  ([conn]
   (let [{:keys [grocery recipe menu user-order]} (-> "dev/resources/seed.edn"
                                                      (slurp)
                                                      (edn/read-string))
         tx-data                                  (concat (map seed-grocery->datomic grocery)
                                                          (map seed-recipe->datomic recipe)
                                                          (map seed-menu->datomic menu)
                                                          (->> user-order
                                                               (keep :user-order/user-id)
                                                               (distinct)
                                                               (map seed-account->datomic))
                                                          (map seed-order->datomic user-order))]
     (:tempids @(d/transact conn tx-data)))))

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
  (datomic/list-entities! (-> state/system :db/datomic :conn) :recipe :page-size 3 :page 2)
  (into {} (partition 2 '(:foo 2 :bar 3)))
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
