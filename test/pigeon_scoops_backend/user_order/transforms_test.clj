(ns pigeon-scoops-backend.user-order.transforms-test
  (:require [clojure.test :refer [are deftest is testing]]
            [pigeon-scoops-backend.user-order.transforms :as transforms :refer [can-submit? infer-order-status]]))

(deftest infer-order-status-test
  (testing "infer-order-status returns the status with the minimum index among all items"
    (are [expected items] (= expected (infer-order-status items))
      :status/draft [{:order-item/status :status/draft}]
      :status/submitted [{:order-item/status :status/submitted}]
      :status/in-progress [{:order-item/status :status/in-progress}]
      :status/complete [{:order-item/status :status/complete}]

      ;; mixed items: the "earliest" status should win
      :status/draft [{:order-item/status :status/draft} {:order-item/status :status/submitted}]
      :status/draft [{:order-item/status :status/draft} {:order-item/status :status/complete}]
      :status/submitted [{:order-item/status :status/submitted} {:order-item/status :status/in-progress}]
      :status/submitted [{:order-item/status :status/submitted} {:order-item/status :status/complete}]
      :status/in-progress [{:order-item/status :status/in-progress} {:order-item/status :status/complete}]
      :status/complete [{:order-item/status :status/complete} {:order-item/status :status/complete}]

      ;; all same
      :status/draft [{:order-item/status :status/draft} {:order-item/status :status/draft}]))
  (testing "infer-order-status handles more complex mixed scenarios"
    (is (= :status/draft (infer-order-status [{:order-item/status :status/complete}
                                              {:order-item/status :status/in-progress}
                                              {:order-item/status :status/submitted}
                                              {:order-item/status :status/draft}])))
    (is (= :status/submitted (infer-order-status [{:order-item/status :status/complete}
                                                  {:order-item/status :status/in-progress}
                                                  {:order-item/status :status/submitted}]))))
  (testing "infer-order-status returns :status/draft when the list is empty"
    (is (= :status/draft (infer-order-status [])))))

(deftest can-submit?-test
  (testing "unlimited (negative) available-quantity always allows submission"
    (are [qty] (can-submit? -1 qty)
      0
      1
      100))
  (testing "limited available-quantity allows submission when enough is available"
    (are [available qty] (can-submit? available qty)
      5 5
      5 3
      5 1
      0 0))
  (testing "limited available-quantity rejects submission when not enough is available"
    (are [available qty] (not (can-submit? available qty))
      0 1
      3 5
      0 100)))

(def ^:private sizes
  {7 {:menu-item-size/id 7 :menu-item-size/amount [1.0 :volume/qt] :menu-item-size/available-quantity 5}
   8 {:menu-item-size/id 8 :menu-item-size/amount [1.0 :volume/qt] :menu-item-size/available-quantity -1}})

(defn- item [id status quantity & [size-id]]
  {:order-item/id             id
   :order-item/recipe         {:recipe/id 1}
   :order-item/status         status
   :order-item/amount         [quantity :volume/qt]
   :order-item/menu-item-size {:menu-item-size/id (or size-id 7)}})

(deftest item-changes-test
  (let [[a b] [(item 1 :status/submitted 1.0) (item 2 :status/draft 1.0)]
        added (dissoc a :order-item/id :order-item/status)]
    (is (= [{:old a :new a}
            {:old nil :new (assoc added :order-item/status :status/draft)}
            {:old b :new nil}]
           (transforms/item-changes [a b] [(dissoc a :order-item/status) added])))))

(deftest stock-changes-test
  (are [expected old new] (= expected (transforms/stock-changes sizes [{:old old :new new}]))
    {7 2} nil (item nil :status/submitted 2.0)
    {7 2} (item 1 :status/draft 2.0) (item 1 :status/submitted 2.0)
    {7 -2} (item 1 :status/submitted 2.0) (item 1 :status/draft 2.0)
    {7 -2} (item 1 :status/submitted 2.0) nil
    {} (item 1 :status/submitted 2.0) (item 1 :status/submitted 2.0)
    {} (item 1 :status/submitted 2.0) (item 1 :status/in-progress 2.0)
    {} (item 1 :status/draft 2.0) nil
    {} nil (dissoc (item nil :status/submitted 2.0) :order-item/menu-item-size))
  (testing "changes to the same size are added up"
    (is (= {7 1} (transforms/stock-changes sizes [{:old (item 1 :status/submitted 2.0) :new nil}
                                                  {:old nil :new (item nil :status/submitted 3.0)}])))))

(deftest stock-tx-test
  (testing "only sizes with limited stock are updated"
    (is (= [[:db/cas 7 :menu-item-size/available-quantity 5 3]]
           (transforms/stock-tx sizes {7 2 8 2}))))
  (testing "insufficient-size"
    (is (nil? (transforms/insufficient-size sizes {7 5 8 100})))
    (is (= 7 (transforms/insufficient-size sizes {7 6})))))
