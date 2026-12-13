(ns pigeon-scoops-backend.user-order.integration-test
  (:require [clojure.test :refer [are deftest is testing use-fixtures]]
            [integrant.repl.state :as state]
            [pigeon-scoops-backend.test-system :as ts]
            [pigeon-scoops-backend.user-order.db.sql :as order-db]
            [pigeon-scoops-backend.user-order.schema :refer [status terminal?]]))

(use-fixtures :once ts/system-fixture (ts/make-account-fixture) (ts/make-roles-fixture [:manage-recipes :manage-orders :manage-menus :manage-production :manage-groceries] [:manage-recipes :manage-orders :manage-menus]))

(def order
  {:user-order/note "my order"})

(def updated-order
  (assoc order :user-order/note "still my order"))

(def order-item
  {:order-item/amount      1
   :order-item/amount-unit :volume/qt})

(def updated-order-item
  (assoc order-item :order-item/amount 3))

(def recipe
  {:recipe/name         "a spicy meatball"
   :recipe/amount       3
   :recipe/amount-unit  :mass/lb
   :recipe/source       "the book"
   :recipe/instructions ["make them"]})

(def menu
  {:menu/name          "test menu"
   :menu/repeats       true
   :menu/active        true
   :menu/duration      3
   :menu/duration-type :duration/month})

(defn- fetch-order
  ([order-id]
   (fetch-order order-id false))
  ([order-id use-other-user?]
   (ts/fetch (str "/v1/orders/" order-id) {:use-other-user use-other-user?})))

(defn- fetch-order-item
  ([order-id order-item-id]
   (fetch-order-item order-id order-item-id false))
  ([order-id order-item-id use-other-user?]
   (ts/find-by :order-item/id order-item-id (:user-order/items (fetch-order order-id use-other-user?)))))

(defn- item-status [order-id order-item-id]
  (:order-item/status (fetch-order-item order-id order-item-id)))

(defn- available-quantity [menu-id menu-item-size-id]
  (->> (ts/fetch (str "/v1/menus/" menu-id))
       :menu/items
       (mapcat :menu-item/sizes)
       (ts/find-by :menu-item-size/id menu-item-size-id)
       :menu-item-size/available-quantity))

(deftest orders-list-test
  (let [recipe-id      (get-in (ts/test-endpoint :post "/v1/recipes" {:use-auth? true :body recipe}) [:body :id])
        menu-id        (-> (ts/test-endpoint :post "/v1/menus" {:use-auth? true :body menu})
                           :body
                           :id)
        menu-item-id   (-> (ts/test-endpoint :post (str "/v1/menus/" menu-id "/items")
                                             {:use-auth? true :body {:menu-item/recipe-id recipe-id}})
                           :body
                           :id)
        admin-order-id (-> (ts/test-endpoint :post "/v1/orders" {:use-auth? true :body order})
                           :body
                           :id
                           (parse-uuid))
        other-order-id (-> (ts/test-endpoint :post "/v1/orders" {:use-auth? true :body order :use-other-user true})
                           :body
                           :id
                           (parse-uuid))]
    (ts/test-endpoint :post (str "/v1/menus/" menu-id "/items/" menu-item-id "/sizes")
                      {:use-auth? true :body {:menu-item-size/amount      1
                                              :menu-item-size/amount-unit :volume/qt}})
    (mapv (fn [[order-id use-other-user?]]
            (ts/test-endpoint :post (str "/v1/orders/" order-id "/items")
                              {:use-auth?      true
                               :use-other-user use-other-user?
                               :body           (assoc order-item :order-item/recipe-id recipe-id)}))
          [[admin-order-id false] [other-order-id true]])
    (testing "List orders"
      (let [{:keys [body]} (ts/test-endpoint :get "/v1/orders" {:use-auth? true})
            body           (map #(update % :user-order/id parse-uuid) body)]
        (is (pos? (count body)))
        (is ((set (map :user-order/id body)) admin-order-id))
        (is (not ((set (map :user-order/id body)) other-order-id)))
        (is (every? nil? (map :user-order/items body)))))
    (testing "List orders with details"
      (let [{:keys [body]} (ts/test-endpoint :get "/v1/orders?detailed=true&admin=true" {:use-auth? true})
            body           (filter #(#{admin-order-id other-order-id} (parse-uuid (:user-order/id %))) body)]
        (is (pos? (count body)))
        (is ((set (map (comp parse-uuid :user-order/id) body)) admin-order-id))
        (is ((set (map (comp parse-uuid :user-order/id) body)) other-order-id))
        (is (every? seq (map :user-order/items body)))))
    (testing "List orders. admins can get orders from all users"
      (let [{:keys [body]} (ts/test-endpoint :get "/v1/orders" {:use-auth? true :params {:admin true}})
            body           (map #(update % :user-order/id parse-uuid) body)]
        (is (pos? (count body)))
        (is ((set (map :user-order/id body)) admin-order-id))
        (is ((set (map :user-order/id body)) other-order-id))))
    (testing "List orders. non authenticated users cannot get orders from all users"
      (let [{:keys [body]} (ts/test-endpoint :get "/v1/orders" {:use-auth? false})
            body           (map #(update % :user-order/id parse-uuid) body)]
        (is (zero? (count body)))))
    (testing "List orders. non admins cannot get orders from all users"
      (let [{:keys [body]} (ts/test-endpoint :get "/v1/orders" {:use-auth? true :use-other-user true :params {:admin true}})
            body           (map #(update % :user-order/id parse-uuid) body)]
        (is (pos? (count body)))
        (is (not ((set (map :user-order/id body)) admin-order-id)))
        (is ((set (map :user-order/id body)) other-order-id))))))

(deftest orders-crud-test
  (let [order-id          (atom nil)
        order-item-id     (atom nil)
        recipe-id         (get-in (ts/test-endpoint :post "/v1/recipes" {:use-auth? true :body recipe}) [:body :id])
        other-recipe-id   (get-in (ts/test-endpoint :post "/v1/recipes" {:use-auth? true :body recipe}) [:body :id])
        ;; Create an active menu and add the recipe to it
        menu-id           (get-in (ts/test-endpoint :post "/v1/menus" {:use-auth? true :body menu}) [:body :id])
        menu-item-id      (get-in (ts/test-endpoint :post (str "/v1/menus/" menu-id "/items")
                                                    {:use-auth? true :body {:menu-item/recipe-id recipe-id}})
                                  [:body :id])
        menu-item-size-id (get-in (ts/test-endpoint :post (str "/v1/menus/" menu-id "/items/" menu-item-id "/sizes")
                                                    {:use-auth? true :body {:menu-item-size/menu-item-id menu-item-id
                                                                            :menu-item-size/amount       1
                                                                            :menu-item-size/amount-unit  :volume/pt}})
                                  [:body :id])]
    (testing "create order"
      (let [{:keys [body]} (ts/test-endpoint :post "/v1/orders" {:use-auth? true :body order})]
        (reset! order-id (:id body))
        (let [created (fetch-order @order-id)]
          (is (= @order-id (:user-order/id created)))
          (is (= (:user-order/note order) (:user-order/note created)))
          (is (= (:uid (first @ts/test-users)) (:user-order/user-id created)))
          (is (empty? (:user-order/items created))))))
    (testing "update order"
      (ts/test-endpoint :put (str "/v1/orders/" @order-id) {:use-auth? true :body updated-order})
      (is (= (:user-order/note updated-order) (:user-order/note (fetch-order @order-id)))))
    (testing "create order-item"
      (let [{:keys [body]} (ts/test-endpoint :post (str "/v1/orders/" @order-id "/items")
                                             {:use-auth? true :body (assoc order-item :order-item/recipe-id recipe-id)})]
        (reset! order-item-id (:id body))
        (is (ts/subset? {:order-item/id          @order-item-id
                         :order-item/order-id    @order-id
                         :order-item/recipe-id   recipe-id
                         :order-item/status      "status/draft"
                         :order-item/amount      1.0
                         :order-item/amount-unit "volume/qt"}
                        (fetch-order-item @order-id @order-item-id)))))
    (testing "production manager can create order-item for recipe not in an active menu"
      (let [{:keys [body]} (ts/test-endpoint :post (str "/v1/orders/" @order-id "/items")
                                             {:use-auth? true :body (assoc order-item :order-item/recipe-id other-recipe-id)})]
        (is (= other-recipe-id (:order-item/recipe-id (fetch-order-item @order-id (:id body)))))))
    (testing "production manager can create order-item for an invalid size"
      (let [{:keys [body]} (ts/test-endpoint :post (str "/v1/orders/" @order-id "/items")
                                             {:use-auth? true :body (assoc order-item :order-item/recipe-id recipe-id :order-item/amount-unit :volume/c)})]
        (is (= "volume/c" (:order-item/amount-unit (fetch-order-item @order-id (:id body)))))))
    (testing "order contains all created items"
      (is (= 3 (count (:user-order/items (fetch-order @order-id))))))
    (testing "update order-item"
      (ts/test-endpoint :patch (str "/v1/orders/" @order-id "/items/" @order-item-id)
                        {:use-auth?       true :body (assoc updated-order-item
                                                      :order-item/recipe-id recipe-id)
                         :expected-status 204})
      (is (ts/subset? {:order-item/recipe-id   recipe-id
                       :order-item/amount      3.0
                       :order-item/amount-unit "volume/qt"}
                      (fetch-order-item @order-id @order-item-id))))
    (testing "production manager can update order-item for recipe not in an active menu"
      (ts/test-endpoint :patch (str "/v1/orders/" @order-id "/items/" @order-item-id)
                        {:use-auth?       true :body (assoc order-item
                                                      :order-item/recipe-id other-recipe-id)
                         :expected-status 204})
      (is (ts/subset? {:order-item/recipe-id other-recipe-id
                       :order-item/amount    1.0}
                      (fetch-order-item @order-id @order-item-id))))
    (testing "production manager can update order-item for an invalid size"
      (ts/test-endpoint :patch (str "/v1/orders/" @order-id "/items/" @order-item-id)
                        {:use-auth?       true :body (assoc order-item
                                                      :order-item/recipe-id recipe-id
                                                      :order-item/amount-unit :volume/c)
                         :expected-status 204})
      (is (ts/subset? {:order-item/recipe-id   recipe-id
                       :order-item/amount-unit "volume/c"}
                      (fetch-order-item @order-id @order-item-id))))
    (testing "update order-item status"
      (ts/test-endpoint :patch (str "/v1/orders/" @order-id "/items/" @order-item-id "/status")
                        {:use-auth?       true :body {:order-item/status :status/complete}
                         :expected-status 204})
      (is (= "status/complete" (item-status @order-id @order-item-id))))
    (testing "cannot delete orders with items"
      (ts/test-endpoint :delete (str "/v1/orders/" @order-id)
                        {:use-auth?       true
                         :expected-status 400})
      (is (some? (ts/find-by :user-order/id @order-id (ts/fetch "/v1/orders")))))
    (testing "can delete orders with no items"
      (->> (ts/test-endpoint :get (str "/v1/orders/" @order-id) {:use-auth? true})
           :body
           :user-order/items
           (map #(-> %
                     :order-item/id
                     ((fn [item-id]
                        (ts/test-endpoint :patch (str "/v1/orders/" @order-id "/items/" item-id "/status")
                                          {:use-auth? true :body {:order-item/status :status/draft} :expected-status 204})
                        (ts/test-endpoint :delete (str "/v1/orders/" @order-id "/items/" item-id)
                                          {:use-auth? true})))))
           (dorun))
      (is (empty? (:user-order/items (fetch-order @order-id))))
      (ts/test-endpoint :delete (str "/v1/orders/" @order-id)
                        {:use-auth? true})
      (is (nil? (ts/find-by :user-order/id @order-id (ts/fetch "/v1/orders")))))
    (let [{:keys [body]} (ts/test-endpoint :post "/v1/orders" {:use-auth? true :use-other-user true :body order})
          order-id       (:id body)
          order-item-id  (atom nil)]
      (testing "other user can create order item for active recipe"
        (let [{:keys [body]}     (ts/test-endpoint :post (str "/v1/orders/" order-id "/items")
                                                   {:use-auth? true :use-other-user true
                                                    :body
                                                    (assoc order-item :order-item/recipe-id recipe-id
                                                           :order-item/menu-item-size-id menu-item-size-id)})
              {order-body :body} (ts/test-endpoint :get (str "/v1/orders/" order-id)
                                                   {:use-auth? true :use-other-user true})]
          (reset! order-item-id (:id body))
          (is (ts/subset? {:order-item/recipe-id         recipe-id
                           :order-item/menu-item-size-id menu-item-size-id
                           :order-item/status            "status/draft"}
                          (ts/find-by :order-item/id @order-item-id (:user-order/items order-body))))
          (is (= (-> order-body
                     :user-order/items
                     (first)
                     :order-item/menu-item-size-quantity)
                 2.0))))
      (testing "other user cannot create order-item for recipe not in an active menu"
        (ts/test-endpoint :post (str "/v1/orders/" order-id "/items")
                          {:use-auth?       true
                           :use-other-user  true
                           :expected-status 400
                           :body            (assoc order-item :order-item/recipe-id other-recipe-id)})
        (is (= 1 (count (:user-order/items (fetch-order order-id true))))))
      (testing "other user cannot create order-item for an invalid size"
        (ts/test-endpoint :post (str "/v1/orders/" order-id "/items")
                          {:use-auth?       true
                           :use-other-user  true
                           :expected-status 400
                           :body            (assoc order-item :order-item/recipe-id recipe-id :order-item/amount-unit :volume/c)})
        (is (= 1 (count (:user-order/items (fetch-order order-id true))))))
      (testing "other user cannot update order-item for recipe not in an active menu"
        (ts/test-endpoint :patch (str "/v1/orders/" order-id "/items/" @order-item-id)
                          {:use-auth?       true :use-other-user true :body (assoc order-item
                                                                             :order-item/recipe-id other-recipe-id)
                           :expected-status 400})
        (is (= recipe-id (:order-item/recipe-id (fetch-order-item order-id @order-item-id true)))))
      (testing "other user cannot update order-item for an invalid size"
        (ts/test-endpoint :patch (str "/v1/orders/" order-id "/items/" @order-item-id)
                          {:use-auth?       true :use-other-user true :body (assoc order-item
                                                                             :order-item/recipe-id recipe-id
                                                                             :order-item/amount-unit :volume/c)
                           :expected-status 400})
        (is (= "volume/qt" (:order-item/amount-unit (fetch-order-item order-id @order-item-id true)))))
      (testing "non production manager can't move items into in progress/completed"
        (doseq [status [:status/in-progress :status/complete]]
          (ts/test-endpoint :patch (str "/v1/orders/" order-id "/items/" @order-item-id "/status")
                            {:use-auth?       true :use-other-user true :body {:order-item/status status}
                             :expected-status 401})
          (is (= "status/draft" (item-status order-id @order-item-id)))))
      (testing "non production manager can't change the status of items that are in progress, completed or canceled"
        (doseq [status [:status/canceled :status/complete :status/in-progress]]
          (ts/test-endpoint :patch (str "/v1/orders/" order-id "/items/" @order-item-id "/status")
                            {:use-auth? true :expected-status 204 :body {:order-item/status status}})
          (is (= (ts/kw->str status) (item-status order-id @order-item-id)))
          (ts/test-endpoint :patch (str "/v1/orders/" order-id "/items/" @order-item-id "/status")
                            {:use-auth?       true :use-other-user true :body {:order-item/status :status/draft}
                             :expected-status 401})
          (is (= (ts/kw->str status) (item-status order-id @order-item-id)))))
      (ts/test-endpoint :patch (str "/v1/orders/" order-id "/items/" @order-item-id "/status")
                        {:use-auth? true :expected-status 204 :body {:order-item/status :status/draft}})
      (testing "non production manager can change the status of items that are not in progress, completed or canceled"
        (doseq [status [:status/submitted :status/draft :status/canceled]]
          (ts/test-endpoint :patch (str "/v1/orders/" order-id "/items/" @order-item-id "/status")
                            {:use-auth?       true :use-other-user true :body {:order-item/status status}
                             :expected-status 204})
          (is (= (ts/kw->str status) (item-status order-id @order-item-id))))))
    (testing "can only delete order item that are not in a terminal state"
      (mapv #(let [order-item-id (-> (ts/test-endpoint :post (str "/v1/orders/" @order-id "/items")
                                                       {:use-auth? true :body (assoc order-item :order-item/recipe-id recipe-id)})
                                     :body
                                     :id)]
               (ts/test-endpoint :patch (str "/v1/orders/" @order-id "/items/" order-item-id "/status")
                                 {:use-auth? true :expected-status 204 :body {:order-item/status %}})
               (ts/test-endpoint :delete (str "/v1/orders/" @order-id "/items/" order-item-id)
                                 {:use-auth?       true                       :body {:order-item/id order-item-id}
                                  :expected-status (if (terminal? %) 400 204)})
               (is (= (boolean (terminal? %))
                      (some? (fetch-order-item @order-id order-item-id)))
                   (str "item in " % " should " (when-not (terminal? %) "not ") "remain after delete")))
            status))))

(deftest order-bom-test
  ;; base (1000 g)       = 200 g sugar + 1.5 c cream
  ;; ice cream (1000 g)  = 0.5 kg base + 100 g sugar
  ;; order: 2000 g ice cream + 1 kg base
  ;;   ice cream x2 -> 1 kg base + 200 g sugar
  ;;   base x1 (from ice cream) -> 200 g sugar + 1.5 c cream
  ;;   base x1 (ordered)        -> 200 g sugar + 1.5 c cream
  ;;   total                    -> 600 g sugar + 3 c cream
  (let [create!       (fn [uri body] (get-in (ts/test-endpoint :post uri {:use-auth? true :body body}) [:body :id]))
        sugar-id      (create! "/v1/groceries" {:grocery/name "sugar" :grocery/department :department/grocery})
        cream-id      (create! "/v1/groceries" {:grocery/name "cream" :grocery/department :department/dairy})
        sugar-unit-id (create! (str "/v1/groceries/" sugar-id "/units")
                               {:grocery-unit/source         "store"
                                :grocery-unit/unit-cost      2.5
                                :grocery-unit/unit-mass      250
                                :grocery-unit/unit-mass-type :mass/g})
        cream-unit-id (create! (str "/v1/groceries/" cream-id "/units")
                               {:grocery-unit/source           "store"
                                :grocery-unit/unit-cost        4.0
                                :grocery-unit/unit-volume      1
                                :grocery-unit/unit-volume-type :volume/qt})
        base-id       (create! "/v1/recipes" (assoc recipe :recipe/name "base" :recipe/amount 1000 :recipe/amount-unit :mass/g))
        ice-cream-id  (create! "/v1/recipes" (assoc recipe :recipe/name "ice cream" :recipe/amount 1000 :recipe/amount-unit :mass/g))
        _             (doseq [[recipe-id ingredient] [[base-id {:ingredient/ingredient-grocery-id sugar-id
                                                                :ingredient/amount                200
                                                                :ingredient/amount-unit           :mass/g}]
                                                      [base-id {:ingredient/ingredient-grocery-id cream-id
                                                                :ingredient/amount                1.5
                                                                :ingredient/amount-unit           :volume/c}]
                                                      [ice-cream-id {:ingredient/ingredient-recipe-id base-id
                                                                     :ingredient/amount               0.5
                                                                     :ingredient/amount-unit          :mass/kg}]
                                                      [ice-cream-id {:ingredient/ingredient-grocery-id sugar-id
                                                                     :ingredient/amount                100
                                                                     :ingredient/amount-unit           :mass/g}]]]
                        (create! (str "/v1/recipes/" recipe-id "/ingredients") ingredient))
        order-id      (create! "/v1/orders" order)]
    (testing "empty order has an empty bom"
      (is (= [] (ts/fetch (str "/v1/orders/" order-id "/bom")))))
    (create! (str "/v1/orders/" order-id "/items")
             {:order-item/recipe-id ice-cream-id :order-item/amount 2000 :order-item/amount-unit :mass/g})
    (create! (str "/v1/orders/" order-id "/items")
             {:order-item/recipe-id base-id :order-item/amount 1 :order-item/amount-unit :mass/kg})
    (testing "bom combines grocery ingredients across items and nested recipes"
      (let [bom   (ts/fetch (str "/v1/orders/" order-id "/bom"))
            sugar (ts/find-by :grocery/id sugar-id bom)
            cream (ts/find-by :grocery/id cream-id bom)]
        (is (= 2 (count bom)))
        (testing "sugar"
          (is (ts/subset? {:grocery/name          "sugar"
                           :grocery/department    "department/grocery"
                           :grocery/required-unit "mass/g"
                           :grocery/purchase-unit "mass/g"}
                          sugar))
          (is (ts/approx= 600 (:grocery/required-amount sugar)))
          ;; three 250 g bags
          (is (ts/approx= 750 (:grocery/purchase-amount sugar)))
          (is (ts/approx= 0.2 (:grocery/waste-ratio sugar)))
          (is (= [[sugar-unit-id 3]]
                 (map (juxt :grocery-unit/id :grocery-unit/quantity) (:grocery/units sugar)))))
        (testing "cream"
          (is (ts/subset? {:grocery/name          "cream"
                           :grocery/department    "department/dairy"
                           :grocery/required-unit "volume/c"
                           :grocery/purchase-unit "volume/qt"}
                          cream))
          (is (ts/approx= 3 (:grocery/required-amount cream)))
          ;; one quart carton
          (is (ts/approx= 1 (:grocery/purchase-amount cream)))
          (is (ts/approx= 0.25 (:grocery/waste-ratio cream)))
          (is (= [[cream-unit-id 1]]
                 (map (juxt :grocery-unit/id :grocery-unit/quantity) (:grocery/units cream)))))))))

(deftest bulk-status-update-test
  (let [db             (:db/postgres state/system)
        recipe-ids     (doall (repeatedly 3 #(parse-uuid (get-in (ts/test-endpoint :post "/v1/recipes" {:use-auth? true :body recipe}) [:body :id]))))
        ;; Create an active menu and add the recipe to it
        menu-id        (get-in (ts/test-endpoint :post "/v1/menus" {:use-auth? true :body menu}) [:body :id])
        menu-item-ids  (mapv #(get-in (ts/test-endpoint :post (str "/v1/menus/" menu-id "/items")
                                                        {:use-auth? true :body {:menu-item/recipe-id %}})
                                      [:body :id])
                             recipe-ids)
        _              (mapv #(ts/test-endpoint :post (str "/v1/menus/" menu-id "/items/" % "/sizes")
                                                {:use-auth? true
                                                 :body      {:menu-item-size/amount      1
                                                             :menu-item-size/amount-unit :volume/pt}})
                             menu-item-ids)
        order-id       (parse-uuid (get-in (ts/test-endpoint :post "/v1/orders" {:use-auth? true :use-other-user true :body order}) [:body :id]))
        order-item-map (into {} (map #(let [order-item-body (assoc order-item :order-item/recipe-id %)]
                                        [(get-in (ts/test-endpoint :post (str "/v1/orders/" order-id "/items")
                                                                   {:use-auth? true :use-other-user true :body order-item-body})
                                                 [:body :id])
                                         order-item-body])
                                     recipe-ids))]
    (testing "unsubmitted orders are canceled"
      (order-db/bulk-status-update! db {:status/submitted :status/in-progress
                                        :status/draft     :status/canceled}
                                    (first recipe-ids))
      (let [items (group-by #(= (:order-item/recipe-id %) (first recipe-ids))
                            (apply concat (vals (order-db/find-all-order-items! db order-id))))]
        (is (every? #(= (:order-item/status %) :status/canceled)
                    (get items true)))
        (is (every? #(= (:order-item/status %) :status/draft)
                    (get items false)))))
    (testing "submitted orders are moved to in-progress"
      (dorun
       (map (fn [[item-id body]]
              (when (= (:order-item/recipe-id body) (first recipe-ids))
                (ts/test-endpoint :patch (str "/v1/orders/" order-id "/items/" item-id "/status")
                                  {:use-auth?       true
                                   :body            {:order-item/status :status/submitted}
                                   :expected-status 204})))
            order-item-map))
      (order-db/bulk-status-update! db {:status/submitted :status/in-progress
                                        :status/draft     :status/canceled}
                                    (first recipe-ids))
      (let [items (group-by #(= (:order-item/recipe-id %) (first recipe-ids))
                            (apply concat (vals (order-db/find-all-order-items! db order-id))))]
        (is (every? #(= (:order-item/status %) :status/in-progress)
                    (get items true)))
        (is (every? #(= (:order-item/status %) :status/draft)
                    (get items false)))))
    (testing "completed orders are not moved to in-progress"
      (dorun
       (map (fn [[item-id body]]
              (when (= (:order-item/recipe-id body) (first recipe-ids))
                (ts/test-endpoint :patch (str "/v1/orders/" order-id "/items/" item-id "/status")
                                  {:use-auth?       true
                                   :body            (assoc body
                                                           :order-item/status :status/complete)
                                   :expected-status 204})))
            order-item-map))
      (order-db/bulk-status-update! db {:status/submitted :status/in-progress
                                        :status/draft     :status/canceled}
                                    (first recipe-ids))
      (let [items (group-by #(= (:order-item/recipe-id %) (first recipe-ids))
                            (apply concat (vals (order-db/find-all-order-items! db order-id))))]
        (is (every? #(= (:order-item/status %) :status/complete)
                    (get items true)))
        (is (every? #(= (:order-item/status %) :status/draft)
                    (get items false)))))))

(deftest list-in-progress-items-test
  (let [db             (:db/postgres state/system)
        recipe-ids     (mapv (fn [_]
                               (get-in (ts/test-endpoint :post "/v1/recipes" {:use-auth? true :body recipe}) [:body :id]))
                             (range 2))
        menu-id        (get-in (ts/test-endpoint :post "/v1/menus" {:use-auth? true :body menu}) [:body :id])
        menu-items     (mapv (fn [recipe-id]
                               (let [menu-item-id (get-in (ts/test-endpoint :post (str "/v1/menus/" menu-id "/items")
                                                                            {:use-auth? true :body {:menu-item/recipe-id recipe-id}})
                                                          [:body :id])]
                                 {:recipe-id recipe-id
                                  :sizes     (mapv (fn [amount]
                                                     {:amount amount
                                                      :id     (get-in (ts/test-endpoint :post (str "/v1/menus/" menu-id "/items/" menu-item-id "/sizes")
                                                                                        {:use-auth? true
                                                                                         :body      {:menu-item-size/amount      amount
                                                                                                     :menu-item-size/amount-unit :volume/qt}})
                                                                      [:body :id])})
                                                   [1 2])}))
                             recipe-ids)
        order-id       (get-in (ts/test-endpoint :post "/v1/orders" {:use-auth? true :body order}) [:body :id])
        filter-recipes (fn [items] (filterv #((set recipe-ids) (:order-item/recipe-id %)) items))]
    ;; Each recipe has two sizes, with two order items (one and two containers) per size.
    (doseq [{:keys [recipe-id sizes]} menu-items
            {:keys [id amount]}       sizes
            quantity                  [1 2]]
      (ts/test-endpoint :post (str "/v1/orders/" order-id "/items")
                        {:use-auth? true
                         :body      (assoc order-item
                                           :order-item/recipe-id recipe-id
                                           :order-item/menu-item-size-id id
                                           :order-item/amount (* amount quantity))}))
    (order-db/bulk-status-update! db {:status/draft :status/in-progress}
                                  (parse-uuid (first recipe-ids)))
    ;; other tests leave in-progress items behind, so only look at this test's recipes
    (testing "separate-sizes=true combines items of the same size and keeps different sizes separate"
      (let [items   (filter-recipes (:body (ts/test-endpoint :get "/v1/production?separate-sizes=true" {:use-auth? true})))
            by-size (into {} (map (juxt :order-item/menu-item-size-id identity)) items)]
        (is (= 2 (count items)))
        (is (= (set (map :id (:sizes (first menu-items)))) (set (keys by-size))))
        (doseq [{:keys [id amount]} (:sizes (first menu-items))]
          (let [item (get by-size id)]
            (is (= {:order-item/recipe-id         (first recipe-ids)
                    :order-item/status            "status/in-progress"
                    :order-item/amount            (* 3.0 amount)
                    :order-item/amount-unit       "volume/qt"
                    :order-item/menu-item-size-id id}
                   (dissoc item :order-item/menu-item-size-quantity)))
            (is (= 3.0 (:order-item/menu-item-size-quantity item)))))))
    (testing "separate-sizes=false and the default combine all sizes and omit size fields"
      (doseq [uri ["/v1/production?separate-sizes=false" "/v1/production"]]
        (is (= [{:order-item/recipe-id   (first recipe-ids)
                 :order-item/status      "status/in-progress"
                 :order-item/amount      9.0
                 :order-item/amount-unit "volume/qt"}]
               (filter-recipes (:body (ts/test-endpoint :get uri {:use-auth? true})))))))))

(deftest complete-orders-for-recipe-test
  (let [db             (:db/postgres state/system)
        recipe-id      (-> (ts/test-endpoint :post "/v1/recipes" {:use-auth? true :body recipe})
                           :body
                           :id
                           parse-uuid)
        order-id       (parse-uuid (get-in (ts/test-endpoint :post "/v1/orders" {:use-auth? true :body order}) [:body :id]))
        order-item-ids (repeatedly 3 #(-> (ts/test-endpoint
                                           :post (str "/v1/orders/" order-id "/items")
                                           {:use-auth? true :body (assoc order-item :order-item/recipe-id recipe-id)})
                                          :body
                                          :id
                                          (parse-uuid)))]
    (mapv #(ts/test-endpoint :patch (str "/v1/orders/" order-id "/items/" % "/status")
                             {:use-auth? true :expected-status 204 :body {:order-item/status :status/in-progress}})
          (take 2 order-item-ids))

    (testing "in progress are moved to complete. Other items are not"
      (ts/test-endpoint :post (str "/v1/production/" recipe-id) {:use-auth? true :expected-status 204})
      (let [updated-items (map (partial order-db/find-order-item-by-id! db) order-item-ids)]
        (are [updated-item expected-status]
             (= (:order-item/status updated-item) expected-status)
          (first updated-items) :status/complete
          (second updated-items) :status/complete
          (last updated-items) :status/draft)))))

(deftest available-quantity-test
  (let [recipe-id         (get-in (ts/test-endpoint :post "/v1/recipes" {:use-auth? true :body recipe}) [:body :id])
        menu-id           (get-in (ts/test-endpoint :post "/v1/menus" {:use-auth? true :body menu}) [:body :id])
        menu-item-id      (get-in (ts/test-endpoint :post (str "/v1/menus/" menu-id "/items")
                                                    {:use-auth? true :body {:menu-item/recipe-id recipe-id}})
                                  [:body :id])
        menu-item-size-id (get-in (ts/test-endpoint :post (str "/v1/menus/" menu-id "/items/" menu-item-id "/sizes")
                                                    {:use-auth? true :body {:menu-item-size/amount             1
                                                                            :menu-item-size/amount-unit        :volume/qt
                                                                            :menu-item-size/available-quantity 2}})
                                  [:body :id])
        order-id-1        (get-in (ts/test-endpoint :post "/v1/orders" {:use-auth? true :use-other-user true :body order}) [:body :id])
        order-id-2        (get-in (ts/test-endpoint :post "/v1/orders" {:use-auth? true :use-other-user true :body order}) [:body :id])
        order-item-body   (assoc order-item :order-item/recipe-id recipe-id
                                 :order-item/menu-item-size-id menu-item-size-id)
        order-item-id-1   (atom nil)
        order-item-id-2   (atom nil)]
    (testing "create order items (draft, no quantity consumed yet)"
      (let [{:keys [body]} (ts/test-endpoint :post (str "/v1/orders/" order-id-1 "/items")
                                             {:use-auth? true :use-other-user true :body order-item-body})]
        (reset! order-item-id-1 (:id body)))
      (let [{:keys [body]} (ts/test-endpoint :post (str "/v1/orders/" order-id-2 "/items")
                                             {:use-auth? true :use-other-user true :body order-item-body})]
        (reset! order-item-id-2 (:id body)))
      (is (= 2 (available-quantity menu-id menu-item-size-id))))
    (testing "submitting first order item decrements available quantity"
      (ts/test-endpoint :patch (str "/v1/orders/" order-id-1 "/items/" @order-item-id-1 "/status")
                        {:use-auth? true :use-other-user true :expected-status 204 :body {:order-item/status :status/submitted}})
      (is (= "status/submitted" (item-status order-id-1 @order-item-id-1)))
      (is (= 1 (available-quantity menu-id menu-item-size-id))))
    (testing "submitting second order item decrements available quantity to zero"
      (ts/test-endpoint :patch (str "/v1/orders/" order-id-2 "/items/" @order-item-id-2 "/status")
                        {:use-auth? true :use-other-user true :expected-status 204 :body {:order-item/status :status/submitted}})
      (is (= 0 (available-quantity menu-id menu-item-size-id))))
    (testing "third order item cannot be submitted when available quantity is exhausted"
      (let [order-id-3      (get-in (ts/test-endpoint :post "/v1/orders" {:use-auth? true :use-other-user true :body order}) [:body :id])
            order-item-id-3 (get-in (ts/test-endpoint :post (str "/v1/orders/" order-id-3 "/items")
                                                      {:use-auth? true :use-other-user true :body order-item-body})
                                    [:body :id])]
        (ts/test-endpoint :patch (str "/v1/orders/" order-id-3 "/items/" order-item-id-3 "/status")
                          {:use-auth? true :use-other-user true :expected-status 400 :body {:order-item/status :status/submitted}})
        (is (= "status/draft" (item-status order-id-3 order-item-id-3)))
        (is (= 0 (available-quantity menu-id menu-item-size-id)))))
    (testing "reverting a submitted order item to draft restores available quantity"
      (ts/test-endpoint :patch (str "/v1/orders/" order-id-1 "/items/" @order-item-id-1 "/status")
                        {:use-auth? true :use-other-user true :expected-status 204 :body {:order-item/status :status/draft}})
      (is (= 1 (available-quantity menu-id menu-item-size-id)))
      (let [order-id-4      (get-in (ts/test-endpoint :post "/v1/orders" {:use-auth? true :use-other-user true :body order}) [:body :id])
            order-item-id-4 (get-in (ts/test-endpoint :post (str "/v1/orders/" order-id-4 "/items")
                                                      {:use-auth? true :use-other-user true :body order-item-body})
                                    [:body :id])]
        (ts/test-endpoint :patch (str "/v1/orders/" order-id-4 "/items/" order-item-id-4 "/status")
                          {:use-auth? true :use-other-user true :expected-status 204 :body {:order-item/status :status/submitted}})
        (is (= 0 (available-quantity menu-id menu-item-size-id)))))
    (testing "deleting a submitted order item restores available quantity"
      (let [order-id-5      (get-in (ts/test-endpoint :post "/v1/orders" {:use-auth? true :use-other-user true :body order}) [:body :id])
            order-item-id-5 (get-in (ts/test-endpoint :post (str "/v1/orders/" order-id-5 "/items")
                                                      {:use-auth? true :use-other-user true :body order-item-body})
                                    [:body :id])]
        (ts/test-endpoint :patch (str "/v1/orders/" order-id-5 "/items/" order-item-id-5 "/status")
                          {:use-auth? true :use-other-user true :expected-status 400 :body {:order-item/status :status/submitted}})
        (ts/test-endpoint :delete (str "/v1/orders/" order-id-2 "/items/" @order-item-id-2)
                          {:use-auth? true :use-other-user true})
        (is (nil? (fetch-order-item order-id-2 @order-item-id-2)))
        (is (= 1 (available-quantity menu-id menu-item-size-id)))
        (ts/test-endpoint :patch (str "/v1/orders/" order-id-5 "/items/" order-item-id-5 "/status")
                          {:use-auth? true :use-other-user true :expected-status 204 :body {:order-item/status :status/submitted}})
        (is (= 0 (available-quantity menu-id menu-item-size-id)))))
    (testing "negative available-quantity means unlimited; submission always succeeds"
      (let [unlimited-size-id   (get-in (ts/test-endpoint :post (str "/v1/menus/" menu-id "/items/" menu-item-id "/sizes")
                                                          {:use-auth? true :body {:menu-item-size/amount             1
                                                                                  :menu-item-size/amount-unit        :volume/qt
                                                                                  :menu-item-size/available-quantity -1}})
                                        [:body :id])
            unlimited-item-body (assoc order-item :order-item/recipe-id recipe-id
                                       :order-item/menu-item-size-id unlimited-size-id)]
        (dotimes [_ 5]
          (let [oid (get-in (ts/test-endpoint :post "/v1/orders" {:use-auth? true :use-other-user true :body order}) [:body :id])
                iid (get-in (ts/test-endpoint :post (str "/v1/orders/" oid "/items")
                                              {:use-auth? true :use-other-user true :body unlimited-item-body})
                            [:body :id])]
            (ts/test-endpoint :patch (str "/v1/orders/" oid "/items/" iid "/status")
                              {:use-auth? true :use-other-user true :expected-status 204 :body {:order-item/status :status/submitted}})))
        (is (= -1 (available-quantity menu-id unlimited-size-id)))))))

(deftest order-ownership-test
  (let [recipe-id     (get-in (ts/test-endpoint :post "/v1/recipes" {:use-auth? true :body recipe}) [:body :id])
        order-id      (get-in (ts/test-endpoint :post "/v1/orders" {:use-auth? true :body order}) [:body :id])
        item          (assoc order-item :order-item/recipe-id recipe-id)
        order-item-id (get-in (ts/test-endpoint :post (str "/v1/orders/" order-id "/items") {:use-auth? true :body item}) [:body :id])
        before        (fetch-order order-id)
        order-uri     (str "/v1/orders/" order-id)
        item-uri      (str order-uri "/items/" order-item-id)
        denied        {:use-auth? true :use-other-user true :expected-status 401}]
    (testing "orders cannot be created without authentication"
      (ts/test-endpoint :post "/v1/orders" {:use-auth? false :expected-status 401 :body order}))
    (testing "other users cannot see the order"
      (ts/test-endpoint :get order-uri denied)
      (ts/test-endpoint :get (str order-uri "/bom") denied)
      (ts/test-endpoint :get order-uri {:use-auth? false :expected-status 401}))
    (doseq [[label method uri body] [["update the order" :put order-uri updated-order]
                                     ["add an item" :post (str order-uri "/items") item]
                                     ["update an item" :patch item-uri (assoc item :order-item/amount 3)]
                                     ["update an item's status" :patch (str item-uri "/status") {:order-item/status :status/submitted}]
                                     ["delete an item" :delete item-uri nil]
                                     ["delete the order" :delete order-uri nil]]]
      (testing (str "other users cannot " label)
        (ts/test-endpoint method uri (cond-> denied body (assoc :body body)))
        (is (= before (fetch-order order-id)))))
    (testing "production managers can see other users' orders"
      (let [other-order-id (get-in (ts/test-endpoint :post "/v1/orders" {:use-auth? true :use-other-user true :body order}) [:body :id])]
        (is (= (:uid (second @ts/test-users))
               (:user-order/user-id (fetch-order other-order-id))))))))

(deftest orders-not-found-test
  (let [missing-uri (str "/v1/orders/" (random-uuid))]
    (testing "production managers get not found for a missing order"
      (is (= "order-not-found"
             (get-in (ts/test-endpoint :get missing-uri {:use-auth? true :expected-status 404}) [:body :type])))
      (ts/test-endpoint :put missing-uri {:use-auth? true :expected-status 404 :body order})
      (ts/test-endpoint :delete missing-uri {:use-auth? true :expected-status 404}))
    (testing "other users are not told whether the order exists"
      (ts/test-endpoint :get missing-uri {:use-auth? true :use-other-user true :expected-status 401}))))
