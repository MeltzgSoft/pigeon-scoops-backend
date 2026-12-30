(ns pigeon-scoops-backend.db.datomic-integration-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.walk :as w]
            [datomic.api :as d]
            [integrant.core :as ig]
            [pigeon-scoops-backend.db.datomic :as datomic])
  (:import (java.util UUID)))

;; A schema independent of the application's, shaped to exercise the service:
;; library -(one component)-> address
;; library -(many component)-> shelf -(many component)-> book -(plain ref)-> author
;; author has two indexed attributes, library has one.
(def test-schema
  [{:db/ident       :library/name
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one
    :db/index       true}
   {:db/ident       :library/description
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one}
   {:db/ident       :library/deleted?
    :db/valueType   :db.type/boolean
    :db/cardinality :db.cardinality/one}
   {:db/ident       :library/address
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one
    :db/isComponent true}
   {:db/ident       :library/shelves
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/many
    :db/isComponent true}
   {:db/ident       :address/street
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one}
   {:db/ident       :shelf/label
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one}
   {:db/ident       :shelf/books
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/many
    :db/isComponent true}
   {:db/ident       :book/title
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one}
   {:db/ident       :book/size
    :db/valueType   :db.type/tuple
    :db/tupleTypes  [:db.type/double :db.type/keyword]
    :db/cardinality :db.cardinality/one}
   {:db/ident       :book/author
    :db/valueType   :db.type/ref
    :db/cardinality :db.cardinality/one}
   {:db/ident       :author/name
    :db/valueType   :db.type/string
    :db/cardinality :db.cardinality/one
    :db/unique      :db.unique/identity}
   {:db/ident       :author/born
    :db/valueType   :db.type/instant
    :db/cardinality :db.cardinality/one
    :db/index       true}
   {:db/ident       :author/deleted?
    :db/valueType   :db.type/boolean
    :db/cardinality :db.cardinality/one}])

(def ^:dynamic *datomic*
  "The initialized :db/datomic component"
  nil)

(defn- datomic-fixture [f]
  (let [config    {:db-url                    (str "datomic:mem://datomic-test-" (UUID/randomUUID))
                   :connection-max-attempts   1
                   :connection-retry-delay-ms 0
                   :delete-on-halt?           true
                   :schema                    test-schema}
        component (ig/init-key :db/datomic config)]
    (try
      (binding [*datomic* component]
        (f))
      (finally
        (ig/halt-key! :db/datomic component)))))

(use-fixtures :each datomic-fixture)

(defn- normalize
  "Drops ids and turns collections of maps into sets so pulled entities can be
  compared regardless of id values or cardinality-many ordering"
  [entity]
  (w/postwalk
   (fn [v]
     (cond
       (map? v) (into {} (remove (comp datomic/id-key? key)) v)
       (and (sequential? v) (every? map? v)
            (seq v)) (set v)
       :else v))
   entity))

(defn- exists? [eid]
  (seq (dissoc (d/pull (d/db (:conn *datomic*)) '[*] eid) :db/id)))

(defn- insert-author! [author-name born]
  (datomic/insert-entity! *datomic* {:author/name author-name :author/born born}))

(defn- insert-library! [author-id]
  (datomic/insert-entity!
   *datomic*
   {:library/name        "Central"
    :library/description "The big one"
    :library/address     {:address/street "1 Main St"}
    :library/shelves     [{:shelf/label "Fiction"
                           :shelf/books [{:book/title  "Dune"
                                          :book/size   [1.2 :kg]
                                          :book/author author-id}
                                         {:book/title "Emma"
                                          :book/size  [0.6 :kg]}]}
                          {:shelf/label "Reference"
                           :shelf/books [{:book/title "Atlas"}]}]}))

(defn- find-by [k v coll]
  (first (filter #(= v (k %)) coll)))

(deftest insert-entity!-test
  (let [author  (insert-author! "Frank Herbert" #inst "1920-10-08")
        library (insert-library! (:author/id author))]
    (testing "returns the stored entity with namespaced ids"
      (is (pos-int? (:author/id author)))
      (is (pos-int? (:library/id library)))
      (is (pos-int? (get-in library [:library/address :address/id])))
      (is (every? (comp pos-int? :shelf/id) (:library/shelves library)))
      (is (every? (comp pos-int? :book/id) (mapcat :shelf/books (:library/shelves library)))))
    (testing "stores nested one and many cardinality components"
      (is (= {:library/name        "Central"
              :library/description "The big one"
              :library/address     {:address/street "1 Main St"}
              :library/shelves     #{{:shelf/label "Fiction"
                                      :shelf/books #{{:book/title  "Dune"
                                                      :book/size   [1.2 :kg]
                                                      :book/author {}}
                                                     {:book/title "Emma"
                                                      :book/size  [0.6 :kg]}}}
                                     {:shelf/label "Reference"
                                      :shelf/books #{{:book/title "Atlas"}}}}}
             (normalize library))))
    (testing "a reference deep inside components resolves to the referenced entity's id"
      (is (= {:author/id (:author/id author)}
             (->> (:library/shelves library)
                  (mapcat :shelf/books)
                  (find-by :book/title "Dune")
                  :book/author))))
    (testing "refs can be given as lookup refs"
      (let [library (datomic/insert-entity!
                     *datomic*
                     {:library/name    "Branch"
                      :library/shelves [{:shelf/label "Sci-fi"
                                         :shelf/books [{:book/title  "Children of Dune"
                                                        :book/author [:author/name "Frank Herbert"]}]}]})]
        (is (= {:author/id (:author/id author)}
               (get-in library [:library/shelves 0 :shelf/books 0 :book/author])))))
    (testing "ids on the inserted entity are ignored, so existing components are never shared"
      (let [existing-shelf (find-by :shelf/label "Reference" (:library/shelves library))
            copy           (datomic/insert-entity!
                            *datomic*
                            {:library/id      (:library/id library)
                             :library/name    "Copy"
                             :library/shelves [existing-shelf]})
            copied-shelf   (first (:library/shelves copy))]
        (is (not= (:library/id library) (:library/id copy)))
        (is (not= (:shelf/id existing-shelf) (:shelf/id copied-shelf)))
        (is (= (normalize existing-shelf) (normalize copied-shelf)))
        (is (= library (datomic/retrieve-entity! *datomic* {:library/id (:library/id library)})))))))

(deftest retrieve-entity!-test
  (let [author  (insert-author! "Jane Austen" #inst "1775-12-16")
        library (insert-library! (:author/id author))]
    (testing "retrieves an entity by its namespaced id"
      (is (= library (datomic/retrieve-entity! *datomic* {:library/id (:library/id library)})))
      (is (= author (datomic/retrieve-entity! *datomic* {:author/id (:author/id author)}))))
    (testing "returns nil for an id that does not exist"
      (is (nil? (datomic/retrieve-entity! *datomic* {:library/id 987654321}))))
    (testing "soft deleted entities are only returned when asked for"
      (datomic/delete-entity! *datomic* library :soft? true)
      (is (nil? (datomic/retrieve-entity! *datomic* {:library/id (:library/id library)})))
      (is (= (assoc library :library/deleted? true)
             (datomic/retrieve-entity! *datomic* {:library/id (:library/id library)}
                                       :include-deleted? true))))))

(defn- update-fixture-data []
  (let [herbert (insert-author! "Frank Herbert" #inst "1920-10-08")
        austen  (insert-author! "Jane Austen" #inst "1775-12-16")
        library (insert-library! (:author/id herbert))
        fiction (find-by :shelf/label "Fiction" (:library/shelves library))
        ref     (find-by :shelf/label "Reference" (:library/shelves library))]
    {:herbert herbert
     :austen  austen
     :library library
     :fiction fiction
     :dune    (find-by :book/title "Dune" (:shelf/books fiction))
     :emma    (find-by :book/title "Emma" (:shelf/books fiction))
     :ref     ref
     :atlas   (first (:shelf/books ref))
     :address (:library/address library)}))

(deftest update-entity!-scalars-test
  (let [{:keys [library]} (update-fixture-data)
        updated           (datomic/update-entity! *datomic* (assoc library :library/name "Central Library"))]
    (testing "updates scalar attributes"
      (is (= "Central Library" (:library/name updated))))
    (testing "unchanged components keep their ids and values"
      (is (= (assoc library :library/name "Central Library") updated)))
    (testing "returns the same entity a fresh retrieve does"
      (is (= (datomic/retrieve-entity! *datomic* {:library/id (:library/id library)})
             updated)))))

(deftest update-entity!-omitted-scalars-test
  (let [{:keys [library fiction dune emma ref herbert]} (update-fixture-data)
        updated                                         (datomic/update-entity!
                                                         *datomic*
                                                         (-> library
                                                             (dissoc :library/description)
                                                             (assoc :library/shelves [(assoc fiction :shelf/books [(dissoc dune :book/size :book/author)
                                                                                                                   emma])
                                                                                      ref])))
        book                                            (->> (:library/shelves updated)
                                                             (find-by :shelf/id (:shelf/id fiction))
                                                             :shelf/books
                                                             (find-by :book/id (:book/id dune)))]
    (testing "omitted scalar attributes on the entity are retracted"
      (is (not (contains? updated :library/description))))
    (testing "omitted attributes on nested components are retracted"
      (is (= {:book/id (:book/id dune) :book/title "Dune"} book)))
    (testing "an omitted plain ref is retracted without retracting its target"
      (is (exists? (:author/id herbert))))
    (testing "returns the same entity a fresh retrieve does"
      (is (= (datomic/retrieve-entity! *datomic* {:library/id (:library/id library)})
             updated)))))

(deftest update-entity!-nested-components-test
  (let [{:keys [library fiction dune emma ref herbert austen]} (update-fixture-data)
        updated                                                (datomic/update-entity!
                                                                *datomic*
                                                                (assoc library :library/shelves [(assoc fiction :shelf/books [(assoc dune :book/title "Dune Messiah")
                                                                                                                              (assoc emma :book/author (:author/id austen))])
                                                                                                 ref]))
        books                                                  (->> (:library/shelves updated)
                                                                    (find-by :shelf/id (:shelf/id fiction))
                                                                    :shelf/books)]
    (testing "updates a component nested two levels deep in place"
      (is (= #{"Dune Messiah" "Emma"} (set (map :book/title books))))
      (is (= (:book/id dune) (:book/id (find-by :book/title "Dune Messiah" books)))))
    (testing "repoints a deep ref without retracting its old target"
      (is (= {:author/id (:author/id austen)}
             (:book/author (find-by :book/title "Emma" books))))
      (is (exists? (:author/id herbert))))
    (testing "components listed with their ids are kept"
      (is (= ref (find-by :shelf/id (:shelf/id ref) (:library/shelves updated)))))))

(deftest update-entity!-drop-many-component-test
  (let [{:keys [library fiction ref atlas]} (update-fixture-data)
        updated                             (datomic/update-entity! *datomic* (assoc library :library/shelves [fiction]))]
    (testing "dropping a many cardinality component retracts it and its nested components"
      (is (= [fiction] (:library/shelves updated)))
      (is (not (exists? (:shelf/id ref))))
      (is (not (exists? (:book/id atlas)))))))

(deftest update-entity!-omit-component-attribute-test
  (let [{:keys [library address ref atlas]} (update-fixture-data)
        updated                             (datomic/update-entity! *datomic* (dissoc library :library/shelves :library/address))]
    (testing "omitting a component attribute retracts its components"
      (is (nil? (:library/shelves updated)))
      (is (nil? (:library/address updated)))
      (is (not (exists? (:address/id address))))
      (is (not (exists? (:shelf/id ref))))
      (is (not (exists? (:book/id atlas)))))))

(deftest update-entity!-replace-nested-component-test
  (let [{:keys [library fiction dune emma ref]} (update-fixture-data)
        updated                                 (datomic/update-entity!
                                                 *datomic*
                                                 (assoc library :library/shelves [(assoc fiction :shelf/books [emma {:book/title "Persuasion"}])
                                                                                  ref]))
        books                                   (->> (:library/shelves updated)
                                                     (find-by :shelf/id (:shelf/id fiction))
                                                     :shelf/books)]
    (testing "replacing a nested component with one without an id retracts the old one"
      (is (= #{"Emma" "Persuasion"} (set (map :book/title books))))
      (is (not (exists? (:book/id dune)))))))

(deftest update-entity!-replace-one-component-test
  (let [{:keys [library address]} (update-fixture-data)
        updated                   (datomic/update-entity! *datomic* (assoc library :library/address {:address/street "2 Elm St"}))]
    (testing "replacing a one cardinality component retracts the old one"
      (is (= "2 Elm St" (get-in updated [:library/address :address/street])))
      (is (not= (:address/id address) (get-in updated [:library/address :address/id])))
      (is (not (exists? (:address/id address)))))))

(deftest update-entity!-soft-deleted-test
  (let [{:keys [library]} (update-fixture-data)
        ghost             (assoc library :library/name "Ghost")]
    (datomic/delete-entity! *datomic* library :soft? true)
    (testing "soft deleted entities are not updated by default"
      (is (nil? (datomic/update-entity! *datomic* ghost)))
      (is (= (assoc library :library/deleted? true)
             (datomic/retrieve-entity! *datomic* {:library/id (:library/id library)}
                                       :include-deleted? true))))
    (testing "soft deleted entities are updated when asked for"
      (is (= (assoc ghost :library/deleted? true)
             (datomic/update-entity! *datomic* ghost :include-deleted? true))))))

(deftest update-entity!-missing-test
  (testing "updating an entity that does not exist writes nothing"
    (let [before (d/basis-t (d/db (:conn *datomic*)))]
      (is (nil? (datomic/update-entity! *datomic* {:library/id 987654321 :library/name "Nowhere"})))
      (is (= before (d/basis-t (d/db (:conn *datomic*))))))))

(deftest list-entities!-test
  (let [authors   (mapv (partial apply insert-author!)
                        [["Charlotte Bronte" #inst "1816-04-21"]
                         ["Agatha Christie" #inst "1890-09-15"]
                         ["Bram Stoker" #inst "1847-11-08"]])
        libraries (mapv #(datomic/insert-entity!
                          *datomic*
                          {:library/name    %
                           :library/shelves [{:shelf/label "A"}]})
                        ["Carnegie" "Alexandria" "Bodleian" "Dewey"])]

    (testing "lists only entities of the namespace, ordered by its single index"
      (let [listed (datomic/list-entities! *datomic* :library)]
        (is (= ["Alexandria" "Bodleian" "Carnegie" "Dewey"] (map :library/name listed)))
        (is (= (set libraries) (set listed)) "components and ids are returned like retrieve")))

    (testing "requires an index key when the namespace has more than one index"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"index-key"
                            (datomic/list-entities! *datomic* :author)))
      (is (= ["Agatha Christie" "Bram Stoker" "Charlotte Bronte"]
             (map :author/name (datomic/list-entities! *datomic* :author :index-key :author/name))))
      (is (= ["Charlotte Bronte" "Bram Stoker" "Agatha Christie"]
             (map :author/name (datomic/list-entities! *datomic* :author :index-key :author/born)))))

    (testing "requires an index key when the namespace has no index"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"index-key"
                            (datomic/list-entities! *datomic* :shelf))))

    (testing "pages through results"
      (is (= ["Alexandria" "Bodleian"]
             (map :library/name (datomic/list-entities! *datomic* :library :page 0 :page-size 2))))
      (is (= ["Carnegie" "Dewey"]
             (map :library/name (datomic/list-entities! *datomic* :library :page 1 :page-size 2))))
      (is (empty? (datomic/list-entities! *datomic* :library :page 2 :page-size 2)))
      (is (= ["Alexandria"]
             (map :library/name (datomic/list-entities! *datomic* :library :page-size 1)))))

    (testing "applies every filter predicate"
      (is (= ["Bodleian" "Carnegie"]
             (map :library/name
                  (datomic/list-entities! *datomic* :library
                                          :filter-preds [#(< (count (:library/name %)) 9)
                                                         #(not= "Dewey" (:library/name %))])))))

    (testing "soft deleted entities are only listed when asked for"
      (datomic/delete-entity! *datomic* (first authors) :soft? true)
      (is (= ["Agatha Christie" "Bram Stoker"]
             (map :author/name (datomic/list-entities! *datomic* :author :index-key :author/name))))
      (is (= ["Agatha Christie" "Bram Stoker" "Charlotte Bronte"]
             (map :author/name (datomic/list-entities! *datomic* :author
                                                       :index-key :author/name
                                                       :include-deleted? true)))))))

(deftest delete-entity!-test
  (let [author  (insert-author! "Bram Stoker" #inst "1847-11-08")
        library (insert-library! (:author/id author))
        shelves (:library/shelves library)
        books   (mapcat :shelf/books shelves)]
    (testing "soft delete keeps the entity and its components"
      (datomic/delete-entity! *datomic* library :soft? true)
      (is (true? (:library/deleted?
                  (datomic/retrieve-entity! *datomic* {:library/id (:library/id library)}
                                            :include-deleted? true))))
      (is (every? (comp exists? :shelf/id) shelves))
      (is (every? (comp exists? :book/id) books)))
    (testing "hard delete retracts the entity and every nested component, but not referenced entities"
      (datomic/delete-entity! *datomic* library)
      (is (nil? (datomic/retrieve-entity! *datomic* {:library/id (:library/id library)}
                                          :include-deleted? true)))
      (is (not (exists? (get-in library [:library/address :address/id]))))
      (is (not-any? (comp exists? :shelf/id) shelves))
      (is (not-any? (comp exists? :book/id) books))
      (is (= author (datomic/retrieve-entity! *datomic* {:author/id (:author/id author)}))))))

(deftest retrieve-entity!-other-kind-test
  (let [author-id (:author/id (insert-author! "Herbert" #inst "1920-10-08"))]
    (testing "an id is only found as the kind of entity it belongs to"
      (is (some? (datomic/retrieve-entity! *datomic* {:author/id author-id})))
      (is (nil? (datomic/retrieve-entity! *datomic* {:library/id author-id}))))
    (testing "invalid-refs! returns the refs that don't exist as what they claim to be"
      (is (= #{{:library/id author-id} {:author/id 999999999}}
             (set (datomic/invalid-refs! *datomic*
                                         {:shelf/books [{:book/author {:author/id author-id}}
                                                        {:book/author {:library/id author-id}}
                                                        {:book/author {:author/id 999999999}}]})))))))

(deftest tx-data-test
  (let [{author-id :author/id} (insert-author! "Herbert" #inst "1920-10-08")
        library                (insert-library! author-id)
        rename                 (fn [from to] [[:db/cas author-id :author/name from to]])
        author-name            #(:author/name (datomic/retrieve-entity! *datomic* {:author/id author-id}))]
    (testing "tx-data is applied with an update"
      (datomic/update-entity! *datomic* (assoc library :library/name "East") :tx-data (rename "Herbert" "Frank"))
      (is (= "Frank" (author-name))))
    (testing "nothing is updated or inserted if tx-data fails"
      (is (thrown? Exception (datomic/update-entity! *datomic* (assoc library :library/name "West") :tx-data (rename "Herbert" "X"))))
      (is (thrown? Exception (datomic/insert-entity! *datomic* {:library/name "North"} :tx-data (rename "Herbert" "X"))))
      (is (= ["East"] (map :library/name (datomic/list-entities! *datomic* :library)))))))
