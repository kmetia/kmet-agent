(ns kmet.app.commands.auth
  "Hub-owned `/login` and `/logout` commands as one-shot interaction flows.

   The commands run on the hub over the session registry's flow helper: each
   provider/method selection, API-key input, OAuth prompt and OAuth wait is a
   plain-EDN `:ui-request` answered with `:respond`. Credentials and account
   aliases belong to the hub process; every mutation reloads the hub model
   config and publishes `:session-state-changed {:field :models}` to every
   session. The OAuth provider contract (`:login` with `:prompt`, `:notify`,
   `:abort-prompt!` and `:signal`) is bridged onto those steps: prompts become
   `:select`/`:input`, the browser URL and device code become cancellable
   `:wait` descriptors, and a callback winning the manual-code race dismisses
   the pending step without cancelling the flow."
  (:require [clojure.string :as str]
            [kmet.ai.auth :as auth]
            [kmet.ai.model-config :as model-config]
            [kmet.ai.models :as models]
            [kmet.app.commands :as commands]
            [kmet.app.config :as cfg]
            [kmet.app.debug :as debug]
            [kmet.app.protocol :as protocol]))

(def ^:private oauth-login-label "Sign in with an account")
(def ^:private api-key-login-label "Sign in with an API key")
(def ^:private browser-wait-timeout-ms (* 11 60 1000))
(def ^:private device-wait-timeout-ms (* 16 60 1000))

(defn- id-string [id]
  (if (keyword? id) (name id) (str id)))

(defn- provider-name [p]
  (or (:name p) (id-string (:id p))))

(defn- auth-type-label [auth-type]
  (if (= :oauth auth-type) "subscription" "API key"))

(defn- api-key-login-path?
  "True when PROVIDER (or its base provider) offers an API-key login path."
  [p]
  (boolean (some (fn [q] (or (seq (:env-vars q)) (:api-key q) (:auth-header q)))
                 [p (models/family-provider p)])))

(defn- provider-login-available?
  [p]
  (boolean (or (:oauth p) (api-key-login-path? p))))

(defn- status-description [status auth-type]
  (cond
    (not (:configured? status)) "unconfigured"
    (not= (:type status) auth-type)
    (if (= :oauth (:type status))
      "subscription configured"
      "API key configured")
    (or (str/blank? (:source status))
        (#{"OAuth" "stored" "stored credential"} (:source status)))
    "configured"
    (:label status) (str "env: " (:label status))
    :else (:source status)))

(defn- provider-option [p auth-type status]
  {:id (id-string (:id p))
   :name (provider-name p)
   :auth-type auth-type
   :status status
   :provider p})

(defn- login-provider-options []
  (->> (models/get-providers)
       (mapcat (fn [p]
                 (let [status (auth/provider-auth-status (:id p))]
                   (cond-> []
                     (:oauth p) (conj (provider-option p :oauth status))
                     (api-key-login-path? p)
                     (conj (provider-option p :api-key status))))))
       (sort-by :name)))

(defn- find-login-provider-options [ref]
  (let [ref (str/lower-case (str/trim (or ref "")))]
    (when (seq ref)
      (filterv (fn [entry]
                 (or (= (str/lower-case (:id entry)) ref)
                     (= (str/lower-case (:name entry)) ref)))
               (login-provider-options)))))

(defn- logout-provider-options []
  (->> (auth/get-credentials)
       (mapv (fn [[pid cred]]
               {:id (id-string pid)
                :name (or (:name (models/get-provider pid))
                          (id-string pid))
                :auth-type (if (= :oauth (:type cred)) :oauth :api-key)}))
       (sort-by :name)))

(defn- auth-option-item [entry description]
  {:value [(:id entry) (:auth-type entry)]
   :label (:name entry)
   :description description})

(defn- provider-option-item [entry]
  (assoc (auth-option-item
          entry
          (str (:id entry) " · " (auth-type-label (:auth-type entry)) " · "
               (status-description (:status entry) (:auth-type entry))))
         :preview {:id (:id entry) :name (:name entry)
                   :auth-type (:auth-type entry)
                   :status (:status entry)}))

(defn- logout-option-item [entry]
  (assoc (auth-option-item entry
                           (str (:id entry) " · "
                                (auth-type-label (:auth-type entry))))
         :preview {:id (:id entry) :name (:name entry)
                   :auth-type (:auth-type entry)}))

(defn- provider-entry-by-value [entries value]
  (some #(when (= [(:id %) (:auth-type %)] value) %) entries))

(defn- login-cancelled! []
  (throw (ex-info "Login cancelled" {:type :login-cancelled})))

(defn- login-cancelled? [t]
  (or (= :login-cancelled (:type (ex-data t)))
      (str/includes? (or (ex-message t) "") "Login cancelled")))

(defn- answered-value!
  "VALUE from a flow step result, or throw the matching cancellation/timeout."
  [result]
  (case (:reason result)
    :answered (if (true? (:cancelled (:answer result)))
                (login-cancelled!)
                (:value result))
    :timeout (throw (ex-info "Login timed out" {:type :login-timeout}))
    (login-cancelled!)))

(defn- await-step [step]
  (if (:closed? step) (:result step) ((:await step))))

(defn- ask-value! [flow request]
  (answered-value! ((:ask! flow) request)))

(defn- dismiss-step!
  [step]
  (when (and step (not (:closed? step)))
    (try ((:dismiss! step) :resolved)
         (catch Throwable t
           (debug/log "auth: dismissing interaction step failed: " t))))
  nil)

(defn- dismiss-wait! [state]
  (let [step (:wait-step @state)]
    (swap! state assoc :wait-step nil)
    (dismiss-step! step))
  nil)

(defn- abort-oauth-prompts! [state active-prompt]
  (dismiss-wait! state)
  (when-let [step (first (reset-vals! active-prompt nil))]
    (dismiss-step! step))
  nil)

(defn- open-prompt-value! [flow active-prompt request]
  (let [step ((:open! flow) request)]
    (try
      (when-not (:closed? step)
        (reset! active-prompt step))
      (answered-value! (await-step step))
      (finally
        (when (identical? @active-prompt step)
          (reset! active-prompt nil))))))

(defn- wait-outcome [result]
  (case (:reason result)
    :answered (let [value (:value result)]
                (if (or (nil? value) (= :cancel value)) :cancel value))
    (:cancelled :timeout) :cancel
    :dismissed :dismissed
    (:reason result)))

(defn- auth-url-descriptor [provider event]
  (cond-> {:kind :wait
           :view :login-wait
           :title (str "Login to " (provider-name provider))
           :description (:instructions event)
           :url (:url event)
           :status "Waiting for authentication..."
           :cancellable? true
           :actions [{:id :paste-code
                      :label "Paste authorization code"
                      :value :paste-code}
                     {:id :cancel :label "Cancel" :cancel? true :value :cancel}]
           :timeout-ms browser-wait-timeout-ms}
    (str/blank? (:instructions event)) (dissoc :description)
    (str/blank? (:url event)) (dissoc :url)))

(defn- device-code-descriptor [provider event]
  (let [expires (:expires-in-seconds event)
        timeout (if (and (number? expires) (pos? expires))
                  (+ (* 1000 (long expires)) 30000)
                  device-wait-timeout-ms)]
    (cond-> {:kind :wait
             :view :login-wait
             :title (str "Login to " (provider-name provider))
             :message "Waiting for authentication..."
             :verification-url (:verification-uri event)
             :user-code (:user-code event)
             :status "Waiting for authentication..."
             :expires-in expires
             :cancellable? true
             :actions [{:id :cancel :label "Cancel"
                        :cancel? true :value :cancel}]
             :timeout-ms (long timeout)}
      (nil? (:verification-uri event)) (dissoc :verification-url)
      (nil? (:user-code event)) (dissoc :user-code)
      (nil? expires) (dissoc :expires-in))))

(defn- oauth-prompt-descriptor [provider prompt auth-info]
  (let [title (str "Login to " (provider-name provider))]
    (case (:type prompt)
      :select
      {:kind :select
       :view :login-method
       :title title
       :message (:message prompt)
       :items (mapv (fn [opt]
                      (let [label (or (:label opt) (id-string (:id opt)))]
                        {:value (if (some? (:id opt)) (:id opt) label)
                         :label label}))
                    (:options prompt))}

      :manual-code
      (cond-> {:kind :input
               :view :login-input
               :title title
               :message (str/join "\n"
                                  (remove str/blank?
                                          [(:instructions auth-info)
                                           (:url auth-info)
                                           (:message prompt)]))
               :placeholder (:placeholder prompt)}
        (seq (:url auth-info)) (assoc :url (:url auth-info)))

      {:kind :input
       :view :login-input
       :title title
       :message (:message prompt)
       :placeholder (:placeholder prompt)})))

(defn- watch-wait-step!
  "Open REQUEST as the flow's wait step, remember it in STATE, and watch it in
   the background: a cancel outcome cancels FLOW, and ON-OUTCOME (when given)
   receives the outcome, including :failed on watcher error."
  [flow state request on-outcome]
  (let [step ((:open! flow) request)
        finish! (fn [outcome]
                  (when (= :cancel outcome)
                    ((:cancel! flow) :cancelled))
                  (when on-outcome
                    (on-outcome outcome)))]
    (swap! state assoc :wait-step step)
    (if (:closed? step)
      (finish! (wait-outcome (:result step)))
      (future
        (try
          (finish! (wait-outcome (await-step step)))
          (catch Throwable t
            (debug/log "auth: oauth wait watcher failed: " t)
            (when on-outcome
              (on-outcome :failed))))))
    nil))

(defn- notify-auth-url! [flow provider state event]
  (let [url-action (promise)]
    (swap! state assoc
           :auth-url {:url (:url event) :instructions (:instructions event)}
           :url-action url-action)
    (watch-wait-step! flow state (auth-url-descriptor provider event)
                      #(deliver url-action %))))

(defn- notify-device-code! [flow provider state event]
  (watch-wait-step! flow state (device-code-descriptor provider event) nil))

(defn- auth-context [ui models-changed!]
  {:ui ui :models-changed! models-changed!})

(defn- oauth-progress! [flow event]
  (when-let [message (:message event)]
    (if (and (= :initiator (:scope flow))
             (fn? (:emit-ui! flow)))
      ((:emit-ui! flow)
       (protocol/ui-request {:method :login-progress
                             :message (str message)
                             :login-kind (:type event)}))
      (commands/call-ui (:ui flow) :info "Login" message))))

(defn- notify-oauth! [flow provider state event]
  (case (:type event)
    :auth-url (notify-auth-url! flow provider state event)
    :device-code (notify-device-code! flow provider state event)
    (:info :progress) (oauth-progress! flow event)
    nil))

(defn- prompt-oauth! [flow active-prompt provider state prompt]
  (when (= :manual-code (:type prompt))
    (when-let [url-action (:url-action @state)]
      (when (not= :paste-code @url-action)
        (login-cancelled!))))
  (open-prompt-value! flow active-prompt
                      (oauth-prompt-descriptor provider prompt
                                               (:auth-url @state))))

(defn- oauth-interaction [flow provider state active-prompt]
  {:signal (:signal flow)
   :prompt (fn [prompt]
             (prompt-oauth! flow active-prompt provider state prompt))
   :abort-prompt! (fn [] (abort-oauth-prompts! state active-prompt))
   :notify (fn [event]
             (notify-oauth! flow provider state event))})

(defn- refresh-models! [f]
  (when (fn? f) (f)))

(defn- saved-message [prefix]
  (str prefix ". Credentials saved to "
       (auth/auth-file-path (cfg/get-agent-dir)) "."))

(defn- login-oauth! [flow provider]
  (let [ui (:ui flow)
        oauth (:oauth provider)
        pname (provider-name provider)
        state (atom {:wait-step nil :auth-url nil :url-action nil})
        active-prompt (atom nil)
        interaction (oauth-interaction flow provider state active-prompt)]
    (try
      (when-not (and oauth (fn? (:login oauth)))
        (throw (ex-info "Provider has no OAuth login method"
                        {:type :oauth-missing-login})))
      (let [credential ((:login oauth) interaction)]
        (abort-oauth-prompts! state active-prompt)
        (when @(:signal flow)
          (login-cancelled!))
        (auth/set-oauth-credential! (:id provider) credential)
        (refresh-models! (:models-changed! flow))
        (commands/call-ui ui :info "Login"
                          (saved-message (str "Logged in to " pname))))
      (catch Throwable t
        (abort-oauth-prompts! state active-prompt)
        (when-not (login-cancelled? t)
          (commands/call-ui ui :warning
                            (str "Failed to login to " pname ": "
                                 (or (ex-message t) (str t)))))))))

(defn- login-api-key! [flow provider]
  (let [ui (:ui flow)
        pname (provider-name provider)
        answer (ask-value! flow
                           {:kind :input
                            :secret? true
                            :view :login-input
                            :title (str "Login to " pname)
                            :message (str "Enter " pname " API key")})
        key (str/trim (str answer))]
    (if (seq key)
      (try
        (auth/set-credential! (:id provider) key)
        (refresh-models! (:models-changed! flow))
        (commands/call-ui ui :info "Login"
                          (saved-message (str "Saved API key for " pname)))
        (catch Exception e
          (commands/call-ui ui :warning
                            (str "Failed to save API key for " pname ": "
                                 (ex-message e)))))
      (commands/call-ui ui :warning "No API key entered — nothing saved."))))

(defn- start-provider-login! [flow entry]
  (if (= :oauth (:auth-type entry))
    (login-oauth! flow (:provider entry))
    (login-api-key! flow (:provider entry))))

(defn- provider-method-options [provider-options]
  (let [oauth-entry (some #(when (= :oauth (:auth-type %)) %) provider-options)
        oauth-label (or (some-> oauth-entry :provider :oauth :login-label)
                        oauth-login-label)
        types (set (map :auth-type provider-options))]
    (cond-> []
      (contains? types :oauth) (conj {:auth-type :oauth :label oauth-label})
      (contains? types :api-key) (conj {:auth-type :api-key
                                        :label api-key-login-label}))))

(defn- choose-provider-method! [flow provider-options]
  (let [options (provider-method-options provider-options)
        pname (or (some-> provider-options first :name) "provider")
        auth-type (if (= 1 (count options))
                    (:auth-type (first options))
                    (ask-value! flow
                                {:kind :select
                                 :view :login-method
                                 :title (str "Select authentication method for "
                                             pname ":")
                                 :items (mapv (fn [{:keys [auth-type label]}]
                                                {:value auth-type
                                                 :label label})
                                              options)}))]
    (when-let [entry (some #(when (= auth-type (:auth-type %))
                              %)
                           provider-options)]
      (start-provider-login! flow entry))))

(defn- show-provider-selector! [flow auth-type search]
  (let [entries (vec (cond->> (login-provider-options)
                       auth-type (filter #(= auth-type (:auth-type %)))))
        title (case auth-type
                :oauth "Select subscription provider:"
                :api-key "Select API key provider:"
                "Select provider to configure:")]
    (if (empty? entries)
      (commands/call-ui (:ui flow) :info "Login"
                        (case auth-type
                          :oauth "No subscription providers available."
                          :api-key "No API key providers available."
                          "No login providers available."))
      (let [descriptor (cond-> {:kind :select
                                :view :login-provider
                                :title title
                                :items (mapv provider-option-item entries)}
                         (not (str/blank? search))
                         (assoc :message
                                (str "No provider matched " (pr-str search) ".")
                                :search search))
            chosen (ask-value! flow descriptor)
            entry (provider-entry-by-value entries chosen)]
        (when entry
          (start-provider-login! flow entry))))))

(defn- run-auth-type-selector! [flow]
  (show-provider-selector!
   flow
   (ask-value! flow
               {:kind :select
                :view :login-method
                :title "Select authentication method:"
                :items [{:value :oauth :label oauth-login-label}
                        {:value :api-key :label api-key-login-label}]})
   nil))

(defn- single-provider-options? [options]
  (and (seq options) (= 1 (count (distinct (map :id options))))))

(defn- choose-login-provider! [flow ref fallback]
  (let [options (find-login-provider-options ref)]
    (cond
      (= 1 (count options))
      (start-provider-login! flow (first options))

      (single-provider-options? options)
      (choose-provider-method! flow options)

      :else
      (fallback))))

(defn- start-login-options! [flow ref]
  (choose-login-provider!
   flow ref
   #(show-provider-selector! flow nil ref)))

(defn- create-account-provider! [flow alias-id base]
  (let [ui (:ui flow)]
    (try
      (model-config/add-account! alias-id {:provider (:id base)}
                                 (cfg/get-agent-dir))
      (refresh-models! (:models-changed! flow))
      (if-let [p (models/get-provider alias-id)]
        (do
          (commands/call-ui ui :info "Login"
                            (str "Created account alias " (name alias-id)
                                 " (" (provider-name p) ")."))
          p)
        (do
          (commands/call-ui ui :warning
                            (str "Failed to compose account alias " (name alias-id) ": "
                                 (or (models/get-model-config-error) "unknown error")))
          nil))
      (catch Exception e
        (commands/call-ui ui :warning
                          (str "Failed to create account alias " (name alias-id) ": "
                               (ex-message e)))
        nil))))

(defn- handle-account-login! [flow alias-id base-id]
  (let [ui (:ui flow)
        alias (models/get-provider alias-id)
        base (models/get-provider base-id)]
    (cond
      alias
      (start-login-options! flow (name alias-id))

      (namespace alias-id)
      (commands/call-ui ui :warning
                        (str "Account alias " (subs (str alias-id) 1)
                             " must not contain '/' (it separates provider and model)."))

      (model-config/get-account alias-id)
      (commands/call-ui ui :warning
                        (str "Account alias " (name alias-id)
                             " is declared but not registered: "
                             (or (models/get-model-config-error) "unknown error")))

      (nil? base)
      (commands/call-ui ui :warning
                        (str "Unknown provider \"" (name base-id)
                             "\" for account alias " (name alias-id) "."))

      (:base-provider base)
      (commands/call-ui ui :warning
                        (str "Cannot create " (name alias-id) ": "
                             (name base-id) " is itself an account alias."))

      (not (provider-login-available? base))
      (commands/call-ui ui :warning
                        (str "Provider \"" (name base-id)
                             "\" has no login methods. Declare the alias with an :api-key in models.edn instead."))

      :else
      (when-let [p (create-account-provider! flow alias-id base)]
        (start-login-options! flow (name (:id p)))))))

(defn- run-login-flow! [flow args]
  (let [ref (str/trim (str args))]
    (if (str/blank? ref)
      (run-auth-type-selector! flow)
      (choose-login-provider!
       flow ref
       (fn []
         (if-let [{:keys [id provider]} (model-config/parse-account-ref ref)]
           (handle-account-login! flow id provider)
           (show-provider-selector! flow nil ref)))))))

(defn- start-auth-flow!
  [interaction ctx label run]
  (let [start! (:start! interaction)
        ui (:ui ctx)]
    (when-not (fn? start!)
      (throw (ex-info (str "/" label " requires an interaction flow")
                      {:type :kmet.app/no-interaction-flow
                       :command label})))
    (start! (fn [flow]
              (try
                (run (merge flow ctx))
                (catch Throwable t
                  (when-not (login-cancelled? t)
                    (commands/call-ui ui :warning
                                      (str label " failed: "
                                           (or (ex-message t) (str t)))))))))
    nil))

(defn- handle-login-command
  [{:keys [ui interaction models-changed!]} args]
  (let [ref (str/trim (str args))
        start! (:start! interaction)]
    (if (and (= "cancel" (str/lower-case ref)) (fn? start!))
      (if (seq ((:flows interaction)))
        (do
          (when-let [cancel-all! (:cancel-all! interaction)]
            (cancel-all! :cancelled))
          (commands/call-ui ui :info "Login" "Login cancelled."))
        (commands/call-ui ui :info "Login" "No login flow is active."))
      (start-auth-flow!
       interaction (auth-context ui models-changed!) "Login"
       (fn [flow] (run-login-flow! flow ref))))))

(defn- remove-credential! [flow entry]
  (let [ui (:ui flow)]
    (try
      (auth/remove-credential! (keyword (:id entry)))
      (refresh-models! (:models-changed! flow))
      (commands/call-ui ui :info "Logout"
                        (if (= :oauth (:auth-type entry))
                          (str "Logged out of " (:name entry))
                          (str "Removed stored API key for " (:name entry)
                               ". Environment variables are unchanged.")))
      (catch Exception e
        (commands/call-ui ui :warning (str "Logout failed: " (ex-message e)))))))

(defn- logout-select! [flow]
  (let [ui (:ui flow)
        entries (logout-provider-options)]
    (if (empty? entries)
      (commands/call-ui ui :message
                        "No stored credentials to remove. /logout only removes credentials saved by /login; environment variables are unchanged.")
      (let [chosen (ask-value! flow
                               {:kind :select
                                :view :login-provider
                                :title "Select provider to logout:"
                                :items (mapv logout-option-item entries)})
            entry (provider-entry-by-value entries chosen)]
        (when entry
          (remove-credential! flow entry))))))

(defn- handle-logout-command
  [{:keys [ui interaction models-changed!]} args]
  (let [ctx (auth-context ui models-changed!)
        ref (str/trim (str args))]
    (if (seq ref)
      (let [needle (str/lower-case ref)
            entry (some (fn [e]
                          (when (or (= needle (str/lower-case (:id e)))
                                    (= needle (str/lower-case (:name e))))
                            e))
                        (logout-provider-options))]
        (if entry
          (remove-credential! ctx entry)
          (commands/call-ui ui :warning
                            (str "No stored credential for " (pr-str ref) "."))))
      (start-auth-flow! interaction ctx "Logout" logout-select!))))

(defn- register-auth-command! [cmd]
  (commands/register-builtin!
   (merge {:frontend :interactive
           :scope :hub
           :requires-agent? false}
          cmd)))

(defn register-commands!
  "Register the hub-owned auth commands on the process's command registry.
   `/login` and `/logout` are interactive-frontend hub builtins that run
   without creating a session agent."
  []
  (register-auth-command!
   {:name "login"
    :description "Configure provider authentication"
    :argument-hint "<provider|provider#alias>"
    :handler handle-login-command})
  (register-auth-command!
   {:name "logout"
    :description "Remove provider authentication"
    :handler handle-logout-command})
  nil)
