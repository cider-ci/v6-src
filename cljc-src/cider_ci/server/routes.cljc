(ns cider-ci.server.routes
  (:require
   #?(:cljs [cider-ci.server.html.history-navigation :as navigation :refer []])
   [reitit.core :as reitit]
   [taoensso.timbre :refer [debug info warn error]]
   [cider-ci.utils.query-params :as query-params]
   [cuerdas.core :as string :refer []]
   [taoensso.timbre :refer [debug info warn error spy]]))

(def projects
  ["/projects"
   ["/" {:name :projects
         :auth-http-safe #{:user}
         :auth-http-unsafe #{:admin}}]
   ["/new" {:name :project-new
            :auth-http-safe #{:admin}}]
   ["/:project-id"
    ["" {:name :project
         :auth-http-safe #{:user}
         :auth-http-unsafe #{:admin}}]
    ["/edit" {:name :project-edit
              :auth-http-safe #{:admin}}]
    ["/fetch" {:name :project-fetch
               :auth-http-unsafe #{:admin}}]
    ["/push-statuses" {:name :project-push-statuses
                       :auth-http-unsafe #{:admin}}]
    ["/push-statuses/*branch-name" {:name :project-branch-push-statuses
                                    :auth-http-unsafe #{:admin}}]
    ["/git/*repository-path" {:name             :project-git
                              :bypass-spa        true
                              :auth-http-safe    #{:public}
                              :auth-http-unsafe  #{:public}}]
    ["/commits/:commit-id"
     ["" {:name :project-commit
          :auth-http-safe #{:user}}]
     ["/configuration" {:name :project-commit-configuration
                        :auth-http-safe #{:user}}]
     ["/submodules" {:name             :project-commit-submodules
                     :auth-http-safe   #{:user}
                     :auth-http-unsafe #{:user}}]
     ["/blob/*blob-path" {:name :project-blob
                          :auth-http-safe #{:user}}]
     ["/jobs-abort-all" {:name :project-jobs-abort-all
                         :auth-http-unsafe #{:user}}]
     ["/jobs"
      ["" {:name :project-jobs
           :auth-http-safe #{:user}
           :auth-http-unsafe #{:user}}]
      ["/graph" {:name :project-jobs-graph
                 :auth-http-safe #{:user}}]
      ["/:job-id"
       ["" {:name :project-job
            :auth-http-safe #{:user}}]
       ["/abort" {:name             :project-job-abort
                  :auth-http-unsafe #{:user}}]
       ["/retry" {:name             :project-job-retry
                  :auth-http-unsafe #{:user}}]
       ["/priority" {:name             :project-job-priority
                     :auth-http-unsafe #{:user}}]
       ["/tasks/:task-id"
        ["" {:name :project-job-task
             :auth-http-safe #{:user}}]
        ["/retry" {:name             :project-job-task-retry
                   :auth-http-unsafe #{:user}}]]]]]
    ["/branches/*branch-name" {:name :project-branch
                               :auth-http-safe #{:user}}]]])

(def users
  ["/users"
   ["/" {:name :users
         :auth-http-safe #{:admin}
         :auth-http-unsafe #{:admin}}]
   ["/new" {:name :user-new
            :auth-http-safe #{:admin}}]
   ["/:user-id"
    ["" {:name :user
         :auth-http-safe #{:self :admin}
         :auth-http-unsafe #{:admin}}]
    ["/edit" {:name :user-edit
              :auth-http-safe #{:admin}}]
    ;; the image shown in place of the user's name, see resources.avatars
    ["/avatar" {:name :user-avatar
                :bypass-spa true
                :auth-http-safe #{:user}}]
    ["/password" {:name :user-password
                  :auth-http-unsafe #{:self :admin}}]
    ["/email-addresses"
     ["/" {:name :user-email-addresses
           :auth-http-safe #{:self :admin}
           :auth-http-unsafe #{:admin}}]
     ["/:email-address"
      ["" {:name :user-email-address
           :auth-http-safe #{:self :admin}
           :auth-http-unsafe #{:admin}}]
      ["/primary" {:name :user-email-address-primary
                   :auth-http-unsafe #{:admin}}]]]
    ["/api-tokens"
     ["/" {:name :user-api-tokens
           :auth-http-safe #{:self :admin}
           :auth-http-unsafe #{:self :admin}}]
     ["/:api-token-id" {:name :user-api-token
                        :auth-http-safe #{:self :admin}
                        :auth-http-unsafe #{:self :admin}}]]
    ["/gpg-keys"
     ["/" {:name :user-gpg-keys
           :auth-http-safe #{:self :admin}
           :auth-http-unsafe #{:self}}]
     ["/:gpg-key-id" {:name :user-gpg-key
                      :auth-http-safe #{:self :admin}
                      :auth-http-unsafe #{:self :admin}}]]
    ["/ssh-signing-keys"
     ["/" {:name :user-ssh-signing-keys
           :auth-http-safe #{:self :admin}
           :auth-http-unsafe #{:self}}]
     ["/:ssh-signing-key-id" {:name :user-ssh-signing-key
                              :auth-http-safe #{:self :admin}
                              :auth-http-unsafe #{:self :admin}}]]]])

(def admin
  ["/admin"
   ["/settings"
    ["" {:name             :admin-settings
         :auth-http-safe   #{:admin}
         :auth-http-unsafe #{:admin}}]
    ["/edit" {:name :admin-settings-edit
              :auth-http-safe #{:admin}}]
    ["/push-statuses" {:name :admin-settings-push-statuses
                       :auth-http-unsafe #{:admin}}]]
   ["/gpg-keys"
    ["/" {:name :admin-gpg-keys
          :auth-http-safe #{:admin}
          :auth-http-unsafe #{:admin}}]
    ["/:gpg-key-id" {:name :admin-gpg-key
                     :auth-http-safe #{:admin}
                     :auth-http-unsafe #{:admin}}]]
   ["/ssh-signing-keys"
    ["/" {:name :admin-ssh-signing-keys
          :auth-http-safe #{:admin}
          :auth-http-unsafe #{:admin}}]
    ["/:ssh-signing-key-id" {:name :admin-ssh-signing-key
                             :auth-http-safe #{:admin}
                             :auth-http-unsafe #{:admin}}]]])

(def executors-ui
  ["/executors"
   ["/" {:name :executors
         :auth-http-safe #{:user}
         :auth-http-unsafe #{:admin}}]
   ["/new" {:name :executor-new
            :auth-http-safe #{:admin}}]
   ["/:executor-id"
    ["" {:name :executor-detail
         :auth-http-safe #{:user}
         :auth-http-unsafe #{:admin}}]
    ["/edit" {:name :executor-edit
              :auth-http-safe #{:admin}}]]])

(def executor
  ["/executor"
   ["/sync" {:name             :executor-sync
             :bypass-spa       true
             :auth-http-safe   #{:public}
             :auth-http-unsafe #{:public}}]
   ["/trials/:trial-id"
    ["" {:name             :executor-trial
         :bypass-spa       true
         :auth-http-safe   #{:public}
         :auth-http-unsafe #{:public}}]
    ["/git-proxies" {:name             :executor-trial-git-proxies
                     :bypass-spa       true
                     :auth-http-safe   #{:public}
                     :auth-http-unsafe #{:public}}]
    ["/attachments/*attachment-path" {:name             :executor-trial-attachment
                                      :bypass-spa       true
                                      :auth-http-safe   #{:public}
                                      :auth-http-unsafe #{:public}}]
    ["/tree-attachments/*attachment-path" {:name             :executor-trial-tree-attachment
                                           :bypass-spa       true
                                           :auth-http-safe   #{:public}
                                           :auth-http-unsafe #{:public}}]]])

(def trials
  ["/trials"
   ["/:trial-id"
    ["" {:name           :trial
         :auth-http-safe #{:user}}]
    ["/attachments/*attachment-path"
     {:name           :trial-attachment
      :bypass-spa     true
      :auth-http-safe #{:user}}]]])

(def tree-attachments
  ["/tree-attachments/:tree-id/*attachment-path"
   {:name           :tree-attachment
    :bypass-spa     true
    :auth-http-safe #{:user}}])

(def avatars
  ;; the avatar of whoever owns the email address (md5 of the lower-cased
  ;; address), else an identicon: commit authors and committers
  ["/avatars/by-email/:email-hash"
   {:name :avatar-by-email
    :bypass-spa true
    :auth-http-safe #{:user}}])

(def workspace
  ["/commits"
   ["/" {:name :commits
         :auth-http-safe #{:user}}]])

(def jobs-dashboard
  ["/jobs"
   ["/" {:name :jobs
         :auth-http-safe #{:user}}]])

(def scheduled
  ["/scheduled"
   ["/" {:name :scheduled
         :auth-http-safe #{:user}}]])

(def routes
  [["/" {:name :root
         :auth-http-unsafe #{}
         :auth-http-safe #{:public}}]
   ["/init" {:name :init
             :no-sign-in-page true
             :auth-http-safe #{:public}
             :auth-http-unsafe #{:public}}]
   admin
   avatars
   executor
   executors-ui
   projects
   trials
   tree-attachments
   ["/sign-in" {:auth-http-unsafe #{:public}}
    ["" {:name :sign-in}]
    ["/authenticate/password" {:name :sign-in-authenticate-password}]
    ;; browser redirects to and back from GitHub, see docs/github-sign-in.md
    ["/github" {:bypass-spa true
                :auth-http-safe #{:public}}
     ["" {:name :sign-in-github}]
     ["/callback" {:name :sign-in-github-callback}]]]
   ["/sign-out" {:name :sign-out
                 :auth-http-unsafe #{:public}
                 :auth-http-safe #{:public}}]
   users
   ;; the push webhook: the project id in the path shows on the remote which
   ;; project a hook is for; the token must be that project's
   ["/projects/:project-id/push-notification/:token"
    {:name             :project-push-notification
     :bypass-spa       true
     :auth-http-safe   #{:public}
     :auth-http-unsafe #{:public}}]
   ;; the path before 2026-12-17, still accepted for hooks set up with it
   ["/projects/push-notification/:token"
    {:name             :project-push-notification-legacy
     :bypass-spa       true
     :auth-http-safe   #{:public}
     :auth-http-unsafe #{:public}}]
   workspace
   jobs-dashboard
   scheduled])

(comment (path :user {:user-id "123"})
         (path :user-password {:user-id "123"}))


(defn readable-without-auth?
  "True if this route's page may be read (GET, i.e. http-safe) without being
   signed in: its :auth-http-safe allows :public, or it is the sign-in page,
   or it is a :no-sign-in-page route (e.g. initial setup). Used both server-
   side (to redirect page loads) and client-side (to redirect in-app nav)."
  [route-data]
  (boolean (or (contains? (:auth-http-safe route-data) :public)
               (= :sign-in (:name route-data))
               (:no-sign-in-page route-data))))


(def router (reitit/router routes {:conflicts nil}))

(def routes-flattened (reitit/routes router))


;(reitit/match->path (reitit/match-by-name router :upload {:upload-id 5}))
;(reitit/match-by-path router "/media-service/")

(defn route [path]
  (-> path
      (string/split #"\?")
      first
      (->> (reitit/match-by-path router))))

(defn path
  ([kw]
   (path kw {}))
  ([kw route-params]
   (path kw route-params {}))
  ([kw route-params query-params]
   (when-let [p (reitit/match->path
                 (reitit/match-by-name
                  router kw route-params))]
     (if (seq query-params)
       (str p "?" (query-params/encode query-params))
       p))))

#?(:cljs
   (defn navigate!
     ([url]
      (navigation/navigate! url nil))
     ([url event & {:keys [reload]
                    :or {reload false}}]
      (if reload
        (set! js/window.location url)
        (navigation/navigate! url event)))))


(comment
  (->> [:user-email-addresses {:user-id "123"}]
       spy
       (apply path)
       spy
       (reitit/match-by-path router)
       spy)

  (->> [:user-email-address {:user-id "123"
                             :email-address "12@abc"}]
       spy
       (apply path)
       spy
       ;(reitit/match-by-path router)
       spy)


  (reitit/match-by-name router :users {:user-id "123"}))
