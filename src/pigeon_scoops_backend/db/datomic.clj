(ns pigeon-scoops-backend.db.datomic
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.walk :as w]
            [datomic.api :as d]
            [integrant.core :as ig]
            [pigeon-scoops-backend.utils :refer [retry!]]))

(def loaded-schema!
  (-> "schema.edn"
      (io/resource)
      (slurp)
      (edn/read-string)))

(def index-map (->> loaded-schema!
                    (filter :db/index)
                    (group-by (comp keyword namespace :db/ident))
                    (#(update-vals % (partial map :db/ident)))))

(defn entity-namespace [entity]
  (let [namespaces (->> entity
                        (keys)
                        (map namespace)
                        (remove (partial = "db"))
                        (set))]
    (when (= (count namespaces) 1)
      (first namespaces))))

(defn entity-id [entity]
  (let [ens (entity-namespace entity)]
    ((keyword ens "id") entity)))

(defn update-maps [operation db entity]
  (w/postwalk
   (fn [val]
     (if (map? val)
       (operation db val)
       val))
   entity))

(def id-key?
  (comp (partial = :id)
        keyword
        name))

(def remove-ids
  (partial
   update-maps
   (fn [_ m]
     (->> m
          (remove (comp id-key? first))
          (into {})))))

(def ->db-ids
  (partial
   update-maps
   (fn [_ m]
     (update-keys m #(if (id-key? %)
                       :db/id
                       %)))))

(def ->entity-ids
  (partial
   update-maps
   (fn [db m]
     (let [ens (or (entity-namespace m)
                   (when-let [db-id (:db/id m)]
                     (->> db-id
                          (d/entity db)
                          (keys)
                          (first)
                          (namespace))))]
       (update-keys m #(if (and (id-key? %) ens)
                         (keyword ens "id")
                         %))))))

(defn insert-entity! [db-conn entity]
  (let [tmp-id "new-id"
        entity (remove-ids entity)]
    (get-in @(d/transact
              db-conn
              [(assoc entity :db/id tmp-id)])
            [:tempids tmp-id])))

(defn retrieve-entity! [db-conn entity & opts]
  (let [db                         (d/db db-conn)
        {:keys [include-deleted?]} (into {} opts)
        entity-id                  (entity-id entity)
        entity-namespace           (entity-namespace entity)
        entity                     (d/q '[:find (pull ?entity-id [*]) .
                                          :in $ ?entity-id]
                                        db
                                        entity-id)]
    (when (or include-deleted?
              (not ((keyword entity-namespace "deleted?") entity)))
      (->entity-ids db entity))))

(defn list-entities! [db-conn entity-key & opts]
  (let [db                       (d/db db-conn)
        {:keys [page page-size]} (apply hash-map opts)
        index-keys               (entity-key index-map)]
    (if (not= (count index-keys) 1)
      (throw (ex-info (str :index-key " was not provided and " entity-key " does not have exactly 1 index")
                      {:index-keys index-keys :entity-key entity-key}))
      (cond->> (d/index-pull
                db
                {:index    :avet
                 :selector '[*]
                 :start    [(first index-keys)]})
        (and page page-size)
        (drop (* page page-size))
        (not (nil? page-size))
        (take page-size)
        true
        (map (partial ->entity-ids db))))))

(defn delete-entity!
  ([db-conn entity]
   (delete-entity! db-conn entity false))
  ([db-conn entity & opts]
   (let [{:keys [soft?]} (into {} opts)
         ens             (entity-namespace entity)
         entity-id       (entity-id entity)]
     (if soft?
       @(d/transact db-conn [[:db/add entity-id (keyword ens "deleted?") true]])
       @(d/transact db-conn
                    [[:db/retractEntity entity-id]])))))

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
