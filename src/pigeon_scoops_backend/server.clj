(ns pigeon-scoops-backend.server
  (:gen-class)
  (:require [clojure.tools.logging :as log]
            [integrant.core :as ig]
            [pigeon-scoops-backend.db-tasks]
            [pigeon-scoops-backend.db.datomic]
            [pigeon-scoops-backend.db.postgres]
            [pigeon-scoops-backend.router :as router]
            [pigeon-scoops-backend.utils :refer [app-version! load-config! init-system!]]
            [ring.adapter.jetty :as jetty])
  (:import (org.eclipse.jetty.server Server)))

(defmethod ig/init-key :server/jetty [_ {:keys [handler port]}]
  (log/info "Server running on port" port)
  (jetty/run-jetty handler {:port port :join? false}))

(defmethod ig/init-key :server/routes [_ config]
  (log/info "Starting app")
  (router/routes (update config :version app-version!)))

(defmethod ig/halt-key! :server/jetty [_ ^Server jetty]
  (log/info "Stopping server")
  (.stop jetty))

(defn -main
  [config-file & _]
  (-> config-file
      (load-config!)
      (init-system!)))
