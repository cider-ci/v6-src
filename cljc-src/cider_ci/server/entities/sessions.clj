(ns cider_ci.server.entities.sessions
  (:require
    [cider-ci.server.db.core :as db]
    [cider_ci.server.entities.users :as users]
    [honey.sql :refer [format] :rename {format sql-format}]
    [honey.sql.helpers :as sql]
    [next.jdbc :as jdbc]
    [taoensso.timbre :refer [debug info warn error spy]])
  (:import
    [java.time Duration Instant]
    [java.util UUID]
    ))


(def COOKIE-NAME "cider-ci-session")

(defn digest-statement [o]
  [:encode [:digest (str o) "sha256"] "base64"])


;;; create ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn insert-session-statement [token user-id request]
  (-> (sql/insert-into :sessions)
      (sql/values [{:user_id user-id
                    :token_digest (digest-statement token)
                    :data [:lift {:user_agent (get-in request [:headers "user-agent"])
                                  :remote_addr (get-in request [:remote-addr])}]}])
      (sql/returning :*)))


(defn insert-session [token user-id {tx :tx :as request}]
  (jdbc/execute-one! tx (sql-format (insert-session-statement token user-id request))))

(defn create [user {:as request}]
  (let [token (java.util.UUID/randomUUID)
        session (insert-session token (:id user) request)]
    (assoc session :token token)))

(defn cookie
  "The ring :cookies entry for a session created with `create`."
  [session]
  {COOKIE-NAME {:value (:token session)
                :http-only true
                ;; not sent with cross-site POSTs (forms on other sites);
                ;; top-level navigations like the GitHub sign-in keep it
                :same-site :lax
                :max-age (.getSeconds
                           (Duration/between (Instant/now) (:valid_until session)))
                :path "/"}})


;;; get ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn valid-session-user-query [token]
  (-> users/base-query
      (sql/join :sessions [:= :sessions.user_id :users.id])
      (sql/select [:sessions.id :session_id]
                  [:sessions.valid_until :session_valid_until])
      (sql/where [:= :sessions.token_digest (digest-statement token)])
      (sql/where [:<= [:now] :sessions.valid_until])))

(defn valid-session-user [tx token]
  (when (try (uuid? (UUID/fromString token)) (catch IllegalArgumentException _ false))
    (jdbc/execute-one! tx (-> token valid-session-user-query sql-format))))


;;; delete ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;


(defn delete-statement [session-id]
  (-> (sql/delete-from :sessions)
      (sql/where [:= :id session-id])))

(defn delete [tx session-id]
  (jdbc/execute-one! tx (sql-format (delete-statement session-id))))


