(ns cider-ci.server.routing-resolver
  (:require
    [cider-ci.server.resources.admin.executors :as admin-executors]
    [cider-ci.server.resources.admin.gpg-keys :as admin-gpg-keys]
    [cider-ci.server.resources.admin.settings :as admin-settings]
    [cider-ci.server.resources.init.page :as init]
    [cider-ci.server.resources.commits.main :as commits]
    [cider-ci.server.resources.jobs.main :as jobs-dashboard]
    [cider-ci.server.resources.scheduled.main :as scheduled]
    [cider-ci.server.resources.projects.blob :as project-blob]
    [cider-ci.server.resources.projects.branch :as project-branch]
    [cider-ci.server.resources.projects.commit :as project-commit]
    [cider-ci.server.resources.projects.configuration :as project-configuration]
    [cider-ci.server.resources.projects.jobs :as project-jobs]
    [cider-ci.server.resources.projects.main :as projects]
    [cider-ci.server.resources.projects.project :as project]
    [cider-ci.server.resources.root :as root]
    [cider-ci.server.resources.sign-in.page :as sign-in]
    [cider-ci.server.resources.ssh-signing-keys :as ssh-signing-keys]
    [cider-ci.server.resources.users.main :as users]
    [cider-ci.server.resources.users.user.email-addresses :as user-email-addresses]
    [cider-ci.server.resources.users.user.api-tokens :as user-api-tokens]
    [cider-ci.server.resources.users.user.gpg-keys :as user-gpg-keys]
    [cider-ci.server.resources.users.user.main :as user]
    [cider-ci.server.resources.trials :as trials]
    [cider-ci.server.resources.users.user.password :as user-password]
    [cider-ci.server.routes :as routes]
    [taoensso.timbre :refer [debug info warn error spy]]
    ))

(def route-page-table
  {:admin-settings      admin-settings/components
   :admin-settings-edit admin-settings/components
   :executors       admin-executors/components
   :executor-new    admin-executors/components
   :executor-edit   admin-executors/components
   :executor-detail admin-executors/components
   :admin-gpg-key  admin-gpg-keys/components
   :admin-gpg-keys admin-gpg-keys/components
   :root root/components
   :init init/components
   :commits commits/components
   :jobs    jobs-dashboard/components
   :scheduled scheduled/components
   :project      project/components
   :project-new  project/components
   :project-edit project/components
   :project-blob project-blob/components
   :project-branch project-branch/components
   :project-commit project-commit/components
   :project-commit-configuration project-configuration/components
   :project-jobs      project-jobs/components
   :project-jobs-graph project-jobs/components
   :project-job       project-jobs/components
   :project-job-task  project-jobs/components
   :trial        trials/components
   :projects projects/components
   :sign-in sign-in/components
   :users    users/components
   :user-new user/components
   :user     user/components
   :user-edit user/components
   :user-email-addresses user-email-addresses/components
   :user-api-token  user-api-tokens/components
   :user-api-tokens user-api-tokens/components
   :user-gpg-key  user-gpg-keys/components
   :user-gpg-keys user-gpg-keys/components
   :user-ssh-signing-keys  ssh-signing-keys/components
   :user-ssh-signing-key   ssh-signing-keys/components
   :admin-ssh-signing-keys ssh-signing-keys/components
   :admin-ssh-signing-key  ssh-signing-keys/components
   :user-password user-password/components})
