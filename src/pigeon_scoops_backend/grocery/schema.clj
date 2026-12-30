(ns pigeon-scoops-backend.grocery.schema
  (:require [pigeon-scoops-backend.schema :refer [sub-schema]]
            [pigeon-scoops-backend.units.schema :as unit-schema]))

(def departments
  [:department/dairy
   :department/produce
   :department/grocery])

(def departments-enum
  (vec (concat [:enum] departments)))

(def grocery-unit
  [:map
   [:grocery-unit/id {:optional true} :int]
   [:grocery-unit/source :string]
   [:grocery-unit/unit-cost :double]
   [:grocery-unit/unit-mass {:optional true} [:tuple [:double {:min 0}] unit-schema/mass-enum]]
   [:grocery-unit/unit-volume {:optional true} [:tuple [:double {:min 0}] unit-schema/volume-enum]]
   [:grocery-unit/unit-common {:optional true} [:tuple [:double {:min 0}] unit-schema/common-enum]]
   [:grocery-unit/quantity {:optional true} [:int {:min 0}]]])

(def grocery
  [:map
   [:grocery/id :int]
   [:grocery/name :string]
   [:grocery/department departments-enum]
   [:grocery/units {:optional true} [:vector grocery-unit]]
   [:grocery/required-amount {:optional true} [:tuple [:double {:min 0}] unit-schema/all-units-enum]]
   [:grocery/purchase-amount {:optional true} [:tuple [:double {:min 0}] unit-schema/all-units-enum]]
   [:grocery/waste-ratio {:optional true} [:double {:min 0 :max 1}]]])

(def grocery-request
  (conj (sub-schema grocery [:grocery/name :grocery/department])
        [:grocery/units {:optional true}
         [:vector (sub-schema grocery-unit [:grocery-unit/id
                                            :grocery-unit/source
                                            :grocery-unit/unit-cost
                                            :grocery-unit/unit-mass
                                            :grocery-unit/unit-volume
                                            :grocery-unit/unit-common])]]))
