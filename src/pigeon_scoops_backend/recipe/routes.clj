(ns pigeon-scoops-backend.recipe.routes
  (:require [pigeon-scoops-backend.grocery.schema :refer [grocery]]
            [pigeon-scoops-backend.middleware :as mw]
            [pigeon-scoops-backend.recipe.handlers :as recipe]
            [pigeon-scoops-backend.recipe.schema :as schema]
            [pigeon-scoops-backend.schema :refer [create-response]]
            [pigeon-scoops-backend.units.schema :as unit-schema]))

(def get-recipe-query
  [:map
   [:amount {:optional true} [:and :double [:> 0]]]
   [:amount-unit {:optional true} unit-schema/all-units-enum]])

(defn routes []
  ["/recipes" {:openapi {:tags ["recipes"]}}
   ["" {:get  {:handler   recipe/list-all-recipes!
               :responses {200 {:body [:vector schema/recipe]}}
               :summary   "list of recipes, without their ingredients"}
        :post {:handler    recipe/create-recipe!
               :middleware [[(mw/wrap-with-permission :create/recipe)]]
               :parameters {:body schema/recipe-request}
               :responses  {201 {:body create-response}}
               :summary    "Create recipe with its instructions and ingredients"}}]
   ["/:recipe-id" {:parameters {:path [:map [:recipe-id :int]]}}
    ["" {:get    {:handler    recipe/retrieve-recipe!
                  :parameters {:query get-recipe-query}
                  :responses  {200 {:body schema/recipe}}
                  :summary    "Retrieve recipe"}
         :put    {:handler    recipe/update-recipe!
                  :middleware [[(mw/wrap-with-permission :edit/recipe)]]
                  :parameters {:body schema/recipe-request}
                  :responses  {204 {:body :nil}}
                  :summary    "Replace recipe with its instructions and ingredients"}
         :delete {:handler    recipe/delete-recipe!
                  :middleware [[(mw/wrap-with-permission :delete/recipe)]]
                  :responses  {204 {:body :nil}}
                  :summary    "Delete recipe"}}]
    ["/bom" {:get {:handler    recipe/retrieve-recipe-bom!
                   :parameters {:query get-recipe-query}
                   :responses  {200 {:body [:vector grocery]}}
                   :summary    "Retrieve recipe bom"}}]]])
