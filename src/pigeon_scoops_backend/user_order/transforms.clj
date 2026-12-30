(ns pigeon-scoops-backend.user-order.transforms
  (:require [pigeon-scoops-backend.units.common :as units]
            [pigeon-scoops-backend.user-order.schema :refer [status terminal?]]))

(defn infer-order-status [order-items]
  (if (empty? order-items)
    :status/draft
    (->> order-items
         (map :order-item/status)
         (apply max-key #(- (.indexOf status %))))))

(defn can-submit? [available-quantity qty]
  (or (nil? available-quantity) (neg? available-quantity) (>= available-quantity qty)))

(defn- size-id [order-item]
  (get-in order-item [:order-item/menu-item-size :menu-item-size/id]))

(defn size-quantity
  "How many of a menu-item-size make up an order item's amount. nil if their
  units aren't comparable."
  [{[amount amount-unit] :order-item/amount} {[size-amount size-unit] :menu-item-size/amount}]
  (some->> (units/convert size-amount size-unit amount-unit)
           (/ amount)))

(defn assoc-size-quantity
  "sizes is a map of id to menu-item-size"
  [sizes order-item]
  (let [quantity (some->> (size-id order-item)
                          (sizes)
                          (size-quantity order-item))]
    (cond-> order-item
      quantity (assoc :order-item/menu-item-size-quantity quantity))))

(defn item-changes
  "Pairs an order's current items with the items replacing them, as maps of :old
  and :new. :old is nil for added items and :new is nil for removed ones. Items
  keep their status if a new one isn't given; added items default to draft."
  [current-items items]
  (let [current-by-id (into {} (map (juxt :order-item/id identity)) current-items)
        kept-ids      (set (keep :order-item/id items))]
    (concat
     (for [item items
           :let [old (current-by-id (:order-item/id item))]]
       {:old old
        :new (update item :order-item/status #(or % (:order-item/status old) :status/draft))})
     (for [old   current-items
           :when (not (kept-ids (:order-item/id old)))]
       {:old old :new nil}))))

(defn- content [order-item]
  (select-keys order-item [:order-item/recipe :order-item/amount :order-item/menu-item-size]))

(defn- made-from-size? [order-item size]
  (some-> (size-quantity order-item size)
          (mod 1)
          (zero?)))

(defn change-error
  "Why a change made by item-changes isn't allowed, as a map of the response
  :status and :body, or nil if it is. active-sizes is a map of the id of each
  recipe on an active menu to its menu-item-sizes. Production managers can order
  recipes and amounts that aren't on a menu, and make any change of status."
  [production-manager? active-sizes {:keys [old new]}]
  (let [old-status (:order-item/status old :status/draft)
        new-status (:order-item/status new)
        edited?    (and new (not= (content old) (content new)))
        recipe-id  (get-in new [:order-item/recipe :recipe/id])]
    (cond
      (nil? new)
      (when (terminal? old-status)
        {:status 400
         :body   {:type    "non-deletable-status"
                  :message (str "Cannot delete an order item that is " old-status)
                  :data    old-status}})
      (and edited? (not= old-status :status/draft))
      {:status 400
       :body   {:type    "recipe-not-editable"
                :message "only draft order items can be changed"
                :data    (str "status " old-status)}}
      production-manager?
      nil
      (and edited? (not (contains? active-sizes recipe-id)))
      {:status 400
       :body   {:type    "recipe-not-in-active-menu"
                :message "recipe is not in an active menu"
                :data    (str "recipe-id " recipe-id)}}
      (and edited? (not-any? (partial made-from-size? new) (active-sizes recipe-id)))
      {:status 400
       :body   {:type    "no-valid-size-order-amount"
                :message "order amount cannot be made from any active item size"
                :data    (active-sizes recipe-id)}}
      (= old-status new-status)
      nil
      (not (#{:status/draft :status/submitted :status/canceled} new-status))
      {:status 401
       :body   {:type    :authorization-required
                :message (str "only admins can set the status to " new-status)
                :data    new}}
      (#{:status/in-progress :status/complete :status/canceled} old-status)
      {:status 401
       :body   {:type    :authorization-required
                :message (str "only admins can change the status of items in " old-status)
                :data    new}})))

(defn stock-changes
  "Map of menu-item-size id to the quantity the changes take from its stock.
  Submitting an item takes stock; deleting a submitted item, or returning it to
  draft, puts it back and is negative."
  [sizes changes]
  (let [quantity (fn [item]
                   (long (or (:order-item/menu-item-size-quantity (assoc-size-quantity sizes item)) 0)))]
    (->> (for [{:keys [old new]} changes
               :let              [old-status (:order-item/status old)
                                  new-status (:order-item/status new)]
               change            [(when (and (= :status/submitted new-status)
                                             (not= :status/submitted old-status))
                                    {(size-id new) (quantity new)})
                                  (when (and (= :status/submitted old-status)
                                             (or (nil? new) (= :status/draft new-status)))
                                    {(size-id old) (- (quantity old))})]]
           change)
         (apply merge-with +)
         (remove (fn [[id quantity]] (or (nil? id) (zero? quantity))))
         (into {}))))

(defn insufficient-size
  "The id of a size that doesn't have enough stock for the changes, or nil"
  [sizes stock]
  (some (fn [[id quantity]]
          (when-not (or (neg? quantity)
                        (can-submit? (get-in sizes [id :menu-item-size/available-quantity]) quantity))
            id))
        stock))

(defn stock-tx
  "Transaction data applying stock-changes to the sizes with limited stock"
  [sizes stock]
  (for [[id quantity] stock
        :let          [available (get-in sizes [id :menu-item-size/available-quantity])]
        :when         (and available (not (neg? available)))]
    [:db/cas id :menu-item-size/available-quantity available (- available quantity)]))

(defn status-tx
  "Transaction data that fails if the status of a kept item was changed since it
  was read"
  [changes]
  (for [{:keys [old new]} changes
        :when             (and old new)]
    [:db/cas (:order-item/id old) :order-item/status (:order-item/status old) (:order-item/status new)]))
