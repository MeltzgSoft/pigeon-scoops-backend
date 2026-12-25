(ns pigeon-scoops-backend.db.datomic-test
  (:require [clojure.test :refer [are deftest is testing]]
            [pigeon-scoops-backend.db.datomic :as datomic]))

(deftest schema->indices-test
  (testing "groups indexed and unique attributes by entity namespace"
    (is (= {:shelf  [:shelf/label]
            :author [:author/name :author/born]}
           (datomic/schema->indices
            [{:db/ident :shelf/label :db/index true}
             {:db/ident :shelf/books :db/isComponent true}
             {:db/ident :author/name :db/unique :db.unique/identity}
             {:db/ident :author/born :db/index true}
             {:db/ident :author/bio}]))))
  (testing "an empty schema has no indices"
    (is (= {} (datomic/schema->indices [])))))

(deftest schema->components-test
  (testing "groups component attributes by entity namespace"
    (is (= {:library [:library/shelves :library/address]
            :shelf   [:shelf/books]}
           (datomic/schema->components
            [{:db/ident :library/name :db/index true}
             {:db/ident :library/shelves :db/isComponent true}
             {:db/ident :library/address :db/isComponent true}
             {:db/ident :shelf/books :db/isComponent true}
             {:db/ident :book/author}])))))

(deftest entity-namespace-test
  (are [expected entity] (= expected (datomic/entity-namespace entity))
    "book" {:book/title "Dune"}
    "book" {:book/title "Dune" :book/id 1}
    "book" {:db/id 1 :book/title "Dune"}
    nil {:db/id 1}
    nil {}
    nil {:book/title "Dune" :author/name "Herbert"}
    nil {:title "Dune"}))

(deftest entity-id-test
  (are [expected entity] (= expected (datomic/entity-id entity))
    42 {:book/id 42 :book/title "Dune"}
    nil {:book/title "Dune"}
    nil {:db/id 42}))

(deftest id-key?-test
  (are [expected k] (= expected (datomic/id-key? k))
    true :db/id
    true :book/id
    true :id
    false :book/title
    false :book/author-id
    false :book/ident))

(deftest remove-ids-test
  (testing "removes id keys at every level, leaving refs to other entities as given"
    (is (= {:library/name    "Central"
            :library/address {:address/street "Main"}
            :library/shelves [{:shelf/label "A"
                               :shelf/books [{:book/title "Dune" :book/author 17}
                                             {:book/title "Emma" :book/author [:author/name "Austen"]}]}]}
           (datomic/remove-ids
            nil
            {:library/id      1
             :library/name    "Central"
             :library/address {:address/id 2 :address/street "Main"}
             :library/shelves [{:db/id       3
                                :shelf/label "A"
                                :shelf/books [{:book/id 4 :book/title "Dune" :book/author 17}
                                              {:book/title "Emma" :book/author [:author/name "Austen"]}]}]})))))

(deftest ->db-ids-test
  (testing "renames namespaced id keys to :db/id at every level"
    (is (= {:db/id           1
            :library/address {:db/id 2 :address/street "Main"}
            :library/shelves [{:db/id       3
                               :shelf/books [{:db/id 4 :book/author {:db/id 5}}]}]}
           (datomic/->db-ids
            nil
            {:library/id      1
             :library/address {:address/id 2 :address/street "Main"}
             :library/shelves [{:shelf/id    3
                                :shelf/books [{:book/id 4 :book/author {:author/id 5}}]}]}))))
  (testing "leaves non-id values like tuples untouched"
    (is (= {:db/id 1 :book/size [1.5 :kg]}
           (datomic/->db-ids nil {:book/id 1 :book/size [1.5 :kg]})))))

(deftest ->entity-ids-test
  (testing "renames :db/id using the namespace of the map's other keys"
    (is (= {:library/id      1
            :library/address {:address/id 2 :address/street "Main"}
            :library/shelves [{:shelf/id 3 :shelf/label "A"}]}
           (datomic/->entity-ids
            nil
            {:db/id           1
             :library/address {:db/id 2 :address/street "Main"}
             :library/shelves [{:db/id 3 :shelf/label "A"}]})))))

(deftest extract-components-test
  (let [component-map {:library [:library/shelves :library/address]
                       :shelf   [:shelf/books]}
        book-a        {:db/id 4 :book/title "Dune" :book/author {:db/id 9}}
        book-b        {:db/id 5 :book/title "Emma"}
        shelf         {:db/id 3 :shelf/label "A" :shelf/books [book-a book-b]}
        empty-shelf   {:db/id 6 :shelf/label "B"}
        address       {:db/id 2 :address/street "Main"}]
    (testing "collects one and many cardinality components, recursing through nested components"
      (is (= #{address shelf empty-shelf book-a book-b}
             (set (datomic/extract-components
                   component-map
                   {:db/id           1
                    :library/name    "Central"
                    :library/address address
                    :library/shelves [shelf empty-shelf]})))))
    (testing "does not follow non-component refs"
      (is (= [] (datomic/extract-components component-map book-a))))
    (testing "an entity without components yields nothing"
      (is (= [] (datomic/extract-components component-map {:library/name "Empty"}))))
    (testing "an entity whose namespace has no component attributes yields nothing"
      (is (= [] (datomic/extract-components component-map {:address/street "Main"}))))))

(deftest omitted-attribute-retractions-test
  (let [component-map {:library [:library/shelves :library/address]
                       :shelf   [:shelf/books]}
        existing      {:db/id            1
                       :library/name     "Central"
                       :library/notes    "old"
                       :library/deleted? true
                       :library/address  {:db/id 2 :address/street "Main"}
                       :library/shelves  [{:db/id       3
                                           :shelf/label "A"
                                           :shelf/books [{:db/id       4
                                                          :book/title  "Dune"
                                                          :book/size   [1.2 :kg]
                                                          :book/author {:db/id 9}}]}
                                          {:db/id 5 :shelf/label "B"}]}]
    (testing "retracts attributes omitted from the entity and from components kept by id"
      (is (= #{[:db/retract 1 :library/notes]
               [:db/retract 4 :book/size]
               [:db/retract 4 :book/author]}
             (set (datomic/omitted-attribute-retractions
                   component-map
                   existing
                   {:db/id           1
                    :library/name    "Central"
                    :library/shelves [{:db/id       3
                                       :shelf/label "A"
                                       :shelf/books [{:db/id 4 :book/title "Dune"}]}]})))))
    (testing "leaves component attributes, deleted? and new components alone"
      (is (= []
             (datomic/omitted-attribute-retractions
              component-map
              existing
              {:db/id           1
               :library/name    "Central"
               :library/notes   "old"
               :library/shelves [{:shelf/label "C"}]}))))
    (testing "nothing to retract when nothing is omitted"
      (is (= [] (datomic/omitted-attribute-retractions component-map existing existing))))))
