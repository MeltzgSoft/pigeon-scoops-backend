(ns pigeon-scoops-backend.user-order.schema
  (:require [pigeon-scoops-backend.recipe.schema :refer [recipe-ref]]
            [pigeon-scoops-backend.schema :refer [sub-schema]]
            [pigeon-scoops-backend.units.schema :as unit-schema]))

(def status
  [:status/draft
   :status/submitted
   :status/in-progress
   :status/complete
   :status/canceled])

(def status-enum
  (vec (concat [:enum] status)))

(defn terminal? [s]
  (#{:status/complete :status/in-progress} s))

(def order-item
  [:map
   [:order-item/id {:optional true} :int]
   [:order-item/recipe recipe-ref]
   [:order-item/status status-enum]
   [:order-item/amount unit-schema/amount]
   [:order-item/menu-item-size {:optional true} [:map [:menu-item-size/id :int]]]
   [:order-item/menu-item-size-quantity {:optional true} [:and :double [:> 0]]]])

(def order
  [:map
   [:user-order/id :int]
   [:user-order/note :string]
   [:user-order/user [:map
                      [:account/id :int]
                      [:account/auth-id :string]]]
   [:user-order/status status-enum]
   [:user-order/created-at inst?]
   [:user-order/items {:optional true} [:vector order-item]]])

(def order-request
  (conj (sub-schema order [:user-order/note])
        [:user-order/items {:optional true}
         [:vector (sub-schema order-item [:order-item/id
                                          :order-item/recipe
                                          [:order-item/status {:optional true}]
                                          :order-item/amount
                                          :order-item/menu-item-size])]]))
