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
            [pigeon-scoops-backend.db-tasks :as db-tasks]
            [pigeon-scoops-backend.db.postgres]
            [pigeon-scoops-backend.db.sql-migration :as sql-migration]
            [pigeon-scoops-backend.server]
            [pigeon-scoops-backend.utils :refer [load-config!]]
            [ring.mock.request :as mock])
  (:import (java.time Instant)
           (java.util Date UUID)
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
    (loop [response (make-request! :post "/v2/account" {:auth true})
           attempts 0]
      (when (= (:status response) 401)
        (println "attempt" attempts "failed")
        (Thread/sleep 1000)
        (recur (make-request! :post "/v2/account" {:auth true})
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
  (loop [response (make-request! :post "/v2/account" {:auth true})
         attempts 0]
    (when (= (:status response) 401)
      (println "attempt" attempts "failed")
      (println (select-keys response [:body :status]))
      (Thread/sleep 1000)
      (recur (make-request! :post "/v2/account" {:auth true})
             (inc attempts)))))

(defn- seed-inst [s]
  (some-> s (Instant/parse) (Date/from)))

(defn load-datomic-seed-data!
  "Imports the seed file, which has the shape of the SQL data, into datomic. All
  orders belong to user, the test user loaded by app initialization, instead of
  the seed's user, who won't exist in this environment. Returns a map of seed id
  -> datomic entity id."
  ([]
   (load-datomic-seed-data! (:db/datomic state/system)
                            (or (first @test-users)
                                (throw (ex-info "No test user loaded; run init-app! first" {})))))
  ([db {:keys [uid username]}]
   (->> (-> "dev/resources/seed.edn"
            (slurp)
            (edn/read-string)
            (assoc :account [{:account/id uid :account/name username}])
            (update :menu (partial map #(update % :menu/end-time seed-inst)))
            (update :user-order (partial map #(-> %
                                                  (assoc :user-order/user-id uid)
                                                  (update :user-order/created-at seed-inst)))))
        (sql-migration/import! db))))

(defn init-app! []
  (if (.exists (io/file users-config))
    (load-test-user!)
    (make-test-users! 1))
  (load-datomic-seed-data!))

(ig-repl/set-prep!
 (fn []
   (let [base-config (load-config! "resources/server-config.edn")
         _           (pprint base-config)
         jdbc-url    (or (-> base-config :db/postgres :jdbc-url)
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
                                "&password=" (.getPassword @db-container))))]
     (println "JDBC-URI:" (str (.getJdbcUrl @db-container)
                               "&user=" (.getUsername @db-container)
                               "&password=" (.getPassword @db-container)))
     (-> "resources/db-task-config.edn"
         (load-config!)
         (assoc-in [:db/postgres :jdbc-url] jdbc-url)
         (db-tasks/run-task! :db-tasks/migration))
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
          (->> (make-request! :get (str "/v2/" v) {:auth true})
               :body
               (map (keyword (name k) "id"))
               (map #(make-request! :get (str "/v2/" v "/" %) {:auth true}))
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
