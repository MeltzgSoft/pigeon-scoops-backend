(ns pigeon-scoops-backend.menu.integration-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [pigeon-scoops-backend.test-system :as ts]))

;; the first user manages recipes and menus, the second has no permissions
(use-fixtures :once ts/system-fixture (ts/make-account-fixture) (ts/make-roles-fixture [:manage-recipes :manage-menus] []))

(def menu
  {:menu/name          "test menu"
   :menu/repeats       true
   :menu/active        false
   :menu/duration      3
   :menu/duration-type :duration/month})

(def recipe
  {:recipe/name         "a spicy meatball"
   :recipe/amount       3
   :recipe/amount-unit  :mass/lb
   :recipe/source       "the book"
   :recipe/instructions ["make them"]})

(deftest menus-list-test
  (let [active-menu-id   (-> (ts/test-endpoint :post "/v1/menus" {:use-auth? true :body (assoc menu :menu/active true)})
                             :body
                             :id
                             (parse-uuid))
        inactive-menu-id (-> (ts/test-endpoint :post "/v1/menus" {:use-auth? true :body (assoc menu :menu/active false)})
                             :body
                             :id
                             (parse-uuid))
        recipe-id        (-> (ts/test-endpoint :post "/v1/recipes" {:use-auth? true :body recipe})
                             :body
                             :id)]
    (mapv #(ts/test-endpoint :post (str "/v1/menus/" % "/items")
                             {:use-auth? true :body {:menu-item/recipe-id recipe-id}})
          [active-menu-id inactive-menu-id])
    (testing "List menus"
      (doseq [include-inactive? [true false]
              detailed?         [true false]]
        (testing (str "include-inactive=" include-inactive? " detailed=" detailed?)
          (let [{:keys [body]} (ts/test-endpoint :get "/v1/menus" {:use-auth? true
                                                                   :params    {:include-inactive include-inactive?
                                                                               :detailed         detailed?}})
                ids            (set (map (comp parse-uuid :menu/id) body))
                ours           (filter #(#{active-menu-id inactive-menu-id} (parse-uuid (:menu/id %))) body)]
            (is (contains? ids active-menu-id))
            (is (= include-inactive? (contains? ids inactive-menu-id)))
            (is (seq ours))
            (doseq [menu ours]
              (is (= (if detailed? 1 0) (count (:menu/items menu)))
                  (str "menu " (:menu/id menu) " items: " (pr-str (:menu/items menu)))))))))))

(defn- menu-json [m]
  (update m :menu/duration-type ts/kw->str))

(deftest menus-crud-test
  (let [menu-id           (atom nil)
        menu-item-id      (atom nil)
        menu-item-size-id (atom nil)
        recipe-ids        (map #(get-in % [:body :id]) (repeatedly 2 #(ts/test-endpoint :post "/v1/recipes" {:use-auth? true :body recipe})))
        fetch-menu        #(ts/fetch (str "/v1/menus/" @menu-id))
        fetch-item        #(ts/find-by :menu-item/id @menu-item-id (:menu/items (fetch-menu)))]
    (testing "create inactive menu"
      (let [{:keys [body]}    (ts/test-endpoint :post "/v1/menus" {:use-auth? true :body menu})
            {menu-body :body} (ts/test-endpoint :get (str "/v1/menus/" (:id body))
                                                {:use-auth? true})]
        (reset! menu-id (:id body))
        (is (= @menu-id (:menu/id menu-body)))
        (is (ts/subset? (menu-json menu) menu-body))
        (is (empty? (:menu/items menu-body)))
        (is (nil? (:menu/end-time menu-body)))))
    (testing "create active menu"
      (let [{:keys [body]}    (ts/test-endpoint :post "/v1/menus" {:use-auth? true :body (assoc menu :menu/active true)})
            {menu-body :body} (ts/test-endpoint :get (str "/v1/menus/" (:id body))
                                                {:use-auth? true})]
        (is (ts/subset? (menu-json (assoc menu :menu/active true)) menu-body))
        (is (some? (:menu/end-time menu-body)))))
    (let [original-endtime (atom nil)]
      (testing "activate menu populates end time"
        (ts/test-endpoint
         :put
         (str "/v1/menus/" @menu-id)
         {:use-auth? true :body (assoc menu :menu/active true)})
        (let [menu-body (fetch-menu)]
          (is (true? (:menu/active menu-body)))
          (is (some? (:menu/end-time menu-body)))
          (reset! original-endtime (:menu/end-time menu-body))))
      (testing "update menu"
        (ts/test-endpoint
         :put
         (str "/v1/menus/" @menu-id)
         {:use-auth? true :body (assoc menu :menu/duration 4 :menu/active true)})
        (let [menu-body (fetch-menu)]
          (is (ts/subset? (menu-json (assoc menu :menu/duration 4 :menu/active true)) menu-body))
          (is (= (:menu/end-time menu-body) @original-endtime)))))
    (testing "deactivate menu nils end time"
      (ts/test-endpoint
       :put
       (str "/v1/menus/" @menu-id)
       {:use-auth? true :body (assoc menu :menu/active false)})
      (let [menu-body (fetch-menu)]
        (is (false? (:menu/active menu-body)))
        (is (nil? (:menu/end-time menu-body)))))
    (testing "create menu-item"
      (let [{:keys [body]} (ts/test-endpoint :post (str "/v1/menus/" @menu-id "/items")
                                             {:use-auth? true :body {:menu-item/recipe-id (first recipe-ids)}})]
        (reset! menu-item-id (:id body))
        (is (= 1 (count (:menu/items (fetch-menu)))))
        (is (= {:menu-item/id        @menu-item-id
                :menu-item/menu-id   @menu-id
                :menu-item/recipe-id (first recipe-ids)
                :menu-item/sizes     []}
               (fetch-item)))))
    (testing "update menu-item"
      (ts/test-endpoint :put (str "/v1/menus/" @menu-id "/items/" @menu-item-id)
                        {:use-auth? true :body {:menu-item/recipe-id (second recipe-ids)}})
      (is (= (second recipe-ids) (:menu-item/recipe-id (fetch-item)))))
    (testing "create menu item size"
      (let [{:keys [body]} (ts/test-endpoint :post (str "/v1/menus/" @menu-id "/items/" @menu-item-id "/sizes")
                                             {:use-auth? true :body {:menu-item-size/amount             4
                                                                     :menu-item-size/amount-unit        :mass/lb
                                                                     :menu-item-size/available-quantity 10}})]
        (reset! menu-item-size-id (:id body))
        (is (= [{:menu-item-size/id                 @menu-item-size-id
                 :menu-item-size/menu-item-id       @menu-item-id
                 :menu-item-size/amount             4.0
                 :menu-item-size/amount-unit        "mass/lb"
                 :menu-item-size/available-quantity 10}]
               (:menu-item/sizes (fetch-item))))))
    (testing "update menu item size"
      (ts/test-endpoint :put (str "/v1/menus/" @menu-id "/items/" @menu-item-id "/sizes/" @menu-item-size-id)
                        {:use-auth? true :body {:menu-item-size/amount      3
                                                :menu-item-size/amount-unit :volume/gal}})
      (is (= [{:menu-item-size/id                 @menu-item-size-id
               :menu-item-size/menu-item-id       @menu-item-id
               :menu-item-size/amount             3.0
               :menu-item-size/amount-unit        "volume/gal"
               :menu-item-size/available-quantity 10}]
             (:menu-item/sizes (fetch-item)))))
    (testing "retrieve menu includes available-quantity on sizes"
      (let [sizes (->> (fetch-menu) :menu/items (mapcat :menu-item/sizes))]
        (is (seq sizes))
        (is (every? #(contains? % :menu-item-size/available-quantity) sizes))))
    (testing "retrieve full menu"
      (let [{:keys [body]} (ts/test-endpoint :get (str "/v1/menus/" @menu-id)
                                             {:use-auth? true})]
        (is (ts/subset? (menu-json menu) body))
        (is (= [@menu-item-id] (map :menu-item/id (:menu/items body))))))
    (let [{:keys [body]} (ts/test-endpoint :post "/v1/menus" {:use-auth? true :body menu})
          other-menu-id  (:id body)
          item-before    (fetch-item)]
      (testing "cannot update menu item without matching menu id"
        (ts/test-endpoint :put (str "/v1/menus/" other-menu-id "/items/" @menu-item-id)
                          {:use-auth? true :expected-status 400 :body {:menu-item/recipe-id (first recipe-ids)}})
        (is (= item-before (fetch-item))))
      (testing "cannot update menu item size without matching menu id"
        (ts/test-endpoint :put (str "/v1/menus/" other-menu-id "/items/" @menu-item-id "/sizes/" @menu-item-size-id)
                          {:use-auth? true :expected-status 400 :body {:menu-item-size/amount      1
                                                                       :menu-item-size/amount-unit :volume/qt}})
        (is (= item-before (fetch-item))))
      (testing "cannot delete menu item size without matching menu id"
        (ts/test-endpoint :delete (str "/v1/menus/" other-menu-id "/items/" @menu-item-id "/sizes/" @menu-item-size-id)
                          {:use-auth? true :expected-status 400})
        (is (= item-before (fetch-item))))
      (testing "cannot delete menu item without matching menu id"
        (ts/test-endpoint :delete (str "/v1/menus/" other-menu-id "/items/" @menu-item-id)
                          {:use-auth? true :expected-status 400})
        (is (= item-before (fetch-item)))))
    (testing "delete menu item size"
      (ts/test-endpoint :delete (str "/v1/menus/" @menu-id "/items/" @menu-item-id "/sizes/" @menu-item-size-id)
                        {:use-auth? true})
      (is (empty? (:menu-item/sizes (fetch-item)))))
    (testing "delete menu item"
      (ts/test-endpoint :delete (str "/v1/menus/" @menu-id "/items/" @menu-item-id)
                        {:use-auth? true})
      (is (nil? (fetch-item)))
      (is (empty? (:menu/items (fetch-menu)))))
    (testing "delete menu"
      (ts/test-endpoint :delete (str "/v1/menus/" @menu-id) {:use-auth? true})
      (is (nil? (ts/find-by :menu/id @menu-id (ts/fetch "/v1/menus" {:params {:include-inactive true}})))))))

(deftest menus-permission-test
  (let [recipe-id    (get-in (ts/test-endpoint :post "/v1/recipes" {:use-auth? true :body recipe}) [:body :id])
        menu-id      (get-in (ts/test-endpoint :post "/v1/menus" {:use-auth? true :body menu}) [:body :id])
        menu-item-id (get-in (ts/test-endpoint :post (str "/v1/menus/" menu-id "/items")
                                               {:use-auth? true :body {:menu-item/recipe-id recipe-id}})
                             [:body :id])
        size         {:menu-item-size/amount 1 :menu-item-size/amount-unit :volume/qt}
        size-id      (get-in (ts/test-endpoint :post (str "/v1/menus/" menu-id "/items/" menu-item-id "/sizes")
                                               {:use-auth? true :body size})
                             [:body :id])
        fetch-menu   #(ts/fetch (str "/v1/menus/" menu-id))
        before       (fetch-menu)
        denied       {:use-auth? true :use-other-user true :expected-status 401}
        item-uri     (str "/v1/menus/" menu-id "/items/" menu-item-id)
        size-uri     (str item-uri "/sizes/" size-id)]
    (testing "cannot create a menu without permission"
      (let [count-menus #(count (ts/fetch "/v1/menus" {:params {:include-inactive true}}))
            before      (count-menus)]
        (ts/test-endpoint :post "/v1/menus" (assoc denied :body menu))
        (ts/test-endpoint :post "/v1/menus" {:use-auth? false :expected-status 401 :body menu})
        (is (= before (count-menus)))))
    (doseq [[label method uri body] [["update a menu" :put (str "/v1/menus/" menu-id) (assoc menu :menu/name "renamed")]
                                     ["create a menu item" :post (str "/v1/menus/" menu-id "/items") {:menu-item/recipe-id recipe-id}]
                                     ["update a menu item" :put item-uri {:menu-item/recipe-id recipe-id}]
                                     ["create a menu item size" :post (str item-uri "/sizes") size]
                                     ["update a menu item size" :put size-uri (assoc size :menu-item-size/amount 2)]
                                     ["delete a menu item size" :delete size-uri nil]
                                     ["delete a menu item" :delete item-uri nil]
                                     ["delete a menu" :delete (str "/v1/menus/" menu-id) nil]]]
      (testing (str "cannot " label " without permission")
        (ts/test-endpoint method uri (cond-> denied body (assoc :body body)))
        (is (= before (fetch-menu)))))
    (testing "menu is still listed"
      (is (some? (ts/find-by :menu/id menu-id (ts/fetch "/v1/menus" {:params {:include-inactive true}})))))))

(deftest menus-not-found-test
  (let [missing-id (random-uuid)]
    (testing "retrieve missing menu"
      (is (= "menu-not-found"
             (get-in (ts/test-endpoint :get (str "/v1/menus/" missing-id) {:use-auth? true :expected-status 404})
                     [:body :type]))))
    (testing "update missing menu"
      (ts/test-endpoint :put (str "/v1/menus/" missing-id) {:use-auth? true :expected-status 404 :body menu}))
    (testing "delete missing menu"
      (ts/test-endpoint :delete (str "/v1/menus/" missing-id) {:use-auth? true :expected-status 404}))))
