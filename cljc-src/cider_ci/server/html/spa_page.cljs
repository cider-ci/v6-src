(ns cider-ci.server.html.spa-page
  (:refer-clojure :exclude [keyword str])
  (:require
   [cider-ci.server.html.utils.times :as times]
   [cider-ci.server.html.breadcrumbs :as breadcrumbs]
   ["react-bootstrap" :as bs]
   [cider-ci.server.html.avatar :as avatar]
   [cider-ci.server.html.icons :as icons]
   [cider-ci.server.html.utils.forms :as forms]
   [cider-ci.server.http.client.main :as http-client]
   [cider-ci.server.routes :refer [path navigate!]]
   [cider-ci.server.state :as state :refer [routing*] :rename {routing* routing-state*}]
   [cljs.core.async :refer [go <!]]
   [cuerdas.core :as string]
   [reagent.core :as reagent]
   [reagent.dom.client :as rdom]
   [taoensso.timbre :refer [debug info warn error spy]]))


(defn append []
  (if (:github_sign_in @state/server*)
    ;; the GitHub sign-in is a plain link: the server redirects to GitHub and back
    [:> bs/SplitButton {:id "sign-in-button" :type :submit :title "Sign in"
                        :align :end :toggle-label "More sign-in options"}
     [:> bs/Dropdown.Item
      {:class "github-sign-in"
       :href (let [return-to (some-> @routing-state* :query-params :return-to)]
               (path :sign-in-github {} (cond-> {} return-to (assoc :return-to return-to))))}
      [icons/github] " Sign in with GitHub"]]
    [:button.btn.btn-primary
     {:type :submit}
     "Sign in"]))


;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn sign-in-form []
  (let [data* (reagent/atom {})]
    (reagent/create-class
     {:component-did-mount
      (fn []
        (swap! data* assoc :login
               (some-> @routing-state* :query-params :login)))
      :render
      (fn []
        [:form.d-flex
         {:on-submit (fn [e]
                       (.preventDefault e)
                       (let [return-to (some-> @routing-state* :query-params :return-to)]
                         (navigate! (path :sign-in {}
                                          (cond-> {:login (:login @data*)}
                                            return-to (assoc :return-to return-to))))))}
         [forms/input-component data* [:login]
          :label :none
          :outer-classes ""
          :placeholder "email or login"
          :append append]])})))


;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

(defn user-uid
  [user]
  (or (some-> user :login)
      (some-> user :github_login)
      (some-> user :email_addresses first)
      (some-> user :id (string/split "-") first)))

(defn user-uid-component
  "The signed-in user as avatar; the uid is the alt text and in the tooltip.
   The tooltip opens to the left: the dropdown menu opens below the avatar
   and a tooltip there would cover its items."
  [user]
  [:span.user-uid
   [avatar/user-avatar user :size 24 :href false :alt (user-uid user) :placement "left"]])

(defn sign-out [& args]
  (go (when (-> {:url (path :sign-out {} {:foo :bar})
                 :method :post}
                http-client/request
                :chan <! http-client/filter-success)
        (navigate! (path :root) nil :reload true))))

(defn user-component [user]
  [user-uid-component user])

(defn navbar-user [user]
  [:> bs/NavDropdown {:title (reagent/as-element [user-component user])}
   [:> bs/NavDropdown.Item
    {:href (path :user {:user-id (-> @state/user* :id)})}
    "My account"]
   (when (:is_admin user)
     [:<>
      [:> bs/NavDropdown.Divider]
      [:> bs/NavDropdown.Item {:href (path :admin-settings)} "Settings"]
      [:> bs/NavDropdown.Item {:href (path :admin-gpg-keys)} "GPG Keys"]
      [:> bs/NavDropdown.Item {:href (path :admin-ssh-signing-keys)} "SSH signing keys"]
      [:> bs/NavDropdown.Item {:href (path :users)} "Users"]])
   [:> bs/NavDropdown.Divider]
   [:> bs/NavDropdown.Item
    {:class "btn btn-warning"
     :on-click sign-out}
    [:span "Sign out"]]])


;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;


(defn header []
  [:> bs/Navbar {:bg :light}
   [:> bs/Container {:class "justify-content-start"}
    [:> bs/Navbar.Brand {:href (path :root)} "Cider-CI"]]
   [:> bs/Container {:class "justify-content-center"}
    [:> bs/Nav.Item
     [:> bs/Nav.Link {:href (path :commits)} [icons/commits] "Commits"]]
    [:> bs/Nav.Item
     [:> bs/Nav.Link {:href (path :jobs)} [icons/jobs] "Jobs"]]
    [:> bs/Nav.Item
     [:> bs/Nav.Link {:href (path :scheduled)} [icons/clock] "Scheduled"]]
    [:> bs/Nav.Item
     [:> bs/Nav.Link {:href (path :executors {})} [icons/server] "Executors"]]
    [:> bs/Nav.Item
     [:> bs/Nav.Link {:href (path :projects)} [icons/projects] "Projects"]]]
   [:<> (when-let [center-nav (:center-nav @state/routing*)]
          [center-nav])]
   [:> bs/Container {:class "justify-content-end"}
    (if-let [user (-> @state/user*)]
      [navbar-user user]
      [:<> (when-not (or (-> @routing-state* :data :no-sign-in-page)
                         (= :sign-in (:name @routing-state*)))
             [sign-in-form])])]])

(defn page-nav []
  [:> bs/Navbar {:bg :light}
   [:> bs/Container {:class "justify-content-start"}
    [breadcrumbs/component]]
   [:> bs/Container {:class "justify-content-end"}
    (when-let [page-nav (:page-nav @state/routing*)]
      [page-nav])
    ;[:> bs/Navbar.Text  "Page-Nav-Here"]
    ]])


(defn- build-info
  "What is running: the commit, linked on GitHub when the tree is clean,
   else the tree hash of the dirty build with the commit it was built on
   in brackets."
  []
  (when-let [{:keys [commit_id commit_url tree_id dirty built_at]} (:build @state/server*)]
    (let [short   #(subs (or % "") 0 (min 8 (count (or % ""))))
          link    (fn [] (if commit_url
                           [:a {:href commit_url :target "_blank" :rel "noopener noreferrer"} [:code (short commit_id)]]
                           [:code (short commit_id)]))]
      [:> bs/Navbar.Text {:class "px-3 small build-info" :title (clojure.core/str "built " built_at)}
       (if dirty
         [:<> [:code.dirty (clojure.core/str (short tree_id) "-dirty")] " (" [link] ")"]
         [link])])))

(defn footer []
  [:> bs/Navbar {:bg :light}
   [build-info]
   [:> bs/Navbar.Collapse {:class_name "justify-content-end"}]
   [:div.px-2 [times/mode-toggle :id "times-absolute-footer"]]
   [:> bs/Form {:inline "true" :class "px-2"}
    [:> bs/Form.Group {:control-id "debug"}
     [:> bs/Form.Check {:type "checkbox" :label "Debug"
                        :checked @state/debug?*
                        :on-change #(swap! state/debug?* (fn [b] (not b)))}]]]])
