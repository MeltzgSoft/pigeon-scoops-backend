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

(defn schema->refs
  "Set of the idents of ref attributes pointing at independent entities"
  [schema]
  (->> schema
       (filter #(and (= :db.type/ref (:db/valueType %))
                     (not (:db/isComponent %))))
       (map :db/ident)
       (set)))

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

(defn component-links
  "Every [parent-id component-id] in the entity, for components that have an id"
  [component-map entity]
  (->> (extract-components component-map entity)
       (cons entity)
       (mapcat (fn [parent]
                 (->> (direct-components component-map parent)
                      (keep entity-id)
                      (map (partial vector (entity-id parent))))))))

(defn invalid-component-ids
  "Ids of the components in updated that aren't under the same parent in
  existing, or are listed more than once. Writing these would let an entity take
  over another entity's components."
  [component-map existing updated]
  (let [links (component-links component-map updated)]
    (->> (concat (remove (set (component-links component-map existing)) links)
                 (keep (fn [[link n]] (when (< 1 n) link)) (frequencies links)))
         (map second)
         (distinct))))

(defn ref-maps
  "All the {:x/id id} values of ref attributes in the entity, at any depth"
  [refs entity]
  (->> (tree-seq coll? seq entity)
       (filter map?)
       (mapcat #(vals (select-keys % refs)))
       (filter map?)
       (distinct)))

(defn refs->eids
  "Replaces the {:x/id id} values of ref attributes, the shape entities are read
  in, with the raw ids insert-entity! needs"
  [refs entity]
  (w/postwalk
   (fn [val]
     (if (map? val)
       (reduce (fn [m ref]
                 (cond-> m
                   (map? (ref m)) (update ref entity-id)))
               val
               refs)
       val))
   entity))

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

(defn retrieve-entity!
  "nil when the id doesn't exist or belongs to another kind of entity"
  [{:keys [conn]} entity & opts]
  (let [db                         (d/db conn)
        {:keys [include-deleted?]} (apply hash-map opts)
        entity-id                  (entity-id entity)
        expected-namespace         (entity-namespace entity)
        entity                     (d/q '[:find (pull ?entity-id [*]) .
                                          :in $ ?entity-id]
                                        db
                                        entity-id)]
    (when (and (seq (dissoc entity :db/id))
               (= expected-namespace (entity-namespace entity))
               (or include-deleted?
                   (not ((keyword expected-namespace "deleted?") entity))))
      (->entity-ids db entity))))

(defn invalid-refs!
  "The entity's ref values that don't point at an entity of the kind they name"
  [{:keys [refs] :as datomic} entity]
  (remove #(retrieve-entity! datomic % :include-deleted? true)
          (ref-maps refs entity)))

(defn insert-entity!
  ":tx-data is transacted along with the entity"
  [{:keys [conn] :as datomic} entity & {:keys [tx-data]}]
  (let [tmp-id "new-id"
        ens    (entity-namespace entity)
        entity (remove-ids (d/db conn) entity)]
    (retrieve-entity!
     datomic
     {(keyword ens "id")
      (get-in @(d/transact
                conn
                (conj (vec tx-data) (assoc entity :db/id tmp-id)))
              [:tempids tmp-id])})))

(defn update-entity!
  "Replaces the stored entity with entity, which must be complete: attributes
  and components it leaves out are retracted. Returns nil without writing when
  the entity does not exist, or is soft deleted and :include-deleted? is not set.
  :tx-data is transacted along with the update."
  [{:keys [conn components] :as datomic} entity & opts]
  (let [db (d/db conn)]
    (when-let [existing-entity (some->> (apply retrieve-entity! datomic entity opts)
                                        (->db-ids db))]
      (let [updated-entity          (->db-ids db entity)
            component-map           components
            remaining-component-ids (->> (extract-components component-map updated-entity)
                                         (keep :db/id)
                                         (set))
            {:keys [tx-data]}       (apply hash-map opts)
            to-retract              (->> (extract-components component-map existing-entity)
                                         (map :db/id)
                                         (remove remaining-component-ids)
                                         (map #(vector :db/retractEntity %)))]
        @(d/transact conn (-> (vec to-retract)
                              (into (omitted-attribute-retractions component-map existing-entity updated-entity))
                              (into tx-data)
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

(defn- cas-failed? [exception]
  (->> exception
       (iterate ex-cause)
       (take-while some?)
       (some (comp (partial = :db.error/cas-failed) :db/error ex-data))
       (boolean)))

(defn retry-conflicts!
  "Runs operation, which reads and then transacts with :db/cas, again if what it
  read was changed before it transacted. Returns on-conflict if it keeps losing."
  [on-conflict operation]
  (loop [attempts 5]
    (let [result (try
                   (operation)
                   (catch Exception exception
                     (if (cas-failed? exception)
                       ::conflict
                       (throw exception))))]
      (cond
        (not= ::conflict result) result
        (< 1 attempts) (recur (dec attempts))
        :else on-conflict))))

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
                :refs (schema->refs schema)
                :indices (schema->indices schema))))
     {:max-attempts connection-max-attempts
      :delay-ms     connection-retry-delay-ms})))

(defmethod ig/halt-key! :db/datomic
  [_ {:keys [conn db-url delete-on-halt?]}]
  (d/release conn)
  (when delete-on-halt?
    (d/delete-database db-url)))

