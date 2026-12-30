(ns pigeon-scoops-backend.schema-test
  (:require [clojure.test :refer [are deftest is testing]]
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
  (testing "an ingredient must be exactly one of a grocery or recipe"
    (are [valid? ref] (= valid? (m/validate recipe-schema/ingredient {:ingredient/amount     [1.0 :mass/g]
                                                                      :ingredient/ingredient ref}))
      true {:grocery/id 1}
      true {:recipe/id 1}
      false {:grocery/id 1 :recipe/id 1}
      false {})))
