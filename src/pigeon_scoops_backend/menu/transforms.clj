(ns pigeon-scoops-backend.menu.transforms
  (:require [pigeon-scoops-backend.utils :as utils])
  (:import (java.util Date)))

(defn end-time [{[length duration-type] :menu/duration} now]
  (Date/from (.toInstant (utils/end-time now length duration-type))))

(defn request->menu
  "Completes a requested menu. The end time is set when the menu is activated and
  kept while it stays active. current is the stored menu, nil for a new one."
  [{:menu/keys [active?] :as menu} current now]
  (cond-> (merge {:menu/repeats? false :menu/active? false} menu)
    active? (assoc :menu/end-time (or (when (:menu/active? current)
                                        (:menu/end-time current))
                                      (end-time menu now)))))
