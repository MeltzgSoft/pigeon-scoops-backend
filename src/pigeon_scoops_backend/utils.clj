(ns pigeon-scoops-backend.utils
  (:require [clojure.java.io :as io]
            [clojure.java.shell :refer [sh]]
            [clojure.string :as str]
            [clojure.tools.logging :as log]
            [environ.core :refer [env]]
            [integrant.core :as ig]
            [malli.core :as m]
            [malli.transform :refer [string-transformer]]
            [next.jdbc :as jdbc]
            [pigeon-scoops-backend.units.common :as common])
  (:import (java.io IOException)
           (java.time Duration)))

(defmulti read-env! type)

(defmethod read-env! clojure.lang.Keyword
  [var-key]
  (read-env! [var-key :string]))

(defmethod read-env! clojure.lang.IPersistentMap
  [{:keys [var-key schema default]}]
  (read-env! [var-key schema default]))

(defmethod read-env! clojure.lang.Sequential
  [[var-key schema default]]
  (m/decode
   schema
   (or (env var-key)
       default)
   string-transformer))

(defn retry! [operation {:keys [max-attempts delay-ms sleep-fn]
                         :or   {sleep-fn #(Thread/sleep %)}}]
  (when-not (pos-int? max-attempts)
    (throw (IllegalArgumentException. "max-attempts must be a positive integer")))
  (loop [attempt 1]
    (let [result (try
                   {:value (operation)}
                   (catch Exception exception
                     {:exception exception}))]
      (if-some [exception (:exception result)]
        (if (< attempt max-attempts)
          (do
            (log/warn exception
                      (format "Database connection attempt %d/%d failed; retrying in %d ms"
                              attempt max-attempts delay-ms))
            (sleep-fn delay-ms)
            (recur (inc attempt)))
          (do
            (log/error exception
                       (format "Could not connect to the database after %d attempts"
                               max-attempts))
            (throw exception)))
        (:value result)))))

(defn load-config! [config-file]
  (->> config-file
       (slurp)
       (ig/read-string
        {:readers {'env read-env!}})))

(defn- git-sha!
  "The commit recorded when the image was built, or the one checked out"
  []
  (or (some-> (io/resource "git-sha") (slurp) (str/trim) (not-empty))
      (try
        (-> (sh "git" "rev-parse" "--short" "HEAD") :out (str/trim) (not-empty))
        (catch IOException _
          nil))
      "unknown"))

(defn app-version!
  "The released version, or the git sha if this isn't a release"
  [release-version]
  (or (not-empty release-version) (git-sha!)))

(defn init-system!
  "Starts the whole system, or only ks and what they depend on"
  ([config]
   (init-system! config (keys config)))
  ([config ks]
   (-> config
       (ig/expand)
       (ig/init ks))))

(defn keyword->db-str [k]
  (subs (str k) 1))

(defn apply-db-str->keyword [entity & keys]
  (reduce (fn [acc k] (if (contains? entity k)
                        (update acc k keyword)
                        acc))
          entity keys))

(defn apply-keyword->db-str [entity & keys]
  (reduce (fn [acc k]
            (if (contains? entity k)
              (update acc k #(subs (str %) 1))
              acc))
          entity keys))

(defn with-connection! [db f]
  (try
    (with-open [conn (jdbc/get-connection db)]
      (let [db (jdbc/with-options conn (:options db))]
        (f db)))
    (catch IllegalArgumentException _
      (f db))))

(defn end-time [now duration duration-type]
  (case duration-type
    :duration/day (.plus now (Duration/ofDays duration))
    :duration/week (.plusWeeks now duration)
    :duration/month (.plusMonths now duration)))

(defn remove-nil-keys [value]
  (cond (map? value)
        (update-vals
         (->> value
              (remove (comp nil? val))
              (into {}))
         remove-nil-keys)
        (coll? value)
        (map remove-nil-keys value)
        :else
        value))

(defn doall-deep [value]
  (cond (map? value)
        (update-vals value doall-deep)
        (or (coll? value) (seq? value))
        (mapv doall-deep value)
        :else
        value))

(defn- has-permission? [request permission]
  (-> request
      (get-in [:claims "https://api.pigeon-scoops.com/perms"])
      (set)
      (contains? permission)))

(defn production-manager? [request]
  (has-permission? request "manage:production"))

(defn recipe-editor? [request]
  (has-permission? request "edit:recipe"))

(defn combine-amounts
  "Sums the [qty unit] tuples under amount-key of entities that share
  discriminant values and a type of unit"
  [entities amount-key & discriminant-keys]
  (as-> entities ?
    (group-by (juxt #(select-keys % discriminant-keys)
                    (comp namespace second amount-key))
              ?)
    (update-vals ? (partial reduce
                            (fn [acc entity]
                              (update acc amount-key
                                      #(apply common/reduce-amounts + (concat % (amount-key entity)))))))
    (vals ?)))
