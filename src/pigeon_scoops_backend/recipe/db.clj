(ns pigeon-scoops-backend.recipe.db
  (:require [pigeon-scoops-backend.db.datomic :as d]
            [pigeon-scoops-backend.grocery.transforms :refer [grocery-for-amount]]
            [pigeon-scoops-backend.recipe.transforms :as transforms]
            [pigeon-scoops-backend.utils :refer [combine-amounts]]))

(defn assoc-ingredient-names!
  "Adds the name of the grocery or recipe to each ingredient's reference"
  [datomic recipe]
  (cond-> recipe
    (:recipe/ingredients recipe)
    (update :recipe/ingredients
            (partial mapv (fn [ingredient]
                            (update ingredient :ingredient/ingredient
                                    #(select-keys (d/retrieve-entity! datomic % :include-deleted? true)
                                                  [:grocery/id :grocery/name :recipe/id :recipe/name])))))))

(defn- ingredient-bom!
  "The combined grocery ingredients needed to make recipes, given as maps of
  :recipe/id and the :recipe/amount to make"
  [datomic recipes]
  (loop [[recipe & remaining] recipes
         grocery-ingredients  []]
    (if-not recipe
      (combine-amounts grocery-ingredients :ingredient/amount :ingredient/ingredient)
      (let [{recipe-ingredients true groceries false}
            (some->> (d/retrieve-entity! datomic (select-keys recipe [:recipe/id]) :include-deleted? true)
                     (#(transforms/scale-recipe % (:recipe/amount recipe)))
                     (:recipe/ingredients)
                     (group-by (comp some? :recipe/id :ingredient/ingredient)))]
        (recur (concat remaining
                       (map (fn [{:ingredient/keys [ingredient amount]}]
                              {:recipe/id (:recipe/id ingredient) :recipe/amount amount})
                            recipe-ingredients))
               (into grocery-ingredients groceries))))))

(defn grocery-bom!
  "The groceries to buy to make recipes, given as maps of :recipe/id and the
  :recipe/amount to make"
  [datomic recipes]
  (mapv (fn [{:ingredient/keys [ingredient amount]}]
          (grocery-for-amount (d/retrieve-entity! datomic ingredient :include-deleted? true)
                              amount))
        (ingredient-bom! datomic recipes)))
