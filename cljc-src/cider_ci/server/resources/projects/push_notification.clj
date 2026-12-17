(ns cider-ci.server.resources.projects.push-notification
  (:require
    [cider-ci.server.projects.repositories.fetch-and-update.shared :refer [fetch-and-update]]
    [cider-ci.server.projects.repositories.sql.repository :refer [get-repository-by-update-notification-token]]
    [cider-ci.server.projects.repositories.state.main :as state]))

(defn handler
  "POST /projects/:project-id/push-notification/:token, and the older
   /projects/push-notification/:token without the project id. With a project
   id the token must be that project's; anything else is a 404."
  [{{{token :token project-id :project-id} :path-params} :route request-method :request-method}]
  (if (= request-method :post)
    (if-let [repo (some-> (get-repository-by-update-notification-token token)
                          (as-> repo (when (or (nil? project-id) (= project-id (:id repo))) repo)))]
      (do
        (state/update-repositories)
        (when-let [repo-state (-> (state/get-db) :repositories (get (keyword (:id repo))))]
          (fetch-and-update repo-state))
        {:status 202 :body {:status "accepted"}})
      {:status 404 :body "Repository not found"})
    {:status 405 :body "Method not allowed"}))
