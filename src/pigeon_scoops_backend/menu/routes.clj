(ns pigeon-scoops-backend.menu.routes
  (:require [pigeon-scoops-backend.menu.handlers :as menu]
            [pigeon-scoops-backend.menu.schema :as schema]
            [pigeon-scoops-backend.middleware :as mw]
            [pigeon-scoops-backend.schema :refer [create-response]]))

(defn routes []
  ["/menus" {:openapi {:tags ["menus"]}}
   ["" {:get  {:handler    menu/list-all-menus!
               :parameters {:query [:map
                                    [:include-inactive {:optional true} :boolean]
                                    [:detailed {:optional true} :boolean]]}
               :responses  {200 {:body [:vector schema/menu]}}
               :summary    "list of menus"}
        :post {:handler    menu/create-menu!
               :middleware [[(mw/wrap-with-permission :create/menu)]]
               :parameters {:body schema/menu-request}
               :responses  {201 {:body create-response}}
               :summary    "create menu with its items and sizes"}}]
   ["/:menu-id" {:parameters {:path [:map [:menu-id :int]]}
                 :get        {:handler   menu/retrieve-menu!
                              :responses {200 {:body schema/menu}}
                              :summary   "retrieve menu"}
                 :put        {:handler    menu/update-menu!
                              :middleware [[(mw/wrap-with-permission :edit/menu)]]
                              :parameters {:body schema/menu-request}
                              :responses  {204 {:body :nil}}
                              :summary    "replace menu with its items and sizes"}
                 :delete     {:handler    menu/delete-menu!
                              :middleware [[(mw/wrap-with-permission :delete/menu)]]
                              :responses  {204 {:body :nil}}
                              :summary    "Delete menu"}}]])
