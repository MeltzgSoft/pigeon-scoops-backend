(ns pigeon-scoops-backend.account.db
  (:require [datomic.api :as datomic]
            [pigeon-scoops-backend.db.datomic :as d]))

(defn find-account-by-auth-id! [datomic auth-id]
  (d/retrieve-entity! datomic {:account/id [:account/auth-id auth-id]}))

(defn delete-account!
  "Deletes the account with this auth id along with its orders"
  [{:keys [conn] :as datomic} auth-id]
  (when-let [{:account/keys [id]} (find-account-by-auth-id! datomic auth-id)]
    (->> (datomic/q '[:find [?order ...]
                      :in $ ?account
                      :where [?order :user-order/user ?account]]
                    (datomic/db conn)
                    id)
         (cons id)
         (mapv (partial vector :db/retractEntity))
         (datomic/transact conn)
         (deref))))
