(ns pigeon-scoops-backend.grocery.integration-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [pigeon-scoops-backend.test-system :as ts]))

(use-fixtures :once ts/system-fixture (ts/make-account-fixture) (ts/make-roles-fixture :manage-groceries))

(def grocery
  {:grocery/name "orange" :grocery/department :department/produce})

(def updated-grocery
  (assoc grocery :grocery/name "lime"))

(def grocery-unit
  {:grocery-unit/source         "store"
   :grocery-unit/unit-cost      3.3
   :grocery-unit/unit-mass      420
   :grocery-unit/unit-mass-type :mass/kg})

(def updated-grocery-unit
  (assoc grocery-unit
         :grocery-unit/unit-common-type :common/unit
         :grocery-unit/unit-common 1000))

(defn- grocery-json [g]
  (update g :grocery/department ts/kw->str))

(defn- grocery-unit-json [u]
  (-> u
      (update :grocery-unit/unit-cost double)
      (update :grocery-unit/unit-mass double)
      (update :grocery-unit/unit-mass-type ts/kw->str)
      (cond-> (:grocery-unit/unit-common u) (update :grocery-unit/unit-common double)
              (:grocery-unit/unit-common-type u) (update :grocery-unit/unit-common-type ts/kw->str))))

(deftest groceries-list-test
  (testing "List groceries"
    (let [grocery-id     (get-in (ts/test-endpoint :post "/v1/groceries" {:use-auth? true :body grocery}) [:body :id])
          {:keys [body]} (ts/test-endpoint :get "/v1/groceries" {:use-auth? true})]
      (is (vector? body))
      (is (ts/subset? (grocery-json grocery) (ts/find-by :grocery/id grocery-id body))))))

(deftest groceries-crud-test
  (let [grocery-id      (atom nil)
        grocery-unit-id (atom nil)
        fetch-grocery   #(ts/fetch (str "/v1/groceries/" @grocery-id))]
    (testing "create grocery"
      (let [{:keys [body]} (ts/test-endpoint :post "/v1/groceries" {:use-auth? true :body grocery})]
        (reset! grocery-id (:id body))
        (let [created (fetch-grocery)]
          (is (= @grocery-id (:grocery/id created)))
          (is (ts/subset? (grocery-json grocery) created))
          (is (empty? (:grocery/units created))))))
    (testing "update grocery"
      (ts/test-endpoint :put (str "/v1/groceries/" @grocery-id) {:use-auth? true :body updated-grocery})
      (is (ts/subset? (grocery-json updated-grocery) (fetch-grocery))))
    (testing "create grocery-unit"
      (let [{:keys [body]} (ts/test-endpoint :post (str "/v1/groceries/" @grocery-id "/units") {:use-auth? true :body grocery-unit})]
        (reset! grocery-unit-id (:id body))
        (let [units (:grocery/units (fetch-grocery))]
          (is (= 1 (count units)))
          (is (ts/subset? (assoc (grocery-unit-json grocery-unit)
                                 :grocery-unit/id @grocery-unit-id
                                 :grocery-unit/grocery-id @grocery-id)
                          (first units))))))
    (testing "update grocery-unit"
      (ts/test-endpoint :put (str "/v1/groceries/" @grocery-id "/units/" @grocery-unit-id) {:use-auth? true :body updated-grocery-unit})
      (let [units (:grocery/units (fetch-grocery))]
        (is (= 1 (count units)))
        (is (ts/subset? (assoc (grocery-unit-json updated-grocery-unit)
                               :grocery-unit/id @grocery-unit-id)
                        (first units)))))
    (testing "delete grocery-unit"
      (ts/test-endpoint :delete (str "/v1/groceries/" @grocery-id "/units/" @grocery-unit-id) {:use-auth? true})
      (is (empty? (:grocery/units (fetch-grocery)))))
    (testing "delete grocery"
      (ts/test-endpoint :delete (str "/v1/groceries/" @grocery-id) {:use-auth? true})
      (is (nil? (ts/find-by :grocery/id @grocery-id (ts/fetch "/v1/groceries")))))))
