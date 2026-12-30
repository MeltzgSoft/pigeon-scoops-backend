(ns pigeon-scoops-backend.recipe.transforms
  (:require [pigeon-scoops-backend.units.common :as common]))

(defn scale-recipe [recipe [amount amount-unit]]
  (let [[recipe-amount recipe-unit] (:recipe/amount recipe)
        scale-factor                (common/scale-factor recipe-amount recipe-unit amount amount-unit)]
    (when scale-factor
      (-> recipe
          (assoc :recipe/amount [amount amount-unit])
          (update :recipe/ingredients
                  (partial mapv #(update-in % [:ingredient/amount 0] * scale-factor)))))))

(defn anonymize-mystery-recipe [recipe]
  (if (:recipe/mystery? recipe)
    (-> recipe
        (assoc :recipe/name "?????"
               :recipe/description "?????")
        (dissoc :recipe/instructions :recipe/ingredients))
    recipe))

(defn sort-instructions [recipe]
  (cond-> recipe
    (:recipe/instructions recipe)
    (update :recipe/instructions (comp vec (partial sort-by :instruction/ordinal)))))
