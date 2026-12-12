(ns pigeon-scoops-backend.grocery.handlers
  (:require [pigeon-scoops-backend.grocery.db.datomic :as grocery-db]
            [pigeon-scoops-backend.middleware :as mw]
            [pigeon-scoops-backend.responses :as responses]
            [ring.util.response :as rr])
  (:import (java.util UUID)))

(defn list-all-groceries! [{::mw/keys [db-conn]}]
  (rr/response (vec (grocery-db/find-all-groceries! db-conn))))

(defn create-grocery! [{::mw/keys [db-conn] :as request}]
  (let [grocery    (-> request :parameters :body)
        grocery-id (grocery-db/insert-grocery! db-conn grocery)]
    (rr/created (str responses/base-url "/groceries/" grocery-id)
                {:id grocery-id})))

(defn retrieve-grocery! [{::mw/keys [db-conn] :as request}]
  (let [grocery-id (-> request :parameters :path :grocery-id)
        grocery    (grocery-db/find-grocery-by-id! db-conn grocery-id)]
    (if grocery
      (rr/response (update grocery :grocery/units
                           (partial mapv #(-> %
                                              (assoc :grocery-unit/unit-mass-type
                                                     (second (:grocery-unit/unit-mass %))
                                                     :grocery-unit/unit-volume-type
                                                     (second (:grocery-unit/unit-volume %))
                                                     :grocery-unit/unit-common-type
                                                     (second (:grocery-unit/unit-common %)))
                                              (update :grocery-unit/unit-mass first)
                                              (update :grocery-unit/unit-volume first)
                                              (update :grocery-unit/unit-common first)))))
      (rr/not-found {:type    "grocery-not-found"
                     :message "grocery not}found"
                     :data    (str "grocery-id " grocery-id)}))))

(defn update-grocery! [{::mw/keys [db-conn] :as request}]
  (let [grocery-id  (-> request :parameters :path :grocery-id)
        grocery     (-> request :parameters :body)
        successful? (grocery-db/update-grocery! db-conn (assoc grocery :grocery/id grocery-id))]
    (if successful?
      (rr/status 204)
      (rr/not-found {:type    "grocery-not-found"
                     :message "grocery not found"
                     :data    (str "grocery-id " grocery-id)}))))

(defn delete-grocery! [{::mw/keys [db-conn] :as request}]
  (let [grocery-id  (-> request :parameters :path :grocery-id)
        successful? (grocery-db/delete-grocery! db-conn grocery-id)]
    (if successful?
      (rr/status 204)
      (rr/not-found {:type    "grocery-not-found"
                     :message "grocery not found"
                     :data    (str "grocery-id " grocery-id)}))))


