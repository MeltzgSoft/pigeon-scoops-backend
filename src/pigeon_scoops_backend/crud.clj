(ns pigeon-scoops-backend.crud
  "Request handling shared by the features whose API shape is their entity shape"
  (:require [pigeon-scoops-backend.db.datomic :as d]
            [pigeon-scoops-backend.responses :as responses]
            [ring.util.response :as rr]))

(defn- id-key [entity-type]
  (keyword (name entity-type) "id"))

(defn not-found [entity-type id]
  (rr/not-found {:type    (str (name entity-type) "-not-found")
                 :message (str (name entity-type) " not found")
                 :data    (str (name entity-type) "-id " id)}))

(defn find-entity! [datomic entity-type id]
  (d/retrieve-entity! datomic {(id-key entity-type) id}))

(defn invalid-refs-response!
  "400 if the entity refers to entities that don't exist, otherwise nil"
  [datomic entity]
  (when-let [invalid (seq (d/invalid-refs! datomic entity))]
    (rr/bad-request {:type    "invalid-reference"
                     :message "referenced entities do not exist"
                     :data    (vec invalid)})))

(defn invalid-components-response
  "400 if updated has component ids that current doesn't, otherwise nil"
  [{:keys [components]} current updated]
  (when-let [invalid (seq (d/invalid-component-ids components current updated))]
    (rr/bad-request {:type    "invalid-component"
                     :message "component ids must be from the same place in the stored entity and used once"
                     :data    (vec invalid)})))

(defn insert! [{:keys [refs] :as datomic} path entity & {:as opts}]
  (let [id (d/entity-id (d/insert-entity! datomic (d/refs->eids refs entity) opts))]
    (rr/created (str responses/api-root path "/" id) {:id id})))

(defn create!
  "Component ids in entity are ignored"
  [datomic path entity]
  (or (invalid-refs-response! datomic entity)
      (insert! datomic path entity)))

(defn update!
  "Replaces the stored entity with the one replace-fn makes from it. Components
  with an id are updated, those without are added, and those left out are deleted."
  [{:keys [refs] :as datomic} entity-type id replace-fn]
  (if-let [current (find-entity! datomic entity-type id)]
    (let [updated (assoc (replace-fn current) (id-key entity-type) id)]
      (or (invalid-refs-response! datomic updated)
          (invalid-components-response datomic current updated)
          (if (d/update-entity! datomic (d/refs->eids refs updated))
            (rr/status 204)
            (not-found entity-type id))))
    (not-found entity-type id)))

(defn delete!
  "Soft deletes the entity"
  [datomic entity-type id]
  (if (find-entity! datomic entity-type id)
    (do (d/delete-entity! datomic {(id-key entity-type) id} :soft? true)
        (rr/status 204))
    (not-found entity-type id)))
