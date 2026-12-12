(ns pigeon-scoops-backend.grocery.routes
  (:require [pigeon-scoops-backend.grocery.handlers :as grocery]
            [pigeon-scoops-backend.grocery.schema :as schema]
            [pigeon-scoops-backend.middleware :as mw]
            [pigeon-scoops-backend.schema :refer [create-response sub-schema]]))

(def public-keys [:grocery/id :grocery/department :grocery/name])

(def create-grocery
  (sub-schema schema/grocery [:grocery/name
                              :grocery/department]))

(def routes
  ["/groceries" {:openapi {:tags ["groceries"]}}
   ["" {:get  {:handler    grocery/list-all-groceries!
               :middleware [[(mw/wrap-with-permission :view/grocery public-keys)]]
               :responses  {200 {:body [:vector schema/grocery]}}
               :summary    "list of groceries"}
        :post {:handler    grocery/create-grocery!
               :middleware [[(mw/wrap-with-permission :create/grocery)]]
               :parameters {:body create-grocery}
               :responses  {201 {:body create-response}}
               :summary    "create a grocery"}}]
   ["/:grocery-id" {:parameters {:path [:map [:grocery-id :int]]}}
    ["" {:get    {:handler    grocery/retrieve-grocery!
                  :middleware [[(mw/wrap-with-permission :view/grocery public-keys)]]
                  :responses  {200 {:body schema/grocery}}
                  :summary    "Retrieve grocery"}
         :put    {:handler    grocery/update-grocery!
                  :middleware [[(mw/wrap-with-permission :edit/grocery)]]
                  :parameters {:body create-grocery}
                  :responses  {204 {:body :nil}}
                  :summary    "Update grocery"}
         :delete {:handler    grocery/delete-grocery!
                  :middleware [[(mw/wrap-with-permission :delete/grocery)]]
                  :responses  {204 {:body :nil}}
                  :summary    "Delete grocery"}}]]])
