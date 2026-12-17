(ns cider-ci.server.resources.projects.project
  (:require
   ["date-fns" :as date-fns]
   [cider-ci.server.html.clipboard :as clipboard]
   [cider-ci.server.html.icons :as icons]
   [cider-ci.server.http.client.main :as http-client]
   [cider-ci.server.routes :refer [path navigate!]]
   [cider-ci.server.state :as state]
   [cider-ci.utils.core :refer [presence]]
   [cljs.core.async :refer [go <!]]
   [cljs.pprint :refer [pprint]]
   [reagent.core :as reagent]))


(defonce _data* (reagent/atom nil))


(defn- project-id []
  (-> @state/routing* :path-params :project-id))

(defn- project-url []
  (path :project {:project-id (project-id)}))

(defn- fetch-data! [& {:keys [quiet?]}]
  (let [url (project-url)]
    (go (when-let [res (-> {:method :get :url url
                            :modal-on-response-error (not quiet?)}
                           http-client/request :chan <! http-client/filter-success :body)]
          ;; ignore responses that arrive after navigating to another project
          (when (= url (project-url))
            (reset! _data* res))))))

(defn- fetch! [& _] (fetch-data!))


(def ^:private reload-interval-ms 15000)


(defn- relative-time [iso-string]
  (when-let [s (presence iso-string)]
    (date-fns/formatDistance (js/Date. s) (js/Date.) (clj->js {:addSuffix true}))))


;;; Shared helpers ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- fetch-request [method url on-success]
  (-> (js/fetch url (clj->js {:method      method
                               :credentials "same-origin"
                               :headers     {"accept"       "application/json"}}))
      (.then on-success)))


;;; Branches table ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- signature-cell [fingerprint]
  (if fingerprint
    [:span.text-success {:title fingerprint} [icons/signed] " signed"]
    [:span.text-muted "—"]))

(defonce branches-sort* (reagent/atom {:key :commit_committer_date :dir :desc}))

(defn- sort-icon [col-key]
  (let [{:keys [key dir]} @branches-sort*]
    (when (= key col-key)
      (if (= dir :asc) " ▲" " ▼"))))

(defn- sort-th [col-key label]
  [:th {:style    {:cursor "pointer" :user-select "none"}
        :on-click #(swap! branches-sort*
                          (fn [{:keys [key dir]}]
                            (if (= key col-key)
                              {:key col-key :dir (if (= dir :asc) :desc :asc)}
                              {:key col-key :dir :asc})))}
   label (sort-icon col-key)])

(defn- sorted-branches [branches]
  (let [{:keys [key dir]} @branches-sort*
        sorted (sort-by #(get % key) branches)]
    (if (= dir :desc) (reverse sorted) sorted)))

(defn- submodules-cell
  "Can the submodule tree of the branch's commit be resolved through the
   configured projects? (commit_submodule_resolutions, see the commit page)"
  [b]
  (let [cid (:current_commit_id b)
        href (when cid (path :project-commit {:project-id (project-id) :commit-id cid}))]
    (case (:submodules_state b)
      "resolved"   [:a.text-success {:href href :title (str "all " (:submodules_total b) " submodules resolvable through the configured projects")}
                    [icons/check-circle]]
      "unresolved" [:a.text-warning {:href href :title (str (:submodules_unresolved b) " of " (:submodules_total b)
                                                            " submodules not resolvable: not pushed, not fetched yet or no project")}
                    [icons/warning] " " (:submodules_unresolved b)]
      "error"      [:a.text-danger {:href href :title "submodule resolution failed, see the commit page"}
                    [icons/warning]]
      "none"       [:span.text-muted {:title "no submodules"} "—"]
      [:a.text-muted {:href href :title "not checked yet"} [icons/unknown-signature]])))

(defonce ^:private repost-result* (reagent/atom nil))

(defn- repost!
  "Push statuses now, for the project's heads or one branch: the response
   says how many jobs were queued."
  [url]
  (-> (js/fetch url (clj->js {:method "POST" :credentials "same-origin"
                              :headers {"accept" "application/json"}}))
      (.then #(.json %))
      (.then (fn [body]
               (reset! repost-result* (js->clj body :keywordize-keys true))
               (fetch-data! :quiet? true)))))

(defn- repost-result []
  (when-let [{:keys [jobs]} @repost-result*]
    [:span.ms-2.small.text-muted.repost-result
     (str "queued " jobs " job" (when (not= 1 jobs) "s") " for re-posting")]))

(defn- branches-table []
  (let [branches (:branches @_data*)
        pushes?  (-> @_data* :status_pushes :enabled)]
    (if (empty? branches)
      [:p.text-muted "No branches yet."]
      [:table.table.table-sm.table-hover.branches
       [:thead
        [:tr
         [sort-th :name "Branch"]
         [:th "Last commit"]
         [sort-th :commit_committer_date "Date"]
         [:th "Signed"]
         [:th {:title "submodule tree resolvable through the configured projects"} "Submodules"]
         [:th "Subject"]
         (when pushes? [:th ""])]]
       [:tbody
        (for [b (sorted-branches branches)]
          ^{:key (:id b)}
          [:tr
           [:td [:a {:href (path :project-branch
                                 {:project-id (project-id)
                                  :branch-name (:name b)})}
                 (:name b)]]
           [:td
            (if-let [cid (:current_commit_id b)]
              [:a {:href (path :project-commit
                               {:project-id (project-id)
                                :commit-id  cid})}
               [:code.small (subs cid 0 8)]]
              "—")]
           [:td [:small (or (relative-time (:commit_committer_date b)) "—")]]
           [:td [signature-cell (:commit_signature_fingerprint b)]]
           [:td.submodules [submodules-cell b]]
           [:td.text-truncate {:style {:max-width "32em"}}
            (:commit_subject b)]
           (when pushes?
             [:td.text-end
              [:button.btn.btn-sm.btn-outline-secondary.py-0.push-branch-statuses
               {:type "button"
                :title (str "Post the states of the jobs of this branch's head to GitHub again")
                :on-click #(repost! (path :project-branch-push-statuses
                                          {:project-id (project-id) :branch-name (:name b)}))}
               [icons/fetch]]])])]])))


;;; View page (route :project) ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- fetch-status-badge [fetch-and-update]
  (let [state (:state fetch-and-update)
        bg    (case state "ok" "bg-success" "bg-warning")]
    [:span.badge {:class bg} (or state "unknown")]))

(defn- push-webhook-url [project-id token]
  (str js/window.location.origin
       (path :project-push-notification {:project-id project-id :token (str token)})))

(defn- remote-hooks-url [git-url]
  (when git-url
    (cond
      (re-find #"github\.com" git-url)
      (when-let [[_ owner repo] (re-find #"github\.com[/:]([^/]+)/([^/\.]+)" git-url)]
        {:label "GitHub webhook settings"
         :url   (str "https://github.com/" owner "/" repo "/settings/hooks/")})
      (re-find #"gitlab\.com" git-url)
      (when-let [[_ owner repo] (re-find #"gitlab\.com[/:]([^/]+)/([^/\.]+)" git-url)]
        {:label "GitLab webhook settings"
         :url   (str "https://gitlab.com/" owner "/" repo "/-/hooks")}))))

(defn- git-url-cell [git-url]
  (if (re-find #"^https?://" (or git-url ""))
    [:a {:href git-url :target "_blank" :rel "noopener noreferrer"} git-url]
    [:code git-url]))

(defn- status-pushes-info
  "Whether and where job states are posted as GitHub commit statuses."
  []
  (let [p @_data*
        {:keys [error repository endpoint context posted errors last_posted_at last_error]} (:status_pushes p)]
    [:<>
     [:dt.col-sm-3 "GitHub statuses"]
     [:dd.col-sm-9.status-pushes
      (cond
        (not (:send_status_notifications p)) [:span.text-muted "disabled"]
        (not (:remote_api_token_set p)) [:span.text-muted "not pushed, no token configured"]
        error [:span.text-danger error]
        :else [:<>
               "pushed to " [:code repository]
               (when (not= endpoint "https://api.github.com")
                 [:span.text-muted " via " [:code endpoint]])
               " as " [:code.status-context (str context " - <job name>")]
               [:span.ms-2.text-muted
                (str posted " posted, " errors " failing in the last 24 hours")
                (when-let [t (relative-time last_posted_at)] (str ", last " t))]])
      (when last_error
        [:div.small.text-danger.status-pushes-last-error
         "Last error " (relative-time (:last_error_at last_error)) " for "
         [:a {:href (path :project-job {:project-id (project-id)
                                        :commit-id (:commit_id last_error)
                                        :job-id (:job_id last_error)})}
          (:job_name last_error)]
         ": " (:last_error last_error)])]]))

(defn- project-metadata []
  (let [p @_data*]
    [:dl.row
     [:dt.col-sm-3 "ID"]      [:dd.col-sm-9 [:code (:id p)]]
     [:dt.col-sm-3 "Name"]    [:dd.col-sm-9 (:name p)]
     [:dt.col-sm-3 "Git URL"] [:dd.col-sm-9 [git-url-cell (:git_url p)]]
     [:dt.col-sm-3 "Fetch state"]
     [:dd.col-sm-9
      [fetch-status-badge (:fetch-and-update p)]
      (when-let [t (relative-time (:last_fetched_at (:fetch-and-update p)))]
        [:span.ms-2.text-muted "last fetched " t])]
     [:dt.col-sm-3 "Auto-trigger branches"]
     [:dd.col-sm-9.branch-trigger-filter
      "matching " [:code.include-match (or (:branch_trigger_include_match p) "^.+$")]
      (if-let [exclude (:branch_trigger_exclude_match p)]
        [:<> ", except " [:code.exclude-match exclude]]
        [:span.text-muted.exclude-match " (no exclusion)"])]
     (when (:branch_trigger_max_commit_age p)
       [:<>
        [:dt.col-sm-3 "Max commit age"] [:dd.col-sm-9 [:code (:branch_trigger_max_commit_age p)]]])
     (when (:remote_fetch_interval p)
       [:<>
        [:dt.col-sm-3 "Fetch interval"] [:dd.col-sm-9 [:code (:remote_fetch_interval p)]]])
     [:dt.col-sm-3 "Cron triggers"]
     [:dd.col-sm-9.cron-triggers
      (if (:cron_trigger_enabled p)
        "enabled"
        [:span.text-muted "disabled; jobs with a run_when entry of type cron are not started"])]
     [status-pushes-info]
     (when (and (-> @state/user* :is_admin) (:update_notification_token p))
       (let [hooks-link (remote-hooks-url (:git_url p))
             webhook    (push-webhook-url (:id p) (:update_notification_token p))]
         [:<>
          [:dt.col-sm-3 "Push webhook URL"]
          [:dd.col-sm-9
           [:code.text-break webhook]
           [:span.ms-2 [clipboard/button-tiny webhook]]
           (when hooks-link
             [:span.ms-2
              [:a {:href (:url hooks-link) :target "_blank" :rel "noopener noreferrer"}
               (:label hooks-link)]])
           [:div.form-text "POST to this URL to trigger an immediate fetch on push."]]]))]))

(defn- pending-branch-triggers-table
  "Branch updates whose job configuration could not be evaluated yet (e.g. a
   submodule commit that is not pushed); the server retries them while the
   commit is within the branch trigger max age."
  []
  (when-let [pending (seq (:pending_branch_triggers @_data*))]
    [:<>
     [:h3.mt-4 "Unresolved Branch Updates"]
     [:p.text-muted.small
      "The job configuration of these commits could not be evaluated (typically a submodule "
      "commit that is not pushed yet). They are retried automatically while the commit is "
      "within the branch trigger max age."]
     [:table.table.table-sm.pending-branch-triggers
      [:thead [:tr [:th "Branch"] [:th "Commit"] [:th "Attempts"] [:th "Last attempt"] [:th "Error"]]]
      [:tbody
       (for [{:keys [branch_name commit_id attempts updated_at error]} pending]
         ^{:key (str branch_name commit_id)}
         [:tr
          [:td branch_name]
          [:td [:a {:href (path :project-jobs {:project-id (project-id) :commit-id commit_id})}
                [:code (subs commit_id 0 8)]]]
          [:td attempts]
          [:td (relative-time updated_at)]
          [:td [:pre.small.mb-0.text-break {:style {:white-space "pre-wrap"}} error]]])]]]))


(defn- detail-page []
  (reagent/with-let [timer (js/setInterval
                             #(when (= :project (:name @state/routing*))
                                (fetch-data! :quiet? true))
                             reload-interval-ms)]
    [:div.page.project
     [state/hidden-routing-state-component :did-change
      #(do (reset! _data* nil) (fetch!))]
     (if-not @_data*
       [:div "Loading..."]
       [:<>
        [:div.d-flex.align-items-center.gap-2.mb-3
         [:h2.mb-0 [icons/projects] " " (or (:name @_data*) (:id @_data*))]
         (when (-> @state/user* :is_admin)
           [:a.btn.btn-sm.btn-outline-secondary
            {:href (path :project-edit {:project-id (project-id)})}
            [icons/edit] " Edit"])
         [:button.btn.btn-sm.btn-outline-secondary.reload
          {:type     "button"
           :on-click fetch!
           :title    (str "Reload (the page also reloads every "
                          (quot reload-interval-ms 1000) " seconds)")}
          [icons/fetch]]]
        [project-metadata]
        (when (-> @state/user* :is_admin)
          [:div.mt-3.d-flex.gap-2
           [:form {:on-submit (fn [e]
                                (.preventDefault e)
                                (fetch-request "POST"
                                               (path :project-fetch {:project-id (project-id)})
                                               (fn [_] (set! js/window.location (project-url)))))}
            [:button.btn.btn-sm.btn-secondary {:type :submit}
             [icons/fetch] " Fetch now"]]
           (when (-> @_data* :status_pushes :enabled)
             [:button.btn.btn-sm.btn-secondary.push-statuses
              {:type     "button"
               :title    "Post the states of the jobs of every branch head to GitHub again, whatever their age"
               :on-click #(repost! (path :project-push-statuses {:project-id (project-id)}))}
              [icons/fetch] " Push statuses now"])
           [repost-result]
           [:button.btn.btn-sm.btn-danger
            {:on-click (fn [_]
                         (when (js/confirm (str "Delete the project " (project-id)
                                                " with all its jobs and its repository on this server?"))
                           (fetch-request "DELETE"
                                          (project-url)
                                          (fn [_] (set! js/window.location (path :projects))))))}
            [icons/delete] " Delete project"]])
        [:h3.mt-4 "Branches"]
        [branches-table]
        [pending-branch-triggers-table]
        (when @state/debug?*
          [:div.debug [:hr] [:pre.bg-light [:code (with-out-str (pprint @_data*))]]])])]
    (finally
      (js/clearInterval timer))))


;;; Edit page (route :project-edit) ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- save-project! [form*]
  (go (when-let [_res (-> {:method      :patch
                            :url         (project-url)
                            :json-params @form*}
                           http-client/request :chan <! http-client/filter-success)]
        (navigate! (project-url)))))

(defn- status-pushes-fields
  "Per project GitHub commit status settings; the token is write-only."
  [form* p]
  (let [text-input (fn [k placeholder]
                     [:input.form-control
                      {:id k :type "text" :placeholder placeholder
                       :value (get @form* k)
                       :on-change #(swap! form* assoc k (.. % -target -value))}])]
    [:fieldset.status-pushes.mb-3.border.rounded.p-3
     [:legend.fs-6.fw-bold "GitHub commit statuses"]
     [:div.form-check.mb-3
      [:input.form-check-input
       {:id "send_status_notifications" :type "checkbox"
        :checked (:send_status_notifications @form*)
        :on-change #(swap! form* update :send_status_notifications not)}]
      [:label.form-check-label {:html-for "send_status_notifications"}
       "Push job states as commit statuses"]]
     [:div.mb-3
      [:label.form-label {:html-for "remote_api_token"} "Token"]
      [:input.form-control
       {:id "remote_api_token" :type "password" :autoComplete "new-password"
        :placeholder (if (:remote_api_token_set p) "set; leave blank to keep it" "not set")
        :value (:remote_api_token @form*)
        :on-change #(swap! form* assoc :remote_api_token (.. % -target -value))}]
      (when (:remote_api_token_set p)
        [:div.form-check.mt-1
         [:input.form-check-input
          {:id "remote_api_token_clear" :type "checkbox"
           :checked (:remote_api_token_clear @form*)
           :on-change #(swap! form* update :remote_api_token_clear not)}]
         [:label.form-check-label {:html-for "remote_api_token_clear"} "Remove the token"]])
      [:div.form-text
       "A GitHub token with write access to commit statuses of this repository. "
       "Nothing is pushed without a token."]]
     [:div.mb-3
      [:label.form-label {:html-for "github_status_context"} "Status context"]
      [text-input :github_status_context "the server setting"]
      [:div.form-text "Statuses are posted as " [:code "<context> - <job name>"]
       "; blank uses the server setting. Set it when this repository's branch "
       "protection rules name a different context."]]
     [:div.mb-3
      [:label.form-label {:html-for "remote_api_endpoint"} "API endpoint"]
      [text-input :remote_api_endpoint "https://api.github.com for github.com URLs"]
      [:div.form-text "Only needed for GitHub Enterprise, e.g. "
       [:code "https://github.example.org/api/v3"] "."]]
     [:div.row
      [:div.col.mb-3
       [:label.form-label {:html-for "remote_api_namespace"} "Owner"]
       [text-input :remote_api_namespace "derived from the Git URL"]]
      [:div.col.mb-3
       [:label.form-label {:html-for "remote_api_name"} "Repository"]
       [text-input :remote_api_name "derived from the Git URL"]]]]))

(defn- edit-page []
  (let [form* (reagent/atom nil)]
    (fn []
      [:div.page
       [state/hidden-routing-state-component :did-change
        #(do (reset! _data* nil) (reset! form* nil) (fetch!))]
       
       (if-not @_data*
         [:div "Loading..."]
         (let [p @_data*]
           (when (nil? @form*)
             (reset! form* {:name                          (or (:name p) "")
                            :git_url                       (or (:git_url p) "")
                            :branch_trigger_include_match  (or (:branch_trigger_include_match p) "")
                            :branch_trigger_exclude_match  (or (:branch_trigger_exclude_match p) "")
                            :branch_trigger_max_commit_age (or (:branch_trigger_max_commit_age p) "")
                            :remote_fetch_interval         (or (:remote_fetch_interval p) "")
                            :cron_trigger_enabled          (boolean (:cron_trigger_enabled p))
                            :send_status_notifications     (boolean (:send_status_notifications p))
                            :remote_api_endpoint           (or (:remote_api_endpoint p) "")
                            :github_status_context         (or (:github_status_context p) "")
                            :remote_api_namespace          (or (:remote_api_namespace p) "")
                            :remote_api_name               (or (:remote_api_name p) "")
                            :remote_api_token              ""
                            :remote_api_token_clear        false}))
           [:div.col-md-6
            [:h2 "Edit " (:name p)]
            [:form {:on-submit (fn [e] (.preventDefault e) (save-project! form*))}
             [:div.mb-3
              [:label.form-label {:html-for "name"} "Name"]
              [:input.form-control
               {:id        "name"
                :type      "text"
                :required  true
                :value     (:name @form*)
                :on-change #(swap! form* assoc :name (.. % -target -value))}]]
             [:div.mb-3
              [:label.form-label {:html-for "git_url"} "Git URL"]
              [:input.form-control
               {:id        "git_url"
                :type      "text"
                :required  true
                :value     (:git_url @form*)
                :on-change #(swap! form* assoc :git_url (.. % -target -value))}]]
             [:div.mb-3
              [:label.form-label {:for "branch_trigger_include_match"} "Auto-trigger branches matching"]
              [:input.form-control
               {:id          "branch_trigger_include_match"
                :type        "text"
                :placeholder "^.+$ (every branch)"
                :value       (:branch_trigger_include_match @form*)
                :on-change   #(swap! form* assoc :branch_trigger_include_match (.. % -target -value))}]
              [:div.form-text
               "Regular expression. Only branches whose name matches are triggered automatically "
               "(pushes, cron, dependencies); jobs can still be started by hand on any branch. "
               "Blank: " [:code "^.+$"] ", every branch."]]
             [:div.mb-3
              [:label.form-label {:for "branch_trigger_exclude_match"} "Except branches matching"]
              [:input.form-control
               {:id          "branch_trigger_exclude_match"
                :type        "text"
                :placeholder "no exclusion"
                :value       (:branch_trigger_exclude_match @form*)
                :on-change   #(swap! form* assoc :branch_trigger_exclude_match (.. % -target -value))}]
              [:div.form-text
               "Regular expression, overrides the include. The default " [:code "NO_CI"]
               " lets you push a branch named like " [:code "wip-NO_CI"]
               " without spending CI time on it. Blank disables this check; "
               [:code "^.*$"] " auto-triggers no branch at all."]]
             [:div.mb-3
              [:label.form-label "Max commit age for auto-trigger"]
              [:input.form-control
               {:type        "text"
                :placeholder "use global default"
                :value       (:branch_trigger_max_commit_age @form*)
                :on-change   #(swap! form* assoc :branch_trigger_max_commit_age (.. % -target -value))}]
              [:div.form-text
               "PostgreSQL interval. Leave blank to use the global default from Settings. "
               "Examples: " [:code "48 hours"] ", " [:code "7 days"] "."]]
             [:div.mb-3
              [:label.form-label "Fetch interval"]
              [:input.form-control
               {:type        "text"
                :placeholder "default"
                :value       (:remote_fetch_interval @form*)
                :on-change   #(swap! form* assoc :remote_fetch_interval (.. % -target -value))}]
              [:div.form-text "PostgreSQL interval. How often to fetch from the remote."]]
             [:div.form-check.mb-3
              [:input.form-check-input
               {:id "cron_trigger_enabled" :type "checkbox"
                :checked (:cron_trigger_enabled @form*)
                :on-change #(swap! form* update :cron_trigger_enabled not)}]
              [:label.form-check-label {:html-for "cron_trigger_enabled"}
               "Enable cron triggers"]
              [:div.form-text
               "Start jobs with a " [:code "run_when"] " entry of type " [:code "cron"]
               " on the heads of the matching branches (times in UTC). Off by default so "
               "that a forked or imported project does not run nightly deploys on its own."]]
             [status-pushes-fields form* p]
             [:div.d-flex.gap-2
              [:button.btn.btn-primary {:type "submit"} "Save"]
              [:a.btn.btn-secondary {:href (project-url)} "Cancel"]]]]))])))


;;; New page (route :project-new) ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- create-project! [form*]
  (go (when-let [res (-> {:method      :post
                           :url         (path :projects)
                           :json-params @form*}
                          http-client/request :chan <! http-client/filter-success :body)]
        (navigate! (path :project {:project-id (:id res)})))))

(defn- new-page []
  (let [form* (reagent/atom {:id "" :name "" :git_url ""})]
    (fn []
      [:div.page
       
       [:h2 "New Project"]
       [:div.col-md-6
        [:form {:on-submit (fn [e] (.preventDefault e) (create-project! form*))}
         [:div.mb-3
          [:label.form-label {:html-for "id"} "Project ID"]
          [:input.form-control
           {:id        "id"
            :type      "text"
            :required  true
            :pattern   "[a-z][a-z0-9_-]*"
            :title     "lowercase letters, digits, - and _, starting with a letter"
            :value     (:id @form*)
            :on-change #(swap! form* assoc :id (.. % -target -value))}]
          [:div.form-text "Unique identifier, used in URLs and scripts: lowercase letters, digits, "
           [:code "-"] " and " [:code "_"] ", starting with a letter, e.g. " [:code "madek-exporter"] "."]]
         [:div.mb-3
          [:label.form-label {:html-for "name"} "Name"]
          [:input.form-control
           {:id        "name"
            :type      "text"
            :required  true
            :value     (:name @form*)
            :on-change #(swap! form* assoc :name (.. % -target -value))}]]
         [:div.mb-3
          [:label.form-label {:html-for "git_url"} "Git URL"]
          [:input.form-control
           {:id        "git_url"
            :type      "text"
            :required  true
            :value     (:git_url @form*)
            :on-change #(swap! form* assoc :git_url (.. % -target -value))}]]
         [:div.d-flex.gap-2
          [:button.btn.btn-primary
           {:type     "submit"
            :disabled (not (and (presence (:id @form*))
                                (presence (:name @form*))
                                (presence (:git_url @form*))))}
           [icons/create] " Create"]
          [:a.btn.btn-secondary {:href (path :projects)} "Cancel"]]]]])))


;;; Page dispatch ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn page []
  (case (:name @state/routing*)
    :project      [detail-page]
    :project-edit [edit-page]
    :project-new  [new-page]
    [:div "Unknown route"]))

(def components {:page page})
