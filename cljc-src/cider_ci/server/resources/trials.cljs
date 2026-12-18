(ns cider-ci.server.resources.trials
  (:require
   [cider-ci.server.html.breadcrumbs :as breadcrumbs]
    [cider-ci.server.html.icons :as icons]
    [cider-ci.server.html.utils.times :as times]
    [cider-ci.server.http.client.main :as http-client]
    [cider-ci.server.resources.projects.scripts-dag :as scripts-dag]
    [cider-ci.server.routes :refer [path]]
    [cider-ci.server.state :as state]
    [cljs.core.async :refer [go go-loop <! chan]]
    [cljs.core.async :as async]
    [cljs.pprint :refer [pprint]]
    [reagent.core :as reagent]))


(defonce _data* (reagent/atom {}))

(def data* (reagent/reaction (get @_data* (:route @state/routing*))))

(def ^:private terminal-states #{"passed" "failed" "aborted" "defective"})

(defonce ^:private _fetch-id* (atom nil))
(defonce ^:private _script-logs* (reagent/atom {}))


(defn- fetch-script-logs! [trial-id scripts]
  (doseq [[key result] (seq scripts)
          :let [key-str (name key)]
          :when (= "executing" (:state result))]
    (let [url (str "/trials/" trial-id "/attachments/scripts/" key-str)
          ch  (chan)]
      (http-client/request {:url                     url
                            :chan                     ch
                            :modal-on-response-error false})
      (go (let [resp (<! ch)]
            (when (= 200 (:status resp))
              (swap! _script-logs* assoc key-str (:body resp))))))))


(defn- start-polling! []
  (let [route (:route @state/routing*)
        my-id (random-uuid)]
    (reset! _fetch-id* my-id)
    (reset! _script-logs* {})
    (go-loop [n 0]
      (let [ch              (chan)
            already-loaded? (some? (get @_data* route))
            _               (http-client/request {:url                     route
                                                  :chan                     ch
                                                  :modal-on-response-error (not already-loaded?)})
            ;; Race the response against a timeout so a stalled request can
            ;; never freeze the polling loop (cljs-http has no default timeout).
            [resp _]        (async/alts! [ch (async/timeout 15000)])]
        (when (= (:route @state/routing*) route)
          ;; Only overwrite good data on a successful (2xx) response; ignore
          ;; timeouts and error bodies so a transient failure doesn't blank
          ;; or revert the page.
          (when (and (map? resp) (:status resp) (< (:status resp) 300))
            (swap! _data* assoc route (:body resp)))
          (when (= @_fetch-id* my-id)
            (let [s (-> @data* :trial_state)]
              ;; Log attachments are larger; fetch them only ~every 3s.
              (when (and (= "executing" s) (zero? (mod n 12)))
                (fetch-script-logs! (-> @data* :trial_id) (-> @data* :result :scripts)))
              (when-not (terminal-states s)
                ;; Auto-refresh: next fetch 250ms after the last one arrived.
                (<! (async/timeout 250))
                (when (= @_fetch-id* my-id)
                  (recur (inc n)))))))))))


(def ^:private gantt-colors
  {"passed"      ["#198754" "#fff"]
   "failed"      ["#dc3545" "#fff"]
   "defective"   ["#212529" "#fff"]
   "executing"   ["#0d6efd" "#fff"]
   "pending"     ["#6c757d" "#fff"]
   "skipped"     ["#e9ecef" "#495057"]
   "aborted"     ["#ffc107" "#212529"]
   "unavailable" ["#dee2e6" "#495057"]})


(defn- scripts-gantt-chart [trial scripts]
  (let [now-ms  (.now js/Date)
        timed   (->> (seq scripts)
                     (filter #(:started_at (val %)))
                     (map (fn [[k v]]
                            {:key         (name k)
                             :state       (:state v)
                             :started-ms  (.getTime (js/Date. (:started_at v)))
                             :finished-ms (if (:finished_at v)
                                            (.getTime (js/Date. (:finished_at v)))
                                            now-ms)})))]
    (when (and (seq timed) (:started_at trial))
      (let [trial-start-ms (.getTime (js/Date. (:started_at trial)))
            first-start-ms (apply min (map :started-ms timed))
            prepare        {:key "prepare" :state "unavailable"
                            :started-ms  trial-start-ms
                            :finished-ms (max trial-start-ms first-start-ms)}
            all-scripts    (sort-by :started-ms (conj timed prepare))
            t-min          (apply min (map :started-ms all-scripts))
            t-max          (apply max (map :finished-ms all-scripts))
            total-ms       (max 1 (- t-max t-min))
            svg-w          800
            row-h          20
            row-m          5
            svg-h          (* (count all-scripts) (+ row-h row-m))
            x-pos          (fn [ms] (* (/ (- ms t-min) total-ms) svg-w))
            bar-w          (fn [s] (max 2 (- (* (/ (- (:finished-ms s) (:started-ms s)) total-ms) svg-w) 1)))]
        [:<>
         [:h5.mt-4 "Script Timeline"]
         [:svg {:view-box (str "0 0 " svg-w " " svg-h)
                :width    "100%"
                :style    {:display "block"}}
          (doall
            (map-indexed
              (fn [i _]
                ^{:key (str "bg-" i)}
                [:rect {:x 0 :y (* i (+ row-h row-m)) :width svg-w :height row-h :fill "#f8f9fa"}])
              all-scripts))
          (doall
            (map-indexed
              (fn [i s]
                (let [[fill _] (get gantt-colors (:state s) ["#dee2e6" "#495057"])]
                  ^{:key (str "bar-" (:key s))}
                  [:rect {:x (x-pos (:started-ms s)) :y (+ (* i (+ row-h row-m)) 1)
                          :width (bar-w s) :height (- row-h 2) :fill fill :rx 2}]))
              all-scripts))
          (doall
            (map-indexed
              (fn [i s]
                (let [x0        (x-pos (:started-ms s))
                      dur-s     (.round js/Math (/ (- (:finished-ms s) (:started-ms s)) 1000))
                      label     (str (:key s) " (" dur-s "s)")
                      mid-y     (+ (* i (+ row-h row-m)) (/ row-h 2))
                      left?     (<= x0 (/ svg-w 2))
                      [lx anch] (if left? [(+ x0 5) "start"] [(- x0 5) "end"])]
                  ^{:key (str "lbl-" (:key s))}
                  [:text {:x lx :y mid-y
                          :dominant-baseline "central"
                          :text-anchor anch
                          :font-size 11
                          :font-family "monospace"
                          :fill "#212529"}
                   label]))
              all-scripts))]]))))


(defn- state-badge [s]
  (let [cls (case s
              "passed"    "bg-success"
              "failed"    "bg-danger"
              "executing" "bg-primary"
              "pending"   "bg-secondary"
              "aborted"   "bg-warning"
              "skipped"   "bg-light text-dark"
              "defective" "bg-dark"
              "bg-secondary")]
    [:span.badge {:class cls} s]))


(defn- trial-duration [trial]
  (when (and (:started_at trial) (:finished_at trial))
    (let [ms (- (js/Date. (:finished_at trial))
                (js/Date. (:started_at trial)))
          s  (.round js/Math (/ ms 1000))]
      (if (>= s 60)
        (str (.floor js/Math (/ s 60)) "m " (mod s 60) "s")
        (str s "s")))))


(defn- trial-times-line
  "Created, dispatched, started and finished, plus how long the trial waited
   for an executor and how long it ran."
  [{:keys [created_at dispatched_at started_at finished_at trial_state]}]
  [:p.small.mb-2.trial-times
   [times/stamps-line [["created" created_at] ["dispatched" dispatched_at]
                       ["started" started_at] ["finished" finished_at]]]
   (when (and created_at started_at)
     [:span.text-muted " · waited " (times/duration created_at started_at)])
   (cond
     (and started_at finished_at)
     [:span.text-muted " · ran " (times/duration started_at finished_at)]
     (and started_at (= trial_state "executing"))
     [:span.text-muted " · running for " (times/duration started_at)]
     :else nil)])

;; The output of a running script, refreshed every few seconds. Follows the
;; end of the output unless frozen; frozen it keeps the scroll position, e.g.
;; to select and copy lines. One switch for all scripts of the page, in the
;; top right corner of the terminal.
(defonce ^:private autoscroll?* (reagent/atom true))

(defn- scroll-to-end! [el]
  (when el (set! (.-scrollTop el) (.-scrollHeight el))))

(defn- live-log [_key-str _log-content]
  (let [el* (atom nil)
        follow! #(when @autoscroll?* (scroll-to-end! @el*))]
    (reagent/create-class
     {:display-name "live-log"
      :component-did-mount follow!
      :component-did-update follow!
      :reagent-render
      (fn [key-str log-content]
        (let [autoscroll? @autoscroll?*
              btn (fn [class label title on?]
                    [:button.btn.btn-sm.py-0
                     {:type "button" :title title
                      :class [class (if on? "btn-light active" "btn-outline-light")]
                      :aria-pressed (str (boolean on?))
                      :style {:font-size "0.7rem"}
                      :on-click #(do (reset! autoscroll?* (= class "autoscroll"))
                                     (follow!))}
                     label])]
          [:div.live-log {:style {:position "relative"}
                          :data-script key-str
                          :data-autoscroll (str autoscroll?)}
           [:div.btn-group.scroll-mode
            {:role "group" :aria-label "Scrolling of the output"
             ;; clear of the scrollbar of the output
             :style {:position "absolute" :top "0.3rem" :right "1.2rem"
                     :opacity 0.85 :z-index 1}}
            [btn "autoscroll" "autoscroll" "Follow the end of the output" autoscroll?]
            [btn "freeze" "freeze" "Keep the scroll position" (not autoscroll?)]]
           [:pre.mb-0.p-2
            {:ref #(reset! el* %)
             :style {:background "#1e1e1e" :color "#d4d4d4"
                     :font-size "0.78rem" :max-height "300px"
                     :overflow-y "auto" :white-space "pre-wrap"
                     :border-radius "0"}}
            log-content]]))})))

(defn- script-row [[key result] trial-id script-logs]
  (let [key-str     (name key)
        executing?  (= "executing" (:state result))
        log-content (get script-logs key-str)]
    ^{:key key-str}
    [:<>
     [:tr
      [:td [:code key-str]]
      [:td [state-badge (:state result)]]
      [:td (when-let [exit (:exit_status result)]
             [:span.text-muted (str exit)])]
      [:td [:a {:href   (str "/trials/" trial-id "/attachments/scripts/" key-str)
                :target "_blank"}
            "Log"]]
      [:td (when-let [err (:error result)]
             [:span.text-danger.small err])]]
     (when (and executing? log-content)
       [:tr {:key (str key-str "-log")}
        [:td {:col-span 5 :style {:padding 0}}
         [live-log key-str log-content]]])]))


(defn- attachment-item [trial-id {:keys [path content_type]}]
  (let [url (str "/trials/" trial-id "/attachments/" path)]
    [:div.mb-2
     (if (clojure.string/starts-with? (or content_type "") "image/")
       [:div
        [:a {:href url :target "_blank"}
         [:img {:src url :alt path :style {:max-width "100%" :max-height "300px"
                                           :border "1px solid #dee2e6" :border-radius "4px"}}]]
        [:div.small.text-muted.mt-1 [:code path]]]
       [:a {:href url :target "_blank"}
        [icons/file-code] " " [:code path]])]))


(defn- attachments-panel [trial-id attachments]
  (let [non-script (remove #(clojure.string/starts-with? (:path %) "scripts/") attachments)]
    (when (seq non-script)
      [:<>
       [:h5.mt-4 "Attachments"]
       (for [a non-script]
         ^{:key (:path a)}
         [attachment-item trial-id a])])))


(defn- tree-attachment-item [tree-id {:keys [path content_type]}]
  (let [url (str "/tree-attachments/" tree-id "/" path)]
    [:div.mb-2
     (if (clojure.string/starts-with? (or content_type "") "image/")
       [:div
        [:a {:href url :target "_blank"}
         [:img {:src url :alt path :style {:max-width "100%" :max-height "300px"
                                           :border "1px solid #dee2e6" :border-radius "4px"}}]]
        [:div.small.text-muted.mt-1 [:code path]]]
       [:a {:href url :target "_blank"}
        [icons/file-code] " " [:code path]])]))


(defn- tree-attachments-panel [tree-id attachments]
  (when (seq attachments)
    [:<>
     [:h5.mt-4 "Tree Attachments"]
     (for [a attachments]
       ^{:key (:path a)}
       [tree-attachment-item tree-id a])]))


(defn- debug-section [trial]
  (let [trial-id  (:trial_id trial)
        task-spec (:task_spec trial)
        exec-info (get-in trial [:result :exec_info])
        ports     (:ports task-spec)
        ;; Real env as reported by the executor (includes assigned port values);
        ;; falls back to a spec-derived approximation until the trial starts.
        real-env  (some->> (:environment_variables exec-info)
                           (map (fn [[k v]] [(name k) (str v)]))
                           (into {}))
        spec-env  (into {} (map (fn [[k v]] [(name k) (str v)])
                                (:environment_variables task-spec)))
        all-vars  (or real-env
                      (merge {"CIDER_CI"               "true"
                              "CONTINUOUS_INTEGRATION"  "true"
                              "CIDER_CI_TRIAL_ID"       trial-id}
                             spec-env
                             (when (seq ports)
                               (into {} (map (fn [[k v]]
                                               [(clojure.string/upper-case (name k))
                                                (str (:min v) "–" (:max v) " (range)")])
                                             ports)))))]
    [:div.mt-5
     [:hr]
     [:h5.text-muted "Debug Information"]
     (when-not exec-info
       [:p.small.text-muted
        "Not yet reported by the executor — values below are derived from the task spec."])
     [:dl.row.small
      [:dt.col-sm-3 "Executor"]
      [:dd.col-sm-9 (or (:executor_name trial) [:span.text-muted "—"])]
      [:dt.col-sm-3 "Working directory"]
      [:dd.col-sm-9 (if-let [wd (:working_dir exec-info)]
                      [:code wd]
                      [:span.text-muted "—"])]
      (when (seq ports)
        [:<>
         [:dt.col-sm-3 "Assigned ports"]
         [:dd.col-sm-9
          [:dl.row.mb-0
           (for [[k v] ports]
             (let [port-key (clojure.string/upper-case (name k))]
               ^{:key port-key}
               [:<>
                [:dt.col-sm-4 [:code port-key]]
                [:dd.col-sm-8 (or (get real-env port-key)
                                  (str (:min v) "–" (:max v) " (range)"))]]))]]])
      [:dt.col-sm-3 "Environment variables"]
      [:dd.col-sm-9
       [:table.table.table-sm.table-bordered.font-monospace
        [:tbody
         (for [[k v] (sort-by key all-vars)]
           ^{:key k}
           [:tr
            [:td.fw-bold k]
            [:td v]])]]]]]))


(defn page []
  [:div.page.trial
   [state/hidden-routing-state-component :did-change start-polling!]
   (if-not (seq @data*)
     [:div "Loading..."]
     (let [trial            @data*
           trial-id         (:trial_id trial)
           task-spec        (:task_spec trial)
           scripts          (-> trial :result :scripts)
           script-logs      @_script-logs*
           attachments      (:attachments trial)
           tree-id          (:tree_id trial)
           tree-attachments (:tree_attachments trial)]
       [:<>
        (breadcrumbs/override!
            (remove nil?
                    [{:label "Projects" :href (path :projects) :icon :projects}
                     {:label (:project_id trial) :href (path :project {:project-id (:project_id trial)})}
                     {:label (subs (:commit_id trial) 0 8) :code? true
                      :href (path :project-commit {:project-id (:project_id trial) :commit-id (:commit_id trial)})}
                     {:label "Jobs" :href (path :project-jobs {:project-id (:project_id trial) :commit-id (:commit_id trial)})}
                     {:label (:job_key trial) :code? true
                      :href (path :project-job {:project-id (:project_id trial) :commit-id (:commit_id trial) :job-id (:job_id trial)})}
                     (when (:task_id trial)
                       {:label (or (:task_name trial) (subs (:task_id trial) 0 8)) :code? true
                        :href (path :project-job-task {:project-id (:project_id trial) :commit-id (:commit_id trial)
                                                       :job-id (:job_id trial) :task-id (:task_id trial)})})
                     {:label (subs trial-id 0 8) :code? true}]))
        [:h3
         (:task_name trial) " "
         [state-badge (:trial_state trial)]
         (when-let [dur (trial-duration trial)]
           [:span.text-muted.ms-2.small dur])]
        [trial-times-line trial]
        (when-let [err (:error trial)]
          [:div.alert.alert-danger.mt-3 err])
        (when (seq scripts)
          [:<>
           (when task-spec
             (try
               (when-let [dag (scripts-dag/scripts-dag task-spec scripts)]
                 [:div.mt-3 dag])
               (catch :default e
                 [:div.text-danger.small (str "DAG error: " (.-message e))])))
           [:h5.mt-4 "Scripts"]
           [:table.table.table-sm
            [:thead
             [:tr [:th "Script"] [:th "State"] [:th "Exit"] [:th "Log"] [:th "Error"]]]
            [:tbody
             (for [entry (seq scripts)]
               [script-row entry trial-id script-logs])]]
           [scripts-gantt-chart trial scripts]])
        [attachments-panel trial-id attachments]
        [tree-attachments-panel tree-id tree-attachments]
        [debug-section trial]
        (when @state/debug?*
          [:div.debug [:hr] [:pre.bg-light [:code (with-out-str (pprint @data*))]]])]))])


(def components {:page page})
