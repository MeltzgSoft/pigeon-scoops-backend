(ns pigeon-scoops-backend.grocery.transforms
  (:require [pigeon-scoops-backend.units.common :as common]))

(defn get-unit-key [[_ amount-unit]]
  (->> amount-unit
       (namespace)
       (keyword)
       (get {:mass   :grocery-unit/unit-mass
             :volume :grocery-unit/unit-volume
             :common :grocery-unit/unit-common})))

(defn get-optimal-unit [units amount]
  (let [unit-key          (get-unit-key amount)
        comparable-amount (apply common/to-comparable amount)]
    (->> units
         (filter unit-key)
         (sort-by #(abs (- comparable-amount (apply common/to-comparable (unit-key %)))))
         (first))))

(defn units-for-amount [units [_ amount-unit :as amount]]
  (let [unit-key     (get-unit-key amount)
        needed-units (loop [needed-units     []
                            remaining-amount amount]
                       (if-let [unit (get-optimal-unit units remaining-amount)]
                         (let [[remaining]  (apply common/reduce-amounts - (concat remaining-amount (unit-key unit)))
                               needed-units (conj needed-units unit)]
                           (if (<= remaining 0)
                             needed-units
                             (recur needed-units [remaining amount-unit])))
                         needed-units))]
    (->> needed-units
         (group-by identity)
         (vals)
         (map (fn [group]
                (assoc (first group) :grocery-unit/quantity (count group)))))))

(defn grocery-for-amount [grocery amount]
  (let [unit-key        (get-unit-key amount)
        units           (units-for-amount (:grocery/units grocery) amount)
        purchase-amount (when (seq units)
                          (->> units
                               (mapcat #(update (unit-key %) 0 * (:grocery-unit/quantity %)))
                               (apply common/reduce-amounts +)))
        waste-ratio     (when purchase-amount
                          (->> (concat amount purchase-amount)
                               (apply common/reduce-amounts /)
                               (first)
                               (- 1)))]
    (assoc grocery
           :grocery/units (vec units)
           :grocery/required-amount amount
           :grocery/purchase-amount purchase-amount
           :grocery/waste-ratio waste-ratio)))
