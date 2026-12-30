(ns pigeon-scoops-backend.db-tasks
  (:gen-class)
  (:require [clojure.java.io :as io]
            [clojure.tools.cli :as cli]
            [clojure.tools.logging :as log]
            [integrant.core :as ig]
            [pigeon-scoops-backend.db.datomic]
            [pigeon-scoops-backend.db.postgres]
            [pigeon-scoops-backend.menu.db :as menu-db]
            [pigeon-scoops-backend.menu.transforms :as menu-transforms]
            [pigeon-scoops-backend.user-order.db :as order-db]
            [pigeon-scoops-backend.utils :refer [load-config! init-system!]]
            [tea-time.core :as tt])
  (:import (java.time ZonedDateTime)
           (org.flywaydb.core Flyway)))

(def options
  [["-c" "--config-file CONFIG_FILE" "Config File"
    :validate [#(.exists (io/file %))]]
   ["-t" "--task TASK" "DB Task"
    :parse-fn keyword]])

(defn expired-menus [menus now]
  (filter #(when (:menu/end-time %)
             (> (.toEpochSecond now) (.getEpochSecond (.toInstant (:menu/end-time %)))))
          menus))

(defn recipes-to-accept [expired-menus]
  (->> expired-menus
       (mapcat :menu/items)
       (map (comp :recipe/id :menu-item/recipe))
       (distinct)))

(defn accept-orders! [datomic]
  (let [now     (ZonedDateTime/now)
        expired (expired-menus (menu-db/list-menus! datomic false) now)
        recipes (recipes-to-accept expired)]
    (log/info "Accepting orders on expired menus at" (.toString now))
    (when (seq recipes)
      (order-db/bulk-status-update! datomic
                                    {:status/submitted :status/in-progress
                                     :status/draft     :status/canceled}
                                    recipes))
    (doseq [{:menu/keys [id repeats?] :as menu} expired]
      (if repeats?
        (menu-db/set-end-time! datomic id (menu-transforms/end-time menu now))
        (menu-db/deactivate-menu! datomic id)))))

(defmethod ig/init-key :db-tasks/migration [_ {:keys [jdbc-url]}]
  (fn []
    (log/info "Migrating database")
    (-> (Flyway/configure)
        (.dataSource (:connectable jdbc-url))
        (.locations (into-array String ["classpath:db/migrations"]))
        (.load)
        (.migrate))))

(defmethod ig/init-key :db-tasks/accept-orders [_ {:keys [datomic]}]
  (fn []
    (accept-orders! datomic)))

(defmethod ig/init-key :db-tasks/scheduler [_ {:keys [datomic accept-orders-interval-seconds]}]
  (log/info "Starting task scheduler")
  (tt/start!)
  (tt/every! accept-orders-interval-seconds (bound-fn [] (accept-orders! datomic))))

(defmethod ig/halt-key! :db-tasks/scheduler [_ task]
  (log/info "Stopping scheduled task")
  (tt/cancel! task)
  (log/info "Stopping task scheduler")
  (tt/stop!))

(defn -main
  [& args]
  (let [opts (cli/parse-opts args options)]
    (if (:errors opts)
      (log/error (:errors opts))
      (let [system (-> opts
                       :options
                       :config-file
                       (load-config!)
                       (init-system!))
            task   (->> opts
                        :options
                        :task
                        (get system))]
        (task)
        (ig/halt! system)))))
