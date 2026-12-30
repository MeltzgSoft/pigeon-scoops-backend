(ns pigeon-scoops-backend.user-order.routes
  (:require [pigeon-scoops-backend.grocery.schema :refer [grocery]]
            [pigeon-scoops-backend.middleware :as mw]
            [pigeon-scoops-backend.schema :refer [create-response]]
            [pigeon-scoops-backend.user-order.db :as order-db]
            [pigeon-scoops-backend.user-order.handlers :as order]
            [pigeon-scoops-backend.user-order.schema :as schema]
            [pigeon-scoops-backend.utils :refer [production-manager?]]))

(defn routes []
  [["/production" {:openapi    {:tags ["production"]}
                   :middleware [[(mw/wrap-with-permission :manage/production)]]}
    ["" {:get {:handler    order/list-in-progress-items!
               :parameters {:query [:map [:separate-sizes {:optional true} :boolean]]}
               :responses  {200 {:body [:vector schema/order-item]}}
               :summary    "list order items for in-progress orders"}}]
    ["/:recipe-id" {:post {:handler    order/complete-orders-for-recipe!
                           :parameters {:path [:map [:recipe-id :int]]}
                           :responses  {204 {:body :nil}}
                           :summary    "mark all in progress items for this recipe as complete"}}]]
   ["/orders" {:openapi {:tags ["orders"]}}
    ["" {:get  {:handler    order/list-all-orders!
                :parameters {:query [:map
                                     [:admin {:optional true} :boolean]
                                     [:detailed {:optional true} :boolean]]}
                :responses  {200 {:body [:vector schema/order]}}
                :summary    "list of orders"}
         :post {:handler    order/create-order!
                :middleware [[(mw/wrap-with-permission :create/order)]]
                :parameters {:body schema/order-request}
                :responses  {201 {:body create-response}}
                :summary    "create an order with its items"}}]
    ["/:order-id" {:parameters {:path [:map [:order-id :int]]}
                   :middleware [[(mw/wrap-owner :order-id :user-order order-db/find-order-owner! production-manager?)]]}
     ["" {:get    {:handler   order/retrieve-order!
                   :responses {200 {:body schema/order}}
                   :summary   "Retrieve order"}
          :put    {:handler    order/update-order!
                   :middleware [[(mw/wrap-with-permission :edit/order)]]
                   :parameters {:body schema/order-request}
                   :responses  {204 {:body :nil}}
                   :summary    "Replace order with its items, including their statuses"}
          :delete {:handler   order/delete-order!
                   :responses {204 {:body :nil}}
                   :summary   "delete order"}}]
     ["/bom" {:get {:handler    order/retrieve-order-bom!
                    :middleware [[(mw/wrap-with-permission :manage/production)]]
                    :responses  {200 {:body [:vector grocery]}}
                    :summary    "Retrieve order bom"}}]]]])
