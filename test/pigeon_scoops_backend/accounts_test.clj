(ns pigeon-scoops-backend.accounts-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [pigeon-scoops-backend.test-system :as ts])
  (:import (java.net URLEncoder)))

(use-fixtures :once ts/system-fixture (ts/make-account-fixture false) (ts/make-roles-fixture :manage-roles))

(defn- find-account [uid]
  (ts/find-by :account/id uid (ts/fetch "/v1/account")))

(deftest account-tests
  (let [{:keys [uid username]} (first @ts/test-users)]
    (testing "Create user account"
      (is (nil? (find-account uid)))
      (ts/test-endpoint :post "/v1/account" {:use-auth? true})
      (is (= {:account/id    uid
              :account/name  username
              :account/roles ["manage-roles"]}
             (find-account uid))))
    (testing "Create duplicate user no-op"
      (ts/test-endpoint :post "/v1/account" {:use-auth? true :expected-status 204})
      (is (= 1 (count (filter #(= uid (:account/id %)) (ts/fetch "/v1/account"))))))
    (testing "Update user role"
      (ts/test-endpoint :put (str "/v1/account/" (URLEncoder/encode ^String uid "UTF-8"))
                        {:use-auth? true
                         :body      {:roles [:manage-recipes :manage-groceries]}})
      (is (= #{"manage-recipes" "manage-groceries"}
             (set (:account/roles (find-account uid))))))
    (testing "Delete user account"
      (ts/test-endpoint :delete "/v1/account" {:use-auth? true})
      (is (nil? (find-account uid))))))
