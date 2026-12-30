(ns pigeon-scoops-backend.user-order.handlers
  (:require [pigeon-scoops-backend.account.db :as account-db]
            [pigeon-scoops-backend.crud :as crud]
            [pigeon-scoops-backend.db.datomic :as d]
            [pigeon-scoops-backend.menu.db :as menu-db]
            [pigeon-scoops-backend.middleware :as mw]
            [pigeon-scoops-backend.recipe.db :as recipe-db]
            [pigeon-scoops-backend.user-order.db :as order-db]
            [pigeon-scoops-backend.user-order.transforms :as transforms]
            [pigeon-scoops-backend.utils :refer [production-manager? combine-amounts]]
            [ring.util.response :as rr])
  (:import (java.util Date)))

(defn- entity->order!
  "Adds the parts of an order that are derived or stored on other entities"
  [datomic {:user-order/keys [items] :as order}]
  (-> order
      (assoc :user-order/status (transforms/infer-order-status items)
             :user-order/items (order-db/assoc-size-quantities! datomic items))
      (update :user-order/user (partial d/retrieve-entity! datomic))))

(defn list-all-orders! [{::mw/keys [datomic] {{:keys [admin detailed]} :query} :parameters :as request}]
  (let [orders (if (and admin (production-manager? request))
                 (order-db/find-all-orders! datomic)
                 (order-db/find-orders-by-user! datomic (-> request :claims :sub)))]
    (rr/response (mapv #(cond-> (entity->order! datomic %)
                          (not detailed) (dissoc :user-order/items))
                       orders))))

(defn retrieve-order! [{::mw/keys [datomic] {{:keys [order-id]} :path} :parameters}]
  (if-let [order (crud/find-entity! datomic :user-order order-id)]
    (rr/response (entity->order! datomic order))
    (crud/not-found :user-order order-id)))

(defn- plan-items!
  "Works out what replacing an order's items involves. Returns the :items to
  store and the :tx-data to store them with, or an :error response."
  [datomic request current-items items]
  (let [production-manager? (production-manager? request)
        active-sizes        (when-not production-manager?
                              (menu-db/active-sizes-by-recipe! datomic))
        changes             (transforms/item-changes current-items items)
        sizes               (order-db/find-sizes! datomic (concat current-items items))
        stock               (transforms/stock-changes sizes changes)
        error               (some (partial transforms/change-error production-manager? active-sizes) changes)
        insufficient-size   (transforms/insufficient-size sizes stock)]
    (cond
      error
      {:error (rr/status (rr/response (:body error)) (:status error))}
      insufficient-size
      {:error (rr/bad-request {:type    "insufficient-quantity"
                               :message "Not enough quantity available for this size"
                               :data    {:menu-item-size/id insufficient-size}})}
      :else
      {:items   (vec (keep :new changes))
       :tx-data (concat (transforms/stock-tx sizes stock)
                        (transforms/status-tx changes))})))

(def ^:private conflict
  (rr/status (rr/response {:type    "conflict"
                           :message "the order or its stock was changed by another request"})
             409))

(defn create-order! [{::mw/keys [datomic] {:keys [body]} :parameters :as request}]
  (d/retry-conflicts!
   conflict
   #(let [auth-id (-> request :claims :sub)
          account (account-db/find-account-by-auth-id! datomic auth-id)
          ;; ids are ignored when creating
          items (map (fn [item] (dissoc item :order-item/id)) (:user-order/items body))]
      (if-not account
        (rr/bad-request {:type    "account-not-found"
                         :message "an account is required to order"
                         :data    (str "account " auth-id)})
        (or (crud/invalid-refs-response! datomic body)
            (let [{:keys [error items tx-data]} (plan-items! datomic request [] items)]
              (or error
                  (crud/insert! datomic "/orders"
                                (assoc body
                                       :user-order/user (:account/id account)
                                       :user-order/created-at (Date.)
                                       :user-order/items items)
                                :tx-data tx-data))))))))

(defn update-order! [{::mw/keys [datomic] {{:keys [order-id]} :path :keys [body]} :parameters :as request}]
  (d/retry-conflicts!
   conflict
   #(if-let [current (crud/find-entity! datomic :user-order order-id)]
      (let [order (merge body (select-keys current [:user-order/id :user-order/user :user-order/created-at]))]
        (or (crud/invalid-refs-response! datomic order)
            (crud/invalid-components-response datomic current order)
            (let [{:keys [error items tx-data]} (plan-items! datomic
                                                             request
                                                             (:user-order/items current)
                                                             (:user-order/items order))]
              (or error
                  (do (d/update-entity! datomic
                                        (d/refs->eids (:refs datomic) (assoc order :user-order/items items))
                                        :tx-data tx-data)
                      (rr/status 204))))))
      (crud/not-found :user-order order-id))))

(defn delete-order! [{::mw/keys [datomic] {{:keys [order-id]} :path} :parameters}]
  (if (seq (:user-order/items (crud/find-entity! datomic :user-order order-id)))
    (rr/bad-request {:type    "non-empty-order"
                     :message "Order can only be deleted if they have no items"
                     :data    (str "order-id " order-id)})
    (crud/delete! datomic :user-order order-id)))

(defn retrieve-order-bom! [{::mw/keys [datomic] {{:keys [order-id]} :path} :parameters}]
  (->> (crud/find-entity! datomic :user-order order-id)
       (:user-order/items)
       (map (fn [{:order-item/keys [recipe amount]}]
              (assoc recipe :recipe/amount amount)))
       (recipe-db/grocery-bom! datomic)
       (rr/response)))

(defn list-in-progress-items! [{::mw/keys [datomic] {{:keys [separate-sizes]} :query} :parameters}]
  (let [discriminants (cond-> [:order-item/recipe]
                        separate-sizes (conj :order-item/menu-item-size))]
    (->> (apply combine-amounts
                (order-db/find-items-by-status! datomic :status/in-progress)
                :order-item/amount
                discriminants)
         (map #(select-keys % (into [:order-item/status :order-item/amount] discriminants)))
         (order-db/assoc-size-quantities! datomic)
         (rr/response))))

(defn complete-orders-for-recipe! [{::mw/keys [datomic] {{:keys [recipe-id]} :path} :parameters}]
  (order-db/bulk-status-update! datomic {:status/in-progress :status/complete} [recipe-id])
  (rr/status 204))
