(ns pigeon-scoops-backend.schema-test
  (:require [clojure.test :refer [deftest is testing]]
            [malli.core :as m]
            [pigeon-scoops-backend.recipe.schema :as recipe-schema]
            [pigeon-scoops-backend.schema :as schema]))

(def ^:private entity
  [:map
   [:entity/id :uuid]
   [:entity/a {:optional true} :int]
   [:entity/b :string]])

(def ^:private exactly-one-of-a-or-b
  [:fn (fn [{:entity/keys [a b]}] (not= (some? a) (some? b)))])

(deftest sub-schema-test
  (testing "keeps only the requested map entries"
    (is (= [:map [:entity/a {:optional true} :int]]
           (schema/sub-schema entity [:entity/a]))))
  (testing "applies option overrides"
    (is (= [:map [:entity/b {:optional true} :string]]
           (schema/sub-schema entity [[:entity/b {:optional true}]]))))
  (testing "rejects keys missing from the original schema"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"missing keys"
                          (schema/sub-schema entity [:entity/c]))))
  (testing "an :and schema keeps its constraints on the reduced map"
    (let [sub (schema/sub-schema [:and entity exactly-one-of-a-or-b]
                                 [:entity/a [:entity/b {:optional true}]])]
      (is (= [:and [:map [:entity/a {:optional true} :int] [:entity/b {:optional true} :string]]
              exactly-one-of-a-or-b]
             sub))
      (is (m/validate sub {:entity/a 1}))
      (is (m/validate sub {:entity/b "b"}))
      (is (not (m/validate sub {:entity/a 1 :entity/b "b"})))
      (is (not (m/validate sub {}))))))

(deftest ingredient-schema-test
  (let [base {:ingredient/id          (random-uuid)
              :ingredient/recipe-id   (random-uuid)
              :ingredient/amount      1.0
              :ingredient/amount-unit :mass/g}]
    (testing "an ingredient must be exactly one of a grocery or recipe ingredient"
      (is (m/validate recipe-schema/ingredient (assoc base :ingredient/ingredient-grocery-id (random-uuid))))
      (is (m/validate recipe-schema/ingredient (assoc base :ingredient/ingredient-recipe-id (random-uuid))))
      (is (not (m/validate recipe-schema/ingredient (assoc base
                                                           :ingredient/ingredient-grocery-id (random-uuid)
                                                           :ingredient/ingredient-recipe-id (random-uuid)))))
      (is (not (m/validate recipe-schema/ingredient base))))))
