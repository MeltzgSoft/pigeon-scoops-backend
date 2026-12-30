(ns pigeon-scoops-backend.menu.integration-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [pigeon-scoops-backend.test-system :as ts]))

;; the first user manages recipes and menus, the second has no permissions
(use-fixtures :once ts/system-fixture (ts/make-account-fixture) (ts/make-roles-fixture [:manage-recipes :manage-menus] []))

(def recipe
  {:recipe/name   "a spicy meatball"
   :recipe/amount [3 :mass/lb]
   :recipe/source "the book"})

(def menu
  {:menu/name     "test menu"
   :menu/repeats? true
   :menu/active?  false
   :menu/duration [3 :duration/month]})

(defn- create! [uri body]
  (get-in (ts/test-endpoint :post uri {:use-auth? true :body body}) [:body :id]))

(defn- menu-with [recipe-id]
  (assoc menu :menu/items [{:menu-item/recipe {:recipe/id recipe-id}
                            :menu-item/sizes  [{:menu-item-size/amount             [4 :mass/lb]
                                                :menu-item-size/available-quantity 10}]}]))

(deftest menus-list-test
  (let [body             (menu-with (create! "/v1/recipes" recipe))
        active-menu-id   (create! "/v1/menus" (assoc body :menu/active? true))
        inactive-menu-id (create! "/v1/menus" body)]
    (doseq [include-inactive? [true false]
            detailed?         [true false]]
      (testing (str "include-inactive=" include-inactive? " detailed=" detailed?)
        (let [menus (ts/fetch "/v1/menus" {:params {:include-inactive include-inactive? :detailed detailed?}})
              ours  (filter (comp #{active-menu-id inactive-menu-id} :menu/id) menus)]
          (is (= (cond-> #{active-menu-id} include-inactive? (conj inactive-menu-id))
                 (set (map :menu/id ours))))
          (is (every? #(= (if detailed? 1 0) (count (:menu/items %))) ours)))))))

(deftest menus-crud-test
  (let [[recipe-id other-recipe-id]          (repeatedly 2 #(create! "/v1/recipes" recipe))
        menu-id                              (create! "/v1/menus" (menu-with recipe-id))
        uri                                  (str "/v1/menus/" menu-id)
        put!                                 #(ts/test-endpoint :put uri {:use-auth? true :body %})
        created                              (ts/fetch uri)
        [{[size] :menu-item/sizes :as item}] (:menu/items created)]
    (testing "create inactive menu with items and sizes"
      (is (= {:menu/id       menu-id
              :menu/name     "test menu"
              :menu/repeats? true
              :menu/active?  false
              :menu/duration [3 "duration/month"]}
             (dissoc created :menu/items)))
      (is (= 1 (count (:menu/items created))))
      (is (= {:recipe/id recipe-id} (:menu-item/recipe item)))
      (is (= {:menu-item-size/amount [4.0 "mass/lb"] :menu-item-size/available-quantity 10}
             (dissoc size :menu-item-size/id))))
    (testing "what was read can be written back unchanged"
      (put! created)
      (is (= created (ts/fetch uri))))
    (testing "create active menu"
      (is (some? (:menu/end-time (ts/fetch (str "/v1/menus/" (create! "/v1/menus" (assoc menu :menu/active? true))))))))
    (testing "the end time is set on activation, kept while active and removed on deactivation"
      (put! (assoc created :menu/active? true))
      (let [end-time (:menu/end-time (ts/fetch uri))]
        (is (some? end-time))
        (put! (assoc created :menu/active? true :menu/duration [4 :duration/month]))
        (is (= (assoc created :menu/active? true :menu/duration [4 "duration/month"] :menu/end-time end-time)
               (ts/fetch uri))))
      (put! created)
      (is (= created (ts/fetch uri))))
    (testing "edit an item and size, and add others"
      (let [edited (assoc item
                          :menu-item/recipe {:recipe/id other-recipe-id}
                          :menu-item/sizes [(assoc size :menu-item-size/amount [3.0 "volume/gal"])
                                            {:menu-item-size/amount [1 :volume/qt]}])]
        (put! (assoc created :menu/items [edited {:menu-item/recipe {:recipe/id recipe-id}}]))
        (let [{:menu/keys [items]} (ts/fetch uri)
              updated              (ts/find-by :menu-item/id (:menu-item/id item) items)]
          (is (= 2 (count items)))
          (is (= {:recipe/id other-recipe-id} (:menu-item/recipe updated)))
          (is (= 2 (count (:menu-item/sizes updated))))
          (is (= (first (:menu-item/sizes edited))
                 (ts/find-by :menu-item-size/id (:menu-item-size/id size) (:menu-item/sizes updated)))))))
    (testing "items and sizes left out are deleted"
      (put! (assoc created :menu/items [(dissoc item :menu-item/sizes)]))
      (is (= [(dissoc item :menu-item/sizes)] (:menu/items (ts/fetch uri))))
      (put! (assoc created :menu/items []))
      (is (= [] (:menu/items (ts/fetch uri)))))
    (testing "delete menu"
      (ts/test-endpoint :delete uri {:use-auth? true})
      (is (nil? (ts/find-by :menu/id menu-id (ts/fetch "/v1/menus" {:params {:include-inactive true}}))))
      (doseq [[method body] [[:get nil] [:put menu] [:delete nil]]]
        (ts/test-endpoint method uri (cond-> {:use-auth? true :expected-status 404} body (assoc :body body)))))))

(deftest menus-invalid-input-test
  (let [recipe-id (create! "/v1/recipes" recipe)
        uri       (str "/v1/menus/" (create! "/v1/menus" (menu-with recipe-id)))
        other     (ts/fetch (str "/v1/menus/" (create! "/v1/menus" (menu-with recipe-id))))
        before    (ts/fetch uri)
        rejected  (fn [method uri body]
                    (get-in (ts/test-endpoint method uri {:use-auth? true :expected-status 400 :body body}) [:body :type]))]
    (testing "a menu item's recipe must exist and be a recipe"
      (doseq [bad-id       [999999999 (:menu/id other)]
              [method uri] [[:post "/v1/menus"] [:put uri]]]
        (is (= "invalid-reference" (rejected method uri (menu-with bad-id))))))
    (testing "a menu can't take another menu's items or sizes"
      (is (= "invalid-component" (rejected :put uri (assoc before :menu/items (:menu/items other)))))
      (is (= "invalid-component" (rejected :put uri (assoc-in before [:menu/items 0 :menu-item/sizes]
                                                              (get-in other [:menu/items 0 :menu-item/sizes]))))))
    (is (= before (ts/fetch uri)))
    (is (= other (ts/fetch (str "/v1/menus/" (:menu/id other)))))))

(deftest menus-permission-test
  (let [uri    (str "/v1/menus/" (create! "/v1/menus" (menu-with (create! "/v1/recipes" recipe))))
        before (ts/fetch uri)
        denied {:use-auth? true :use-other-user true :expected-status 401}]
    (testing "cannot create a menu without permission"
      (let [count-menus #(count (ts/fetch "/v1/menus" {:params {:include-inactive true}}))
            before      (count-menus)]
        (ts/test-endpoint :post "/v1/menus" (assoc denied :body menu))
        (ts/test-endpoint :post "/v1/menus" {:use-auth? false :expected-status 401 :body menu})
        (is (= before (count-menus)))))
    (testing "cannot update or delete a menu without permission"
      (ts/test-endpoint :put uri (assoc denied :body menu))
      (ts/test-endpoint :delete uri denied)
      (is (= before (ts/fetch uri))))))

(deftest menus-not-found-test
  ;; the id of another kind of entity is not a menu
  (doseq [id   [999999999 (create! "/v1/recipes" recipe)]
          :let [uri (str "/v1/menus/" id)]]
    (is (= "menu-not-found"
           (get-in (ts/test-endpoint :get uri {:use-auth? true :expected-status 404}) [:body :type])))
    (ts/test-endpoint :put uri {:use-auth? true :expected-status 404 :body menu})
    (ts/test-endpoint :delete uri {:use-auth? true :expected-status 404})))
