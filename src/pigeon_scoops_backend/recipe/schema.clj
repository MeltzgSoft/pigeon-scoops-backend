(ns pigeon-scoops-backend.recipe.schema
  (:require [pigeon-scoops-backend.schema :refer [sub-schema]]
            [pigeon-scoops-backend.units.schema :as unit-schema]))

(def recipe-ref
  [:map [:recipe/id :int]])

(def ingredient-ref
  [:and
   [:map
    [:grocery/id {:optional true} :int]
    [:grocery/name {:optional true} :string]
    [:recipe/id {:optional true} :int]
    [:recipe/name {:optional true} :string]]
   [:fn {:error/message           "ingredient must be exactly one of a grocery or a recipe"
         :json-schema/description "exactly one of grocery/id or recipe/id is required"}
    (fn [ingredient]
      (not= (some? (:grocery/id ingredient)) (some? (:recipe/id ingredient))))]])

(def ingredient
  [:map
   [:ingredient/id {:optional true} :int]
   [:ingredient/ingredient ingredient-ref]
   [:ingredient/amount unit-schema/amount]])

(def instruction
  [:map
   [:instruction/id {:optional true} :int]
   [:instruction/text :string]
   [:instruction/ordinal :int]])

(def recipe
  [:map
   [:recipe/id :int]
   [:recipe/name :string]
   [:recipe/mystery? {:optional true} :boolean]
   [:recipe/amount unit-schema/amount]
   [:recipe/source :string]
   [:recipe/instructions {:optional true} [:vector instruction]]
   [:recipe/ingredients {:optional true} [:vector ingredient]]
   [:recipe/description {:optional true} :string]
   [:recipe/mystery-description {:optional true} :string]])

(def recipe-request
  (conj (sub-schema recipe [:recipe/name
                            :recipe/mystery?
                            :recipe/amount
                            :recipe/source
                            :recipe/instructions
                            :recipe/description
                            :recipe/mystery-description])
        [:recipe/ingredients {:optional true}
         [:vector (conj (sub-schema ingredient [:ingredient/id :ingredient/amount])
                        [:ingredient/ingredient (sub-schema ingredient-ref [:grocery/id :recipe/id])])]]))
