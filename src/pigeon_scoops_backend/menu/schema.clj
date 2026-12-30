(ns pigeon-scoops-backend.menu.schema
  (:require [pigeon-scoops-backend.recipe.schema :refer [recipe-ref]]
            [pigeon-scoops-backend.schema :refer [sub-schema]]
            [pigeon-scoops-backend.units.schema :as unit-schema]))

(def durations
  [:duration/day
   :duration/week
   :duration/month])

(def duration-enum
  (vec (concat [:enum] durations)))

(def menu-item-size
  [:map
   [:menu-item-size/id {:optional true} :int]
   [:menu-item-size/amount unit-schema/amount]
   [:menu-item-size/available-quantity
    {:optional true :json-schema/description "unlimited when negative or left out"}
    :int]])

(def menu-item
  [:map
   [:menu-item/id {:optional true} :int]
   [:menu-item/recipe recipe-ref]
   [:menu-item/sizes {:optional true} [:vector menu-item-size]]])

(def menu
  [:map
   [:menu/id :int]
   [:menu/name :string]
   [:menu/repeats? {:optional true} :boolean]
   [:menu/active? {:optional true} :boolean]
   [:menu/duration [:tuple [:and :int [:> 0]] duration-enum]]
   [:menu/items {:optional true} [:vector menu-item]]
   [:menu/end-time {:optional true} inst?]])

(def menu-request
  (sub-schema menu [:menu/name
                    :menu/repeats?
                    :menu/active?
                    :menu/duration
                    :menu/items]))
