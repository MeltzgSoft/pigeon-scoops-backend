(ns pigeon-scoops-backend.grocery.handlers
  (:require [pigeon-scoops-backend.crud :as crud]
            [pigeon-scoops-backend.db.datomic :as d]
            [pigeon-scoops-backend.middleware :as mw]
            [ring.util.response :as rr]))

(defn list-all-groceries! [{::mw/keys [datomic]}]
  (rr/response (mapv #(dissoc % :grocery/units)
                     (d/list-entities! datomic :grocery))))

(defn create-grocery! [{::mw/keys [datomic] {:keys [body]} :parameters}]
  (crud/create! datomic "/groceries" body))

(defn retrieve-grocery! [{::mw/keys [datomic] {{:keys [grocery-id]} :path} :parameters}]
  (if-let [grocery (crud/find-entity! datomic :grocery grocery-id)]
    (rr/response (update grocery :grocery/units vec))
    (crud/not-found :grocery grocery-id)))

(defn update-grocery! [{::mw/keys [datomic] {{:keys [grocery-id]} :path :keys [body]} :parameters}]
  (crud/update! datomic :grocery grocery-id (constantly body)))

(defn delete-grocery! [{::mw/keys [datomic] {{:keys [grocery-id]} :path} :parameters}]
  (crud/delete! datomic :grocery grocery-id))
