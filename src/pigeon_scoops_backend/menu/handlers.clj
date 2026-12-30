(ns pigeon-scoops-backend.menu.handlers
  (:require [pigeon-scoops-backend.crud :as crud]
            [pigeon-scoops-backend.menu.db :as menu-db]
            [pigeon-scoops-backend.menu.transforms :as transforms]
            [pigeon-scoops-backend.middleware :as mw]
            [ring.util.response :as rr])
  (:import (java.time ZonedDateTime)))

(defn list-all-menus! [{::mw/keys [datomic] {{:keys [include-inactive detailed]} :query} :parameters}]
  (rr/response (mapv #(cond-> %
                        (not detailed) (dissoc :menu/items))
                     (menu-db/list-menus! datomic include-inactive))))

(defn create-menu! [{::mw/keys [datomic] {:keys [body]} :parameters}]
  (crud/create! datomic "/menus" (transforms/request->menu body nil (ZonedDateTime/now))))

(defn retrieve-menu! [{::mw/keys [datomic] {{:keys [menu-id]} :path} :parameters}]
  (if-let [menu (crud/find-entity! datomic :menu menu-id)]
    (rr/response (update menu :menu/items vec))
    (crud/not-found :menu menu-id)))

(defn update-menu! [{::mw/keys [datomic] {{:keys [menu-id]} :path :keys [body]} :parameters}]
  (crud/update! datomic :menu menu-id #(transforms/request->menu body % (ZonedDateTime/now))))

(defn delete-menu! [{::mw/keys [datomic] {{:keys [menu-id]} :path} :parameters}]
  (crud/delete! datomic :menu menu-id))
