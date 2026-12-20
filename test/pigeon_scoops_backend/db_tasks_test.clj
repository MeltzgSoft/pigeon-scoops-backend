(ns pigeon-scoops-backend.db-tasks-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [integrant.repl.state :as state]
            [pigeon-scoops-backend.db-tasks :as db-tasks]
            [pigeon-scoops-backend.menu.db :as menu-db]
            [pigeon-scoops-backend.test-system :as ts])
  (:import (java.sql Timestamp)
           (java.time Instant ZonedDateTime)))

(use-fixtures :once
  ts/system-fixture
  (ts/make-account-fixture)
  (ts/make-roles-fixture :manage-recipes :manage-menus :manage-orders :manage-production))

(defn- timestamp [^ZonedDateTime t]
  (Timestamp/from (.toInstant t)))

(deftest expired-menus-test
  (let [now     (ZonedDateTime/now)
        expired {:menu/id 1 :menu/end-time (timestamp (.minusDays now 1))}
        current {:menu/id 2 :menu/end-time (timestamp (.plusDays now 1))}
        no-end  {:menu/id 3}]
    (testing "only menus whose end time has passed are expired"
      (is (= [expired] (db-tasks/expired-menus [expired current no-end] now))))
    (testing "no menus are expired when none have passed their end time"
      (is (empty? (db-tasks/expired-menus [current no-end] now))))))

(deftest recipes-to-accept-test
  (let [items [{:menu-item/menu-id :a :menu-item/recipe-id :r1}
               {:menu-item/menu-id :b :menu-item/recipe-id :r2}
               {:menu-item/menu-id :a :menu-item/recipe-id :r3}]]
    (testing "returns the recipes of items on expired menus"
      (is (= [:r1 :r3] (db-tasks/recipes-to-accept items #{:a}))))
    (testing "returns nothing when no menus are expired"
      (is (= [] (db-tasks/recipes-to-accept items #{}))))))

(def ^:private recipe
  {:recipe/name         "a spicy meatball"
   :recipe/amount       3
   :recipe/amount-unit  :mass/lb
   :recipe/source       "the book"
   :recipe/instructions ["make them"]})

(def ^:private menu
  {:menu/name          "test menu"
   :menu/active        true
   :menu/duration      1
   :menu/duration-type :duration/week})

(defn- create! [uri body]
  (get-in (ts/test-endpoint :post uri {:use-auth? true :body body}) [:body :id]))

(defn- menu-with-recipe!
  "Creates an active menu with a single new recipe on it, returning [menu-id recipe-id]."
  [repeats?]
  (let [recipe-id (create! "/v1/recipes" recipe)
        menu-id   (create! "/v1/menus" (assoc menu :menu/repeats repeats?))]
    (create! (str "/v1/menus/" menu-id "/items") {:menu-item/recipe-id recipe-id})
    [menu-id recipe-id]))

(defn- draft-and-submitted-items!
  "Creates a draft and a submitted order item for the recipe, returning [draft-id submitted-id]."
  [order-id recipe-id]
  (let [item         {:order-item/recipe-id recipe-id :order-item/amount 1 :order-item/amount-unit :volume/qt}
        draft-id     (create! (str "/v1/orders/" order-id "/items") item)
        submitted-id (create! (str "/v1/orders/" order-id "/items") item)]
    (ts/test-endpoint :patch (str "/v1/orders/" order-id "/items/" submitted-id "/status")
                      {:use-auth? true :expected-status 204 :body {:order-item/status :status/submitted}})
    [draft-id submitted-id]))

(defn- expire-menu! [db menu-id]
  (menu-db/update-menu! db {:menu/id       (parse-uuid menu-id)
                            :menu/end-time (.minusHours (ZonedDateTime/now) 1)}))

(deftest accept-orders-test
  (let [db                         (:db/postgres state/system)
        [one-off-menu one-off]     (menu-with-recipe! false)
        [repeating-menu repeating] (menu-with-recipe! true)
        [current-menu current]     (menu-with-recipe! false)
        order-id                   (create! "/v1/orders" {:user-order/note "my order"})
        items                      (into {} (map (fn [recipe-id]
                                                   [recipe-id (draft-and-submitted-items! order-id recipe-id)])
                                                 [one-off repeating current]))
        fetch-menu                 #(ts/fetch (str "/v1/menus/" %))
        current-before             (fetch-menu current-menu)
        status-of                  #(->> (ts/fetch (str "/v1/orders/" order-id))
                                         :user-order/items
                                         (ts/find-by :order-item/id %)
                                         :order-item/status)]
    (expire-menu! db one-off-menu)
    (expire-menu! db repeating-menu)
    (db-tasks/accept-orders! db)
    (testing "orders for recipes on expired menus are accepted"
      (doseq [recipe-id [one-off repeating]
              :let      [[draft-id submitted-id] (get items recipe-id)]]
        (is (= "status/canceled" (status-of draft-id)) "draft items are canceled")
        (is (= "status/in-progress" (status-of submitted-id)) "submitted items move to in progress")))
    (testing "orders for recipes on current menus are untouched"
      (let [[draft-id submitted-id] (get items current)]
        (is (= "status/draft" (status-of draft-id)))
        (is (= "status/submitted" (status-of submitted-id)))))
    (testing "expired menus that do not repeat are deactivated"
      (is (false? (:menu/active (fetch-menu one-off-menu)))))
    (testing "expired menus that repeat get a new end time"
      (let [repeating-menu (fetch-menu repeating-menu)]
        (is (true? (:menu/active repeating-menu)))
        (is (.isAfter (Instant/parse (:menu/end-time repeating-menu)) (Instant/now)))))
    (testing "current menus are untouched"
      (is (= current-before (fetch-menu current-menu))))))
