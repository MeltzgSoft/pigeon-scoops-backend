(ns pigeon-scoops-backend.grocery.integration-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [pigeon-scoops-backend.test-system :as ts]))

(use-fixtures :once ts/system-fixture (ts/make-account-fixture) (ts/make-roles-fixture :manage-groceries))

(def grocery
  {:grocery/name "orange" :grocery/department :department/produce})

(def updated-grocery
  (assoc grocery :grocery/name "lime"))

(deftest groceries-list-test
  (testing "List groceries"
    (let [{:keys [body]} (ts/test-endpoint :get "/v1/groceries" {:use-auth? true})]
      (is (vector? body)))))

(deftest groceries-crud-test
  (let [grocery-id (atom nil)]
    (testing "create grocery"
      (let [{:keys [body]} (ts/test-endpoint :post "/v1/groceries" {:use-auth? true :body grocery})]
        (reset! grocery-id (:id body))))
    (testing "update grocery"
      (ts/test-endpoint :put (str "/v1/groceries/" @grocery-id) {:use-auth? true :body updated-grocery}))
    (testing "delete grocery"
      (ts/test-endpoint :delete (str "/v1/groceries/" @grocery-id) {:use-auth? true}))))
