(ns cider-ci.server.resources.ssh-signing-keys
  "SSH signing keys, a user's (routes :user-ssh-signing-keys, -key) or the
   global ones (:admin-ssh-signing-keys, -key; user_id NULL): list, add (a
   public key line, with retroactive verification of the commits it signed),
   detail, remove (with the verifications it provided)."
  (:require
    [cider-ci.server.projects.repositories.commits :as repo-commits]
    [cider-ci.utils.core :refer [presence]]
    [cider-ci.utils.ssh-sig :as ssh-sig]
    [next.jdbc :as jdbc]
    [next.jdbc.result-set :as jdbc-rs]))

(def ^:private columns
  "id, fingerprint, key_type, name, description, source, created_at, updated_at")

(defn- owner-clause [user-id]
  (if user-id ["user_id = ?::uuid" user-id] ["user_id IS NULL"]))

(defn- list-keys [tx user-id]
  (let [[clause & params] (owner-clause user-id)]
    (jdbc/execute! tx (into [(str "SELECT " columns " FROM ssh_signing_keys WHERE " clause
                                  " ORDER BY created_at ASC")] params)
                   {:builder-fn jdbc-rs/as-unqualified-lower-maps})))

(defn- find-key [tx user-id key-id]
  (let [[clause & params] (owner-clause user-id)]
    (jdbc/execute-one! tx (into [(str "SELECT " columns ", public_key FROM ssh_signing_keys WHERE "
                                      clause " AND id = ?::uuid")]
                                (concat params [key-id]))
                       {:builder-fn jdbc-rs/as-unqualified-lower-maps})))

(defn- add! [tx user-id body]
  (let [line (-> body :public_key presence
                 (or (throw (ex-info "public_key is required" {:status 422}))))
        k    (or (ssh-sig/parse-public-key line)
                 (throw (ex-info (str "Not an SSH public key: expected a line like "
                                      "`ssh-ed25519 AAAA... comment`") {:status 422})))
        name (or (-> body :name presence) (:comment k)
                 (throw (ex-info "name is required" {:status 422})))]
    (when (jdbc/execute-one! tx ["SELECT 1 FROM ssh_signing_keys WHERE fingerprint = ?" (:fingerprint k)])
      (throw (ex-info (str "The key " (:fingerprint k) " is already configured") {:status 422})))
    (jdbc/execute-one! tx
      ["INSERT INTO ssh_signing_keys (user_id, fingerprint, key_type, public_key, name, description)
        VALUES (?::uuid, ?, ?, ?, ?, ?)"
       user-id (:fingerprint k) (:key_type k) (:public_key k) name (-> body :description presence)])
    (repo-commits/retroactive-verify-ssh! tx (:public_key k) (:fingerprint k) user-id)))

(defn- remove! [tx user-id key-id]
  (when-let [{:keys [fingerprint]} (find-key tx user-id key-id)]
    (repo-commits/revoke-ssh-fingerprint! tx fingerprint key-id)
    (jdbc/execute-one! tx ["DELETE FROM ssh_signing_keys WHERE id = ?::uuid" key-id])))

(defn handler [{{{user-id :user-id key-id :ssh-signing-key-id} :path-params
                 {route-name :name} :data} :route
                body   :body
                method :request-method
                tx     :tx}]
  ;; the admin routes have no :user-id: global keys
  (case route-name
    (:user-ssh-signing-keys :admin-ssh-signing-keys)
    (case method
      :get  {:body (list-keys tx user-id)}
      :post (do (add! tx user-id body)
                {:body (list-keys tx user-id)}))

    (:user-ssh-signing-key :admin-ssh-signing-key)
    (case method
      :get    (if-let [k (find-key tx user-id key-id)]
                {:body k}
                {:status 404 :body "SSH signing key not found"})
      :delete (do (remove! tx user-id key-id)
                  {:body (list-keys tx user-id)}))))
