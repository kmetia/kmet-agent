(ns kmet.ui.tui.interactive.dialogs
  "Non-blocking terminal renderer for hub interaction records and approvals.

   A `:ui-request` interaction descriptor or approval `:request` arrives on the
   session stream; its component mounts on the dock, the client listener stays
   free, and the user's answer returns as a `:respond` command.
   `:request-resolved` dismisses the mounted dialog without answering. There is
   no local blocking dialog flow or local fallback provider here: every
   interaction is a session-stream record answered by the attached client."
  (:require [clojure.string :as str]
            [kmet.app.debug :as debug]
            [kmet.app.libs.text :as text]
            [kmet.app.permissions :as permissions]
            [kmet.app.tools.registry :as tool-registry]
            [kmet.app.tools.util :as tool-util]
            [kmet.srce.core :as srce]
            [kmet.tui.components.editor :as editor]
            [kmet.tui.components.settings-list :as settings-list]
            [kmet.tui.components.spinner :as spinner]
            [kmet.tui.core :as tui]
            [kmet.tui.hikap :as hikap]
            [kmet.tui.keybindings :as kb]
            [kmet.tui.keys :as keys]
            [kmet.tui.macros :refer [defcomponent]]
            [kmet.tui.protocols :as protocols]
            [kmet.tui.timers :as timers]
            [kmet.tui.theme :as th]
            [kmet.ui.client :as runtime]
            [kmet.ui.tui.dialogs :as widgets]
            [kmet.ui.tui.auth-selector :as auth-selector]
            [kmet.ui.tui.config-selector :as config-selector]
            [kmet.ui.tui.dock :as dock]
            [kmet.ui.tui.fork-selector :as fork-selector]
            [kmet.ui.tui.login-dialog :as login-dialog]
            [kmet.ui.tui.model-selector :as model-selector]
            [kmet.ui.tui.scoped-models-selector :as scoped-models-selector]
            [kmet.ui.tui.session-selector :as session-selector]
            [kmet.ui.tui.settings-selector :as settings-selector]
            [kmet.ui.tui.settings-submenu :as submenu]
            [kmet.ui.tui.status-indicator :as status-indicator]
            [kmet.ui.tui.thinking-selector :as thinking-selector]
            [kmet.ui.tui.tools-selector :as tools-selector]
            [kmet.ui.tui.tree-selector :as tree-selector]
            [kmet.ui.tui.interactive.status :as status]))

(defonce ^:private pending-client-dialogs
  ;; Open client-routed dialogs keyed by request id: {:cs :dismiss!}. The
  ;; listener thread mounts and returns; request-resolved records dismiss them.
  (atom {}))

(defn deny-pending!
  "Dismiss every client-routed dialog still open, so a stopped mode never
   leaves a dialog on the dock. Returns nil."
  []
  (let [pending @pending-client-dialogs]
    (reset! pending-client-dialogs {})
    (doseq [[_ {:keys [dismiss!]}] pending]
      (try (dismiss!) (catch Throwable _ nil))))
  nil)

(defn dismiss-all!
  "Dismiss every client-routed dialog open for CS without responding. Used when
   the transport closes or the session stream resets. Returns nil."
  [cs]
  (doseq [[id handle] @pending-client-dialogs]
    (when (identical? cs (:cs handle))
      (swap! pending-client-dialogs dissoc id)
      (try ((:dismiss! handle)) (catch Throwable _ nil))))
  nil)

(defn resolve-client-request!
  "Dismiss CS's dialog for RECORD's request id without sending a response: the
   request was answered elsewhere, timed out, was cancelled or detached."
  [cs record]
  (when-let [id (:id record)]
    (when-let [handle (get @pending-client-dialogs id)]
      (when (identical? cs (:cs handle))
        (swap! pending-client-dialogs dissoc id)
        (try ((:dismiss! handle)) (catch Throwable _ nil))
        true))))

(declare abandon-on-cancel!)

(defn mount-client-dialog!
  "Mount MAKE's dialog on CS for request ID without blocking. ANSWER! delivers
   the dialog value to ON-ANSWER (which sends the protocol response), while a
   dismissal closes the dialog without responding. Returns nil."
  [cs id make {:keys [on-answer on-close] :as opts}]
  (let [dlg-atom (atom nil)
        settled? (atom false)
        watcher (atom nil)
        cleanup! (fn []
                   (some-> @watcher timers/cancel!)
                   (try (dock/close-atom! cs dlg-atom) (catch Throwable _ nil))
                   (when on-close
                     (try (on-close) (catch Throwable _ nil)))
                   (swap! pending-client-dialogs dissoc id))
        finish! (fn [value send?]
                  (when (compare-and-set! settled? false true)
                    (cleanup!)
                    (when (and send? on-answer)
                      (try (on-answer value)
                           (catch Throwable t
                             (debug/log "extension UI response failed: " t))))))
        answer! (fn [value] (finish! value true))]
    (swap! pending-client-dialogs assoc id
           {:cs cs
            :dismiss! (fn [] (finish! nil false))})
    (try
      (let [dlg (make answer!)]
        (reset! dlg-atom dlg)
        (dock/mount! cs dlg)
        (tui/tui-request-render (:tui cs))
        (when-not @settled?
          (reset! watcher (abandon-on-cancel! opts answer!))))
      (catch Throwable t
        (finish! nil false)
        (throw t)))
    nil))

(defn- abandon-on-cancel!
  "Arm the watcher that answers an open dialog with OPTS' `:abandon` once its
   cancel signal — OPTS' `:signal` or its `:cancelled?` predicate — says the
   run is gone. Returns the timer id for the caller to cancel when the dialog
   closes first, nil when the dialog names no run."
  [{:keys [signal cancelled? abandon]} answer!]
  (let [cancelled? (or cancelled? (when signal (fn [] @signal)))]
    (when (and cancelled? abandon)
      (timers/every! 100 (fn [] (when (cancelled?) (answer! abandon)))))))

(defn dialog-title
  "TITLE and MESSAGE as the selector's one title block."
  [request]
  (let [title (or (:title request) "Confirm")
        message (str (:message request))]
    (if (str/blank? message) title (str title "\n" message))))

(defn- request-title
  [request fallback]
  (or (:title request) (:label request) (:prompt request) fallback))

(defn- request-description
  "The descriptor's message/description as a vector of non-blank lines."
  [request]
  (vec (remove str/blank?
               (map #(some-> % str)
                    [(:description request) (:message request)]))))

(defn- answer-value!
  [answer! value]
  (answer! {:value value :cancelled false}))

(defn- answer-cancelled!
  [answer! value]
  (answer! {:value value :cancelled true}))

(defn- option-entry
  "ITEM normalized to the select-list map shape used by the submenu/select
   components, preserving its answer value and description."
  [item]
  (if (map? item)
    {:label (or (:label item)
                (some-> (:value item) str)
                (some-> (:id item) str)
                "")
     :value (cond
              (contains? item :value) (:value item)
              (contains? item :id) (:id item)
              :else (:label item))
     :description (:description item)
     :default? (true? (:default? item))
     :disabled? (true? (:disabled? item))}
    {:label (str item) :value item}))

(defn- request-options
  [request]
  (->> (or (:items request) (:options request))
       (map option-entry)
       (remove :disabled?)
       vec))

(defn- selectable-options
  "OPTIONS projected to the submenu/select-list item shape."
  [options]
  (mapv #(select-keys % [:label :value :description]) options))

(defn- action-options
  "ACTIONS as submenu items keyed by their action id for selection lookup."
  [actions]
  (mapv (fn [{:keys [id label description]}]
          {:label label :value id :description description})
        actions))

(defn- select-option
  "The option value selected initially: REQUEST's explicit default when it
   names an option, else the first default?-marked option, else the first."
  [request options]
  (let [default (when (contains? request :default) (:default request))]
    (cond
      (and (some? default)
           (some #(= default (:value %)) options)) default
      (some :default? options) (:value (first (filter :default? options)))
      :else (:value (first options)))))

(defn- action-keyword
  [value fallback]
  (cond
    (keyword? value) value
    (some? value) (keyword (str/trim (str value)))
    :else fallback))

(defn- action-entry
  [index action]
  (if (map? action)
    (let [id (action-keyword (or (:id action) (:value action) (:label action))
                             (keyword (str "action-" index)))]
      {:id id
       :label (or (:label action) (name id))
       :description (:description action)
       :value (when (contains? action :value) (:value action))
       :default? (true? (:default? action))})
    (let [id (action-keyword action (keyword (str "action-" index)))]
      {:id id :label (if (keyword? action) (name action) (str action))})))

(defn- request-actions
  [request]
  (vec (map-indexed action-entry (:actions request))))

(defn- field-key
  [index field]
  (or (:id field) (:key field) (:name field) (keyword (str "field-" index))))

(defn- field-kind
  [field]
  (let [k (or (:kind field) (:type field))]
    (cond
      (or (seq (:items field)) (seq (:options field))) :select
      (#{:select :choices :choice :radio} k) :select
      (#{:confirm :boolean :checkbox :switch :toggle} k) :boolean
      (#{:editor :textarea :multiline} k) :editor
      (#{:number :integer :float} k) :number
      :else :input)))

(defn- field-label
  [key field]
  (or (:label field) (some-> key name) (str key)))

(defn- field-initial
  [field key defaults]
  (cond
    (contains? field :value) (:value field)
    (contains? field :default) (:default field)
    (contains? defaults key) (get defaults key)
    :else nil))

(defn- form-values
  [request fields]
  (let [defaults (if (map? (:default request)) (:default request) {})]
    (into {}
          (map-indexed
           (fn [index field]
             (let [k (field-key index field)
                   v (field-initial field k defaults)]
               [k (if (= :boolean (field-kind field)) (boolean v) v)]))
           fields))))

(defn- coerce-field-value
  [kind value]
  (case kind
    :boolean (= "true" (str value))
    :number (or (parse-long (str value)) value)
    value))

(defn- field-display
  [kind current options]
  (case kind
    :boolean (str (boolean current))
    :select (or (:label (some #(when (= (:value %) current) %) options))
                (if (nil? current) "" (str current)))
    (if (nil? current) "" (str current))))

(defn- field-submenu
  [kind k field values-atom options theme label description]
  (case kind
    :select
    (fn [_current done]
      (submenu/make-select-submenu
       label description (selectable-options options)
       (select-option {:default (get @values-atom k)} options)
       :on-select done :on-cancel #(done)))

    :editor
    (fn [current done]
      (widgets/make-editor-dialog
       label (str (or current ""))
       done #(done) theme {:height (or (:rows field) 6)}))

    (fn [current done]
      (widgets/make-input-dialog
       label done #(done) theme (str (or current ""))))))

(defn- field-row
  [index field values-atom theme]
  (let [k (field-key index field)
        kind (field-kind field)
        options (when (= kind :select) (request-options field))
        label (field-label k field)
        description (or (:description field) (:placeholder field))
        row {:id [:field k]
             :label label
             :description description
             :value (field-display kind (get @values-atom k) options)}]
    (cond-> row
      (= kind :boolean)
      (assoc :values ["false" "true"])

      (not= kind :boolean)
      (assoc :submenu
             (field-submenu kind k field values-atom options theme
                            label description)))))

(defn- selected-settings-row
  [sl]
  (let [items @(:items-atom sl)
        index @(:selected-idx-atom sl)]
    (get (vec items) index)))

(defcomponent FormDialog [root sl on-action]
  (render [this width] (protocols/render (:root this) width))
  (handle-input [this data]
    (let [item (selected-settings-row (:sl this))]
      (if (and (= :action (:form-row item))
               (or (kb/global-match? data "tui.select.confirm")
                   (keys/matches-key? data "space")))
        ((:on-action this) (:form-action item))
        (protocols/handle-input (:sl this) data))))
  (invalidate [this]
    (protocols/invalidate (:root this))
    (protocols/invalidate (:sl this)))
  (dispose [this]
    (protocols/dispose (:root this))
    (protocols/dispose (:sl this))))

(extend-type FormDialog
  protocols/IFocusable
  (focused [this] (protocols/focused (:sl this)))
  (set-focused! [this val] (protocols/set-focused! (:sl this) val)))

(defn- form-action-rows
  [request]
  (let [actions (or (seq (request-actions request))
                    [{:id :submit :label "Submit"}])]
    (mapv (fn [action]
            {:id [:action (:id action)]
             :label (:label action)
             :description (:description action)
             :value ""
             :form-row :action
             :form-action (:id action)})
          actions)))

(defn- make-form-dialog
  [request answer! theme]
  (let [fields (vec (:fields request))
        by-key (into {} (map-indexed (fn [index field]
                                       [(field-key index field) field])
                                     fields))
        kinds (into {} (map (fn [[k field]] [k (field-kind field)]) by-key))
        values-atom (atom (form-values request fields))
        field-rows (mapv (fn [index field]
                           (field-row index field values-atom theme))
                         (range)
                         fields)
        items (into field-rows (form-action-rows request))
        sl (settings-list/make-settings-list
            items
            :theme (th/get-settings-list-theme theme)
            :max-visible (min (max 4 (+ (count items) 1)) 15)
            :max-description-lines 4)
        title (request-title request "Form")
        description (request-description request)
        root (hikap/root
              (fn [_]
                (into [:container {}
                       [:spacer {:lines 1}]
                       [:text {:padding-x 1 :padding-y 0}
                        (th/fg theme :accent (th/bold title))]]
                      (concat
                       (when (seq description)
                         [[:text {:padding-x 1 :padding-y 0}
                           (th/fg theme :muted (str/join "\n" description))]])
                       [[:spacer {:lines 1}]
                        sl
                        [:spacer {:lines 1}]
                        [:text {:padding-x 1 :padding-y 0}
                         (th/fg theme :dim "Enter edit/select · Esc cancel")]]))))]
    (settings-list/settings-list-set-on-escape! sl #(answer! {:cancelled true}))
    (settings-list/settings-list-set-on-change!
     sl (fn [row-id value]
          (let [field-id (when (and (vector? row-id)
                                    (= :field (first row-id)))
                           (second row-id))]
            (when field-id
              (let [kind (get kinds field-id :input)
                    coerced (coerce-field-value kind value)]
                (swap! values-atom assoc field-id coerced)
                (when-let [label (when (= kind :select)
                                   (:label (some #(when (= (:value %) coerced) %)
                                                 (request-options
                                                  (get by-key field-id)))))]
                  (settings-list/settings-list-set-value! sl row-id label)))))))
    (map->FormDialog
     {:root root
      :sl sl
      :on-action (fn [action-id]
                   (answer! {:values @values-atom :action action-id}))})))

(defn- wait-dialog
  [request answer!]
  (let [actions (or (seq (request-actions request))
                    [{:id :continue :label "Continue" :value true}])
        options (action-options actions)
        title (request-title request "Waiting")
        lines (vec (remove str/blank?
                           (concat (request-description request)
                                   (keep (fn [[label value]]
                                           (when (some? value)
                                             (str label ": " value)))
                                         [["Status" (:status request)]
                                          ["Progress" (:progress request)]
                                          ["URL" (or (:url request)
                                                     (:verification-url request))]
                                          ["Code" (or (:user-code request)
                                                      (:device-code request)
                                                      (:code request))]
                                          ["Expires in" (:expires-in request)]]))))
        current (or (:id (first (filter :default? actions)))
                    (:id (first actions)))]
    (submenu/make-select-submenu
     title lines options current
     :on-select (fn [action-id]
                  (let [action (some #(when (= action-id (:id %)) %)
                                     actions)]
                    (answer! {:value (if (contains? action :value)
                                       (:value action)
                                       action-id)})))
     :on-cancel (fn []
                  (when-not (false? (:cancellable? request))
                    (answer! {:cancelled true}))))))

(defn- text-dialog
  "The terminal dialog for an :input/:editor REQUEST: one-line input unless
   the descriptor asks for an editor or multiline text."
  [request theme]
  (let [content (some-> (or (:prefill request) (:value request)
                            (:default request))
                        str)
        single-line? (and (= :input (:kind request))
                          (not (:multiline? request)))]
    {:make (fn [answer!]
             (let [value! (partial answer-value! answer!)
                   cancelled! (if (contains? request :cancel-value)
                                (fn []
                                  (answer-value! answer!
                                                 (:cancel-value request)))
                                (partial answer-cancelled! answer! nil))]
               (if single-line?
                 (widgets/make-input-dialog
                  (dialog-title request) value! cancelled! theme content)
                 (widgets/make-editor-dialog
                  (dialog-title request) (or content "")
                  value! cancelled!
                  theme {:height (or (:rows request) 6)}))))}))

(defn- interaction-dialog
  "Return `{:make (fn [answer!] component)}` for interaction descriptor
   REQUEST, or nil for an unknown kind. The dialog answers by calling ANSWER!
   with a valid interaction answer map."
  [request]
  (let [theme (th/get-current-theme)
        kind (:kind request)]
    (case kind
      :confirm
      {:make (fn [answer!]
               (widgets/make-selector-dialog
                (dialog-title request) ["Yes" "No"]
                #(answer-value! answer! (= "Yes" %))
                #(answer-cancelled! answer! false)
                theme))}

      :select
      (let [options (request-options request)]
        {:make (fn [answer!]
                 (let [value! (partial answer-value! answer!)
                       cancelled! (if (contains? request :cancel-value)
                                    (fn []
                                      (answer-value! answer!
                                                     (:cancel-value request)))
                                    (partial answer-cancelled! answer! nil))]
                   (if (seq options)
                     (submenu/make-select-submenu
                      (request-title request "Select")
                      (request-description request)
                      (selectable-options options)
                      (select-option request options)
                      :on-select value!
                      :on-cancel cancelled!)
                     (widgets/make-selector-dialog
                      (dialog-title request) []
                      (fn [_] nil)
                      cancelled!
                      theme))))})

      (:input :editor) (text-dialog request theme)

      :form
      {:make (fn [answer!]
               (make-form-dialog request answer! theme))}

      :wait
      {:make (fn [answer!]
               (wait-dialog request answer!))}

      nil)))

(defn- send-response!
  "Send RESPONSE through CS's attached client, if it has one."
  [cs response]
  (when-let [conn (:client-conn cs)]
    (try
      (runtime/send! conn response)
      (catch Throwable t
        (debug/log "UI response failed: " t))))
  nil)

(defn- branch-summary-progress-request?
  [request]
  (and (= :wait (:kind request))
       (= :branch-summary (:view request))))

(defn- share-progress-request?
  [request]
  (and (= :wait (:kind request))
       (= :share (:view request))))

(defn- share-progress!
  [cs request]
  (let [id (:id request)
        settled? (atom false)
        cleanup! (fn []
                   (when (compare-and-set! settled? false true)
                     (when (and (:status-current cs) (:status-indicator cs))
                       (status/release-background-status! cs :share))
                     (when-let [tui* (:tui cs)]
                       (tui/tui-request-render tui*))
                     (swap! pending-client-dialogs dissoc id)))]
    (swap! pending-client-dialogs assoc id {:cs cs :dismiss! cleanup!})
    (when (and (:status-current cs) (:status-indicator cs))
      (status/show-status-indicator!
       cs :share
       (spinner/make-spinner :text "Creating gist" :active true)))
    (when-let [tui* (:tui cs)]
      (tui/tui-request-render tui*))
    nil))

(defn- branch-summary-progress!
  "Show the branch-summary status indicator for REQUEST and wire Escape to
   cancel the hub's summary progress step. Registers a pending handle so a
   `:request-resolved` record clears the indicator and restores the editor
   action."
  [cs request]
  (let [id (:id request)
        ed (or (some-> (:current-editor-atom cs) deref)
               (:editor cs))
        previous (when ed (get @(:action-handlers ed) "app.interrupt"))
        settled? (atom false)
        sent? (atom false)
        cleanup! (fn []
                   (when (compare-and-set! settled? false true)
                     (when ed
                       (editor/editor-set-on-action!
                        ed "app.interrupt" previous))
                     (when (and (:status-current cs)
                                (:status-indicator cs))
                       (status/release-background-status! cs :branch-summary))
                     (when-let [tui* (:tui cs)]
                       (tui/tui-request-render tui*))
                     (swap! pending-client-dialogs dissoc id)))
        cancel! (fn []
                  (when (compare-and-set! sent? false true)
                    (send-response! cs {:type :respond :id id
                                        :answer {:cancelled true
                                                 :value nil}})))]
    (swap! pending-client-dialogs assoc id {:cs cs :dismiss! cleanup!})
    (when ed
      (editor/editor-set-on-action!
       ed "app.interrupt"
       (fn []
         (when-not @settled?
           (cancel!)))))
    (when (and (:status-current cs) (:status-indicator cs))
      (status/show-status-indicator!
       cs :branch-summary
       (status-indicator/make-branch-summary-status-indicator)))
    (when-let [tui* (:tui cs)]
      (tui/tui-request-render tui*))
    nil))

(defn- auth-method-dialog
  [request answer!]
  (let [items (vec (:items request))
        options (mapv #(or (:label %) (str (:value %))) items)]
    (auth-selector/make-auth-method-selector
     (or (:title request) "Select authentication method")
     options
     (fn [label]
       (if-let [item (some #(when (= label (or (:label %) (str (:value %)))) %)
                           items)]
         (answer! {:value (:value item) :cancelled false})
         (answer! {:cancelled true :value nil})))
     #(answer! {:cancelled true :value nil}))))

(defn- auth-provider-dialog
  [request answer!]
  (let [items (vec (:items request))
        mode (if (str/includes? (str (:title request)) "logout")
               :logout
               :login)
        entries (mapv (fn [item]
                        (let [v (:value item)
                              [vid vtype] (if (sequential? v)
                                            [(first v) (second v)]
                                            [v nil])
                              preview (or (:preview item) {})
                              id (or (:id preview) vid (str (:label item)))]
                          {:id (str id)
                           :name (or (:name preview)
                                     (:label item) (str id))
                           :auth-type (or (:auth-type preview)
                                          vtype :api-key)
                           :status (:status preview)}))
                      items)]
    (auth-selector/make-auth-selector
     mode entries
     (fn [id auth-type]
       (answer! {:value [id auth-type] :cancelled false}))
     #(answer! {:cancelled true :value nil})
     (:search request))))

(defn- register-login-dialog!
  [request dialog]
  (when-let [handle (get @pending-client-dialogs (:id request))]
    (swap! pending-client-dialogs assoc (:id request)
           (assoc handle :login-dialog dialog))))

(defn- login-input-dialog
  [cs request answer!]
  (let [settled? (atom false)
        answer-once! (fn [answer]
                       (when (compare-and-set! settled? false true)
                         (answer! answer)))
        d (login-dialog/make-login-dialog
           (:tui cs)
           (str/replace (str (or (:title request) "Login"))
                        #"^Login to " "")
           (fn [_ _]
             (when (contains? @pending-client-dialogs (:id request))
               (answer-once! {:cancelled true :value nil}))))
        message (str (:message request))
        p (if (seq (str (:url request)))
            (login-dialog/login-dialog-show-manual-input! d message)
            (login-dialog/login-dialog-show-prompt!
             d message (:placeholder request)))]
    (register-login-dialog! request d)
    (future
      (let [v @p]
        (when (contains? @pending-client-dialogs (:id request))
          (if (instance? Throwable v)
            (answer-once! {:cancelled true :value nil})
            (answer-once! {:value v :cancelled false})))))
    d))

(defn login-progress!
  "Append an OAuth login progress/info line to the active login dialog
   for CS. Returns true when a login dialog handled it."
  [cs record]
  (let [message (some-> (:message record) str)
        dialog (some (fn [[_ handle]]
                       (when (and (identical? cs (:cs handle))
                                  (:login-dialog handle))
                         (:login-dialog handle)))
                     @pending-client-dialogs)]
    (if (and dialog (seq message))
      (do (case (:login-kind record)
            :progress (login-dialog/login-dialog-show-progress! dialog message)
            (login-dialog/login-dialog-show-info! dialog message))
          true)
      false)))

(defn- login-wait-dialog
  [cs request answer!]
  (let [settled? (atom false)
        answer-once! (fn [answer]
                       (when (compare-and-set! settled? false true)
                         (answer! answer)))
        d (login-dialog/make-login-dialog
           (:tui cs)
           (str/replace (str (or (:title request) "Login"))
                        #"^Login to " "")
           (fn [_ _]
             (when (contains? @pending-client-dialogs (:id request))
               (answer-once! {:cancelled true :value nil}))))
        status (or (:status request) (:message request)
                   "Waiting for authentication...")
        paste-code? (some #(= :paste-code (:value %)) (:actions request))]
    (cond
      (:verification-url request)
      (do (login-dialog/login-dialog-show-device-code!
           d (:verification-url request) (:user-code request))
          (login-dialog/login-dialog-show-waiting! d status))

      (:url request)
      (do (login-dialog/login-dialog-show-auth!
           d (:url request) (:description request))
          (when paste-code?
            (reset! (:on-paste-code-atom d)
                    (fn [] (answer-once! {:value :paste-code
                                          :cancelled false})))
            (login-dialog/login-dialog-show-info!
             d "Press Enter to paste the authorization code.")))

      :else
      (login-dialog/login-dialog-show-waiting! d status))
    (register-login-dialog! request d)
    d))

(defn- view-dialog-make
  [cs request]
  (case (:view request)
    :tree (fn [answer!] (tree-selector/make-tree-dialog cs request answer!))
    :model (fn [answer!] (model-selector/make-model-dialog cs request answer!))
    :thinking (fn [answer!] (thinking-selector/make-thinking-dialog cs answer!))
    :fork (fn [answer!] (fork-selector/make-fork-dialog cs answer!))
    :resume (fn [answer!] (session-selector/make-resume-dialog cs answer!))
    :tools (fn [answer!] (tools-selector/make-tools-dialog cs answer!))
    :config (fn [answer!] (config-selector/make-config-dialog cs answer!))
    :settings (fn [answer!] (settings-selector/make-settings-dialog cs answer!))
    :scoped-models (fn [answer!]
                     (scoped-models-selector/make-scoped-models-dialog
                      cs answer!))
    :login-method (fn [answer!] (auth-method-dialog request answer!))
    :login-provider (fn [answer!] (auth-provider-dialog request answer!))
    :login-input (fn [answer!] (login-input-dialog cs request answer!))
    :login-wait (fn [answer!] (login-wait-dialog cs request answer!))
    nil))

(defn answer-client!
  "Mount a `:ui-request` interaction descriptor on CS's terminal and return
   immediately — the client listener stays free for another client's answer, a
   timeout, a gap or an output record while the dialog is open. Answering later
   sends the `:respond` command with the descriptor's answer map;
   `resolve-client-request!` dismisses it. A non-interaction output record is
   ignored here (the client applies it). Returns nil."
  [cs request]
  (let [id (:id request)
        kind (:kind request)]
    (when (and id (not (get @pending-client-dialogs id)))
      (cond
        (branch-summary-progress-request? request)
        (branch-summary-progress! cs request)

        (share-progress-request? request)
        (share-progress! cs request)

        :else
        (if-let [make (if (contains? request :view)
                        (view-dialog-make cs request)
                        (:make (interaction-dialog request)))]
          (try
            (mount-client-dialog!
             cs id make
             {:on-answer (fn [answer]
                           (send-response! cs {:type :respond :id id
                                               :answer (or answer
                                                           {:cancelled true
                                                            :value nil})}))})
            (catch Throwable t
              (debug/log "extension UI dialog failed: " t)
              (send-response! cs {:type :respond :id id
                                  :answer {:cancelled true :value nil}})))
          (when kind
            (send-response! cs {:type :respond :id id
                                :answer {:cancelled true :value nil}})))))))

(def ask-choices
  "What a permission `:ask` can be answered with at the terminal. The labels are
   the list order a human reads: the narrow answer first, then the two that are
   remembered (`kmet.app.permissions/remembering`), then no."
  ["Yes" "Always for this agent" "Always for this workspace" "No"])

(defn ask-answer
  "The approver answer CHOICE names: `:allow` for this call, `:allow` scoped to
   the agent or the workspace, or a deny — `:once` is what an unscoped `:allow`
   already means, so `Yes` carries no scope rather than a redundant one. A
   cancelled dialog (nil) is the No answer: it denies this one call, remembers
   nothing, and is not a verdict of its own. A ready answer map — the deny a
   cancelled run answers its question with — passes through."
  [choice]
  (if (map? choice)
    choice
    (case choice
      "Yes" :allow
      "Always for this agent" {:decision :allow :scope :agent}
      "Always for this workspace" {:decision :allow :scope :workspace}
      ;; "No", and a cancelled dialog (nil): deny this call, remember nothing
      {:decision :deny :reason "denied at the terminal"})))

(def ^:private ask-strings-preview-lines
  "Lines a permission question shows from a call's `strings` payload. The
   full call is in the transcript behind the dialog; the selector, its
   options and the policy reason must stay on screen."
  8)

(defn- ask-strings-preview
  "Plain-text preview of ARGS' `strings` argument for a permission question:
   a one-line summary of the entry names when there are several, `$ \"name\":`
   labels over a bounded head of the text, and the count of lines not shown.
   The full text is in the transcript call block. Nil when the call carries
   none."
  [args]
  (when-let [entries (tool-util/strings-entries args)]
    (let [summary (when (< 1 (count entries))
                    (text/title-line
                     (str "strings: "
                          (str/join ", " (map (comp pr-str :name) entries)))
                     100))
          lines (mapcat (fn [{:keys [name text]}]
                          (cons (str "$ " (pr-str name) ":")
                                (str/split-lines text)))
                        entries)
          budget (- ask-strings-preview-lines (if summary 1 0))
          [shown hidden] (split-at budget lines)]
      (str (when summary (str summary "\n"))
           (str/join "\n" (map #(or (text/title-line %) "") shown))
           (when (seq hidden)
             (str "\n... (+" (count hidden)
                  " lines not shown; see transcript)"))))))

(defn ask-title
  "The dialog title a permission `:ask` puts to the human: the tool's name, the
   call's one-line title when its definition has one (`$ <command>` for bash,
   the path for read/write/edit — `kmet.app.tools.util/title-body`, the same
   plain-text body the quiet transcript line falls back to), a bounded preview
   of the call's `strings` payload, then the policy's reason. Plain text: the
   dialog styles it. The call belongs in the question because the transcript
   block is behind the dialog and may be scrolled out of the visible window —
   a human approves what they can see; the full string text stays in the
   transcript call block behind it."
  [ctx request]
  ;; stringified: a broken policy reason must degrade this line, not throw it
  (let [reason (str (:reason request))
        call (or (:call request)
                 (when-let [tools (srce/get ctx :tools)]
                   (when-let [tool (tool-registry/get-tool tools (:tool-name request))]
                     (tool-util/title-body (:title tool) (:args request)))))
        strings (ask-strings-preview (:args request))]
    (str "Allow " (or (:tool-name request) "this tool") "?"
         (when call (str "\n" call))
         (when strings (str "\n" strings))
         (when-not (str/blank? reason) (str "\n" reason)))))

(defn- approval-data
  "The verdict map an approval `:respond` carries for ANSWER: a map
   passes through, a bare `:allow` becomes its decision, and anything
   else is a deny."
  [answer]
  (cond
    (map? answer) answer
    (= :allow answer) {:decision :allow}
    (= :deny answer) {:decision :deny}
    :else {:decision :deny :reason "denied at the terminal"}))

(defn- client-cancel-predicate
  "A predicate polling the attached client's live cancel signal, or nil when CS
   has no client connection."
  [cs]
  (let [engine (:engine cs)]
    (when (:tui-client engine)
      (fn []
        (try (boolean (runtime/cancel-signal engine))
             (catch Throwable _ false))))))

(defn- approval-cancel-opts
  "OPTS with the request's cancel signal, or CS's client cancel predicate,
   and the abandon answer attached."
  [cs request opts]
  (let [signal (:signal request)
        cancelled? (when (nil? signal) (client-cancel-predicate cs))
        abandon (or (:abandon opts) permissions/cancelled-answer)]
    (cond
      signal (assoc opts :signal signal :abandon abandon)
      (and cancelled? (not (:cancelled? opts)))
      (assoc opts :cancelled? cancelled? :abandon abandon)
      :else opts)))

(defn- add-dialog-listener!
  "Install OPTS's `:listener` on CS's terminal while its dialog is open;
   returns whether one was installed."
  [cs opts]
  (let [listener (:listener opts)
        tui (:tui cs)
        listen? (and listener (:input-listeners tui))]
    (when listen? (tui/tui-add-input-listener tui listener))
    listen?))

(defn- remove-dialog-listener!
  [cs opts listen?]
  (when listen?
    (try (tui/tui-remove-input-listener (:tui cs) (:listener opts))
         (catch Throwable _ nil))))

(defn answer-approval!
  "Mount an approval `:request` record (`:method :ask`) on CS's terminal
   and return immediately; the listener stays free while the dialog is
   open. The first terminal answer sends its `:respond` verdict data;
   `resolve-client-request!` dismisses the dialog. Returns nil (also for a
   record that is not an approval question)."
  ([cs request] (answer-approval! cs request nil))
  ([cs request opts]
   (let [id (:id request)]
     (when (and id (= :ask (:method request))
                (not (get @pending-client-dialogs id)))
       (let [opts (approval-cancel-opts cs request (or opts {}))
             listen? (add-dialog-listener! cs opts)]
         (try
           (mount-client-dialog!
            cs id
            (fn [answer!]
              (widgets/make-selector-dialog
               (ask-title (:ctx (:engine cs)) request) ask-choices
               answer! #(answer! nil) (th/get-current-theme)))
            (assoc opts
                   :on-close (when listen?
                               #(remove-dialog-listener! cs opts true))
                   :on-answer (fn [answer]
                                (send-response!
                                 cs
                                 {:type :respond
                                  :id id
                                  :answer (approval-data (ask-answer answer))}))))
           nil
           (catch Throwable t
             (remove-dialog-listener! cs opts listen?)
             (debug/log "approval dialog failed: " t)
             (send-response! cs {:type :respond :id id
                                 :answer permissions/cancelled-answer})
             nil)))
       nil))))
