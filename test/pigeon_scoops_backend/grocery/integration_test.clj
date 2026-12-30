(ns pigeon-scoops-backend.grocery.integration-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [pigeon-scoops-backend.test-system :as ts]))

;; the first user manages groceries, the second has no permissions
(use-fixtures :once ts/system-fixture (ts/make-account-fixture) (ts/make-roles-fixture [:manage-groceries] []))

(def grocery-unit
  {:grocery-unit/source    "store"
   :grocery-unit/unit-cost 3.3
   :grocery-unit/unit-mass [420 :mass/kg]})

(def grocery
  {:grocery/name       "orange"
   :grocery/department :department/produce
   :grocery/units      [grocery-unit]})

(def ^:private unit-json
  {:grocery-unit/source    "store"
   :grocery-unit/unit-cost 3.3
   :grocery-unit/unit-mass [420.0 "mass/kg"]})

(defn- create-grocery!
  "Returns the location of the new grocery"
  [body]
  (let [{:keys [headers body]} (ts/test-endpoint :post "/v2/groceries" {:use-auth? true :body body})
        location               (get headers "Location")]
    (is (= (str "/v2/groceries/" (:id body)) location))
    location))

(deftest groceries-crud-test
  (let [uri           (create-grocery! grocery)
        fetch-grocery #(ts/fetch uri)
        put!          #(ts/test-endpoint :put uri {:use-auth? true :body %})
        created       (fetch-grocery)
        [unit]        (:grocery/units created)]
    (testing "create grocery with its units"
      (is (ts/subset? {:grocery/name "orange" :grocery/department "department/produce"} created))
      (is (= [unit-json] (map #(dissoc % :grocery-unit/id) (:grocery/units created)))))
    (testing "a grocery can be created without units"
      (is (= [] (:grocery/units (ts/fetch (create-grocery! (dissoc grocery :grocery/units)))))))
    (testing "groceries are listed without units"
      (is (= (dissoc created :grocery/units)
             (ts/find-by :grocery/id (:grocery/id created) (ts/fetch "/v2/groceries")))))
    (testing "what was read can be written back unchanged"
      (put! created)
      (is (= created (fetch-grocery))))
    (testing "update grocery, edit a unit and add another"
      (put! (assoc created
                   :grocery/name "lime"
                   :grocery/units [(assoc unit :grocery-unit/unit-common [1000 :common/unit])
                                   (assoc grocery-unit :grocery-unit/source "market")]))
      (let [{:grocery/keys [name units]} (fetch-grocery)]
        (is (= "lime" name))
        (is (= 2 (count units)))
        (is (= (assoc unit :grocery-unit/unit-common [1000.0 "common/unit"])
               (ts/find-by :grocery-unit/id (:grocery-unit/id unit) units)))))
    (testing "units and attributes left out are removed"
      (put! (assoc created :grocery/units [(dissoc unit :grocery-unit/unit-mass)]))
      (is (= [(dissoc unit :grocery-unit/unit-mass)] (:grocery/units (fetch-grocery))))
      (put! (dissoc created :grocery/units))
      (is (= [] (:grocery/units (fetch-grocery)))))
    (testing "delete grocery"
      (ts/test-endpoint :delete uri {:use-auth? true})
      (is (nil? (ts/find-by :grocery/id (:grocery/id created) (ts/fetch "/v2/groceries"))))
      (ts/test-endpoint :get uri {:use-auth? true :expected-status 404}))))

(deftest groceries-invalid-component-test
  (let [uri       (create-grocery! grocery)
        other-uri (create-grocery! grocery)
        before    (ts/fetch uri)
        other     (ts/fetch other-uri)
        [unit]    (:grocery/units before)]
    (doseq [[label units] [["another grocery's unit" (:grocery/units other)]
                           ["the same unit twice" [unit unit]]
                           ["a unit that doesn't exist" [(assoc unit :grocery-unit/id 999999999)]]]]
      (testing (str "a grocery cannot be given " label)
        (is (= "invalid-component"
               (get-in (ts/test-endpoint :put uri {:use-auth?       true
                                                   :expected-status 400
                                                   :body            (assoc before :grocery/units units)})
                       [:body :type])))
        (is (= before (ts/fetch uri)))
        (is (= other (ts/fetch other-uri)))))))

(deftest groceries-public-view-test
  (let [uri    (create-grocery! grocery)
        id     (:grocery/id (ts/fetch uri))
        public {:grocery/id id :grocery/name "orange" :grocery/department "department/produce"}]
    (testing "users with view permission see the full grocery"
      (is (= 1 (count (:grocery/units (ts/fetch uri))))))
    (testing "users without view permission only see public keys"
      (is (= public (ts/fetch uri {:use-other-user true})))
      (is (= public (ts/find-by :grocery/id id (ts/fetch "/v2/groceries" {:use-other-user true})))))
    (testing "unauthenticated users only see public keys"
      (is (= public (ts/find-by :grocery/id id (ts/fetch "/v2/groceries" {:use-auth? false})))))))

(deftest groceries-permission-test
  (let [uri    (create-grocery! grocery)
        before (ts/fetch uri)
        denied {:use-auth? true :use-other-user true :expected-status 401}]
    (testing "cannot create a grocery without permission"
      (let [before-count (count (ts/fetch "/v2/groceries"))]
        (ts/test-endpoint :post "/v2/groceries" (assoc denied :body grocery))
        (ts/test-endpoint :post "/v2/groceries" {:use-auth? false :expected-status 401 :body grocery})
        (is (= before-count (count (ts/fetch "/v2/groceries"))))))
    (testing "cannot update or delete a grocery without permission"
      (ts/test-endpoint :put uri (assoc denied :body grocery))
      (ts/test-endpoint :delete uri denied)
      (is (= before (ts/fetch uri))))))

(deftest groceries-not-found-test
  (let [uri "/v2/groceries/999999999"]
    (is (= "grocery-not-found"
           (get-in (ts/test-endpoint :get uri {:use-auth? true :expected-status 404}) [:body :type])))
    (ts/test-endpoint :put uri {:use-auth? true :expected-status 404 :body grocery})
    (ts/test-endpoint :delete uri {:use-auth? true :expected-status 404})))
