(ns pigeon-scoops-backend.grocery.db.datomic
  (:require [datomic.api :as d]
            [pigeon-scoops-backend.db.datomic :refer [db-id->entity-id entity-id->db-id]]))

(defn- ->db-ids [grocery]
  (-> (entity-id->db-id :grocery/id grocery)
      (update :grocery/units (partial map (partial entity-id->db-id :grocery-unit/id)))))

(defn- ->entity-ids [grocery]
  (-> (db-id->entity-id :grocery/id grocery)
      (update :grocery/units (partial map (partial db-id->entity-id :grocery-unit/id)))))

(defn find-all-groceries!
  ([conn]
   (find-all-groceries! conn false))
  ([conn include-deleted?]
   (->> {:index    :avet
         :selector '[*]
         :start    [:grocery/name]}
        (d/index-pull (d/db conn))
        (remove #(and (not include-deleted?)
                      (:grocery/deleted? %)))
        (map ->entity-ids))))

(defn find-grocery-by-id! [conn grocery-id]
  (some-> (d/q '[:find (pull ?grocery-id [*]) .
                 :where (not [?grocery-id :grocery/deleted? true])
                 :in $ ?grocery-id]
               (d/db conn)
               grocery-id)
          (->entity-ids)))

(defn insert-grocery! [conn grocery]
  (let [tid     "temp-id"
        grocery (-> grocery
                    (dissoc :db/id :grocery/id)
                    (update :grocery/units (partial map #(dissoc % :db/id :grocery-unit/id))))]
    (get-in @(d/transact
              conn
              [(assoc grocery :db/id tid)])
            [:tempids tid])))

(defn update-grocery! [conn grocery]
  (let [grocery (->db-ids grocery)]
    (when-let [{:grocery/keys [units]} (->db-ids (find-grocery-by-id! conn (:db/id grocery)))]
      (let [units-to-keep (set (remove nil? (map :db/id (:grocery/units grocery))))]
        @(d/transact conn (conj (->> units
                                     (map :db/id)
                                     (remove units-to-keep)
                                     (map (partial vector :db/retractEntity)))
                                (->db-ids grocery)))))))

(defn delete-grocery! [conn grocery-id]
  @(d/transact conn [[:db/add grocery-id :grocery/deleted? true]]))

