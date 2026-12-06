(ns pigeon-scoops-backend.db.postgres
  (:require [clojure.tools.logging :as log]
            [integrant.core :as ig]
            [next.jdbc :as jdbc]
            [next.jdbc.connection :as njc]
            [next.jdbc.result-set :as rs]
            [pigeon-scoops-backend.utils :refer [retry!]])
  (:import (com.zaxxer.hikari HikariDataSource)
           (java.sql Array)))

(defn create-pool! [jdbc-url]
  (let [pool (njc/->pool HikariDataSource {:jdbcUrl jdbc-url})]
    (try
      (with-open [_connection (.getConnection pool)]
        pool)
      (catch Exception exception
        (.close pool)
        (throw exception)))))

(defmethod ig/init-key :db/postgres
  [_ {:keys [jdbc-url connection-max-attempts connection-retry-delay-ms]
      :or   {connection-max-attempts   10
             connection-retry-delay-ms 3000}}]
  (log/info "Configured DB")
  (extend-protocol rs/ReadableColumn
    Array
    (read-column-by-label [v _]
      (vec (.getArray v)))                                  ; Convert the SQL array into a vector
    (read-column-by-index [v _ _]
      (vec (.getArray v))))                                 ; Convert the SQL array into a vector
  (jdbc/with-options
    (retry! #(create-pool! jdbc-url)
            {:max-attempts connection-max-attempts
             :delay-ms     connection-retry-delay-ms})
    jdbc/snake-kebab-opts))

(defmethod ig/halt-key! :db/postgres [_ config]
  (.close ^HikariDataSource (:connectable config)))
