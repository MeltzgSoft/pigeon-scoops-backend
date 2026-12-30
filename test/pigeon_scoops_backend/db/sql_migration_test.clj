(ns pigeon-scoops-backend.db.sql-migration-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [integrant.core :as ig]
            [integrant.repl.state :as state]
            [next.jdbc :as jdbc]
            [next.jdbc.sql :as sql]
            [pigeon-scoops-backend.db-tasks]
            [pigeon-scoops-backend.db.datomic :as datomic]
            [pigeon-scoops-backend.db.sql-migration :as sql-migration]
            [pigeon-scoops-backend.test-system :as ts]
            [pigeon-scoops-backend.user-order.db :as order-db])
  (:import (java.sql Timestamp)))

(use-fixtures :once ts/system-fixture)

(def ^:private created-at #inst "2026-01-02T03:04:05.678")
(def ^:private end-time #inst "2026-02-03T04:05:06")

(def ^:private ids
  (into {} (map (fn [k] [k (random-uuid)]))
        [:sugar :old-sugar :sugar-unit :base :ice-cream :i1 :i2 :i3 :i4
         :menu :old-menu :base-item :ice-cream-item :pint :quart :other-pint
         :order :old-order :sized :unsized]))

(def ^:private rows
  "Parents are inserted before children, as SQL requires"
  (let [id ids]
    [[:account {:id "auth0|1" :name "one@example.com" :picture "http://picture"}]
     [:account {:id "auth0|2" :name "two@example.com"}]
     [:grocery {:id (id :sugar) :name "sugar" :department "department/grocery"}]
     [:grocery {:id (id :old-sugar) :name "sugar" :department "department/produce" :deleted true}]
     [:grocery-unit {:id             (id :sugar-unit) :grocery-id (id :sugar) :source "store" :unit-cost 2.5 :unit-mass 1.1
                     :unit-mass-type "mass/kg"}]
     ;; ice cream is made from base, which comes after it, and base is made from itself
     [:recipe {:id           (id :ice-cream)                           :name       "ice cream" :amount      1.5      :amount-unit "volume/qt" :source "book"
               :instructions (into-array String ["mix" "churn" "mix"]) :is-mystery true        :description "secret"}]
     [:recipe {:id           (id :base)             :name    "base" :amount 2 :amount-unit "volume/pt" :source "book"
               :instructions (into-array String []) :deleted true}]
     [:ingredient {:id (id :i1) :recipe-id (id :ice-cream) :ingredient-recipe-id (id :base) :amount 1 :amount-unit "volume/pt"}]
     [:ingredient {:id (id :i2) :recipe-id (id :ice-cream) :ingredient-grocery-id (id :sugar) :amount 200 :amount-unit "mass/g"}]
     [:ingredient {:id (id :i3) :recipe-id (id :base) :ingredient-grocery-id (id :old-sugar) :amount 3 :amount-unit "common/pinch"}]
     [:ingredient {:id (id :i4) :recipe-id (id :base) :ingredient-recipe-id (id :base) :amount 1 :amount-unit "volume/c"}]
     [:menu {:id     (id :menu) :name     "menu"                          :duration 2 :duration-type "duration/week" :repeats true
             :active true       :end-time (Timestamp. (inst-ms end-time))}]
     [:menu {:id (id :old-menu) :name "old menu" :duration 1 :duration-type "duration/day" :deleted true}]
     [:menu-item {:id (id :ice-cream-item) :menu-id (id :menu) :recipe-id (id :ice-cream)}]
     [:menu-item {:id (id :base-item) :menu-id (id :menu) :recipe-id (id :base)}]
     ;; both items have a pint, so sizes can only be told apart by id
     [:menu-item-size {:id                 (id :pint) :menu-id (id :menu) :menu-item-id (id :ice-cream-item) :amount 1 :amount-unit "volume/pt"
                       :available-quantity 7}]
     [:menu-item-size {:id (id :quart) :menu-id (id :menu) :menu-item-id (id :ice-cream-item) :amount 1 :amount-unit "volume/qt"}]
     [:menu-item-size {:id (id :other-pint) :menu-id (id :menu) :menu-item-id (id :base-item) :amount 1 :amount-unit "volume/pt"}]
     [:user-order {:id (id :order) :note "order" :user-id "auth0|2" :created-at (Timestamp. (inst-ms created-at))}]
     [:user-order {:id (id :old-order) :note "old order" :user-id "auth0|1" :deleted true}]
     [:order-item {:id     (id :sized)        :order-id          (id :order) :recipe-id (id :ice-cream) :amount 3 :amount-unit "volume/pt"
                   :status "status/submitted" :menu-item-size-id (id :pint)}]
     [:order-item {:id     (id :unsized)  :order-id (id :order) :recipe-id (id :base) :amount 1 :amount-unit "volume/c"
                   :status "status/draft"}]]))

(defn- with-datomic
  "Calls f with an empty datomic database"
  [f]
  (let [component (ig/init-key :db/datomic {:db-url                    (str "datomic:mem://" (random-uuid))
                                            :connection-max-attempts   1
                                            :connection-retry-delay-ms 0
                                            :delete-on-halt?           true})]
    (try
      (f component)
      (finally
        (ig/halt-key! :db/datomic component)))))

(defn- with-rows [f]
  (let [db    (:db/postgres state/system)
        clear #(jdbc/execute! db ["TRUNCATE account, grocery, recipe, menu, user_order CASCADE"])]
    (clear)
    (try
      (doseq [[table row] rows]
        (sql/insert! db table row))
      (f db)
      (finally
        (clear)))))

(defn- find-by [k v coll]
  (first (filter #(= v (k %)) coll)))

(deftest migrate-sql-data!-test
  (with-rows
    (fn [db]
      (with-datomic
        (fn [datomic]
          (sql-migration/migrate-sql-data! db datomic)
          (let [entities       #(apply datomic/list-entities! datomic % :include-deleted? true %&)
                accounts       (entities :account)
                groceries      (entities :grocery)
                recipes        (entities :recipe)
                menus          (entities :menu :index-key :menu/name)
                orders         (entities :user-order :index-key :user-order/created-at)
                sugar          (find-by :grocery/deleted? false groceries)
                old-sugar      (find-by :grocery/deleted? true groceries)
                base           (find-by :recipe/name "base" recipes)
                ice-cream      (find-by :recipe/name "ice cream" recipes)
                menu           (find-by :menu/name "menu" menus)
                item-of        (fn [recipe]
                                 (find-by :menu-item/recipe (select-keys recipe [:recipe/id]) (:menu/items menu)))
                order          (find-by :user-order/note "order" orders)
                ingredients    (fn [recipe]
                                 (set (map (juxt :ingredient/ingredient :ingredient/amount) (:recipe/ingredients recipe))))
                without-nested #(into {} (remove (comp (some-fn coll? integer?) val)) %)]
            (testing "every row is migrated once"
              (is (= [2 2 2 2 2] (map count [accounts groceries recipes menus orders]))))
            (testing "accounts"
              (is (= #{["auth0|1" "one@example.com"] ["auth0|2" "two@example.com"]}
                     (set (map (juxt :account/auth-id :account/name) accounts)))))
            (testing "groceries and units"
              (is (= {:grocery/name "sugar" :grocery/department :department/grocery :grocery/deleted? false}
                     (without-nested sugar)))
              (is (= [{:grocery-unit/source "store" :grocery-unit/unit-cost 2.5 :grocery-unit/unit-mass [1.1 :mass/kg]}]
                     (map #(dissoc % :grocery-unit/id) (:grocery/units sugar)))))
            (testing "recipes keep the order of their instructions, including repeated ones"
              (is (= {:recipe/name                "ice cream"
                      :recipe/description         "secret"
                      :recipe/mystery?            true
                      :recipe/mystery-description ""
                      :recipe/source              "book"
                      :recipe/deleted?            false}
                     (without-nested ice-cream)))
              (is (= [1.5 :volume/qt] (:recipe/amount ice-cream)))
              (is (= ["mix" "churn" "mix"]
                     (map :instruction/text (sort-by :instruction/ordinal (:recipe/instructions ice-cream))))))
            (testing "ingredients refer to the right groceries and recipes, even deleted ones and themselves"
              (is (= #{[(select-keys base [:recipe/id]) [1.0 :volume/pt]]
                       [(select-keys sugar [:grocery/id]) [200.0 :mass/g]]}
                     (ingredients ice-cream)))
              (is (= #{[(select-keys old-sugar [:grocery/id]) [3.0 :common/pinch]]
                       [(select-keys base [:recipe/id]) [1.0 :volume/c]]}
                     (ingredients base))))
            (testing "menus, items and sizes"
              (is (= {:menu/name "menu" :menu/repeats? true :menu/active? true :menu/deleted? false :menu/end-time end-time}
                     (without-nested menu)))
              (is (= [2 :duration/week] (:menu/duration menu)))
              (is (true? (:menu/deleted? (find-by :menu/name "old menu" menus))))
              (is (= #{[[1.0 :volume/pt] 7] [[1.0 :volume/qt] -1]}
                     (set (map (juxt :menu-item-size/amount :menu-item-size/available-quantity)
                               (:menu-item/sizes (item-of ice-cream))))))
              (is (= [[1.0 :volume/pt]] (map :menu-item-size/amount (:menu-item/sizes (item-of base))))))
            (testing "orders refer to their account, recipes and exact size"
              (is (= created-at (:user-order/created-at order)))
              (is (= (select-keys (find-by :account/auth-id "auth0|2" accounts) [:account/id])
                     (:user-order/user order)))
              (is (= #{{:order-item/recipe         (select-keys ice-cream [:recipe/id])
                        :order-item/status         :status/submitted
                        :order-item/amount         [3.0 :volume/pt]
                        :order-item/menu-item-size (select-keys (find-by :menu-item-size/amount [1.0 :volume/pt]
                                                                         (:menu-item/sizes (item-of ice-cream)))
                                                                [:menu-item-size/id])}
                       {:order-item/recipe (select-keys base [:recipe/id])
                        :order-item/status :status/draft
                        :order-item/amount [1.0 :volume/c]}}
                     (set (map #(dissoc % :order-item/id) (:user-order/items order)))))
              (is (true? (:user-order/deleted? (find-by :user-order/note "old order" orders)))))
            (testing "migrating again is refused instead of duplicating data"
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already has data"
                                    (sql-migration/migrate-sql-data! db datomic)))
              (is (= 2 (count (entities :recipe)))))))))))

(deftest migrate-accounts-test
  (with-rows
    (fn [db]
      (sql/insert! db :account {:id "auth0|3" :name "no-orders@example.com"})
      (with-datomic
        (fn [datomic]
          ;; signed in to the new version before the migration
          (let [{existing-id :account/id} (datomic/insert-entity! datomic {:account/auth-id "auth0|2"
                                                                           :account/name    "two@example.com"})]
            (sql-migration/migrate-sql-data! db datomic)
            (let [accounts (datomic/list-entities! datomic :account)]
              (testing "every account is migrated once, with or without orders"
                (is (= {"auth0|1" "one@example.com"
                        "auth0|2" "two@example.com"
                        "auth0|3" "no-orders@example.com"}
                       (into {} (map (juxt :account/auth-id :account/name)) accounts)))
                (is (= 3 (count accounts))))
              (testing "an account that already exists is reused"
                (is (= existing-id (:account/id (find-by :account/auth-id "auth0|2" accounts)))))
              (testing "users can find and own their migrated orders"
                (let [[order :as orders] (order-db/find-orders-by-user! datomic "auth0|2")]
                  (is (= ["order"] (map :user-order/note orders)))
                  (is (= "auth0|2" (order-db/find-order-owner! datomic (:user-order/id order)))))
                (is (empty? (order-db/find-orders-by-user! datomic "auth0|3")))))))))))

(deftest import!-test
  (with-datomic
    (fn [datomic]
      (testing "nothing is imported when a reference is missing"
        (is (thrown? Exception
                     (sql-migration/import! datomic
                                            {:grocery    [{:grocery/id (random-uuid) :grocery/name "sugar"}]
                                             :user-order [{:user-order/id (random-uuid) :user-order/user-id "auth0|missing"}]})))
        (is (empty? (datomic/list-entities! datomic :grocery))))
      (testing "accounts that signed in before the migration are kept"
        (let [{:account/keys [id]} (datomic/insert-entity! datomic {:account/auth-id "auth0|1" :account/name "one"})]
          (is (= id (get (sql-migration/import! datomic {:account [{:account/id "auth0|1" :account/name "one"}]})
                         "auth0|1"))))))))

(deftest datomic-migration-task-test
  (let [task (fn [db-url calls]
               (ig/init-key :db-tasks/datomic-migration {:migration #(swap! calls conj :schema)
                                                         :jdbc-url  :sql
                                                         :datomic   {:db-url db-url}}))]
    (testing "the SQL schema is migrated before the data"
      (let [calls (atom [])]
        (with-redefs [sql-migration/migrate-sql-data! (fn [& args] (swap! calls conj args))]
          ((task "datomic:dev://localhost:4334/db" calls)))
        (is (= [:schema [:sql {:db-url "datomic:dev://localhost:4334/db"}]] @calls))))
    (testing "refuses to migrate to a database that won't be kept"
      (let [calls (atom [])]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"DATOMIC_DATABASE_URL"
                              ((task "datomic:mem://test" calls))))
        (is (= [] @calls))))))
