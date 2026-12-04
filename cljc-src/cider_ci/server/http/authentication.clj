(ns cider-ci.server.http.authentication
  (:require
    [cider-ci.server.http.api-tokens :as api-tokens]
    [cider-ci.utils.core :refer [presence]]
    [cider_ci.server.entities.passwords :refer [password-authenticated-user]]
    [cider_ci.server.entities.sessions :as sessions]
    [honey.sql :refer [format] :rename {format sql-format}]
    [honey.sql.helpers :as sql]
    [next.jdbc :as jdbc]
    [taoensso.timbre :refer [debug info warn error]]
    ))


(defn wrap [handler]
  (fn [{tx :tx :as  request}]
    (if-let [user (or (some->> [:cookies sessions/COOKIE-NAME :value]
                               (get-in request)
                               (sessions/valid-session-user tx))
                      ;; scripts and agents: Authorization: token <secret>
                      (api-tokens/user-for-request tx request))]
      (handler (assoc request :user user))
      (handler request))))
