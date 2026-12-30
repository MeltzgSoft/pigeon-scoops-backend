(ns pigeon-scoops-backend.account.handlers
  (:require [pigeon-scoops-backend.account.db :as account-db]
            [pigeon-scoops-backend.auth :as auth0]
            [pigeon-scoops-backend.db.datomic :as d]
            [pigeon-scoops-backend.middleware :as mw]
            [ring.util.codec :refer [form-decode]]
            [ring.util.response :as rr]))

(defn get-accounts! [auth]
  (fn [{::mw/keys [datomic]}]
    (let [roles->uids (update-vals (auth0/get-roles->uids! auth) set)]
      (rr/response
       (mapv (fn [{:account/keys [auth-id] :as account}]
               (assoc account :account/roles
                      (vec (keep (fn [[role uids]] (when (uids auth-id) role))
                                 roles->uids))))
             (d/list-entities! datomic :account))))))

(defn create-account! [{::mw/keys [datomic] {:keys [sub] :as claims} :claims}]
  (if (account-db/find-account-by-auth-id! datomic sub)
    (rr/status 204)
    (do
      (d/insert-entity! datomic {:account/auth-id sub
                                 :account/name    (get claims "https://api.pigeon-scoops.com/email")})
      (rr/status 201))))

(defn delete-account! [auth]
  (fn [{::mw/keys [datomic] :as request}]
    (let [uid                   (-> request :claims :sub)
          delete-auth0-account! (auth0/delete-user! auth uid)]
      (if (= (:status delete-auth0-account!) 204)
        (do
          (account-db/delete-account! datomic uid)
          (rr/status 204))
        (rr/not-found {:type    "user-not-found"
                       :message "User not found"
                       :data    (str "uid " uid)})))))

(defn update-roles! [auth]
  (fn [request]
    (let [uid   (-> request :parameters :path :user-id form-decode)
          roles (-> request :parameters :body :roles)]
      (if (auth0/update-roles! auth uid roles)
        (rr/status 204)
        (rr/status 500)))))
