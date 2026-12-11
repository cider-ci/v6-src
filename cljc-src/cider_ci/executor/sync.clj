(ns cider-ci.executor.sync
  (:require
    [cider-ci.executor.accepted-gpg-keys :as accepted-gpg-keys]
    [cider-ci.executor.accepted-repositories :as accepted-repositories]
    [cider-ci.executor.trials :as trials]
    [cheshire.core :as json]
    [clojure.string :as str]
    [org.httpkit.client :as http-client]
    [taoensso.timbre :refer [info warn]]))


(def ^:private traits-file "/etc/cider-ci/traits")

(defn- read-traits []
  (or (when-let [env-traits (System/getenv "CIDER_CI_EXECUTOR_TRAITS")]
        (let [ts (->> (str/split env-traits #",") (map str/trim) (remove str/blank?))]
          (when (seq ts) ts)))
      (try
        (->> (str/split-lines (slurp traits-file))
             (map str/trim)
             (remove str/blank?))
        (catch Exception _
          ["Bash"]))))


(defn- do-sync! [{:keys [server-url token max-load] :as opts}]
  (try
    (let [active-ids     (trials/active-trial-ids)
          used-load      (trials/active-load)
          available-load (max 0.0 (- (double max-load) used-load))
          resp           @(http-client/post
                            (str server-url "/executor/sync")
                            {:headers {"Authorization" (str "Bearer " token)
                                       "Content-Type"  "application/json"
                                       "Accept"        "application/json"}
                             :body    (json/generate-string {:available_load         available-load
                                                             :max_load               (double max-load)
                                                             :traits                 (read-traits)
                                                             :accepted_repositories  (accepted-repositories/current)
                                                             ;; GPG and SSH signing keys in one list (an
                                                             ;; older server matches no SSH entry: safe)
                                                             :accepted_gpg_keys      (accepted-gpg-keys/entries)
                                                             :openssh_version        (accepted-gpg-keys/openssh-version)
                                                             :trials_being_processed active-ids})
                             ;; A full batch takes the server a few seconds
                             ;; (one dispatch query, plus the busy ones
                             ;; ahead); giving up early loses the batch.
                             :timeout 30000})]
      (if (= 200 (:status resp))
        (let [body (json/parse-string (:body resp) true)]
          (doseq [trial-id (:trials_to_abort body)]
            (trials/abort-executing-trial! trial-id))
          (doseq [trial (:trials_to_execute body)]
            (future (trials/execute! trial opts))))
        (warn "Sync failed:" (if-let [e (:error resp)]
                               (.getMessage ^Throwable e)
                               (str "HTTP status " (:status resp) " " (:body resp))))))
    (catch Exception e
      (warn "Sync error:" (.getMessage e)))))


(defn start! [opts]
  ;; println goes to stdout so the spec's log-file poll can detect startup.
  (println "Executor sync loop starting")
  (info "Executor sync loop starting, server:" (:server-url opts)
        "token-prefix:" (subs (or (:token opts) "") 0 (min 8 (count (or (:token opts) "")))))
  (loop []
    (do-sync! opts)
    (Thread/sleep 2000)
    (recur)))
