(ns cider-ci.server.resources.users.user.api-tokens
  "A user's API tokens: list, create (the secret is returned once), revoke,
   delete. Admin scopes only for admins; tokens are managed with a browser
   session, never with another token."
  (:require
    [cider-ci.server.http.api-tokens :as api-tokens]
    [cider-ci.utils.core :refer [presence]]
    [honey.sql :refer [format] :rename {format sql-format}]
    [honey.sql.helpers :as sql]
    [next.jdbc :as jdbc]))

(def ^:private columns
  [:id :token_part :description :revoked :scope_read :scope_write
   :scope_admin_read :scope_admin_write :expires_at :last_used_at :created_at])

(defn- tokens [tx user-id]
  (jdbc/execute! tx (sql-format (-> (apply sql/select columns)
                                    (sql/from :api_tokens)
                                    (sql/where [:= :user_id [:cast user-id :uuid]])
                                    (sql/order-by [:created_at :desc]))
                                {:inline false})))

(defn- session-only! [request]
  (when (-> request :user :api_token)
    (throw (ex-info "API tokens are managed with a browser session, not with a token" {:status 403}))))

(defn- scopes [body user]
  (let [b (fn [k] (boolean (get body k)))
        read? (if (contains? body :scope_read) (b :scope_read) true)
        write? (b :scope_write)
        aread? (b :scope_admin_read)
        awrite? (b :scope_admin_write)]
    (when (and (or aread? awrite?) (not (:is_admin user)))
      (throw (ex-info "Admin scopes are only possible for admins" {:status 422})))
    ;; the constraints of the table, as the form offers them
    {:scope_read        (or read? write? aread? awrite?)
     :scope_write       (or write? awrite?)
     :scope_admin_read  (or aread? awrite?)
     :scope_admin_write awrite?}))

(defn- create! [tx user-id body request]
  (session-only! request)
  (let [user   (jdbc/execute-one! tx ["SELECT id, is_admin FROM users WHERE id = ?" (java.util.UUID/fromString user-id)]
                                  {:builder-fn next.jdbc.result-set/as-unqualified-lower-maps})
        _      (when-not user (throw (ex-info "User not found" {:status 404})))
        secret (str (java.util.UUID/randomUUID) (java.util.UUID/randomUUID))
        secret (clojure.string/replace secret "-" "")
        days   (let [d (:expires_in_days body)] (if (number? d) (max 1 (min 3650 (int d))) 365))
        row    (merge {:user_id     [:cast user-id :uuid]
                       :token_hash  (api-tokens/sha256 secret)
                       :token_part  (subs secret 0 5)
                       :description (some-> body :description presence)
                       :expires_at  [:raw (str "now() + interval '" days " days'")]}
                      (scopes body user))]
    (jdbc/execute-one! tx (sql-format (-> (sql/insert-into :api_tokens) (sql/values [row]))))
    {:body {:token secret :api_tokens (tokens tx user-id)}}))

(defn handler [{{{user-id :user-id token-id :api-token-id} :path-params
                 {route-name :name} :data} :route
                body :body method :request-method tx :tx :as request}]
  (case route-name
    :user-api-tokens
    (case method
      :get  {:body (tokens tx user-id)}
      :post (create! tx user-id body request)
      {:status 405 :body "Method not allowed"})

    :user-api-token
    (do
      (when (not= :get method) (session-only! request))
      (case method
        :patch  (do (jdbc/execute-one! tx
                      ["UPDATE api_tokens SET revoked = ?, description = COALESCE(?, description), updated_at = now()
                        WHERE id = ? AND user_id = ?"
                       (boolean (:revoked body)) (some-> body :description presence)
                       (java.util.UUID/fromString token-id) (java.util.UUID/fromString user-id)])
                    {:body (tokens tx user-id)})
        :delete (do (jdbc/execute-one! tx
                      ["DELETE FROM api_tokens WHERE id = ? AND user_id = ?"
                       (java.util.UUID/fromString token-id) (java.util.UUID/fromString user-id)])
                    {:body (tokens tx user-id)})
        {:status 405 :body "Method not allowed"}))))
