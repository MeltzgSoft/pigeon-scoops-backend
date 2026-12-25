(ns pigeon-scoops-backend.db.datomic
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.walk :as w]
            [datomic.api :as d]
            [integrant.core :as ig]
            [pigeon-scoops-backend.utils :refer [retry!]]))

(def loaded-schema
  (-> "schema.edn"
      (io/resource)
      (slurp)
      (edn/read-string)))

(def indices (->> loaded-schema
                  (filter #(or (:db/index %) (:db/unique %)))
                  (group-by (comp keyword namespace :db/ident))
                  (#(update-vals % (partial map :db/ident)))))

(def components (->> loaded-schema
                     (filter :db/isComponent)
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

(defn- direct-components [component-map entity]
  (let [ens (keyword (entity-namespace entity))]
    (->> (component-map ens)
         (select-keys entity)
         (vals)
         (mapcat #(if (map? %) [%] %)))))

(defn extract-components
  "Recursively extract component entities"
  [component-map entity]
  (->> [entity]
       (iterate #(mapcat (partial direct-components component-map) %))
       (rest)
       (take-while seq)
       (apply concat)))

(defn retrieve-entity! [db-conn entity & opts]
  (let [db                         (d/db db-conn)
        {:keys [include-deleted?]} (apply hash-map opts)
        entity-id                  (entity-id entity)
        entity-namespace           (entity-namespace entity)
        entity                     (d/q '[:find (pull ?entity-id [*]) .
                                          :in $ ?entity-id]
                                        db
                                        entity-id)]
    (when (and (seq (dissoc entity :db/id))
               (or include-deleted?
                   (not ((keyword entity-namespace "deleted?") entity))))
      (->entity-ids db entity))))

(defn insert-entity! [db-conn entity]
  (let [tmp-id "new-id"
        ens    (entity-namespace entity)
        entity (remove-ids (d/db db-conn) entity)]
    (retrieve-entity!
     db-conn
     {(keyword ens "id")
      (get-in @(d/transact
                db-conn
                [(assoc entity :db/id tmp-id)])
              [:tempids tmp-id])})))

(defn update-entity! [db-conn entity & opts]
  (let [db                      (d/db db-conn)
        existing-entity         (->db-ids db (apply retrieve-entity! db-conn entity opts))
        updated-entity          (->db-ids db entity)
        remaining-component-ids (->> (extract-components components updated-entity)
                                     (keep :db/id)
                                     (set))
        to-retract              (->> (extract-components components existing-entity)
                                     (map :db/id)
                                     (remove remaining-component-ids)
                                     (map #(vector :db/retractEntity %)))]
    @(d/transact db-conn (conj (vec to-retract) updated-entity))
    (apply retrieve-entity! db-conn entity opts)))

(defn list-entities! [db-conn entity-namespace & opts]
  (let [db                       (d/db db-conn)
        {:keys [page
                page-size
                include-deleted?
                filter-preds
                index-key]}      (apply hash-map opts)
        index-keys               (entity-namespace indices)]
    (if (and (not index-key)
             (not= (count index-keys) 1))
      (throw (ex-info (str :index-key " was not provided and " entity-namespace " does not have exactly 1 index")
                      {:index-keys index-keys :entity-namespace entity-namespace}))
      (cond->> (d/index-pull
                db
                {:index    :avet
                 :selector '[*]
                 :start    [(or index-key (first index-keys))]})
        (not include-deleted?)
        (remove (keyword (name entity-namespace) "deleted?"))
        (seq filter-preds)
        (filter (apply every-pred filter-preds))
        (and page page-size)
        (drop (* page page-size))
        (not (nil? page-size))
        (take page-size)
        true
        (map (partial ->entity-ids db))))))

(defn delete-entity!
  [db-conn entity & opts]
  (let [{:keys [soft?]} (apply hash-map opts)
        ens             (entity-namespace entity)
        entity-id       (entity-id entity)]
    (if soft?
      @(d/transact db-conn [[:db/add entity-id (keyword ens "deleted?") true]])
      @(d/transact db-conn
                   [[:db/retractEntity entity-id]]))))

(defmethod ig/init-key :db/datomic
  [_ {:keys [db-url connection-max-attempts connection-retry-delay-ms] :as config}]
  (retry!
   (fn []
     (d/create-database db-url)
     (assoc config :conn
            (let [conn (d/connect db-url)]
              @(d/transact conn loaded-schema)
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
