(ns pigeon-scoops-backend.grocery.routes
  (:require [pigeon-scoops-backend.grocery.handlers :as grocery]
            [pigeon-scoops-backend.grocery.schema :as schema]
            [pigeon-scoops-backend.middleware :as mw]
            [pigeon-scoops-backend.schema :refer [create-response]]))

(def public-keys [:grocery/id :grocery/department :grocery/name])

(defn routes []
  ["/groceries" {:openapi {:tags ["groceries"]}}
   ["" {:get  {:handler    grocery/list-all-groceries!
               :middleware [[(mw/wrap-with-permission :view/grocery public-keys)]]
               :responses  {200 {:body [:vector schema/grocery]}}
               :summary    "list of groceries, without their units"}
        :post {:handler    grocery/create-grocery!
               :middleware [[(mw/wrap-with-permission :create/grocery)]]
               :parameters {:body schema/grocery-request}
               :responses  {201 {:body create-response}}
               :summary    "create a grocery and its units"}}]
   ["/:grocery-id" {:parameters {:path [:map [:grocery-id :int]]}
                    :get        {:handler    grocery/retrieve-grocery!
                                 :middleware [[(mw/wrap-with-permission :view/grocery public-keys)]]
                                 :responses  {200 {:body schema/grocery}}
                                 :summary    "Retrieve grocery"}
                    :put        {:handler    grocery/update-grocery!
                                 :middleware [[(mw/wrap-with-permission :edit/grocery)]]
                                 :parameters {:body schema/grocery-request}
                                 :responses  {204 {:body :nil}}
                                 :summary    "Replace grocery and its units"}
                    :delete     {:handler    grocery/delete-grocery!
                                 :middleware [[(mw/wrap-with-permission :delete/grocery)]]
                                 :responses  {204 {:body :nil}}
                                 :summary    "Delete grocery"}}]])
