(ns pigeon-scoops-backend.recipe.integration-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [integrant.repl.state]
            [pigeon-scoops-backend.test-system :as ts]
            [pigeon-scoops-backend.units.common :as units]))

(use-fixtures
  :once
  ts/system-fixture
  (ts/make-account-fixture)
  (ts/make-roles-fixture :manage-recipes :manage-groceries))

(def grocery
  {:grocery/name "orange" :grocery/department :department/produce})

(def recipe
  {:recipe/name         "a spicy meatball"
   :recipe/amount       3
   :recipe/amount-unit  :mass/lb
   :recipe/source       "the book"
   :recipe/instructions ["make them"]})

(def updated-recipe
  (assoc recipe :recipe/source "a scroll"))

(def ingredient
  {:ingredient/amount      1
   :ingredient/amount-unit :volume/floz})

(defn- recipe-json [r]
  (-> r
      (update :recipe/amount double)
      (update :recipe/amount-unit ts/kw->str)))

(def ^:private scale-3lb->5g
  (units/scale-factor 3 :mass/lb 5 :mass/g))

(deftest recipes-list-test
  (testing "List recipes"
    (let [recipe-id (get-in (ts/test-endpoint :post "/v1/recipes" {:use-auth? true :body recipe}) [:body :id])]
      (testing "with auth"
        (let [{:keys [body]} (ts/test-endpoint :get "/v1/recipes" {:use-auth? true})]
          (is (vector? body))
          (is (ts/subset? (recipe-json recipe) (ts/find-by :recipe/id recipe-id body)))))
      (testing "without auth"
        (let [{:keys [body]} (ts/test-endpoint :get "/v1/recipes" {:use-auth? false})]
          (is (vector? body))
          (is (ts/subset? (recipe-json recipe) (ts/find-by :recipe/id recipe-id body))))))))

(deftest recipes-crud-test
  (let [recipe-id          (atom nil)
        ingredient-id      (atom nil)
        grocery-ingredient (atom nil)
        grocery-id         (get-in (ts/test-endpoint :post "/v1/groceries" {:use-auth? true :body grocery}) [:body :id])
        fetch-recipe       #(ts/fetch (str "/v1/recipes/" @recipe-id))
        fetch-ingredient   #(ts/find-by :ingredient/id % (:recipe/ingredients (fetch-recipe)))]
    (testing "create recipe"
      (let [{:keys [body]} (ts/test-endpoint :post "/v1/recipes" {:use-auth? true :body recipe})]
        (reset! recipe-id (:id body))
        (let [created (fetch-recipe)]
          (is (= @recipe-id (:recipe/id created)))
          (is (ts/subset? (recipe-json recipe) created))
          (is (empty? (:recipe/ingredients created))))))
    (testing "update recipe"
      (ts/test-endpoint :put (str "/v1/recipes/" @recipe-id) {:use-auth? true :body updated-recipe})
      (is (ts/subset? (recipe-json updated-recipe) (fetch-recipe))))
    (testing "create ingredient from recipe"
      (let [ingredient     (assoc ingredient :ingredient/ingredient-recipe-id @recipe-id)
            {:keys [body]} (ts/test-endpoint :post (str "/v1/recipes/" @recipe-id "/ingredients") {:use-auth? true :body ingredient})]
        (reset! ingredient-id (:id body))
        (is (= 1 (count (:recipe/ingredients (fetch-recipe)))))
        (is (= {:ingredient/id                   @ingredient-id
                :ingredient/recipe-id            @recipe-id
                :ingredient/ingredient-recipe-id @recipe-id
                :ingredient/amount               1.0
                :ingredient/amount-unit          "volume/floz"
                :recipe/name                     (:recipe/name recipe)}
               (fetch-ingredient @ingredient-id)))))
    (testing "update ingredient"
      (ts/test-endpoint :put (str "/v1/recipes/" @recipe-id "/ingredients/" @ingredient-id)
                        {:use-auth? true :body (assoc ingredient
                                                      :ingredient/amount 3000
                                                      :ingredient/ingredient-recipe-id @recipe-id)})
      (let [updated (fetch-ingredient @ingredient-id)]
        (is (= 3000.0 (:ingredient/amount updated)))
        (is (= @recipe-id (:ingredient/ingredient-recipe-id updated)))))
    (testing "switching from recipe to grocery ingredient"
      (let [ingredient (-> ingredient
                           (assoc :ingredient/ingredient-grocery-id grocery-id)
                           (dissoc :ingredient/ingredient-recipe-id))]
        (ts/test-endpoint :put (str "/v1/recipes/" @recipe-id "/ingredients/" @ingredient-id) {:use-auth? true :body ingredient})
        (let [updated (fetch-ingredient @ingredient-id)]
          (is (= grocery-id (:ingredient/ingredient-grocery-id updated)))
          (is (nil? (:ingredient/ingredient-recipe-id updated)))
          (is (= "orange" (:grocery/name updated)))
          (is (= 1.0 (:ingredient/amount updated))))))
    (testing "create ingredient from grocery"
      (let [ingredient     (assoc ingredient :ingredient/ingredient-grocery-id grocery-id)
            {:keys [body]} (ts/test-endpoint :post (str "/v1/recipes/" @recipe-id "/ingredients") {:use-auth? true :body ingredient})]
        (reset! grocery-ingredient (:id body))
        (is (= 2 (count (:recipe/ingredients (fetch-recipe)))))
        (is (ts/subset? {:ingredient/ingredient-grocery-id grocery-id
                         :ingredient/amount                1.0
                         :ingredient/amount-unit           "volume/floz"}
                        (fetch-ingredient @grocery-ingredient)))))
    (testing "retrieve recipe"
      (let [{:keys [body]} (ts/test-endpoint :get (str "/v1/recipes/" @recipe-id) {:use-auth? true})]
        (is (ts/subset? (recipe-json updated-recipe) body))
        (is (= #{@ingredient-id @grocery-ingredient}
               (set (map :ingredient/id (:recipe/ingredients body)))))))
    (testing "retrieve scaled"
      (let [{:keys [body]} (ts/test-endpoint :get (str "/v1/recipes/" @recipe-id) {:use-auth? true :params {:amount 5 :amount-unit "mass/g"}})
            scale          scale-3lb->5g]
        (is (= 5.0 (:recipe/amount body)))
        (is (= "mass/g" (:recipe/amount-unit body)))
        (is (= 2 (count (:recipe/ingredients body))))
        (is (every? #(ts/approx= scale (:ingredient/amount %)) (:recipe/ingredients body)))
        (is (every? #(= "volume/floz" (:ingredient/amount-unit %)) (:recipe/ingredients body)))))
    (testing "retrieve bom"
      (let [{:keys [body]} (ts/test-endpoint :get (str "/v1/recipes/" @recipe-id "/bom") {:use-auth? true :params {:amount 5 :amount-unit "mass/g"}})]
        (is (= 1 (count body)))
        (is (ts/subset? {:grocery/id            grocery-id
                         :grocery/name          "orange"
                         :grocery/required-unit "volume/floz"}
                        (first body)))
        (is (ts/approx= (* 2 scale-3lb->5g) (:grocery/required-amount (first body))))))
    (testing "delete ingredient"
      (ts/test-endpoint :delete (str "/v1/recipes/" @recipe-id "/ingredients/" @ingredient-id) {:use-auth? true})
      (is (= [@grocery-ingredient] (map :ingredient/id (:recipe/ingredients (fetch-recipe))))))
    (testing "delete recipe"
      (ts/test-endpoint :delete (str "/v1/recipes/" @recipe-id) {:use-auth? true})
      (is (nil? (ts/find-by :recipe/id @recipe-id (ts/fetch "/v1/recipes")))))))
