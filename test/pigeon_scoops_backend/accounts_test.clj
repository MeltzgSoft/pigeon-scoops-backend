(ns pigeon-scoops-backend.accounts-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [pigeon-scoops-backend.test-system :as ts])
  (:import (java.net URLEncoder)))

;; the first user can manage roles, the second has no permissions
(use-fixtures :once ts/system-fixture (ts/make-account-fixture false) (ts/make-roles-fixture [:manage-roles] []))

(defn- find-account [uid]
  (ts/find-by :account/auth-id uid (ts/fetch "/v1/account")))

(deftest account-tests
  (let [{:keys [uid username]} (first @ts/test-users)]
    (testing "Create user account"
      (is (nil? (find-account uid)))
      (ts/test-endpoint :post "/v1/account" {:use-auth? true})
      (is (= {:account/auth-id uid
              :account/name    username
              :account/roles   ["manage-roles"]}
             (dissoc (find-account uid) :account/id))))
    (testing "Create duplicate user no-op"
      (ts/test-endpoint :post "/v1/account" {:use-auth? true :expected-status 204})
      (is (= 1 (count (filter #(= uid (:account/auth-id %)) (ts/fetch "/v1/account"))))))
    (testing "Update user role"
      (ts/test-endpoint :put (str "/v1/account/" (URLEncoder/encode ^String uid "UTF-8"))
                        {:use-auth? true
                         :body      {:roles [:manage-recipes :manage-groceries]}})
      (is (= #{"manage-recipes" "manage-groceries"}
             (set (:account/roles (find-account uid))))))
    (testing "Delete user account"
      (ts/test-endpoint :delete "/v1/account" {:use-auth? true})
      (is (nil? (find-account uid))))))

(deftest account-roles-test
  (let [{other-uid :uid other-name :username} (second @ts/test-users)
        role-uri                              (str "/v1/account/" (URLEncoder/encode ^String other-uid "UTF-8"))]
    (ts/test-endpoint :post "/v1/account" {:use-auth? true :use-other-user true})
    (testing "accounts are listed with their roles"
      (is (= {:account/auth-id other-uid :account/name other-name :account/roles []}
             (dissoc (find-account other-uid) :account/id))))
    (testing "users without the role permission cannot list accounts"
      (ts/test-endpoint :get "/v1/account" {:use-auth? true :use-other-user true :expected-status 401})
      (ts/test-endpoint :get "/v1/account" {:use-auth? false :expected-status 401}))
    (testing "users without the role permission cannot change roles"
      (ts/test-endpoint :put role-uri {:use-auth? true                     :use-other-user true :expected-status 401
                                       :body      {:roles [:manage-roles]}})
      (is (= [] (:account/roles (find-account other-uid)))))
    (testing "role changes show up in the account list"
      (ts/test-endpoint :put role-uri {:use-auth? true :body {:roles [:manage-menus]}})
      (is (= ["manage-menus"] (:account/roles (find-account other-uid)))))))

(deftest delete-account-with-orders-test
  (let [uid      (:uid (second @ts/test-users))
        role-uri (str "/v1/account/" (URLEncoder/encode ^String uid "UTF-8"))
        other    {:use-auth? true :use-other-user true}]
    (ts/test-endpoint :post "/v1/account" (assoc other :expected-status (if (find-account uid) 204 201)))
    (ts/test-endpoint :put role-uri {:use-auth? true :expected-status 204 :body {:roles [:manage-orders]}})
    ;; the token made by the fixture doesn't have the new role
    (swap! ts/tokens assoc 1 nil)
    (ts/test-endpoint :post "/v1/orders" (assoc other :body {:user-order/note "my order"}))
    (is (= 1 (count (ts/fetch "/v1/orders" other))))
    (ts/test-endpoint :delete "/v1/account" other)
    (testing "deleting an account deletes its orders"
      (is (nil? (find-account uid)))
      (is (= [] (ts/fetch "/v1/orders" other))))
    (testing "ordering requires an account"
      (is (= "account-not-found"
             (get-in (ts/test-endpoint :post "/v1/orders" (assoc other :expected-status 400 :body {:user-order/note "x"}))
                     [:body :type]))))
    (ts/test-endpoint :put role-uri {:use-auth? true :expected-status 204 :body {:roles []}})))
