(ns pigeon-scoops-backend.menu.transforms-test
  (:require [clojure.test :refer [deftest is testing]]
            [pigeon-scoops-backend.menu.transforms :as transforms])
  (:import (java.time ZonedDateTime)))

(deftest request->menu-test
  (let [now      (ZonedDateTime/parse "2026-01-01T00:00:00Z")
        previous #inst "2025-06-01"
        menu     {:menu/active? true :menu/duration [1 :duration/week]}
        end-time #(:menu/end-time (transforms/request->menu %1 %2 now))]
    (testing "activating a menu sets its end time"
      (doseq [current [nil {:menu/active? false}]]
        (is (= #inst "2026-01-08" (end-time menu current)))))
    (testing "a menu that stays active keeps its end time"
      (is (= previous (end-time menu (assoc menu :menu/end-time previous)))))
    (testing "an inactive menu has no end time"
      (is (nil? (end-time (assoc menu :menu/active? false) (assoc menu :menu/end-time previous)))))
    (testing "flags default to false"
      (is (= {:menu/duration [1 :duration/week] :menu/active? false :menu/repeats? false}
             (transforms/request->menu (dissoc menu :menu/active?) nil now))))))
