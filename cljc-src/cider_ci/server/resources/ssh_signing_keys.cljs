(ns cider-ci.server.resources.ssh-signing-keys
  "SSH signing keys, a user's or the global ones: list, add, detail, remove.
   One page for both; the route decides (see the .clj resource)."
  (:refer-clojure :exclude [keyword str])
  (:require
   [cider-ci.server.html.breadcrumbs :as breadcrumbs]
   [cider-ci.server.html.icons :as icons]
   [cider-ci.server.html.utils.forms :as forms]
   [cider-ci.server.html.utils.times :as times]
   [cider-ci.server.http.client.main :as http-client]
   [cider-ci.server.routes :refer [path navigate!]]
   [cider-ci.server.state :as state]
   [cider-ci.utils.core :refer [str presence]]
   [cljs.core.async :refer [go <!]]
   [cljs.pprint :refer [pprint]]
   [reagent.core :as reagent]))

(defonce _data* (reagent/atom nil))

(def data* (reagent/reaction (get @_data* (:route @state/routing*))))

(defn fetch-data [& _]
  (http-client/route-cached-fetch _data*))

(defn- user-id []
  (-> @state/routing* :path-params :user-id))

(defn- global? [] (nil? (user-id)))

(defn- keys-url []
  (if (global?)
    (path :admin-ssh-signing-keys {})
    (path :user-ssh-signing-keys {:user-id (user-id)})))

(defn- key-url [id]
  (if (global?)
    (path :admin-ssh-signing-key {:ssh-signing-key-id id})
    (path :user-ssh-signing-key {:user-id (user-id) :ssh-signing-key-id id})))

(defn- delete-key [id]
  (go (when-let [res (-> {:method :delete :url (key-url id)}
                         http-client/request :chan <!
                         http-client/filter-success :body)]
        (swap! _data* assoc (:route @state/routing*) res))))

(defn- github-badge [source]
  (when (= "github" source)
    [:span.badge.bg-secondary.ms-2.source-github
     {:title "Imported from GitHub; updated at each sign-in with GitHub"}
     "GitHub"]))


;;; list ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- keys-list []
  (let [ks @data*]
    [:div.mt-4
     (when (global?)
       [:p.text-muted "These keys are trusted for all commits, regardless of author."])
     (if (empty? ks)
       [:p.text-muted "No SSH signing keys configured."]
       [:table.table.table-sm.ssh-signing-keys
        [:thead [:tr [:th "Name"] [:th "Type"] [:th "Fingerprint"] [:th "Added"] [:th]]]
        [:tbody
         (for [k ks]
           ^{:key (:id k)}
           [:tr
            [:td [:a.key-name {:href (key-url (:id k))} (:name k)] [github-badge (:source k)]]
            [:td (:key_type k)]
            [:td [:code.small (:fingerprint k)]]
            [:td [:small [times/stamp (:created_at k)]]]
            [:td
             [:form {:on-submit (fn [e] (.preventDefault e) (delete-key (:id k)))}
              [forms/submit-component
               :btn-classes [:btn-danger :btn-sm]
               :inner [:span [icons/delete] " Remove"]]]]])]])]))


;;; add ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(def ^:private empty-form {:name "" :description "" :public_key ""})

(defn- add-key [form*]
  (go (when-let [res (-> {:method      :post
                          :url         (keys-url)
                          :json-params @form*}
                         http-client/request :chan <! http-client/filter-success :body)]
        (reset! form* empty-form)
        (swap! _data* assoc (:route @state/routing*) res))))

(defn- add-form []
  (let [form* (reagent/atom empty-form)]
    (fn []
      [:div.mt-5
       [:h3 (if (global?) "Add a global SSH signing key" "Add an SSH signing key")]
       [:p.text-muted.small
        "The public key the commits are signed with (" [:code "git config user.signingkey"]
        ", " [:code "gpg.format ssh"] "), e.g. the line of " [:code "~/.ssh/id_ed25519.pub"] "."]
       [:form {:on-submit (fn [e] (.preventDefault e) (add-key form*))}
        [forms/input-component form* [:name]
         :label "Name (optional, defaults to the key's comment)"
         :type :text]
        [forms/input-component form* [:description]
         :label "Description (optional)"
         :type :text]
        [forms/input-component form* [:public_key]
         :label "Public key"
         :element :textarea
         :rows 3]
        [forms/submit-component
         :btn-classes [:btn :btn-primary]
         :disabled (not (presence (:public_key @form*)))
         :inner [:span "Add key"]]]])))


;;; detail ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- remove-and-leave [id]
  (go (when (-> {:method :delete :url (key-url id)}
                http-client/request :chan <! http-client/filter-success)
        (navigate! (keys-url)))))

(defn- detail-page []
  [:div.page
   [state/hidden-routing-state-component :did-change #(fetch-data)]
   (breadcrumbs/label! :ssh-signing-key-id
                       (-> @state/routing* :path-params :ssh-signing-key-id) (:name @data*))
   (if-let [k @data*]
     [:div.ssh-signing-key-detail
      [:h2 [icons/gpg-key] " " (:name k) [github-badge (:source k)]]
      (when (presence (:description k)) [:p.text-muted (:description k)])
      [:dl.row
       [:dt.col-sm-3 "Fingerprint"] [:dd.col-sm-9 [:code (:fingerprint k)]]
       [:dt.col-sm-3 "Type"]        [:dd.col-sm-9 (:key_type k)]
       [:dt.col-sm-3 "Added"]       [:dd.col-sm-9 [times/stamp (:created_at k)]]
       [:dt.col-sm-3 "Public key"]
       [:dd.col-sm-9
        [:textarea.form-control.font-monospace.small
         {:read-only true :rows 3 :value (:public_key k)
          :on-focus #(.select (.-target %))}]]]
      (when (global?)
        [:p.text-muted "A global key is trusted for all commits, regardless of author."])
      [:form.mt-3 {:on-submit (fn [e] (.preventDefault e) (remove-and-leave (:id k)))}
       [forms/submit-component
        :btn-classes [:btn-danger :btn-sm]
        :inner [:span [icons/delete] " Remove this key"]]]]
     [:div "Loading..."])
   (when @state/debug?*
     [:div.debug [:hr] [:pre.bg-light [:code (with-out-str (pprint @_data*))]]])])


;;; page ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn- list-page []
  [:div.page
   [state/hidden-routing-state-component :did-change #(fetch-data)]
   [:h2 (if (global?) "Admin: Global SSH signing keys" "SSH signing keys")]
   [keys-list]
   [add-form]
   (when @state/debug?*
     [:div.debug [:hr] [:pre.bg-light [:code (with-out-str (pprint @_data*))]]])])

(defn page []
  (case (:name @state/routing*)
    (:user-ssh-signing-key :admin-ssh-signing-key) [detail-page]
    [list-page]))

(def components {:page page})
