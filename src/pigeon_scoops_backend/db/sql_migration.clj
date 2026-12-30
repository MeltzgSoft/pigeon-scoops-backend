(ns pigeon-scoops-backend.db.sql-migration
  "Copies the data in the SQL database into datomic"
  (:require [clojure.tools.logging :as log]
            [datomic.api :as d]
            [next.jdbc :as jdbc]
            [next.jdbc.sql :as sql]
            [pigeon-scoops-backend.utils :refer [with-connection!]])
  (:import (java.util Date)))

(defn- entity
  "An entity with the id of its row as its tempid, so that anything transacted
  with it can refer to it by that id"
  [row-id attributes]
  (into {:db/id (str row-id)}
        (remove (comp nil? val))
        attributes))

(defn- ref-to [row-id]
  (some-> row-id (str)))

(defn- amount [qty unit]
  (when (and (some? qty) (some? unit))
    [(double qty) (keyword unit)]))

(defn- date [inst]
  (some-> inst (inst-ms) (Date.)))

(defn- account->entity [{:account/keys [id name]}]
  (entity id {:account/auth-id id
              :account/name    name}))

(defn- grocery-unit->entity
  [{:grocery-unit/keys [id source unit-cost unit-common unit-common-type unit-mass unit-mass-type unit-volume unit-volume-type]}]
  (entity id {:grocery-unit/source      source
              :grocery-unit/unit-cost   (some-> unit-cost (double))
              :grocery-unit/unit-common (amount unit-common unit-common-type)
              :grocery-unit/unit-mass   (amount unit-mass unit-mass-type)
              :grocery-unit/unit-volume (amount unit-volume unit-volume-type)}))

(defn- grocery->entity [{:grocery/keys [id name department deleted units]}]
  (entity id {:grocery/name       name
              :grocery/department (some-> department (keyword))
              :grocery/deleted?   (boolean deleted)
              :grocery/units      (mapv grocery-unit->entity units)}))

(defn- ingredient->entity
  [{:ingredient/keys [id ingredient-grocery-id ingredient-recipe-id] qty :ingredient/amount unit :ingredient/amount-unit}]
  (entity id {:ingredient/ingredient (ref-to (or ingredient-grocery-id ingredient-recipe-id))
              :ingredient/amount     (amount qty unit)}))

(defn- recipe->entity
  [{:recipe/keys [id name description is-mystery mystery-description source deleted instructions ingredients]
    qty          :recipe/amount
    unit         :recipe/amount-unit}]
  (entity id {:recipe/name                name
              :recipe/description         description
              :recipe/mystery?            (boolean is-mystery)
              :recipe/mystery-description mystery-description
              :recipe/amount              (amount qty unit)
              :recipe/source              source
              :recipe/deleted?            (boolean deleted)
              :recipe/instructions        (vec (map-indexed (fn [i text]
                                                              {:instruction/ordinal i
                                                               :instruction/text    text})
                                                            instructions))
              :recipe/ingredients         (mapv ingredient->entity ingredients)}))

(defn- menu-item-size->entity
  [{:menu-item-size/keys [id available-quantity] qty :menu-item-size/amount unit :menu-item-size/amount-unit}]
  (entity id {:menu-item-size/amount             (amount qty unit)
              :menu-item-size/available-quantity (some-> available-quantity (long))}))

(defn- menu-item->entity [{:menu-item/keys [id recipe-id sizes]}]
  (entity id {:menu-item/recipe (ref-to recipe-id)
              :menu-item/sizes  (mapv menu-item-size->entity sizes)}))

(defn- menu->entity [{:menu/keys [id name repeats active duration duration-type end-time deleted items]}]
  (entity id {:menu/name     name
              :menu/repeats? (boolean repeats)
              :menu/active?  (boolean active)
              :menu/duration (when (and duration duration-type)
                               [(long duration) (keyword duration-type)])
              :menu/end-time (date end-time)
              :menu/deleted? (boolean deleted)
              :menu/items    (mapv menu-item->entity items)}))

(defn- order-item->entity
  [{:order-item/keys [id recipe-id status menu-item-size-id] qty :order-item/amount unit :order-item/amount-unit}]
  (entity id {:order-item/recipe         (ref-to recipe-id)
              :order-item/status         (some-> status (keyword))
              :order-item/amount         (amount qty unit)
              :order-item/menu-item-size (ref-to menu-item-size-id)}))

(defn- order->entity [{:user-order/keys [id note user-id created-at deleted items]}]
  (entity id {:user-order/note       note
              :user-order/user       (ref-to user-id)
              :user-order/created-at (date created-at)
              :user-order/deleted?   (boolean deleted)
              :user-order/items      (mapv order-item->entity items)}))

(defn sql-data->tx-data
  "sql-data is a map of table to its rows, with child rows nested in their
  parents under the keys the SQL based API used, e.g. :recipe/ingredients"
  [{:keys [account grocery recipe menu user-order]}]
  (concat (map account->entity account)
          (map grocery->entity grocery)
          (map recipe->entity recipe)
          (map menu->entity menu)
          (map order->entity user-order)))

(defn import!
  "Transacts all of sql-data at once, so rows can refer to each other in any
  order, and nothing is imported if any refer to a row that isn't there. Returns
  a map of the string form of each row's id to its new entity id."
  [{:keys [conn]} sql-data]
  (:tempids @(d/transact-async conn (sql-data->tx-data sql-data))))

(defn read-sql-data!
  "Every row in the database, in the shape sql-data->tx-data takes"
  [db]
  (with-connection!
    db
    (fn [db]
      (jdbc/with-transaction+options [db db {:isolation :repeatable-read :read-only true}]
        (let [rows          #(sql/find-by-keys db % :all)
              with-children (fn [parents parent-key children-key children child-key]
                              (let [children-by-parent (group-by child-key children)]
                                (map #(assoc % children-key (get children-by-parent (parent-key %) []))
                                     parents)))
              menu-items    (with-children (rows :menu-item) :menu-item/id :menu-item/sizes
                              (rows :menu-item-size) :menu-item-size/menu-item-id)]
          (update-vals
           {:account    (rows :account)
            :grocery    (with-children (rows :grocery) :grocery/id :grocery/units
                          (rows :grocery-unit) :grocery-unit/grocery-id)
            :recipe     (with-children (rows :recipe) :recipe/id :recipe/ingredients
                          (rows :ingredient) :ingredient/recipe-id)
            :menu       (with-children (rows :menu) :menu/id :menu/items
                          menu-items :menu-item/menu-id)
            :user-order (with-children (rows :user-order) :user-order/id :user-order/items
                          (rows :order-item) :order-item/order-id)}
           vec))))))

(defn- has-data?
  "Accounts don't count, since importing one that exists updates it"
  [{:keys [conn]}]
  (some #(seq (d/datoms (d/db conn) :aevt %))
        [:grocery/name :recipe/name :menu/name :user-order/created-at]))

(defn migrate-sql-data!
  "Copies all SQL data into datomic, which must not have any yet: SQL ids aren't
  kept, so a second copy couldn't be told apart from the first"
  [db datomic]
  (when (has-data? datomic)
    (throw (ex-info "Datomic already has data. Migrating SQL data again would duplicate it." {})))
  (let [sql-data (read-sql-data! db)]
    (log/info "Migrating SQL data to datomic:" (update-vals sql-data count))
    (import! datomic sql-data)
    (log/info "Migrated SQL data to datomic")))
