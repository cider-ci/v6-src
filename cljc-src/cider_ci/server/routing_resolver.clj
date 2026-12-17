(ns cider-ci.server.routing-resolver
  (:require
    [cider-ci.server.resources.users.user.api-tokens :as user-api-tokens]
    [cider-ci.server.resources.admin.executors :as admin-executors]
    [cider-ci.server.resources.admin.gpg-keys :as admin-gpg-keys]
    [cider-ci.server.resources.admin.settings :as admin-settings]
    [cider-ci.server.resources.avatars :as avatars]
    [cider-ci.server.resources.commits.main :as commits]
    [cider-ci.server.resources.jobs.main :as jobs-dashboard]
    [cider-ci.server.resources.scheduled.main :as scheduled]
    [cider-ci.server.executors.handler :as executors]
    [cider-ci.server.github-sign-in.main :as github-sign-in]
    [cider-ci.server.resources.init.http :as init]
    [cider-ci.server.resources.projects.blob :as project-blob]
    [cider-ci.server.resources.projects.branch :as project-branch]
    [cider-ci.server.resources.projects.commit :as project-commit]
    [cider-ci.server.resources.projects.configuration :as project-configuration]
    [cider-ci.server.resources.projects.fetch :as project-fetch]
    [cider-ci.server.resources.projects.status-pushes :as project-status-pushes]
    [cider-ci.server.resources.projects.push-notification :as project-push-notification]
    [cider-ci.server.projects.repositories.http-backend :as project-git]
    [cider-ci.server.resources.projects.jobs :as project-jobs]
    [cider-ci.server.resources.projects.main :as projects]
    [cider-ci.server.resources.projects.project :as project]
    [cider-ci.server.resources.sign-in.password-authentication :as password-authentication]
    [cider-ci.server.resources.sign-out :as sign-out]
    [cider-ci.server.resources.ssh-signing-keys :as ssh-signing-keys]
    [cider-ci.server.resources.trials :as trials]
    [cider-ci.server.resources.users.main :as users]
    [cider-ci.server.resources.users.user.email-addresses :as user-email-addresses]
    [cider-ci.server.resources.users.user.gpg-keys :as user-gpg-keys]
    [cider-ci.server.resources.users.user.main :as user]
    [cider-ci.server.resources.users.user.password :as user-password]
    [cider-ci.server.routes :as routes]
    [taoensso.timbre :refer [debug info warn error spy]]
    ))

(def route-resource-table
  {:admin-settings            #'admin-settings/handler
   :executors                 #'admin-executors/handler
   :executor-new              #'admin-executors/handler
   :executor-detail           #'admin-executors/handler
   :executor-edit             #'admin-executors/handler
   :admin-gpg-key             #'admin-gpg-keys/handler
   :admin-gpg-keys            #'admin-gpg-keys/handler
   :avatar-by-email           #'avatars/handler
   :user-avatar               #'avatars/handler
   :executor-sync                  #'executors/handler
   :executor-trial                 #'executors/handler
   :executor-trial-git-proxies     #'executors/handler
   :executor-trial-attachment      #'executors/handler
   :executor-trial-tree-attachment #'executors/handler
   :trial                          #'trials/handler
   :trial-attachment               #'trials/handler
   :tree-attachment                #'trials/handler
   :init                      #'init/handler
   :commits                   #'commits/handler
   :jobs                      #'jobs-dashboard/handler
   :scheduled                 #'scheduled/handler
   :project  #'project/handler
   :project-blob #'project-blob/handler
   :project-branch #'project-branch/handler
   :project-commit #'project-commit/handler
   :project-commit-submodules #'project-commit/handler
   :project-commit-configuration #'project-configuration/handler
   :project-fetch #'project-fetch/handler
   :project-push-statuses #'project-status-pushes/handler
   :project-branch-push-statuses #'project-status-pushes/handler
   :admin-settings-push-statuses #'admin-settings/handler
   :project-push-notification #'project-push-notification/handler
   :project-push-notification-legacy #'project-push-notification/handler
   :project-git   #'project-git/http-handler
   :project-jobs-abort-all #'project-jobs/handler
   :project-jobs            #'project-jobs/handler
   :project-job             #'project-jobs/handler
   :project-job-abort       #'project-jobs/handler
   :project-job-retry       #'project-jobs/handler
   :project-job-priority    #'project-jobs/handler
   :project-job-task        #'project-jobs/handler
   :project-job-task-retry  #'project-jobs/handler
   :projects #'projects/handler
   :sign-in-authenticate-password #'password-authentication/handler
   :sign-in-github          #'github-sign-in/handler
   :sign-in-github-callback #'github-sign-in/handler
   :sign-out #'sign-out/handler
   :users    #'users/handler
   :user-new #'users/handler
   :user     #'user/handler
   :user-edit #'user/handler
   :user-email-address #'user-email-addresses/handler
   :user-email-addresses #'user-email-addresses/handler
   :user-gpg-key  #'user-gpg-keys/handler
   :user-api-tokens #'user-api-tokens/handler
   :user-api-token #'user-api-tokens/handler
   :user-gpg-keys #'user-gpg-keys/handler
   :user-ssh-signing-keys  #'ssh-signing-keys/handler
   :user-ssh-signing-key   #'ssh-signing-keys/handler
   :admin-ssh-signing-keys #'ssh-signing-keys/handler
   :admin-ssh-signing-key  #'ssh-signing-keys/handler
   :user-password #'user-password/handler})

(defn route-resolve [handler {uri :uri :as request}]
  (if-let [route (routes/route uri)]
    (let [{{route-name :name} :data} route]
      (debug "matched route " uri " -> " route)
      (handler (-> request
                   (assoc
                     :route route
                     :route-name route-name
                     :route-handler (route-resource-table route-name))
                   (update-in [:params] #(merge {} % (:path-params route))))))
    (do (warn "unresolved route for " uri)
        (handler request))))

(defn wrap [handler]
  (fn [request]
    (route-resolve handler request)))

