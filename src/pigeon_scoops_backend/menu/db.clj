(ns pigeon-scoops-backend.menu.db
  (:require [datomic.api :as datomic]
            [pigeon-scoops-backend.db.datomic :as d]))

(defn list-menus! [datomic include-inactive?]
  (d/list-entities! datomic :menu
                    :index-key :menu/name
                    :filter-preds [#(or include-inactive? (:menu/active? %))]))

(defn active-sizes-by-recipe!
  "Map of the id of each recipe on an active menu to its menu-item-sizes"
  [datomic]
  (->> (list-menus! datomic false)
       (mapcat :menu/items)
       (map (juxt (comp :recipe/id :menu-item/recipe) (comp vec :menu-item/sizes)))
       (reduce (fn [acc [recipe-id sizes]]
                 (update acc recipe-id (fnil into []) sizes))
               {})))

;; These only touch the attributes that change. Writing whole menus back would
;; overwrite the available quantities of orders submitted in the meantime.

(defn deactivate-menu! [{:keys [conn]} menu-id]
  @(datomic/transact conn [[:db/add menu-id :menu/active? false]
                           [:db/retract menu-id :menu/end-time]]))

(defn set-end-time! [{:keys [conn]} menu-id end-time]
  @(datomic/transact conn [[:db/add menu-id :menu/end-time end-time]]))
