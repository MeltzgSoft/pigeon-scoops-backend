(ns pigeon-scoops-backend.db-tasks-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [integrant.repl.state :as state]
            [pigeon-scoops-backend.db-tasks :as db-tasks]
            [pigeon-scoops-backend.menu.db :as menu-db]
            [pigeon-scoops-backend.test-system :as ts])
  (:import (java.time Instant ZonedDateTime)
           (java.util Date)))

(use-fixtures :once
  ts/system-fixture
  (ts/make-account-fixture)
  (ts/make-roles-fixture :manage-recipes :manage-menus :manage-orders :manage-production))

(defn- timestamp [^ZonedDateTime t]
  (Date/from (.toInstant t)))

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
  (let [menu (fn [& recipe-ids]
               {:menu/items (map #(hash-map :menu-item/recipe {:recipe/id %}) recipe-ids)})]
    (testing "returns the distinct recipes on the menus"
      (is (= [1 2 3] (db-tasks/recipes-to-accept [(menu 1 2) (menu 2 3) {}]))))
    (testing "returns nothing when there are no menus"
      (is (empty? (db-tasks/recipes-to-accept []))))))

(defn- create! [uri body]
  (get-in (ts/test-endpoint :post uri {:use-auth? true :body body}) [:body :id]))

(defn- menu-with-recipe!
  "Creates an active menu with a single new recipe on it, returning [menu-id recipe-id]."
  [repeats?]
  (let [recipe-id (create! "/v2/recipes" {:recipe/name   "a spicy meatball"
                                          :recipe/amount [3 :mass/lb]
                                          :recipe/source "the book"})]
    [(create! "/v2/menus" {:menu/name     "test menu"
                           :menu/active?  true
                           :menu/repeats? repeats?
                           :menu/duration [1 :duration/week]
                           :menu/items    [{:menu-item/recipe {:recipe/id recipe-id}
                                            :menu-item/sizes  [{:menu-item-size/amount [1 :volume/qt]}]}]})
     recipe-id]))

(deftest accept-orders-test
  (let [datomic                    (:db/datomic state/system)
        [one-off-menu one-off]     (menu-with-recipe! false)
        [repeating-menu repeating] (menu-with-recipe! true)
        [current-menu current]     (menu-with-recipe! false)
        order-id                   (create! "/v2/orders"
                                            {:user-order/note  "my order"
                                             :user-order/items (for [recipe-id [one-off repeating current]
                                                                     status    [:status/draft :status/submitted]]
                                                                 {:order-item/recipe {:recipe/id recipe-id}
                                                                  :order-item/amount [1 :volume/qt]
                                                                  :order-item/status status})})
        fetch-menu                 #(ts/fetch (str "/v2/menus/" %))
        repeating-before           (fetch-menu repeating-menu)
        current-before             (fetch-menu current-menu)
        statuses                   (fn [recipe-id]
                                     (->> (ts/fetch (str "/v2/orders/" order-id))
                                          :user-order/items
                                          (filter #(= recipe-id (get-in % [:order-item/recipe :recipe/id])))
                                          (map :order-item/status)
                                          (set)))]
    (doseq [menu-id [one-off-menu repeating-menu]]
      (menu-db/set-end-time! datomic menu-id (timestamp (.minusHours (ZonedDateTime/now) 1))))
    (db-tasks/accept-orders! datomic)
    (testing "on expired menus drafts are canceled and submitted items move to in progress"
      (is (= #{"status/canceled" "status/in-progress"} (statuses one-off)))
      (is (= #{"status/canceled" "status/in-progress"} (statuses repeating))))
    (testing "orders for recipes on current menus are untouched"
      (is (= #{"status/draft" "status/submitted"} (statuses current))))
    (testing "expired menus that do not repeat are deactivated"
      (is (= {:menu/active? false} (select-keys (fetch-menu one-off-menu) [:menu/active? :menu/end-time]))))
    (testing "expired menus that repeat only get a new end time"
      (let [repeated (fetch-menu repeating-menu)]
        (is (.isAfter (Instant/parse (:menu/end-time repeated)) (Instant/now)))
        (is (= (dissoc repeating-before :menu/end-time) (dissoc repeated :menu/end-time)))))
    (testing "current menus are untouched"
      (is (= current-before (fetch-menu current-menu))))))
