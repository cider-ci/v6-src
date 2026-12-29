(ns cider-ci.server.db.migrations.migrations
  (:require
    [next.jdbc :as jdbc]
    [cider-ci.server.db.core :as db]
    [clj-yaml.core :as yaml]
    [cider-ci.server.db.migrations.repair-ssh-signatures :as repair-ssh-signatures]
    [cider-ci.server.db.migrations.utils :refer [exec-resource-sql!]]
    [clojure.pprint :refer [pprint]]
    [clojure.java.io :as io]
    [clojure.tools.cli :as cli :refer [parse-opts]]
    [environ.core :refer [env]]
    [taoensso.timbre :refer [debug info warn error]]
    ))


(def migrations
  (sorted-map
    0 {:up (partial exec-resource-sql! "migrations/00000_up.sql")
       :down (partial exec-resource-sql! "migrations/00000_down.sql") }
    1 {:up (partial exec-resource-sql! "migrations/00001_settings_up.sql")
       :down (partial exec-resource-sql! "migrations/00001_settings_down.sql")}
    2 {:up (partial exec-resource-sql! "migrations/00002_users_up.sql")
       :down (partial exec-resource-sql! "migrations/00002_users_down.sql")}
    10 {:up (partial exec-resource-sql! "migrations/00010_git_up.sql")
        :down (partial exec-resource-sql! "migrations/00010_git_down.sql")}
    11 {:up (partial exec-resource-sql! "migrations/00011_gpg_up.sql")
        :down (partial exec-resource-sql! "migrations/00011_gpg_down.sql")}
    12 {:up (partial exec-resource-sql! "migrations/00012_jobs_up.sql")
        :down (partial exec-resource-sql! "migrations/00012_jobs_down.sql")}
    13 {:up (partial exec-resource-sql! "migrations/00013_tasks_up.sql")
        :down (partial exec-resource-sql! "migrations/00013_tasks_down.sql")}
    14 {:up (partial exec-resource-sql! "migrations/00014_trials_up.sql")
        :down (partial exec-resource-sql! "migrations/00014_trials_down.sql")}
    15 {:up (partial exec-resource-sql! "migrations/00015_executors_up.sql")
        :down (partial exec-resource-sql! "migrations/00015_executors_down.sql")}
    16 {:up (partial exec-resource-sql! "migrations/00016_trial_attachments_up.sql")
        :down (partial exec-resource-sql! "migrations/00016_trial_attachments_down.sql")}
    17 {:up (partial exec-resource-sql! "migrations/00017_jobs_unique_key_up.sql")
        :down (partial exec-resource-sql! "migrations/00017_jobs_unique_key_down.sql")}
    18 {:up (partial exec-resource-sql! "migrations/00018_pgcrypto_up.sql")
        :down (partial exec-resource-sql! "migrations/00018_pgcrypto_down.sql")}
    19 {:up (partial exec-resource-sql! "migrations/00019_trial_attachments_cascade_up.sql")
        :down (partial exec-resource-sql! "migrations/00019_trial_attachments_cascade_down.sql")}
    20 {:up (partial exec-resource-sql! "migrations/00020_tree_attachments_up.sql")
        :down (partial exec-resource-sql! "migrations/00020_tree_attachments_down.sql")}
    21 {:up (partial exec-resource-sql! "migrations/00021_lowercase_traits_up.sql")
        :down (partial exec-resource-sql! "migrations/00021_lowercase_traits_down.sql")}
    22 {:up (partial exec-resource-sql! "migrations/00022_settings_dispatch_timeout_up.sql")
        :down (partial exec-resource-sql! "migrations/00022_settings_dispatch_timeout_down.sql")}
    23 {:up (partial exec-resource-sql! "migrations/00023_settings_commit_age_default_up.sql")
        :down (partial exec-resource-sql! "migrations/00023_settings_commit_age_default_down.sql")}
    24 {:up (partial exec-resource-sql! "migrations/00024_remote_fetch_interval_default_up.sql")
        :down (partial exec-resource-sql! "migrations/00024_remote_fetch_interval_default_down.sql")}
    25 {:up (partial exec-resource-sql! "migrations/00025_jobs_priority_up.sql")
        :down (partial exec-resource-sql! "migrations/00025_jobs_priority_down.sql")}
    26 {:up (partial exec-resource-sql! "migrations/00026_pending_branch_triggers_up.sql")
        :down (partial exec-resource-sql! "migrations/00026_pending_branch_triggers_down.sql")}
    27 {:up (partial exec-resource-sql! "migrations/00027_commit_submodule_resolutions_up.sql")
        :down (partial exec-resource-sql! "migrations/00027_commit_submodule_resolutions_down.sql")}
    28 {:up (partial exec-resource-sql! "migrations/00028_trials_active_executor_index_up.sql")
        :down (partial exec-resource-sql! "migrations/00028_trials_active_executor_index_down.sql")}
    29 {:up (partial exec-resource-sql! "migrations/00029_executors_accepted_repositories_up.sql")
        :down (partial exec-resource-sql! "migrations/00029_executors_accepted_repositories_down.sql")}
    30 {:up (partial exec-resource-sql! "migrations/00030_executors_accepted_repositories_branches_up.sql")
        :down (partial exec-resource-sql! "migrations/00030_executors_accepted_repositories_branches_down.sql")}
    31 {:up (partial exec-resource-sql! "migrations/00031_executors_accepted_jobs_up.sql")
        :down (partial exec-resource-sql! "migrations/00031_executors_accepted_jobs_down.sql")}
    32 {:up (partial exec-resource-sql! "migrations/00032_job_status_pushes_up.sql")
        :down (partial exec-resource-sql! "migrations/00032_job_status_pushes_down.sql")}
    33 {:up (partial exec-resource-sql! "migrations/00033_github_sign_in_up.sql")
        :down (partial exec-resource-sql! "migrations/00033_github_sign_in_down.sql")}
    34 {:up (partial exec-resource-sql! "migrations/00034_executors_accepted_gpg_keys_up.sql")
        :down (partial exec-resource-sql! "migrations/00034_executors_accepted_gpg_keys_down.sql")}
    35 {:up (partial exec-resource-sql! "migrations/00035_user_images_up.sql")
        :down (partial exec-resource-sql! "migrations/00035_user_images_down.sql")}
    36 {:up (partial exec-resource-sql! "migrations/00036_jobs_finished_at_up.sql")
        :down (partial exec-resource-sql! "migrations/00036_jobs_finished_at_down.sql")}
    37 {:up (partial exec-resource-sql! "migrations/00037_commit_depths_up.sql")
        :down (partial exec-resource-sql! "migrations/00037_commit_depths_down.sql")}
    38 {:up (partial exec-resource-sql! "migrations/00038_status_push_attempts_up.sql")
        :down (partial exec-resource-sql! "migrations/00038_status_push_attempts_down.sql")}
    39 {:up (partial exec-resource-sql! "migrations/00039_branch_trigger_defaults_up.sql")
        :down (partial exec-resource-sql! "migrations/00039_branch_trigger_defaults_down.sql")}
    40 {:up (partial exec-resource-sql! "migrations/00040_github_status_context_up.sql")
        :down (partial exec-resource-sql! "migrations/00040_github_status_context_down.sql")}
    41 {:up (partial exec-resource-sql! "migrations/00041_status_push_repost_up.sql")
        :down (partial exec-resource-sql! "migrations/00041_status_push_repost_down.sql")}
    42 {:up (partial exec-resource-sql! "migrations/00042_jobs_abort_reason_up.sql")
        :down (partial exec-resource-sql! "migrations/00042_jobs_abort_reason_down.sql")}
    43 {:up (partial exec-resource-sql! "migrations/00043_branches_current_commit_idx_up.sql")
        :down (partial exec-resource-sql! "migrations/00043_branches_current_commit_idx_down.sql")}
    44 {:up (partial exec-resource-sql! "migrations/00044_trials_pending_idx_up.sql")
        :down (partial exec-resource-sql! "migrations/00044_trials_pending_idx_down.sql")}
    45 {:up (partial exec-resource-sql! "migrations/00045_api_tokens_up.sql")
        :down (partial exec-resource-sql! "migrations/00045_api_tokens_down.sql")}
    46 {:up (partial exec-resource-sql! "migrations/00046_project_id_slug_up.sql")
        :down (partial exec-resource-sql! "migrations/00046_project_id_slug_down.sql")}
    47 {:up (partial exec-resource-sql! "migrations/00047_exclusive_global_resources_up.sql")
        :down (partial exec-resource-sql! "migrations/00047_exclusive_global_resources_down.sql")}
    48 {:up (fn [ds]
              (exec-resource-sql! "migrations/00048_ssh_signing_keys_up.sql" ds)
              (repair-ssh-signatures/repair! ds))
        :down (partial exec-resource-sql! "migrations/00048_ssh_signing_keys_down.sql")}
    49 {:up (partial exec-resource-sql! "migrations/00049_finish_aborting_jobs_up.sql")
        :down (partial exec-resource-sql! "migrations/00049_finish_aborting_jobs_down.sql")}
    ))

(defn available []
  (-> migrations keys
      (->> (into (sorted-set)))))
