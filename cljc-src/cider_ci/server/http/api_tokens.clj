(ns cider-ci.server.http.api-tokens
  "API tokens in requests: `Authorization: token <secret>` (legacy
   convention) or `Authorization: Bearer <secret>`. The token's user becomes
   the request's user within the token's scopes: read for safe methods,
   write for unsafe ones, and admin_read / admin_write on top for an admin's
   token to count as admin. Executor routes have their own bearer tokens and
   are left alone."
  (:require
    [cider-ci.server.http.core :refer [HTTP_SAFE_METHODS]]
    [cider-ci.utils.core :refer [presence]]
    [clojure.string :as str]
    [next.jdbc :as jdbc])
  (:import [java.security MessageDigest]))

(defn sha256 [^String s]
  (format "%064x" (BigInteger. 1 (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8")))))

(defn secret-in-header
  "The secret of an `Authorization: token …` or `Bearer …` header, or nil."
  [request]
  (when-let [[_ secret] (some->> (get-in request [:headers "authorization"])
                                 (re-matches #"(?i)\s*(?:token|bearer)\s+(\S+)\s*"))]
    (presence secret)))

(defn- find-token [tx secret]
  (jdbc/execute-one! tx
    ["SELECT t.id, t.user_id, t.revoked, t.expires_at < now() AS expired,
             t.scope_read, t.scope_write, t.scope_admin_read, t.scope_admin_write,
             t.last_used_at,
             u.id AS u_id, u.login, u.github_login, u.name, u.is_admin
      FROM api_tokens t JOIN users u ON u.id = t.user_id
      WHERE t.token_hash = ?"
     (sha256 secret)]
    {:builder-fn next.jdbc.result-set/as-unqualified-lower-maps}))

(defn- note-use! [tx {:keys [id last_used_at]}]
  ;; once a minute is enough for "last used"
  (when (or (nil? last_used_at)
            (< (inst-ms last_used_at) (- (System/currentTimeMillis) 60000)))
    (jdbc/execute-one! tx ["UPDATE api_tokens SET last_used_at = now() WHERE id = ?" id])))

(def own-bearer-paths
  "Paths whose handlers check an executor's bearer token themselves: the
   executor API and the git proxy the executors clone from (ZHdK 2026-12-04:
   clones failed with 401 when the proxy's bearer was taken for an API token)."
  #"^/(executor/|projects/[^/]+/git/)")

(defn user-for-request
  "The request's user from its API token, with :api_token, or nil without a
   token header. Throws 401 for an unknown, revoked or expired token and 403
   when the token's scopes do not cover the request's method."
  [tx request]
  (when-let [secret (and (not (re-find own-bearer-paths (or (:uri request) "")))
                         (secret-in-header request))]
    (let [t     (find-token tx secret)
          safe? (contains? HTTP_SAFE_METHODS (:request-method request))]
      (cond
        (nil? t)        (throw (ex-info "Unknown API token" {:status 401}))
        (:revoked t)    (throw (ex-info "The API token is revoked" {:status 401}))
        (:expired t)    (throw (ex-info "The API token is expired" {:status 401}))
        (and safe? (not (:scope_read t)))
        (throw (ex-info "The API token has no read scope" {:status 403}))
        (and (not safe?) (not (:scope_write t)))
        (throw (ex-info "The API token has no write scope" {:status 403}))
        :else
        (do (note-use! tx t)
            {:id           (:u_id t)
             :login        (:login t)
             :github_login (:github_login t)
             :name         (:name t)
             :is_admin     (boolean (and (:is_admin t)
                                         (if safe? (:scope_admin_read t) (:scope_admin_write t))))
             :api_token    {:id (:id t)
                            :scope_read (:scope_read t) :scope_write (:scope_write t)
                            :scope_admin_read (:scope_admin_read t)
                            :scope_admin_write (:scope_admin_write t)}})))))
