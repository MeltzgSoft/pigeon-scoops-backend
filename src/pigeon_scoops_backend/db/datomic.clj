(ns pigeon-scoops-backend.db.datomic
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [datomic.api :as d]
            [integrant.core :as ig]
            [pigeon-scoops-backend.utils :refer [retry!]]))

(def loaded-schema!
  (-> "schema.edn"
      (io/resource)
      (slurp)
      (edn/read-string)))

(defmethod ig/init-key :db/datomic
  [_ {:keys [db-url connection-max-attempts connection-retry-delay-ms] :as config}]
  (retry!
   (fn []
     (d/create-database db-url)
     (assoc config :conn
            (let [conn (d/connect db-url)]
              @(d/transact conn loaded-schema!)
              conn)))
   {:max-attempts connection-max-attempts
    :delay-ms     connection-retry-delay-ms}))

(defmethod ig/halt-key! :db/datomic
  [_ {:keys [conn db-url delete-on-halt?]}]
  (d/release conn)
  (when delete-on-halt?
    (d/delete-database db-url)))

(defmethod ig/resolve-key :db/datomic
  [_ {:keys [conn]}]
  conn)

(defn entity-id->db-id [id-key entity]
  (update-keys entity #(if (= id-key %)
                         :db/id
                         %)))

(defn db-id->entity-id [id-key entity]
  (update-keys entity #(if (= :db/id %)
                         id-key
                         %)))

