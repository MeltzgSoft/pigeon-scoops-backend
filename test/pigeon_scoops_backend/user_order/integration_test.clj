(ns pigeon-scoops-backend.user-order.integration-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [integrant.repl.state :as state]
            [pigeon-scoops-backend.test-system :as ts]
            [pigeon-scoops-backend.user-order.schema :refer [status terminal?]]))

;; the first user manages production, the second is a customer who can also set up menus
(use-fixtures :once ts/system-fixture (ts/make-account-fixture) (ts/make-roles-fixture [:manage-recipes :manage-orders :manage-menus :manage-production :manage-groceries] [:manage-recipes :manage-orders :manage-menus]))

(def recipe
  {:recipe/name   "a spicy meatball"
   :recipe/amount [3 :mass/lb]
   :recipe/source "the book"})

(def customer {:use-other-user true})

(defn- create!
  ([uri body]
   (create! uri body nil))
  ([uri body opts]
   (get-in (ts/test-endpoint :post uri (merge {:use-auth? true :body body} opts)) [:body :id])))

(defn- create-recipe! []
  (create! "/v1/recipes" recipe))

(defn- create-menu!
  "Creates an active menu with the recipe in the sizes. Returns its uri."
  [recipe-id & sizes]
  (str "/v1/menus/" (create! "/v1/menus" {:menu/name     "test menu"
                                          :menu/active?  true
                                          :menu/duration [3 :duration/month]
                                          :menu/items    [{:menu-item/recipe {:recipe/id recipe-id}
                                                           :menu-item/sizes  (vec sizes)}]})))

(defn- fetch-sizes [menu-uri]
  (mapcat :menu-item/sizes (:menu/items (ts/fetch menu-uri))))

(defn- size-ref [size]
  (select-keys size [:menu-item-size/id]))

(defn- item
  ([recipe-id amount]
   (item recipe-id amount nil))
  ([recipe-id amount size]
   (cond-> {:order-item/recipe {:recipe/id recipe-id} :order-item/amount amount}
     size (assoc :order-item/menu-item-size (size-ref size)))))

(defn- create-order!
  "Returns the order's uri"
  [opts & items]
  (str "/v1/orders/" (create! "/v1/orders" {:user-order/note "my order" :user-order/items (vec items)} opts)))

(defn- put!
  "Replaces the order's items with the result of (apply f items args). Returns the error type, if any."
  [uri opts f & args]
  (let [order (ts/fetch uri)]
    (get-in (ts/test-endpoint :put uri (merge {:use-auth? true
                                               :body      (assoc order :user-order/items (vec (apply f (:user-order/items order) args)))}
                                              opts))
            [:body :type])))

(defn- set-status [items status]
  (map #(assoc % :order-item/status status) items))

(defn- statuses [uri]
  (map :order-item/status (:user-order/items (ts/fetch uri))))

(def ^:private rejected (assoc customer :expected-status 400))
(def ^:private unauthorized (assoc customer :expected-status 401))

(deftest orders-list-test
  (let [recipe-id (create-recipe!)
        _         (create-menu! recipe-id {:menu-item-size/amount [1 :volume/qt]})
        order-id  #(:user-order/id (ts/fetch %))
        admin-id  (order-id (create-order! nil (item recipe-id [1 :volume/qt])))
        other-id  (order-id (create-order! customer (item recipe-id [1 :volume/qt])))
        ours      (fn [opts]
                    (filter (comp #{admin-id other-id} :user-order/id) (ts/fetch "/v1/orders" opts)))
        ids       (comp set (partial map :user-order/id) ours)]
    (testing "users see their own orders, without items"
      (is (= #{admin-id} (ids nil)))
      (is (= #{other-id} (ids customer)))
      (is (every? (comp nil? :user-order/items) (ours nil)))
      (is (= ["status/draft"] (map :user-order/status (ours nil)))))
    (testing "admins can get orders from all users"
      (is (= #{admin-id other-id} (ids {:params {:admin true}}))))
    (testing "detailed orders have items"
      (is (= [1 1] (map (comp count :user-order/items) (ours {:params {:admin true :detailed true}})))))
    (testing "others cannot get orders from all users"
      (is (= #{other-id} (ids (assoc customer :params {:admin true}))))
      (is (= [] (ts/fetch "/v1/orders" {:use-auth? false :params {:admin true}}))))))

(deftest orders-crud-test
  (let [recipe-id       (create-recipe!)
        other-recipe-id (create-recipe!)
        [size]          (fetch-sizes (create-menu! recipe-id {:menu-item-size/amount [1 :volume/pt]}))
        uri             (create-order! nil (item recipe-id [1 :volume/qt] size))
        created         (ts/fetch uri)
        [created-item]  (:user-order/items created)]
    (testing "create order with items"
      (is (= "my order" (:user-order/note created)))
      (is (= "status/draft" (:user-order/status created)))
      (is (= (:uid (first @ts/test-users)) (get-in created [:user-order/user :account/auth-id])))
      (is (= [{:order-item/recipe                  {:recipe/id recipe-id}
               :order-item/status                  "status/draft"
               :order-item/amount                  [1.0 "volume/qt"]
               :order-item/menu-item-size          (size-ref size)
               :order-item/menu-item-size-quantity 2.0}]
             (map #(dissoc % :order-item/id) (:user-order/items created)))))
    (testing "what was read can be written back unchanged"
      (put! uri nil identity)
      (is (= created (ts/fetch uri))))
    (testing "update the note, edit an item, and add items"
      (ts/test-endpoint :put uri {:use-auth? true
                                  :body      {:user-order/note  "still my order"
                                              :user-order/items [(assoc created-item :order-item/amount [3 :volume/qt])
                                                                 ;; production managers can order what isn't on a menu
                                                                 (item other-recipe-id [1 :volume/qt])
                                                                 (item recipe-id [1 :volume/c])]}})
      (let [updated (ts/fetch uri)]
        (is (= (assoc created :user-order/note "still my order")
               (assoc updated :user-order/items (:user-order/items created))))
        (is (= 3 (count (:user-order/items updated))))
        (is (= (assoc created-item :order-item/amount [3.0 "volume/qt"] :order-item/menu-item-size-quantity 6.0)
               (ts/find-by :order-item/id (:order-item/id created-item) (:user-order/items updated))))))
    (testing "cannot delete orders with items"
      (ts/test-endpoint :delete uri {:use-auth? true :expected-status 400})
      (is (some? (ts/find-by :user-order/id (:user-order/id created) (ts/fetch "/v1/orders")))))
    (testing "items left out are deleted, and orders with no items can be deleted"
      (put! uri nil (constantly []))
      (is (= [] (:user-order/items (ts/fetch uri))))
      (ts/test-endpoint :delete uri {:use-auth? true})
      (is (nil? (ts/find-by :user-order/id (:user-order/id created) (ts/fetch "/v1/orders")))))))

(deftest customer-items-test
  (let [recipe-id       (create-recipe!)
        other-recipe-id (create-recipe!)
        _               (create-menu! recipe-id {:menu-item-size/amount [1 :volume/pt]})
        uri             (create-order! customer (item recipe-id [1 :volume/qt]))
        before          (ts/fetch uri)]
    (doseq [[error bad-item] [["recipe-not-in-active-menu" (item other-recipe-id [1 :volume/pt])]
                              ["no-valid-size-order-amount" (item recipe-id [1 :volume/c])]
                              ["no-valid-size-order-amount" (item recipe-id [1 :mass/lb])]]]
      (testing (str "customers cannot order when " error)
        (is (= error (get-in (ts/test-endpoint :post "/v1/orders" (assoc rejected
                                                                         :use-auth? true
                                                                         :body {:user-order/note "x" :user-order/items [bad-item]}))
                             [:body :type])))
        (is (= error (put! uri rejected conj bad-item)))
        (is (= error (put! uri rejected (partial map #(merge % bad-item)))))))
    (testing "customers cannot start or complete production"
      (doseq [status [:status/in-progress :status/complete]]
        (put! uri unauthorized set-status status)
        (put! uri unauthorized conj (assoc (item recipe-id [1 :volume/pt]) :order-item/status status))))
    (is (= before (ts/fetch uri)))
    (testing "one invalid item rejects the whole update"
      (put! uri rejected #(conj (set-status % :status/submitted) (item other-recipe-id [1 :volume/pt])))
      (is (= before (ts/fetch uri))))
    (testing "customers cannot change the status of items that are in progress, completed or canceled"
      (doseq [status [:status/canceled :status/complete :status/in-progress]]
        (put! uri nil set-status status)
        (put! uri unauthorized set-status :status/draft)
        (is (= [(ts/kw->str status)] (statuses uri)))))
    (testing "customers can still add items to an order in production"
      (put! uri customer conj (item recipe-id [1 :volume/pt]))
      (is (= #{"status/in-progress" "status/draft"} (set (statuses uri)))))
    (put! uri nil (comp (partial take 1) #(set-status % :status/draft)))
    (testing "customers can submit, return to draft and cancel"
      (doseq [status [:status/submitted :status/draft :status/canceled]]
        (put! uri customer set-status status)
        (is (= [(ts/kw->str status)] (statuses uri)))))))

(deftest item-status-rules-test
  (let [recipe-id (create-recipe!)]
    (doseq [status status
            :let   [uri (create-order! nil (assoc (item recipe-id [1 :volume/qt]) :order-item/status status))]]
      (testing (str "items in " status)
        (is (= [(ts/kw->str status)] (statuses uri)))
        (testing "can only be edited as drafts"
          (is (= (when-not (= :status/draft status) "recipe-not-editable")
                 (put! uri (when-not (= :status/draft status) {:expected-status 400})
                       (partial map #(assoc % :order-item/amount [2 :volume/qt]))))))
        (testing "can only be deleted before production"
          (is (= (when (terminal? status) "non-deletable-status")
                 (put! uri (when (terminal? status) {:expected-status 400}) (constantly []))))
          (is (= (if (terminal? status) 1 0) (count (statuses uri)))))))))

(deftest orders-invalid-input-test
  (let [recipe-id (create-recipe!)
        uri       (create-order! nil (item recipe-id [1 :volume/qt]))
        other-uri (create-order! nil (item recipe-id [1 :volume/qt]))
        before    (ts/fetch uri)
        other     (ts/fetch other-uri)]
    (testing "an order can't take another order's items"
      (is (= "invalid-component" (put! uri {:expected-status 400} (constantly (:user-order/items other))))))
    (testing "recipes and sizes must exist"
      (is (= "invalid-reference" (put! uri {:expected-status 400} conj (item 999999999 [1 :volume/qt]))))
      (is (= "invalid-reference" (put! uri {:expected-status 400} conj (item recipe-id [1 :volume/qt] {:menu-item-size/id recipe-id})))))
    (is (= before (ts/fetch uri)))
    (is (= other (ts/fetch other-uri)))))

(deftest order-bom-test
  ;; base (1000 g)       = 200 g sugar + 1.5 c cream
  ;; ice cream (1000 g)  = 0.5 kg base + 100 g sugar
  ;; order: 2000 g ice cream + 1 kg base
  ;;   ice cream x2 -> 1 kg base + 200 g sugar
  ;;   base x1 (from ice cream) -> 200 g sugar + 1.5 c cream
  ;;   base x1 (ordered)        -> 200 g sugar + 1.5 c cream
  ;;   total                    -> 600 g sugar + 3 c cream
  (let [sugar-id     (create! "/v1/groceries" {:grocery/name       "sugar"
                                               :grocery/department :department/grocery
                                               :grocery/units      [{:grocery-unit/source    "store"
                                                                     :grocery-unit/unit-cost 2.5
                                                                     :grocery-unit/unit-mass [250 :mass/g]}]})
        cream-id     (create! "/v1/groceries" {:grocery/name       "cream"
                                               :grocery/department :department/dairy
                                               :grocery/units      [{:grocery-unit/source      "store"
                                                                     :grocery-unit/unit-cost   4.0
                                                                     :grocery-unit/unit-volume [1 :volume/qt]}]})
        ingredient   (fn [ref amount] {:ingredient/ingredient ref :ingredient/amount amount})
        base-id      (create! "/v1/recipes" (assoc recipe
                                                   :recipe/amount [1000 :mass/g]
                                                   :recipe/ingredients [(ingredient {:grocery/id sugar-id} [200 :mass/g])
                                                                        (ingredient {:grocery/id cream-id} [1.5 :volume/c])]))
        ice-cream-id (create! "/v1/recipes" (assoc recipe
                                                   :recipe/amount [1000 :mass/g]
                                                   :recipe/ingredients [(ingredient {:recipe/id base-id} [0.5 :mass/kg])
                                                                        (ingredient {:grocery/id sugar-id} [100 :mass/g])]))
        bom          #(ts/fetch (str % "/bom"))
        amount=      (fn [[amount unit] [actual actual-unit]]
                       (and (= unit actual-unit) (ts/approx= amount actual)))]
    (testing "empty order has an empty bom"
      (is (= [] (bom (create-order! nil)))))
    (testing "customers cannot see the bom of their own order"
      (let [uri (create-order! customer)]
        (is (some? (ts/fetch uri customer)))
        (ts/test-endpoint :get (str uri "/bom") (assoc unauthorized :use-auth? true))
        (is (= [] (bom uri)))))
    (testing "bom combines grocery ingredients across items and nested recipes"
      (let [bom   (bom (create-order! nil (item ice-cream-id [2000 :mass/g]) (item base-id [1 :mass/kg])))
            sugar (ts/find-by :grocery/id sugar-id bom)
            cream (ts/find-by :grocery/id cream-id bom)]
        (is (= 2 (count bom)))
        (testing "sugar"
          (is (ts/subset? {:grocery/name "sugar" :grocery/department "department/grocery"} sugar))
          (is (amount= [600 "mass/g"] (:grocery/required-amount sugar)))
          ;; three 250 g bags
          (is (amount= [750 "mass/g"] (:grocery/purchase-amount sugar)))
          (is (ts/approx= 0.2 (:grocery/waste-ratio sugar)))
          (is (= [3] (map :grocery-unit/quantity (:grocery/units sugar)))))
        (testing "cream"
          (is (ts/subset? {:grocery/name "cream" :grocery/department "department/dairy"} cream))
          (is (amount= [3 "volume/c"] (:grocery/required-amount cream)))
          ;; one quart carton
          (is (amount= [1 "volume/qt"] (:grocery/purchase-amount cream)))
          (is (ts/approx= 0.25 (:grocery/waste-ratio cream)))
          (is (= [1] (map :grocery-unit/quantity (:grocery/units cream)))))))))

(deftest production-test
  (let [recipe-id       (create-recipe!)
        other-recipe-id (create-recipe!)
        sizes           (fetch-sizes (create-menu! recipe-id
                                                   {:menu-item-size/amount [1 :volume/qt]}
                                                   {:menu-item-size/amount [2 :volume/qt]}))
        in-progress     #(assoc % :order-item/status :status/in-progress)
        uri             (apply create-order! nil
                               (in-progress (item other-recipe-id [5 :volume/qt]))
                               (item recipe-id [7 :volume/qt])
                               ;; one and two containers of each size
                               (for [{[amount] :menu-item-size/amount :as size} sizes
                                     quantity                                   [1 2]]
                                 (in-progress (item recipe-id [(* amount quantity) :volume/qt] size))))
        ;; other tests leave in-progress items behind
        production      (fn [query]
                          (filter #(= {:recipe/id recipe-id} (:order-item/recipe %))
                                  (ts/fetch (str "/v1/production" query))))]
    (testing "separate-sizes=true combines items of the same size and keeps different sizes separate"
      (is (= (set (for [{[amount] :menu-item-size/amount :as size} sizes]
                    {:order-item/recipe                  {:recipe/id recipe-id}
                     :order-item/status                  "status/in-progress"
                     :order-item/amount                  [(* 3.0 amount) "volume/qt"]
                     :order-item/menu-item-size          (size-ref size)
                     :order-item/menu-item-size-quantity 3.0}))
             (set (production "?separate-sizes=true")))))
    (testing "separate-sizes=false and the default combine all sizes and omit size fields"
      (doseq [query ["?separate-sizes=false" ""]]
        (is (= [{:order-item/recipe {:recipe/id recipe-id}
                 :order-item/status "status/in-progress"
                 :order-item/amount [9.0 "volume/qt"]}]
               (production query)))))
    (testing "completing a recipe only completes its items that are in progress"
      (ts/test-endpoint :post (str "/v1/production/" recipe-id) {:use-auth? true :expected-status 204})
      (is (= {[recipe-id "status/complete"]          4
              [recipe-id "status/draft"]             1
              [other-recipe-id "status/in-progress"] 1}
             (->> (:user-order/items (ts/fetch uri))
                  (map (juxt (comp :recipe/id :order-item/recipe) :order-item/status))
                  (frequencies)))))
    (testing "customers cannot see or complete production"
      (ts/test-endpoint :get "/v1/production" (assoc unauthorized :use-auth? true))
      (ts/test-endpoint :post (str "/v1/production/" recipe-id) (assoc unauthorized :use-auth? true)))))

(deftest available-quantity-test
  (let [recipe-id (create-recipe!)
        menu-uri  (create-menu! recipe-id {:menu-item-size/amount [1 :volume/qt] :menu-item-size/available-quantity 2})
        [size]    (fetch-sizes menu-uri)
        available #(:menu-item-size/available-quantity (first (fetch-sizes menu-uri)))
        one       (item recipe-id [1 :volume/qt] size)
        uri       (create-order! customer one one)]
    (testing "drafts don't take stock"
      (is (= 2 (available))))
    (testing "submitting takes stock, once"
      (put! uri customer (fn [[a b]] [(assoc a :order-item/status :status/submitted) b]))
      (is (= 1 (available)))
      (put! uri customer identity)
      (is (= 1 (available)))
      (put! uri customer set-status :status/submitted)
      (is (= 0 (available))))
    (testing "items can't be submitted when stock is exhausted"
      (let [other-uri (create-order! customer one)]
        (is (= "insufficient-quantity" (put! other-uri rejected set-status :status/submitted)))
        (is (= ["status/draft"] (statuses other-uri)))
        (ts/test-endpoint :post "/v1/orders"
                          (assoc rejected
                                 :use-auth? true
                                 :body {:user-order/note  "x"
                                        :user-order/items [(assoc one :order-item/status :status/submitted)]}))
        (is (= 0 (available)))))
    (testing "returning to draft and deleting restore stock"
      (put! uri customer (fn [[a _]] [(assoc a :order-item/status :status/draft)]))
      (is (= 2 (available))))
    (testing "the items of an order are counted together"
      (is (= "insufficient-quantity" (put! uri rejected #(set-status (concat % [one one]) :status/submitted))))
      (is (= 2 (available))))
    (testing "creating an order with submitted items takes stock"
      (create-order! customer (assoc one :order-item/status :status/submitted))
      (is (= 1 (available))))
    (testing "a negative or missing available-quantity is unlimited"
      (doseq [size [{:menu-item-size/amount [1 :volume/qt] :menu-item-size/available-quantity -1}
                    {:menu-item-size/amount [1 :volume/qt]}]
              :let [menu-uri (create-menu! recipe-id size)
                    before (fetch-sizes menu-uri)]]
        (create-order! customer (assoc (item recipe-id [50 :volume/qt] (first before))
                                       :order-item/status :status/submitted))
        (is (= before (fetch-sizes menu-uri)))))))

(deftest concurrent-submission-test
  (let [recipe-id (create-recipe!)
        menu-uri  (create-menu! recipe-id {:menu-item-size/amount [1 :volume/qt] :menu-item-size/available-quantity 2})
        [size]    (fetch-sizes menu-uri)
        app       (:server/routes state/system)
        orders    (doall (repeatedly 4 #(create-order! customer (item recipe-id [1 :volume/qt] size))))
        start     (promise)
        submits   (mapv (fn [uri]
                          (let [order (ts/fetch uri)]
                            (future
                              @start
                              (:status (app (ts/request :put uri {:use-auth?      true
                                                                  :use-other-user true
                                                                  :body           (update order :user-order/items set-status :status/submitted)}))))))
                        orders)]
    (deliver start true)
    (testing "stock is never oversold by simultaneous orders"
      (is (= {204 2 400 2} (frequencies (map deref submits))))
      (is (= {"status/submitted" 2 "status/draft" 2} (frequencies (mapcat statuses orders))))
      (is (= 0 (:menu-item-size/available-quantity (first (fetch-sizes menu-uri))))))))

(deftest order-ownership-test
  (let [recipe-id (create-recipe!)
        uri       (create-order! nil (item recipe-id [1 :volume/qt]))
        before    (ts/fetch uri)
        denied    (assoc unauthorized :use-auth? true)]
    (testing "orders cannot be created without authentication"
      (ts/test-endpoint :post "/v1/orders" {:use-auth? false :expected-status 401 :body {:user-order/note "x"}}))
    (testing "other users cannot see or change the order"
      (doseq [[method uri body] [[:get uri nil]
                                 [:get (str uri "/bom") nil]
                                 [:put uri {:user-order/note "mine now"}]
                                 [:delete uri nil]]
              opts              [denied {:use-auth? false :expected-status 401}]]
        (ts/test-endpoint method uri (cond-> opts body (assoc :body body))))
      (is (= before (ts/fetch uri))))
    (testing "production managers can see other users' orders"
      (is (= (:uid (second @ts/test-users))
             (get-in (ts/fetch (create-order! customer)) [:user-order/user :account/auth-id]))))))

(deftest orders-not-found-test
  (let [uri "/v1/orders/999999999"]
    (testing "production managers get not found for a missing order"
      (is (= "user-order-not-found"
             (get-in (ts/test-endpoint :get uri {:use-auth? true :expected-status 404}) [:body :type])))
      (ts/test-endpoint :put uri {:use-auth? true :expected-status 404 :body {:user-order/note "x"}})
      (ts/test-endpoint :delete uri {:use-auth? true :expected-status 404}))
    (testing "other users are not told whether the order exists"
      (ts/test-endpoint :get uri {:use-auth? true :use-other-user true :expected-status 401})
      (ts/test-endpoint :get uri {:use-auth? false :expected-status 401}))))
