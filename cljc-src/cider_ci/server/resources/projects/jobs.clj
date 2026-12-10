(ns cider-ci.server.resources.projects.jobs
  (:require
    [cider-ci.server.db.core :refer [get-ds]]
    [cider-ci.server.jobs.abort :as abort]
    [cider-ci.server.jobs.auto-trigger :as auto-trigger]
    [cider-ci.server.jobs.decompose :as decompose]
    [cider-ci.server.jobs.dependencies :as dependencies]
    [cider-ci.server.jobs.generate :as generate]
    [cider-ci.server.projects.repositories.project-configuration.direct :as config]
    [cider-ci.server.projects.repositories.shared :as shared]
    [cider-ci.utils.cron :as cron]
    [clojure.string :as str]
    [honey.sql :refer [format] :rename {format sql-format}]
    [honey.sql.helpers :as sql]
    [next.jdbc :as jdbc]
    [next.jdbc.sql :as jdbc-sql]
    [taoensso.timbre :refer [warn]])
  (:import [org.eclipse.jgit.revwalk RevWalk]))

(defn- full-job-configs [repo commit-id]
  (try
    (let [cfg      (config/build repo commit-id)
          jobs-map (or (:jobs cfg) {})]
      (->> jobs-map
           (map (fn [[k v]]
                  {:key       (name k)
                   :name      (or (:name v) (name k))
                   :full-spec v}))
           vec))
    (catch clojure.lang.ExceptionInfo e
      (if (= 404 (:status (ex-data e)))
        []
        (throw e)))))

(defn- cron-info
  "The English description of a cron entry's expression, or the error of an
   invalid one (the cron-trigger ignores such entries)."
  [value]
  (try
    {:description (str (cron/describe value) " UTC")}
    (catch clojure.lang.ExceptionInfo e
      {:error (ex-message e)})))

(defn- annotate-job [job-entry created-by-key repo commit-id]
  (let [key-str       (:key job-entry)
        depends-on    (:depends_on (:full-spec job-entry))
        has-instance? (contains? created-by-key key-str)
        unmet-deps    (when (and (not has-instance?) depends-on)
                        (dependencies/unmet (get-ds) repo commit-id (:full-spec job-entry) created-by-key))
        runnable?     (and (not has-instance?) (empty? unmet-deps))
        dep-job-keys  (->> depends-on
                           vals
                           (filter #(= "job" (:type %)))
                           (keep :job_key)
                           (map name)
                           vec)
        ;; Full dependency / trigger entries for the dependency graph (edge
        ;; labels and submodule-qualified source nodes, as in the legacy UI).
        entries       (fn [m kind]
                        (->> m
                             (map (fn [[entry-name d]]
                                    (let [type (some-> (:type d) name)]
                                      (cond-> {:name      (name entry-name)
                                               :kind      kind
                                               :type      type
                                               :job_key   (some-> (:job_key d) name)
                                               :submodule (mapv name (or (:submodule d) []))
                                               :states    (mapv name (or (:states d) []))
                                               :include_match (:include_match d)
                                               :exclude_match (:exclude_match d)
                                               :branch_include_match (:branch_include_match d)
                                               :branch_exclude_match (:branch_exclude_match d)
                                               :rerun     (boolean (:rerun d))
                                               :value     (:value d)}
                                        (= "cron" type) (merge (cron-info (:value d)))))))
                             vec))]
    {:key          key-str
     :name         (:name job-entry)
     :runnable     runnable?
     :has_instance has-instance?
     :unmet_deps   (or unmet-deps [])
     :dep_job_keys dep-job-keys
     :depends_on   (entries depends-on "dependency")
     :run_when     (entries (:run_when (:full-spec job-entry)) "trigger")}))

(defn- available-jobs
  "The jobs of the commit's configuration, by key: the configuration is a map,
   its order says nothing."
  [repo commit-id created]
  (let [created-by-key (into {} (map (fn [j] [(:key j) j]) created))]
    (->> (full-job-configs repo commit-id)
         (sort-by :key)
         (map #(annotate-job % created-by-key repo commit-id)))))

(defn- created-jobs [project-id commit-id]
  (->> (-> (sql/select :id :key :name :state :created_at :priority)
           (sql/from :jobs)
           (sql/where [:= :project_id project-id])
           (sql/where [:= :commit_id commit-id])
           (sql/order-by [:created_at :desc])
           sql-format)
       (jdbc-sql/query (get-ds))))

(defn- create-job [repo project-id commit-id body user]
  (let [job-key (:key body)]
    (when-not (seq job-key)
      {:status 400 :body "Missing job key"})
    (let [all-configs (full-job-configs repo commit-id)
          job-entry   (some #(when (= (:key %) job-key) %) all-configs)]
      (if-not job-entry
        {:status 404 :body "Job not found in configuration"}
        (let [created-by (:id user)
              full-spec  (generate/expand project-id commit-id (:full-spec job-entry))
              task-specs (decompose/decompose full-spec)
              job-state  (auto-trigger/initial-job-state task-specs)
              new-job-id (java.util.UUID/randomUUID)]
          ;; Ensure the commit row exists with tree_id so tree attachments work.
          ;; Done outside the job transaction to avoid deadlock with the fetch daemon.
          (when-let [oid (.resolve repo (str commit-id "^{commit}"))]
            (let [tree-id (.. (RevWalk. repo) (parseCommit oid) getTree getName)]
              (jdbc/execute-one! (get-ds)
                ["INSERT INTO commits (id, tree_id) VALUES (?, ?)
                  ON CONFLICT (id) DO UPDATE SET tree_id = EXCLUDED.tree_id
                  WHERE commits.tree_id IS NULL"
                 commit-id tree-id])))
          (try
            (jdbc/with-transaction [tx (get-ds)]
              (jdbc/execute-one! tx
                (-> (sql/insert-into :jobs)
                    (sql/values [{:id          new-job-id
                                  :project_id  project-id
                                  :commit_id   commit-id
                                  :jobs/key    job-key
                                  :jobs/name   (:name job-entry)
                                  :state       job-state
                                  :spec        [:lift full-spec]
                                  :priority    (auto-trigger/spec-priority full-spec)
                                  :finished_at (when (= job-state "passed") [:raw "now()"])
                                  :created_by  created-by}])
                    sql-format))
              (doseq [task-spec task-specs]
                (let [new-task-id (java.util.UUID/randomUUID)]
                  ;; Shared with the auto-trigger: also sets traits + load, so
                  ;; UI-triggered tasks are trait-gated like auto-triggered ones.
                  (auto-trigger/insert-task! tx new-job-id new-task-id task-spec)
                  (let [eager    (or (:eager_trials task-spec) 1)
                        max-t    (or (:max_trials task-spec) 2)
                        n-trials (max 1 (min eager max-t))]
                    (doseq [_ (range n-trials)]
                      (jdbc/execute-one! tx
                        (-> (sql/insert-into :trials)
                            (sql/values [{:task_id new-task-id
                                          :state   "pending"}])
                            sql-format)))))))
            {:status 201 :body {:id    new-job-id
                                :key   job-key
                                :name  (:name job-entry)
                                :state job-state}}
            (catch org.postgresql.util.PSQLException e
              (if (= "23505" (.getSQLState e))
                {:status 409 :body "A job with this key already exists for this commit"}
                (throw e)))))))))

(defn- get-trials-for-task [task-id]
  (jdbc-sql/query (get-ds)
    (-> (sql/select :id :state :created_at :dispatched_at :started_at :finished_at :error :result)
        (sql/from :trials)
        (sql/where [:= :task_id task-id])
        (sql/order-by [:created_at :asc])
        sql-format)))

(defn- commit-signature
  "Whether the job's commit is signed and by which trusted key: executors
   with accepted GPG keys only run commits verified by one of them."
  [commit-id]
  (first (jdbc-sql/query (get-ds)
           ["SELECT (c.signature IS NOT NULL) AS is_signed, c.signature_fingerprint,
                    gk.name AS signing_key_name,
                    u.id AS signing_key_user_id,
                    u.name AS signing_key_user_name,
                    COALESCE(u.login, u.github_login) AS signing_key_user_login
             FROM commits c
             LEFT JOIN gpg_keys gk ON gk.fingerprint = c.signature_fingerprint
             LEFT JOIN users u ON u.id = gk.user_id
             WHERE c.id = ?" commit-id])))

(defn- get-job-with-tasks [project-id job-id]
  (when-let [job (first (jdbc-sql/query (get-ds)
                          (-> (sql/select :*)
                              (sql/from :jobs)
                              (sql/where [:= :id (java.util.UUID/fromString job-id)])
                              (sql/where [:= :project_id project-id])
                              sql-format)))]
    (let [tasks (mapv (fn [t]
                        (assoc t :trials (get-trials-for-task (:id t))))
                      (jdbc-sql/query (get-ds)
                        (-> (sql/select :id :name :state :created_at :spec)
                            (sql/from :tasks)
                            (sql/where [:= :job_id (:id job)])
                            (sql/order-by [:name :asc])
                            sql-format)))]
      (assoc job
             :tasks tasks
             :commit_signature (commit-signature (:commit_id job))
             :status_push (first (jdbc-sql/query (get-ds)
                                   ["SELECT github_state, posted_at, last_error, last_error_at,
                                            attempts, next_attempt_at
                                     FROM job_status_pushes WHERE job_id = ?" (:id job)]))))))

(defn- resource-holders
  "The active trials holding one of the task's exclusive global resources:
   what a pending task with such resources is waiting for."
  [task-id]
  (jdbc/execute! (get-ds)
    ["SELECT at.id AS trial_id, at.state, atk.name AS task_name, j.key AS job_key, j.id AS job_id,
            j.project_id, j.commit_id,
            array_to_string(ARRAY(SELECT unnest(atk.exclusive_global_resources)
                                  INTERSECT SELECT unnest(tsk.exclusive_global_resources)), ', ') AS resources
      FROM tasks tsk
      JOIN tasks atk ON atk.exclusive_global_resources && tsk.exclusive_global_resources AND atk.id <> tsk.id
      JOIN trials at ON at.task_id = atk.id AND at.state IN ('dispatching', 'executing')
      JOIN jobs j ON j.id = atk.job_id
      WHERE tsk.id = ?" task-id]
    {:builder-fn next.jdbc.result-set/as-unqualified-lower-maps}))

(defn- get-task-with-trials [project-id job-id task-id]
  (when-let [task (first (jdbc-sql/query (get-ds)
                           (-> (sql/select :t.id :t.name :t.state :t.spec :t.created_at :j.commit_id
                                           [[:array_to_json :t.exclusive_global_resources] :exclusive_global_resources])
                               (sql/from [:tasks :t])
                               (sql/join [:jobs :j] [:= :j.id :t.job_id])
                               (sql/where [:= :t.id (java.util.UUID/fromString task-id)])
                               (sql/where [:= :t.job_id (java.util.UUID/fromString job-id)])
                               (sql/where [:= :j.project_id project-id])
                               sql-format)))]
    (assoc task
           :trials (get-trials-for-task (:id task))
           :resource_holders (when (= "pending" (:state task)) (resource-holders (:id task)))
           :commit_signature (commit-signature (:commit_id task)))))


(defn- abort-all-jobs!
  "Every unfinished job of the commit (not only those a state filter shows):
   pending trials aborted, running ones aborting and killed by their
   executor at its next sync."
  [project-id commit-id user]
  (let [reason (str "aborted by " (or (:login user) (:github_login user) "a user")
                    " with all jobs of the commit")
        jobs   (jdbc/with-transaction [tx (get-ds)]
                 (let [jobs (jdbc/execute! tx
                              ["SELECT id FROM jobs WHERE project_id = ? AND commit_id = ?
                                AND state NOT IN ('passed', 'failed', 'defective', 'aborted', 'aborting')"
                               project-id commit-id]
                              {:builder-fn next.jdbc.result-set/as-unqualified-lower-maps})]
                   (doseq [{:keys [id]} jobs]
                     (abort/abort-job! tx id :reason reason))
                   jobs))]
    {:status 200 :body {:jobs (count jobs)}}))

(defn- abort-job! [project-id job-id]
  (let [job-uuid (java.util.UUID/fromString job-id)]
    (when-not (first (jdbc-sql/query (get-ds)
                       (-> (sql/select :id)
                           (sql/from :jobs)
                           (sql/where [:= :id job-uuid])
                           (sql/where [:= :project_id project-id])
                           sql-format)))
      (throw (ex-info "Job not found" {:status 404})))
    (jdbc/with-transaction [tx (get-ds)]
      (abort/abort-job! tx job-uuid))
    {:status 200 :body {:status "aborting"}}))


(defn- retry-job! [project-id job-id]
  (let [job-uuid (java.util.UUID/fromString job-id)]
    (when-not (first (jdbc-sql/query (get-ds)
                       (-> (sql/select :id)
                           (sql/from :jobs)
                           (sql/where [:= :id job-uuid])
                           (sql/where [:= :project_id project-id])
                           sql-format)))
      (throw (ex-info "Job not found" {:status 404})))
    (jdbc/with-transaction [tx (get-ds)]
      ;; Add a new pending trial for each task that hasn't passed and isn't already
      ;; pending or actively executing. Existing trial history is preserved.
      (jdbc/execute! tx
        ["INSERT INTO trials (task_id, state)
          SELECT id, 'pending' FROM tasks
          WHERE job_id = ?
            AND state IN ('failed', 'defective', 'aborted')"
         job-uuid])
      (jdbc/execute! tx
        ["UPDATE tasks SET state = 'pending', updated_at = now()
          WHERE job_id = ? AND state IN ('failed', 'defective', 'aborted')"
         job-uuid])
      (jdbc/execute-one! tx
        ["UPDATE jobs SET state = 'executing', finished_at = NULL, updated_at = now()
          WHERE id = ? AND state IN ('failed', 'defective', 'aborted')"
         job-uuid]))
    {:status 200 :body {:status "retrying"}}))


(defn- retry-task! [project-id job-id task-id]
  (let [task-uuid (java.util.UUID/fromString task-id)
        job-uuid  (java.util.UUID/fromString job-id)]
    (when-not (first (jdbc-sql/query (get-ds)
                       (-> (sql/select :id)
                           (sql/from :tasks)
                           (sql/where [:= :id task-uuid])
                           (sql/where [:= :job_id job-uuid])
                           sql-format)))
      (throw (ex-info "Task not found" {:status 404})))
    (jdbc/with-transaction [tx (get-ds)]
      (jdbc/execute-one! tx
        (-> (sql/insert-into :trials)
            (sql/values [{:task_id task-uuid :state "pending"}])
            sql-format))
      (jdbc/execute-one! tx
        ["UPDATE tasks SET state = 'pending', updated_at = now()
          WHERE id = ? AND state NOT IN ('pending', 'passed')"
         task-uuid])
      (jdbc/execute-one! tx
        ["UPDATE jobs SET state = 'executing', finished_at = NULL, updated_at = now()
          WHERE id = ? AND state IN ('failed', 'defective', 'aborted')"
         job-uuid]))
    {:status 200 :body {:status "retrying"}}))


(defn- set-job-priority!
  "Run-time override of the job's priority (from the configuration or the
  default 0). Only pending trials are affected: the dispatcher orders by it."
  [project-id job-id body]
  (let [p (:priority body)
        p (cond (integer? p) p
                (number? p)  (Math/round (double p))
                (string? p)  (parse-long (str/trim p))
                :else        nil)]
    (if (nil? p)
      {:status 422 :body "priority must be an integer"}
      (let [result (jdbc/execute-one! (get-ds)
                     ["UPDATE jobs SET priority = ?, updated_at = now()
                       WHERE id = ? AND project_id = ?"
                      (int p) (java.util.UUID/fromString job-id) project-id])]
        (if (= 1 (:next.jdbc/update-count result))
          {:status 200 :body {:priority (int p)}}
          {:status 404 :body "Job not found"})))))


(defn handler [{{{:keys [project-id commit-id job-id task-id]} :path-params} :route
                route-name    :route-name
                request-method :request-method
                body           :body
                user           :user}]
  (case route-name
    :project-job
    (case request-method
      :get (if-let [result (get-job-with-tasks project-id job-id)]
             {:status 200 :body result}
             {:status 404 :body "Job not found"})
      {:status 405 :body "Method not allowed"})

    :project-job-task
    (case request-method
      :get (if-let [result (get-task-with-trials project-id job-id task-id)]
             {:status 200 :body result}
             {:status 404 :body "Task not found"})
      {:status 405 :body "Method not allowed"})

    :project-job-abort
    (case request-method
      :post (abort-job! project-id job-id)
      {:status 405 :body "Method not allowed"})

    :project-job-retry
    (case request-method
      :post (retry-job! project-id job-id)
      {:status 405 :body "Method not allowed"})

    :project-job-priority
    (case request-method
      :post (set-job-priority! project-id job-id body)
      {:status 405 :body "Method not allowed"})

    :project-job-task-retry
    (case request-method
      :post (retry-task! project-id job-id task-id)
      {:status 405 :body "Method not allowed"})

    :project-jobs-abort-all
    (case request-method
      :post (abort-all-jobs! project-id commit-id user)
      {:status 405 :body "Method not allowed"})

    :project-jobs
    (with-open [repo (shared/file-repository (shared/path {:project-id project-id}))]
      (try
        (case request-method
          :get  (let [created (created-jobs project-id commit-id)]
                  {:status 200
                   :body   {:available (available-jobs repo commit-id created)
                            :created   created}})
          :post (create-job repo project-id commit-id body user)
          {:status 405 :body "Method not allowed"})
        ;; A full SHA always "resolves" in JGit; reading it throws when the
        ;; commit has not been fetched yet. That is a 404, not a 500.
        (catch org.eclipse.jgit.errors.MissingObjectException _
          {:status 404 :body (str "Commit " commit-id " not (yet) present in the repository")})))

    {:status 500 :body "Unresolved route"}))
