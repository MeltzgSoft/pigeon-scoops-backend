(ns pigeon-scoops-backend.user-order.db
  (:require [datomic.api :as datomic]
            [pigeon-scoops-backend.db.datomic :as d]
            [pigeon-scoops-backend.user-order.transforms :as transforms]))

(defn find-sizes!
  "Map of id to menu-item-size for the sizes the order items refer to"
  [datomic order-items]
  (->> order-items
       (keep :order-item/menu-item-size)
       (distinct)
       (keep (partial d/retrieve-entity! datomic))
       (into {} (map (juxt :menu-item-size/id identity)))))

(defn assoc-size-quantities! [datomic order-items]
  (mapv (partial transforms/assoc-size-quantity (find-sizes! datomic order-items))
        order-items))

(defn find-all-orders! [datomic]
  (d/list-entities! datomic :user-order :index-key :user-order/created-at))

(defn find-orders-by-user! [{:keys [conn] :as datomic} auth-id]
  (when auth-id
    (->> (datomic/q '[:find [?order ...]
                      :in $ ?auth-id
                      :where
                      [?user :account/auth-id ?auth-id]
                      [?order :user-order/user ?user]]
                    (datomic/db conn)
                    auth-id)
         (keep #(d/retrieve-entity! datomic {:user-order/id %}))
         (sort-by :user-order/created-at))))

(defn find-order-owner!
  "The auth id of the user that made the order"
  [datomic order-id]
  (some->> (d/retrieve-entity! datomic {:user-order/id order-id})
           (:user-order/user)
           (d/retrieve-entity! datomic)
           (:account/auth-id)))

(defn find-items-by-status! [{:keys [conn] :as datomic} status]
  (->> (datomic/q '[:find [?item ...]
                    :in $ ?status
                    :where [?item :order-item/status ?status]]
                  (datomic/db conn)
                  status)
       (map #(d/retrieve-entity! datomic {:order-item/id %}))))

(defn bulk-status-update!
  "Moves the recipes' order items from each status that is a key of
  status-updates to the status it maps to"
  [{:keys [conn]} status-updates recipe-ids]
  (when (= ::conflict
           (d/retry-conflicts!
            ::conflict
            #(->> (datomic/q '[:find ?item ?status
                               :in $ [?recipe ...] [?status ...]
                               :where
                               [?item :order-item/recipe ?recipe]
                               [?item :order-item/status ?status]]
                             (datomic/db conn)
                             recipe-ids
                             (keys status-updates))
                  (mapv (fn [[item status]]
                          [:db/cas item :order-item/status status (status-updates status)]))
                  (datomic/transact conn)
                  (deref))))
    (throw (ex-info "Order items kept changing during a bulk status update" {:recipe-ids recipe-ids}))))
