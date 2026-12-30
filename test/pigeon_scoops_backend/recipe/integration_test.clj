(ns pigeon-scoops-backend.recipe.integration-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [pigeon-scoops-backend.test-system :as ts]
            [pigeon-scoops-backend.units.common :as units]))

(use-fixtures
  :once
  ts/system-fixture
  (ts/make-account-fixture)
  ;; the first user manages recipes and groceries, the second has no permissions
  (ts/make-roles-fixture [:manage-recipes :manage-groceries] []))

(def recipe
  {:recipe/name         "a spicy meatball"
   :recipe/amount       [3 :mass/lb]
   :recipe/source       "the book"
   :recipe/instructions [{:instruction/text "eat them" :instruction/ordinal 2}
                         {:instruction/text "make them" :instruction/ordinal 1}]})

(defn- create! [uri body]
  (get-in (ts/test-endpoint :post uri {:use-auth? true :body body}) [:body :id]))

(defn- create-grocery! []
  (create! "/v1/groceries" {:grocery/name "orange" :grocery/department :department/produce}))

(defn- with-ingredients [recipe & refs]
  (assoc recipe :recipe/ingredients (mapv #(hash-map :ingredient/ingredient % :ingredient/amount [1 :volume/floz]) refs)))

(defn- without-ids [recipe]
  (-> recipe
      (dissoc :recipe/id)
      (update :recipe/instructions (partial map #(dissoc % :instruction/id)))
      (update :recipe/ingredients (partial map #(dissoc % :ingredient/id)))))

(deftest recipes-crud-test
  (let [grocery-id      (create-grocery!)
        grocery-ref     {:grocery/id grocery-id}
        base-id         (create! "/v1/recipes" (assoc recipe :recipe/name "base"))
        recipe-id       (create! "/v1/recipes" (with-ingredients recipe grocery-ref {:recipe/id base-id}))
        uri             (str "/v1/recipes/" recipe-id)
        put!            #(ts/test-endpoint :put uri {:use-auth? true :body %})
        created         (ts/fetch uri)
        find-ingredient (fn [recipe k] (first (filter (comp k :ingredient/ingredient) (:recipe/ingredients recipe))))]
    (testing "create recipe with instructions, in order, and named ingredients"
      (is (= {:recipe/name         "a spicy meatball"
              :recipe/amount       [3.0 "mass/lb"]
              :recipe/source       "the book"
              :recipe/instructions [{:instruction/text "make them" :instruction/ordinal 1}
                                    {:instruction/text "eat them" :instruction/ordinal 2}]
              :recipe/ingredients  #{{:ingredient/ingredient {:grocery/id grocery-id :grocery/name "orange"}
                                      :ingredient/amount     [1.0 "volume/floz"]}
                                     {:ingredient/ingredient {:recipe/id base-id :recipe/name "base"}
                                      :ingredient/amount     [1.0 "volume/floz"]}}}
             (update (without-ids created) :recipe/ingredients set))))
    (testing "recipes are listed without ingredients, with or without auth"
      (doseq [use-auth? [true false]]
        (is (= (dissoc created :recipe/ingredients)
               (ts/find-by :recipe/id recipe-id (ts/fetch "/v1/recipes" {:use-auth? use-auth?}))))))
    (testing "what was read can be written back unchanged"
      (put! created)
      (is (= created (ts/fetch uri))))
    (testing "switching an ingredient from a recipe to a grocery"
      (let [ingredient (find-ingredient created :recipe/id)]
        (put! (assoc created
                     :recipe/source "a scroll"
                     :recipe/ingredients [(find-ingredient created :grocery/id)
                                          (assoc ingredient
                                                 :ingredient/ingredient grocery-ref
                                                 :ingredient/amount [2 :volume/floz])]))
        (let [updated (ts/fetch uri)]
          (is (= "a scroll" (:recipe/source updated)))
          (is (= 2 (count (:recipe/ingredients updated))))
          (is (= (assoc ingredient
                        :ingredient/ingredient {:grocery/id grocery-id :grocery/name "orange"}
                        :ingredient/amount [2.0 "volume/floz"])
                 (ts/find-by :ingredient/id (:ingredient/id ingredient) (:recipe/ingredients updated)))))))
    (testing "retrieve scaled"
      (let [scale (units/scale-factor 3 :mass/lb 5 :mass/g)
            body  (ts/fetch uri {:params {:amount 5 :amount-unit "mass/g"}})]
        (is (= [5.0 "mass/g"] (:recipe/amount body)))
        (is (= #{"volume/floz"} (set (map (comp second :ingredient/amount) (:recipe/ingredients body)))))
        (is (every? true? (map ts/approx=
                               [scale (* 2 scale)]
                               (sort (map (comp first :ingredient/amount) (:recipe/ingredients body))))))
        (testing "bom"
          (let [[grocery :as bom] (ts/fetch (str uri "/bom") {:params {:amount 5 :amount-unit "mass/g"}})
                [amount unit]     (:grocery/required-amount grocery)]
            (is (= 1 (count bom)))
            (is (ts/subset? {:grocery/id grocery-id :grocery/name "orange"} grocery))
            (is (= "volume/floz" unit))
            (is (ts/approx= (* 3 scale) amount))))))
    (testing "instructions and ingredients left out are deleted"
      (put! (dissoc recipe :recipe/instructions))
      (let [updated (ts/fetch uri)]
        (is (empty? (:recipe/instructions updated)))
        (is (empty? (:recipe/ingredients updated)))))
    (testing "delete recipe"
      (ts/test-endpoint :delete uri {:use-auth? true})
      (is (nil? (ts/find-by :recipe/id recipe-id (ts/fetch "/v1/recipes")))))))

(deftest recipes-permission-test
  (let [uri    (str "/v1/recipes/" (create! "/v1/recipes" (with-ingredients recipe {:grocery/id (create-grocery!)})))
        before (ts/fetch uri)
        denied {:use-auth? true :use-other-user true :expected-status 401}]
    (testing "cannot create a recipe without permission"
      (let [before-count (count (ts/fetch "/v1/recipes"))]
        (ts/test-endpoint :post "/v1/recipes" (assoc denied :body recipe))
        (ts/test-endpoint :post "/v1/recipes" {:use-auth? false :expected-status 401 :body recipe})
        (is (= before-count (count (ts/fetch "/v1/recipes"))))))
    (testing "cannot update or delete a recipe without permission"
      (ts/test-endpoint :put uri (assoc denied :body recipe))
      (ts/test-endpoint :delete uri denied)
      (is (= before (ts/fetch uri))))))

(deftest recipes-not-found-test
  (let [uri "/v1/recipes/999999999"]
    (is (= "recipe-not-found"
           (get-in (ts/test-endpoint :get uri {:use-auth? true :expected-status 404}) [:body :type])))
    (ts/test-endpoint :put uri {:use-auth? true :expected-status 404 :body recipe})
    (ts/test-endpoint :delete uri {:use-auth? true :expected-status 404})))

(deftest recipes-invalid-input-test
  (let [grocery-id (create-grocery!)
        recipe-id  (create! "/v1/recipes" (with-ingredients recipe {:grocery/id grocery-id}))
        uri        (str "/v1/recipes/" recipe-id)
        before     (ts/fetch uri)]
    (testing "scaling requires both amount and amount-unit, of the recipe's class of unit"
      (doseq [params [{:amount 5} {:amount-unit "mass/g"} {:amount 5 :amount-unit "volume/c"}]]
        (is (= "invalid-amount"
               (get-in (ts/test-endpoint :get uri {:use-auth? true :params params :expected-status 400})
                       [:body :type])))))
    (testing "an ingredient must be exactly one existing grocery or recipe"
      (doseq [ref           [{:grocery/id grocery-id :recipe/id recipe-id}
                             {}
                             {:grocery/id 999999999}
                             {:grocery/id recipe-id}
                             {:recipe/id grocery-id}]
              [method path] [[:post "/v1/recipes"] [:put uri]]]
        (ts/test-endpoint method path {:use-auth? true :body (with-ingredients recipe ref) :expected-status 400}))
      (is (= before (ts/fetch uri))))))

(deftest mystery-recipe-test
  (let [recipe-id (create! "/v1/recipes" (-> recipe
                                             (assoc :recipe/mystery? true
                                                    :recipe/description "the secret"
                                                    :recipe/mystery-description "guess what")
                                             (with-ingredients {:grocery/id (create-grocery!)})))
        uri       (str "/v1/recipes/" recipe-id)
        expected  {:recipe/id                  recipe-id
                   :recipe/name                "?????"
                   :recipe/description         "?????"
                   :recipe/mystery-description "guess what"
                   :recipe/mystery?            true
                   :recipe/source              "the book"
                   :recipe/amount              [3.0 "mass/lb"]}]
    (doseq [[label opts] [["the user can't edit recipes" {:use-other-user true}]
                          ["unauthenticated" {:use-auth? false}]]]
      (testing (str "mystery details are hidden when " label)
        (is (= (assoc expected :recipe/ingredients []) (ts/fetch uri opts)))
        (is (= expected (ts/find-by :recipe/id recipe-id (ts/fetch "/v1/recipes" opts))))))
    (testing "only recipe editors can see the bom"
      (let [params    {:amount 3 :amount-unit "mass/lb"}
            check-bom (fn []
                        (doseq [opts [{:use-auth? true :use-other-user true} {:use-auth? false}]]
                          (is (= "authorization-required"
                                 (get-in (ts/test-endpoint :get (str uri "/bom") (assoc opts :params params :expected-status 401))
                                         [:body :type]))))
                        (is (= ["orange"] (map :grocery/name (ts/fetch (str uri "/bom") {:params params})))))
            full      (ts/fetch uri)]
        (check-bom)
        (testing "other recipes' boms stay public"
          (ts/test-endpoint :put uri {:use-auth? true :body (assoc full :recipe/mystery? false)})
          (is (= 1 (count (ts/fetch (str uri "/bom") {:use-auth? false :params params}))))
          (ts/test-endpoint :put uri {:use-auth? true :body full}))))
    (testing "recipe editors see the full recipe"
      (let [full (ts/fetch uri)]
        (is (ts/subset? {:recipe/name "a spicy meatball" :recipe/description "the secret" :recipe/mystery? true} full))
        (is (= [2 1] (map count ((juxt :recipe/instructions :recipe/ingredients) full))))
        (is (= (dissoc full :recipe/ingredients)
               (ts/find-by :recipe/id recipe-id (ts/fetch "/v1/recipes"))))
        (testing "and can write it back unchanged"
          (ts/test-endpoint :put uri {:use-auth? true :body full})
          (is (= full (ts/fetch uri))))))
    (testing "the bom stays hidden once the recipe is deleted"
      (ts/test-endpoint :delete uri {:use-auth? true})
      (ts/test-endpoint :get (str uri "/bom") {:use-auth? false :expected-status 401}))))
