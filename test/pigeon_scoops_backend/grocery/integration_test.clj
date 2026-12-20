(ns pigeon-scoops-backend.grocery.integration-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [pigeon-scoops-backend.test-system :as ts]))

;; the first user manages groceries, the second has no permissions
(use-fixtures :once ts/system-fixture (ts/make-account-fixture) (ts/make-roles-fixture [:manage-groceries] []))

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

(deftest groceries-public-view-test
  (let [grocery-id (get-in (ts/test-endpoint :post "/v1/groceries" {:use-auth? true :body grocery}) [:body :id])
        public     (assoc (grocery-json grocery) :grocery/id grocery-id)]
    (ts/test-endpoint :post (str "/v1/groceries/" grocery-id "/units") {:use-auth? true :body grocery-unit})
    (testing "users with view permission see the full grocery"
      (is (= 1 (count (:grocery/units (ts/fetch (str "/v1/groceries/" grocery-id)))))))
    (testing "users without view permission only see public keys"
      (is (= public (ts/fetch (str "/v1/groceries/" grocery-id) {:use-other-user true})))
      (is (= public (ts/find-by :grocery/id grocery-id (ts/fetch "/v1/groceries" {:use-other-user true})))))
    (testing "unauthenticated users only see public keys"
      (is (= public (ts/find-by :grocery/id grocery-id (ts/fetch "/v1/groceries" {:use-auth? false})))))))

(deftest groceries-permission-test
  (let [grocery-id    (get-in (ts/test-endpoint :post "/v1/groceries" {:use-auth? true :body grocery}) [:body :id])
        unit-id       (get-in (ts/test-endpoint :post (str "/v1/groceries/" grocery-id "/units") {:use-auth? true :body grocery-unit}) [:body :id])
        fetch-grocery #(ts/fetch (str "/v1/groceries/" grocery-id))
        before        (fetch-grocery)
        denied        {:use-auth? true :use-other-user true :expected-status 401}]
    (testing "cannot create a grocery without permission"
      (let [before-count (count (ts/fetch "/v1/groceries"))]
        (ts/test-endpoint :post "/v1/groceries" (assoc denied :body grocery))
        (ts/test-endpoint :post "/v1/groceries" {:use-auth? false :expected-status 401 :body grocery})
        (is (= before-count (count (ts/fetch "/v1/groceries"))))))
    (testing "cannot update a grocery without permission"
      (ts/test-endpoint :put (str "/v1/groceries/" grocery-id) (assoc denied :body updated-grocery))
      (is (= before (fetch-grocery))))
    (testing "cannot create a grocery unit without permission"
      (ts/test-endpoint :post (str "/v1/groceries/" grocery-id "/units") (assoc denied :body grocery-unit))
      (is (= before (fetch-grocery))))
    (testing "cannot update a grocery unit without permission"
      (ts/test-endpoint :put (str "/v1/groceries/" grocery-id "/units/" unit-id) (assoc denied :body updated-grocery-unit))
      (is (= before (fetch-grocery))))
    (testing "cannot delete a grocery unit without permission"
      (ts/test-endpoint :delete (str "/v1/groceries/" grocery-id "/units/" unit-id) denied)
      (is (= before (fetch-grocery))))
    (testing "cannot delete a grocery without permission"
      (ts/test-endpoint :delete (str "/v1/groceries/" grocery-id) denied)
      (is (some? (ts/find-by :grocery/id grocery-id (ts/fetch "/v1/groceries")))))))

(deftest groceries-not-found-test
  (let [missing-id (random-uuid)]
    (testing "retrieve missing grocery"
      (is (= "grocery-not-found"
             (get-in (ts/test-endpoint :get (str "/v1/groceries/" missing-id) {:use-auth? true :expected-status 404})
                     [:body :type]))))
    (testing "update missing grocery"
      (ts/test-endpoint :put (str "/v1/groceries/" missing-id) {:use-auth? true :expected-status 404 :body grocery}))
    (testing "delete missing grocery"
      (ts/test-endpoint :delete (str "/v1/groceries/" missing-id) {:use-auth? true :expected-status 404}))))
