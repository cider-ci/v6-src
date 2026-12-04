(ns cider-ci.server.resources.users.user.api-tokens
  "A user's API tokens: list, create (the secret is shown once), revoke, delete."
  (:refer-clojure :exclude [keyword str])
  (:require
   [cider-ci.server.html.icons :as icons]
   [cider-ci.server.html.utils.forms :as forms]
   [cider-ci.server.html.utils.times :as times]
   [cider-ci.server.http.client.main :as http-client]
   [cider-ci.server.routes :refer [path]]
   [cider-ci.server.state :as state]
   [cider-ci.utils.core :refer [str presence]]
   [cljs.core.async :refer [go <!]]
   [cljs.pprint :refer [pprint]]
   [reagent.core :as reagent]))

(defonce _data* (reagent/atom nil))
(def data* (reagent/reaction (get @_data* (:route @state/routing*))))
(defonce new-secret* (reagent/atom nil))

(defn fetch-data [& _]
  (http-client/route-cached-fetch _data*))

(defn- user-id []
  (-> @state/routing* :path-params :user-id))

(defn- token-url [id]
  (path :user-api-token {:user-id (user-id) :api-token-id id}))

(defn- set-tokens! [tokens]
  (swap! _data* assoc (:route @state/routing*) tokens))

(defn- revoke! [id]
  (go (when-let [res (-> {:method :patch :url (token-url id) :json-params {:revoked true}}
                         http-client/request :chan <! http-client/filter-success :body)]
        (set-tokens! res))))

(defn- delete! [id]
  (go (when-let [res (-> {:method :delete :url (token-url id)}
                         http-client/request :chan <! http-client/filter-success :body)]
        (set-tokens! res))))


;;; list ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- scope-badges [t]
  [:span.scopes
   (for [[k label] [[:scope_read "read"] [:scope_write "write"]
                    [:scope_admin_read "admin read"] [:scope_admin_write "admin write"]]
         :when (get t k)]
     ^{:key k} [:span.badge.bg-secondary.me-1 {:class (name k)} label])])

(defn- expired? [t]
  (some-> (:expires_at t) js/Date. (< (js/Date.))))

(defn- tokens-list []
  (let [ts @data*]
    [:div.mt-4
     [:h3 "API tokens"]
     (if (empty? ts)
       [:p.text-muted "No API tokens."]
       [:table.table.table-sm.api-tokens
        [:thead [:tr [:th "Token"] [:th "Description"] [:th "Scopes"] [:th "Created"] [:th "Expires"] [:th "Last used"] [:th "State"] [:th]]]
        [:tbody
         (for [t ts]
           ^{:key (:id t)}
           [:tr {:id (str "token-" (:token_part t)) :class (when (or (:revoked t) (expired? t)) "text-muted")}
            [:td [:code (:token_part t) "…"]]
            [:td (or (:description t) [:span.text-muted "—"])]
            [:td [scope-badges t]]
            [:td [:small [times/stamp (:created_at t)]]]
            [:td [:small [times/stamp (:expires_at t)]]]
            [:td [:small (if (:last_used_at t) [times/stamp (:last_used_at t)] "never")]]
            [:td (cond (:revoked t) [:span.badge.bg-danger "revoked"]
                       (expired? t) [:span.badge.bg-warning.text-dark "expired"]
                       :else [:span.badge.bg-success "active"])]
            [:td.text-nowrap
             (when-not (:revoked t)
               [:button.btn.btn-outline-warning.btn-sm.me-1.revoke
                {:on-click #(revoke! (:id t))} "Revoke"])
             [:button.btn.btn-danger.btn-sm.delete
              {:on-click #(when (js/confirm "Delete this token?") (delete! (:id t)))}
              [icons/delete] " Delete"]]])]])]))


;;; add ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- new-secret-panel []
  (when-let [secret @new-secret*]
    [:div.alert.alert-success.new-token
     [:p.mb-1 [:strong "New token created."] " Copy it now, it is shown only once:"]
     [:pre.mb-2 [:code#new-token-secret secret]]
     [:p.mb-0.small "Use it as " [:code "Authorization: token " secret] " (or " [:code "Bearer"] ")."]
     [:button.btn.btn-sm.btn-outline-secondary.mt-2 {:on-click #(reset! new-secret* nil)} "Dismiss"]]))

(def ^:private empty-form
  {:description "" :scope_read true :scope_write false
   :scope_admin_read false :scope_admin_write false :expires_in_days 365})

(defn- create! [form*]
  (go (when-let [res (-> {:method :post
                          :url (path :user-api-tokens {:user-id (user-id)})
                          :json-params (update @form* :expires_in_days #(or (js/parseInt %) 365))}
                         http-client/request :chan <! http-client/filter-success :body)]
        (reset! new-secret* (:token res))
        (reset! form* empty-form)
        (set-tokens! (:api_tokens res)))))

(defn- scope-checkbox [form* k label & {:keys [disabled hint]}]
  (let [id (name k)]
    [:div.form-check
     [:input.form-check-input {:id id :type "checkbox" :disabled disabled
                               :checked (boolean (get @form* k))
                               :on-change #(swap! form* assoc k (.. % -target -checked))}]
     [:label.form-check-label {:for id} label
      (when hint [:small.text-muted " " hint])]]))

(defn- add-form []
  (let [form* (reagent/atom empty-form)]
    (fn []
      (let [admin? (-> @state/user* :is_admin)]
        [:div.mt-5
         [:h3 "Add an API token"]
         [:form.add-token {:on-submit (fn [e] (.preventDefault e) (create! form*))}
          [forms/input-component form* [:description]
           :label "Description" :type :text]
          [:div.mb-3
           [:label.form-label "Scopes"]
           [scope-checkbox form* :scope_read "read" :disabled true
            :hint "(always; inspect projects, commits, jobs, tasks, trials)"]
           [scope-checkbox form* :scope_write "write"
            :hint "(what you can do in the UI: trigger, retry, abort …)"]
           (when admin?
             [:<>
              [scope-checkbox form* :scope_admin_read "admin read"
               :hint "(admin pages: users, executors, settings; implies write)"]
              [scope-checkbox form* :scope_admin_write "admin write"
               :hint "(change admin things; implies admin read)"]])]
          [forms/input-component form* [:expires_in_days]
           :label "Expires in days" :type :number]
          [forms/submit-component
           :btn-classes [:btn :btn-primary]
           :inner [:span "Create token"]]]]))))


;;; page ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- page []
  [:div.page
   [state/hidden-routing-state-component :did-change #(do (reset! new-secret* nil) (fetch-data))]
   [:h2 "API tokens"]
   [:p.text-muted "For scripts and agents. Tokens act as you, within their scopes: "
    [:code "read"] " for GET requests, " [:code "write"] " for the others; the admin scopes make an admin's token count as admin. "
    "Send it as " [:code "Authorization: token <secret>"] " with " [:code "Accept: application/json"]
    " to the same paths the browser uses, e.g. " [:code "/jobs/"] " or " [:code "/projects/<name>/commits/<id>/jobs/<job-id>"] "."]
   [new-secret-panel]
   [tokens-list]
   [add-form]
   (when @state/debug?*
     [:div.debug [:hr] [:pre.bg-light [:code (with-out-str (pprint @_data*))]]])])

(def components {:page page})
