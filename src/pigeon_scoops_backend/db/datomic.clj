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

(defn- group-idents-by-namespace [attrs]
  (->> attrs
       (group-by (comp keyword namespace :db/ident))
       (#(update-vals % (partial map :db/ident)))))

(defn schema->indices
  "Map of entity namespace keyword to the idents of its indexed or unique attributes"
  [schema]
  (->> schema
       (filter #(or (:db/index %) (:db/unique %)))
       (group-idents-by-namespace)))

(defn schema->components
  "Map of entity namespace keyword to the idents of its component attributes"
  [schema]
  (->> schema
       (filter :db/isComponent)
       (group-idents-by-namespace)))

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

(defn omitted-attribute-retractions
  "Retractions for the attributes existing has that updated left out, on the
  entity and on each component kept by id. Component attributes are left to
  component retraction and deleted? flags to delete-entity!."
  [component-map existing updated]
  (let [component-attrs (set (mapcat val component-map))
        existing-by-id  (->> (extract-components component-map existing)
                             (cons existing)
                             (map (juxt :db/id identity))
                             (into {}))]
    (for [entity (cons updated (extract-components component-map updated))
          :let   [eid (:db/id entity)
                  old (existing-by-id eid)]
          :when  old
          attr   (keys old)
          :when  (not (or (contains? entity attr)
                          (= :db/id attr)
                          (component-attrs attr)
                          (= "deleted?" (name attr))))]
      [:db/retract eid attr])))

(defn retrieve-entity! [{:keys [conn]} entity & opts]
  (let [db                         (d/db conn)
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

(defn insert-entity! [{:keys [conn] :as datomic} entity]
  (let [tmp-id "new-id"
        ens    (entity-namespace entity)
        entity (remove-ids (d/db conn) entity)]
    (retrieve-entity!
     datomic
     {(keyword ens "id")
      (get-in @(d/transact
                conn
                [(assoc entity :db/id tmp-id)])
              [:tempids tmp-id])})))

(defn update-entity!
  "Replaces the stored entity with entity, which must be complete: attributes
  and components it leaves out are retracted. Returns nil without writing when
  the entity does not exist, or is soft deleted and :include-deleted? is not set"
  [{:keys [conn components] :as datomic} entity & opts]
  (let [db (d/db conn)]
    (when-let [existing-entity (some->> (apply retrieve-entity! datomic entity opts)
                                        (->db-ids db))]
      (let [updated-entity          (->db-ids db entity)
            component-map           components
            remaining-component-ids (->> (extract-components component-map updated-entity)
                                         (keep :db/id)
                                         (set))
            to-retract              (->> (extract-components component-map existing-entity)
                                         (map :db/id)
                                         (remove remaining-component-ids)
                                         (map #(vector :db/retractEntity %)))]
        @(d/transact conn (-> (vec to-retract)
                              (into (omitted-attribute-retractions component-map existing-entity updated-entity))
                              (conj updated-entity)))
        (apply retrieve-entity! datomic entity opts)))))

(defn list-entities! [{:keys [conn indices]} entity-namespace & opts]
  (let [db                       (d/db conn)
        {:keys [page
                page-size
                include-deleted?
                filter-preds
                index-key]}      (apply hash-map opts)
        index-keys               (indices entity-namespace)]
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
  [{:keys [conn]} entity & opts]
  (let [{:keys [soft?]} (apply hash-map opts)
        ens             (entity-namespace entity)
        entity-id       (entity-id entity)]
    (if soft?
      @(d/transact conn [[:db/add entity-id (keyword ens "deleted?") true]])
      @(d/transact conn
                   [[:db/retractEntity entity-id]]))))

(defmethod ig/init-key :db/datomic
  [_ {:keys [db-url connection-max-attempts connection-retry-delay-ms schema] :as config}]
  (let [schema (or schema loaded-schema)]
    (retry!
     (fn []
       (d/create-database db-url)
       (let [conn (d/connect db-url)]
         @(d/transact conn schema)
         (assoc config
                :conn conn
                :schema schema
                :components (schema->components schema)
                :indices (schema->indices schema))))
     {:max-attempts connection-max-attempts
      :delay-ms     connection-retry-delay-ms})))

(defmethod ig/halt-key! :db/datomic
  [_ {:keys [conn db-url delete-on-halt?]}]
  (d/release conn)
  (when delete-on-halt?
    (d/delete-database db-url)))

