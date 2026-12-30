(ns kmet.app.session.registry
  "The session-keyed runtime: sessions own their live agents, their event
   stream and their approval questions.

   A session entry is created from the `:sessions` log or loaded from a stored
   file. It has no agent until the first send, submit or steer asks for one;
   `attach` only subscribes and replays. Detaching drops the subscription and
   leaves the run alone; reaping disposes an idle, unattached agent and keeps
   the session log.

   Every session-stream record is stamped with the session's id and its next
   `:seq` (`kmet.app.protocol/stamp`), kept in a bounded replay ring, and fanned
   out to the session's subscribers. Command responses are not stream records:
   they name the session but are never replayed. One session's stream,
   subscribers and agent lifecycle are serialized by its own lock, so attach
   replay cannot interleave with a live publish and a reaper cannot dispose an
   agent a send is starting.

   Approvals and extension UI requests are per session. A question is a
   stamped stream record in the replay ring, delivered by scope: `:session`
   broadcasts to every subscriber (first answer wins, late attach replays
   pending questions even if the ring evicted them), while `:initiator`
   delivers only to the originating connection (only it replays and answers,
   and its detach or a session move cancels). A secret descriptor forces
   `:initiator`. A resolved question publishes `:request-resolved` in the same
   scope. A late attach also receives a `:ui-state` snapshot of stateful
   extension output (statuses, widgets, title). With no permitted subscriber
   the answer is the default deny (approvals) or no listener (UI requests) and
   the pending question is dismissed. That is the routing rule the socket
   transport and the in-process client share."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [kmet.app.agents :as agent-registry]
            [kmet.app.commands :as commands]
            [kmet.app.commands.builtins :as builtins]
            [kmet.app.config :as cfg]
            [kmet.app.debug :as debug]
            [kmet.app.events :as events]
            [kmet.app.extensions.core :as extensions]
            [kmet.app.front-end :as front-end]
            [kmet.app.permissions :as permissions]
            [kmet.app.root :as root]
            [kmet.net.http :as net-http]
            [kmet.app.presets :as presets]
            [kmet.app.protocol :as protocol]
            [kmet.app.session.core :as session]
            [kmet.app.session.export :as session-export]
            [kmet.app.session.listing :as listing]
            [kmet.app.session.resume :as session-resume]
            [kmet.app.session.lifecycle :as lifecycle]
            [kmet.app.session.submission :as submission]
            [kmet.app.session.tree :as session-tree]
            [kmet.app.session.runtime :as runtime]
            [kmet.app.session.views :as views]
            [kmet.app.session.world :as world]
            [kmet.app.session.interactions
             :refer [broadcast! cancel-flow! cancel-flows!
                     cancel-pending-by-origin! default-interaction-timeout-ms
                     delivery-visible? deny-pending! emit! flow-summaries
                     launch-flow! locked now-ms pending-records publish!
                     publish-pending! request-pending! resolve-pending!
                     respond-request! signal-bash-cancel! subscriber-id!]]
            [kmet.app.tools.bash :as bash-tool]
            [kmet.app.tools.bash-executor :as bash-exec]
            [kmet.app.tools.util :as tools-util]
            [kmet.app.ui-port :as ui-port]
            [kmet.ai.models :as models]
            [kmet.host.concurrent :as concurrent]
            [kmet.srce.core :as srce])
  (:import [java.util.concurrent.locks ReentrantLock]))

(def default-max-records
  "How many session-stream records one session keeps for replay. A reconnect
   older than the ring is told it was truncated and can read the durable log
   instead; an unbounded ring would make a long-lived server's memory grow with
   every turn."
  1024)

(def ^:private interactive-bash-timeout-s
  "The interactive `!`/`!!` command timeout in seconds (pi's TUI shell command
   timeout)."
  300)

(def ^:private bash-settle-ms
  "How long a session move waits for a cancelled interactive bash command to
   record its result before dropping the late result."
  1000)

(defn- bash-failure-result
  "The result map for a bash worker that threw before producing one."
  [t]
  {:output (or (ex-message t) (str t))
   :exit-code nil
   :cancelled false
   :truncated false
   :truncation nil
   :full-output-path nil
   :failed true})

(defn- bash-session-env
  "The KMET_* session env HANDLE runs with, when it has an agent state."
  [handle sess]
  (let [ag (runtime/agent-state handle)]
    (bash-tool/session-env
     {:session sess
      :provider (when ag (runtime/provider handle))
      :model (when ag (runtime/model handle))
      :thinking-level (when ag (runtime/thinking-level handle))})))

(defn- empty-output
  "The starting stateful extension UI state of a session: keyed status and
   widget records and the terminal title."
  []
  {:statuses {} :widgets {} :title nil})

(defn- apply-output
  "Apply a `:ui!` record's stateful method to OUTPUT: `:set-status` and
   `:set-widget` keyed last-write-wins (nil clears the key), `:set-title` sets
   the title. Transient methods (notify, chat-info, editor text) change no
   state."
  [output record]
  (case (:method record)
    :set-status
    (let [k (:status-key record)
          text (:status-text record)]
      (if (nil? text)
        (update output :statuses dissoc k)
        (assoc-in output [:statuses k] text)))

    :set-widget
    (let [k (:widget-key record)
          lines (:widget-lines record)]
      (if (nil? lines)
        (update output :widgets dissoc k)
        (assoc-in output [:widgets k]
                  (cond-> {:lines lines}
                    (:widget-placement record)
                    (assoc :placement (:widget-placement record))))))

    :set-title
    (assoc output :title (:title record))

    output))

(defn- output-snapshot
  "The attach-time `:ui-state` record for OUTPUT, or nil when no stateful
   output is set."
  [output session-id]
  (when (or (seq (:statuses output))
            (seq (:widgets output))
            (some? (:title output)))
    (protocol/with-session
      (assoc output :type :ui-state)
      session-id)))

(def ^:private wire-ui-capabilities
  "Extension UI capabilities whose hub provider implementation stays authoritative
   over an in-process terminal's local map: output records cross the session
   stream, and dialogs use the hub's request/respond path."
  (conj ui-port/output-capabilities :request))

(defn- session-front-end
  "The front-end surface a hub session's extension calls read: the composition's
   :ui provider port (the hub provider routes records to the session's stream),
   its extension mode and whether a UI port exists. LOCAL-UI, an in-process
   terminal's local capability map, adds front-end-only capabilities (custom
   components, editor access, shortcuts) while the provider's wire output and
   dialog request path stay authoritative. Built per call so a composition
   with no UI provider still answers the headless defaults."
  [scope local-ui]
  (let [provider (when (srce/ctx? scope) (srce/get scope :ui))
        port (or (:port provider) {})
        ui (if local-ui
             (merge port local-ui (select-keys port wire-ui-capabilities))
             port)]
    (front-end/surface
     (cond-> {:mode (or (:extension-mode provider) :rpc)
              :has-ui (boolean (or (:port provider) local-ui))
              :ui ui}
       local-ui (merge (select-keys local-ui [:context-sink :entry-sink]))))))

(defn- entry-for
  "A fresh session entry. `:seqs` feeds `protocol/stamp`; `:pending` holds
   the approval questions and extension UI requests the session's subscribers
   may answer; `:flows` owns multi-step interaction flows and their cancel
   signals; `:bash` owns the one active interactive `!`/`!!` command;
   `:ui-state` is the last stateful output (statuses, widgets,
   title) a late subscriber receives as a snapshot. `:ops` serializes agent
   operations, moves included, without holding the entry lock that event
   publishing, cancellation and replay need."
  [sess create-opts]
  {:id (:id sess)
   :session sess
   :session-file (:file sess)
   :create-opts create-opts
   :handle (atom nil)
   :listener (atom nil)
   :world-cache (atom nil)
   :config-cache (atom nil)
   :lock (ReentrantLock.)
   :ops (ReentrantLock.)
   :subscribers (atom {})
   :seqs (atom {})
   :records (atom [])
   :pending (atom {})
   :flows (atom {})
   :bash (atom nil)
   :ui-state (atom (empty-output))
   :last-active (atom (now-ms))})

(defn- entry-by-ctx
  [entries ctx]
  (some (fn [[_ entry]]
          (when-let [handle @(:handle entry)]
            (when (srce/inside? ctx (:ctx handle))
              entry)))
        @entries))

(defn- create-entry!
  [entries session create-opts]
  (let [entry (entry-for session create-opts)]
    (swap! entries (fn [m]
                     (if (contains? m (:id entry))
                       m
                       (assoc m (:id entry) entry))))
    (get @entries (:id session))))

(defn- entry-file
  "The stored file for ENTRY, even after its live session value was released."
  [entry]
  (or (:session-file entry)
      (some-> (:session entry) :file)))

(defn- unknown-session!
  [id]
  (throw (ex-info (str "unknown session: " (pr-str id))
                  {:type :kmet.app/unknown-session :session id})))

(defn- find-entry
  "Find session ID in ENTRIES or throw an unknown-session error."
  [entries id]
  (or (get @entries id) (unknown-session! id)))

(defn- session-of!
  "ENTRY's session, reloading a persisted one that was released from memory.
   The reload is serialized by the entry's lock and tracks the session in the
   log index again."
  [entries sessions entry]
  (or (:session entry)
      (locked (:lock entry)
              (fn []
                (let [id (:id entry)]
                  (or (:session (get @entries id))
                      (let [file (entry-file entry)
                            sess (when file
                                   (or ((:get sessions) id)
                                       ((:load sessions) file)))]
                        (when-not sess (unknown-session! id))
                        (swap! entries
                               (fn [m]
                                 (if-let [e (get m id)]
                                   (assoc m id
                                          (if (:session e)
                                            e
                                            (assoc e
                                                   :session sess
                                                   :session-file (or (:file sess) file))))
                                   m)))
                        (or (:session (get @entries id)) sess))))))))

(defn- canonical-file
  [path]
  (try (str (fs/canonicalize path))
       (catch Throwable _ (str path))))

(defn- entry-by-file
  "The registry entry whose session file is PATH, or nil. A deleted or
   not-yet-created file still compares by its literal path."
  [entries path]
  (let [path (canonical-file path)]
    (some (fn [[_ entry]]
            (when (= path (canonical-file (entry-file entry)))
              entry))
          @entries)))

(defn- session-path!
  "PATH canonical when it is an existing `.ednl` file under BASE-DIR; throws a
   typed error otherwise. The socket server passes its own session root, never
   a client-supplied one."
  [path base-dir]
  (let [raw-path path
        path (try (some-> path fs/canonicalize str) (catch Throwable _ nil))
        root (try (some-> base-dir fs/canonicalize str) (catch Throwable _ nil))]
    (when-not (and path root
                   (str/ends-with? path ".ednl")
                   (fs/regular-file? path)
                   (fs/starts-with? (fs/path path) (fs/path root)))
      (throw (ex-info (str "a session path must be an .ednl file under the session root: "
                           (pr-str raw-path))
                      {:type :kmet.app/outside-session-root
                       :path raw-path
                       :base-dir base-dir})))
    path))

(defn- extension-summary
  "One loaded extension as EDN for the loaded-resources panel: identity,
   path and lifecycle state; a failure carries its message, not the throwable."
  [ext]
  (cond-> (select-keys ext [:name :path :kind :fiber-state :waiting-for])
    (:error ext) (assoc :error (some-> (:error ext) ex-message))))

(defn service
  "The `:sessionRegistry` value serving SCOPE over the `:agents` registry and
   the `:sessions` log. OPTS may carry `:max-records` (the replay ring size)
   `:interaction-timeout-ms` (the default flow-step deadline) and
   `:projections` (the derived-state cache to forget on delete/rekey)."
  ([scope agents sessions] (service scope agents sessions {}))
  ([scope agents sessions {:keys [max-records max-pending projections
                                  interaction-timeout-ms]
                           :or {max-records default-max-records
                                max-pending protocol/max-pending-requests
                                interaction-timeout-ms
                                default-interaction-timeout-ms}}]
   (when-not (and (fn? (:create! agents)) (fn? (:dispose! agents)))
     (throw (ex-info "a session registry needs the :agents service"
                     {:type :kmet.app/incomplete-service :missing :agents})))
   (when-not (and (fn? (:create! sessions)) (fn? (:load sessions)))
     (throw (ex-info "a session registry needs the :sessions service"
                     {:type :kmet.app/incomplete-service :missing :sessions})))
   (let [entries (atom {})
         rekey-lock (Object.)
         forget-projection! (fn [session]
                              (when-let [forget (:forget! projections)]
                                (try (forget session)
                                     (catch Throwable t
                                       (debug/log "session registry: projection forget failed: " t)))))
         local-ui (atom nil)
         front-end-for (fn [] (session-front-end scope @local-ui))
         entry-context (fn [entry]
                         (let [sess (fn [] (or (some-> @(:handle entry)
                                                       runtime/session)
                                               (session-of! entries sessions entry)))
                               surface (fn [] (or (some-> @(:handle entry)
                                                          front-end/read-surface)
                                                  (front-end-for)))]
                           (if-let [handle @(:handle entry)]
                             (assoc (runtime/extension-agent-context handle)
                                    :front-end (or (front-end/read-surface handle)
                                                   (front-end-for)))
                             {:session sess
                              :runtime {}
                              :context (fn []
                                         (let [cwd (some-> (sess)
                                                           session/session-cwd)]
                                           (cond-> {} cwd (assoc :cwd cwd))))
                              :front-end (surface)})))
         with-context (fn [entry f]
                        (extensions/call-in-context (entry-context entry) f))
         start-hub-flow! (fn [entry origin opts run]
                           (launch-flow! entry
                                         (cond-> opts
                                           (nil? (:origin opts))
                                           (assoc :origin origin))
                                         run
                                         {:with-context with-context
                                          :max-records max-records
                                          :max-pending max-pending
                                          :interaction-timeout-ms
                                          interaction-timeout-ms}))
         interaction-helper (fn [entry origin]
                              {:session (:id entry)
                               :origin origin
                               :start! (fn
                                         ([run]
                                          (start-hub-flow! entry origin {} run))
                                         ([opts run]
                                          (start-hub-flow! entry origin opts run)))
                               :cancel! (fn [flow-id & [reason]]
                                          (cancel-flow! entry flow-id
                                                        (or reason :cancelled)
                                                        max-records))
                               :cancel-all! (fn [& [reason]]
                                              (cancel-flows! entry
                                                             (or reason :cancelled)
                                                             max-records nil))
                               :flows (fn [] (flow-summaries entry))})
         event-ctx (fn [entry]
                     (or (some-> @(:handle entry) :ctx) scope))
         session-event! (fn [entry type event after]
                          (with-context
                            entry
                            (fn []
                              (let [ctx (event-ctx entry)
                                    result (events/emit! ctx (assoc event :type type))]
                                (when after (after ctx))
                                result))))
         emit-session-event! (fn [entry event]
                               (if-let [handle @(:handle entry)]
                                 (runtime/emit-event! handle event)
                                 (do
                                   (session-event! entry (:type event) event nil)
                                   (publish! entry event max-records))))
         emit-state-change! (fn [entry field]
                              (emit-session-event!
                               entry
                               {:type :session-state-changed :field field}))
         discover-resources! (fn [ctx reason]
                               (try (extensions/discover-resources! ctx reason)
                                    (catch Throwable t
                                      (debug/log
                                       "session-start: resource discovery failed: "
                                       t))))
         add-entry (fn [session create-opts]
                     (locking rekey-lock
                       (create-entry! entries session create-opts)))
         listen! (fn [entry handle]
                   (events/on-every (:ctx handle)
                                    (fn [event] (publish! entry event max-records))))
         stop-listener! (fn [entry]
                          (when-let [dispose @(:listener entry)]
                            (reset! (:listener entry) nil)
                            (try (dispose)
                                 (catch Throwable t
                                   (debug/log "session registry: listener dispose failed: " t)))))
         detach-handle! (fn [entry]
                          (when-let [handle @(:handle entry)]
                            (stop-listener! entry)
                            (reset! (:handle entry) nil)
                            handle))
         rewire-listener! (fn [entry]
                            (stop-listener! entry)
                            (when-let [handle @(:handle entry)]
                              (reset! (:listener entry) (listen! entry handle))))
         ensure-agent! (fn ensure-agent!
                         [entry]
                         (or @(:handle entry)
                             (locked (:lock entry)
                                     (fn []
                                       (or @(:handle entry)
                                           (let [entry-opts (:create-opts entry)
                                                 sess (session-of! entries sessions entry)
                                                 cwd (or (session/session-cwd sess)
                                                         (str (fs/cwd)))
                                                 config (world/config-for cwd entry-opts)
                                                 opts (cond-> (-> entry-opts
                                                                  (dissoc :resume :cwd :session)
                                                                  (assoc :session sess
                                                                         :config config))
                                                        (:presets entry-opts)
                                                        (assoc :setup (presets/setup (:presets entry-opts))))
                                                 handle ((:create! agents) scope opts)]
                                             (front-end/publish! handle (front-end-for))
                                             (reset! (:handle entry) handle)
                                             (reset! (:listener entry)
                                                     (listen! entry handle))
                                             handle))))))
         dispose-handle! (fn [handle]
                           (try ((:dispose! agents) handle)
                                (catch Throwable t
                                  (srce/log! scope :error
                                             "session agent teardown failed" t))))
         release-session! (fn [entry]
                            (when-let [sess (:session entry)]
                              (let [file (or (:file sess) (:session-file entry))]
                                (when (and file
                                           (fs/exists? file)
                                           (empty? @(:subscribers entry))
                                           (nil? @(:handle entry)))
                                  (let [released? (atom false)]
                                    (swap! entries
                                           (fn [m]
                                             (if-let [e (get m (:id entry))]
                                               (if (identical? (:session e) sess)
                                                 (do (reset! released? true)
                                                     (assoc m (:id entry)
                                                            (-> e
                                                                (assoc :session nil
                                                                       :session-file file
                                                                       :records (atom [])
                                                                       :seqs (atom {})
                                                                       :listener nil
                                                                       :pending (atom {})
                                                                       :flows (atom {})
                                                                       :bash (atom nil)
                                                                       :ui-state (atom (empty-output))))))
                                                 m)
                                               m)))
                                    (when @released?
                                      (forget-projection! sess)
                                      (when-let [forget (:forget! sessions)]
                                        (forget sess))))))))
         dispose-entry! (fn [entry]
                          (locked (:lock entry)
                                  (fn []
                                    (when-let [job @(:bash entry)]
                                      (reset! (:abandoned? job) true)
                                      (reset! (:signal job) true)
                                      (reset! (:bash entry) nil))
                                    (when-let [handle (detach-handle! entry)]
                                      (dispose-handle! handle))
                                    (cancel-flows! entry :cancelled max-records nil)
                                    (deny-pending! entry max-records :cancelled)
                                    (release-session! entry))))
         ;; Control ops skip the per-session locks so cancellation and replies
         ;; are never parked behind a blocking move or summary; moves run under
         ;; :ops only, and ordinary ops hold both :ops and :lock.
         lock-free-ops #{:cancel! :abort-compaction! :clear-compaction-queue!
                         :clear-queues! :branch-summary! :when-idle}
         move-ops #{:new-session! :resume-session! :switch-session!
                    :import-session! :fork! :fork-from! :branch-session! :clone!}
         settle-bash! (fn [entry]
                        (when-let [job (locked (:lock entry)
                                               (fn []
                                                 (when-let [job @(:bash entry)]
                                                   (signal-bash-cancel! entry job max-records)
                                                   job)))]
                          (when (= ::timeout
                                   (deref (:done job) bash-settle-ms ::timeout))
                            (reset! (:abandoned? job) true)
                            (locked (:lock entry)
                                    (fn []
                                      (when (identical? job @(:bash entry))
                                        (reset! (:bash entry) nil)))))))
         state-change-fields
         {:set-config! :config
          :set-scoped-models! :scoped-models
          :set-run-options! :run-options
          :set-auto-compaction! :auto-compact
          :set-steering-mode! :steering-mode
          :set-follow-up-mode! :follow-up-mode
          :set-block-images! :block-images
          :set-http-idle-timeout-ms! :http-idle-timeout
          :set-http-total-timeout-ms! :http-total-timeout
          :refresh-loop-stages! :loop-stages
          :apply-run-tools! :active-tools
          :rebuild-system-prompt! :system-prompt
          :set-system-prompt! :system-prompt}
         dispatch-op (fn [op ensure?]
                       (fn [id & args]
                         (let [entry (find-entry entries id)
                               handle! (fn []
                                         (or @(:handle entry)
                                             (when ensure?
                                               (locked (:lock entry)
                                                       (fn []
                                                         (ensure-agent! entry))))))
                               run! (fn [handle]
                                      (when handle
                                        (when ensure?
                                          (reset! (:last-active entry) (now-ms)))
                                        (front-end/publish! handle (front-end-for))
                                        (with-context
                                          entry
                                          (fn [] (apply (get agents op) handle args)))))
                               result (cond
                                        (contains? lock-free-ops op)
                                        (run! (handle!))

                                        (contains? move-ops op)
                                        (locked (:ops entry)
                                                (fn []
                                                  (settle-bash! entry)
                                                  (run! (handle!))))

                                        :else
                                        (locked (:ops entry)
                                                (fn []
                                                  (locked (:lock entry)
                                                          (fn []
                                                            (run! (if ensure?
                                                                    (ensure-agent! entry)
                                                                    @(:handle entry))))))))]
                           (when-let [field (get state-change-fields op)]
                             (emit-state-change! entry field))
                           result)))
         entry-cwd (fn [entry]
                     (str (fs/absolutize
                           (or (session/session-cwd
                                (session-of! entries sessions entry))
                               (str (fs/cwd))))))
         entry-world (fn [entry]
                       (or (some-> @(:handle entry) runtime/session-world)
                           (let [sess (session-of! entries sessions entry)
                                 cwd (entry-cwd entry)
                                 key [(:id sess) (:file sess) cwd]
                                 cache (:world-cache entry)
                                 hit (when (and cache (= key (:key @cache)))
                                       (:world @cache))]
                             (or hit
                                 (let [derived (world/derive-for-ctx scope cwd {})]
                                   (when cache
                                     (reset! cache {:key key :world derived}))
                                   derived)))))
         entry-config (fn [entry]
                        (let [sess (session-of! entries sessions entry)
                              cwd (entry-cwd entry)
                              create-opts (:create-opts entry)
                              key [(:id sess) (:file sess) cwd (hash create-opts)]
                              cache (:config-cache entry)
                              hit (when (and cache (= key (:key @cache)))
                                    (:config @cache))]
                          (or hit
                              (let [derived (runtime/create-opts-config create-opts cwd)]
                                (when cache
                                  (reset! cache {:key key :config derived}))
                                derived))))
         snapshot (fn [entry]
                    (let [handle @(:handle entry)
                          status (when (and handle (:status agents))
                                   ((:status agents) handle))]
                      (views/state (views/session-info
                                    (session-of! entries sessions entry))
                                   handle
                                   (count @(:subscribers entry))
                                   status
                                   (:create-opts entry)
                                   (when-not handle (entry-config entry)))))
         ensured (fn [id]
                   (let [entry (find-entry entries id)]
                     (locked (:lock entry)
                             (fn []
                               (let [handle (ensure-agent! entry)]
                                 (reset! (:last-active entry) (now-ms))
                                 handle)))))
         abort-bash! (fn [id]
                       (let [entry (find-entry entries id)]
                         (locked (:lock entry)
                                 (fn []
                                   (boolean
                                    (when-let [job @(:bash entry)]
                                      (signal-bash-cancel! entry job max-records)))))))
         record-bash-result! (fn [entry job result]
                               (try
                                 (with-context
                                   entry
                                   (fn []
                                     ((:add-bash-result! (:handle job))
                                      (:command job) result
                                      (:exclude-from-context? job))))
                                 (catch Throwable t
                                   (debug/log
                                    "session registry: bash result record failed: "
                                    t))))
         finish-bash! (fn [entry job result]
                        (let [done (:done job)]
                          (try
                            (locked (:lock entry)
                                    (fn []
                                      (when-not @(:abandoned? job)
                                        (record-bash-result! entry job result)
                                        (emit! entry
                                               {:type :bash-end
                                                :bash-id (:id job)
                                                :command (:command job)
                                                :exclude-from-context? (:exclude-from-context? job)
                                                :result result}
                                               max-records))
                                      (when (identical? job @(:bash entry))
                                        (reset! (:bash entry) nil))))
                            (catch Throwable t
                              (debug/log "session registry: bash completion failed: " t))
                            (finally (deliver done true)))))
         start-bash! (fn [id command exclude-from-context?]
                       (let [entry (find-entry entries id)
                             exclude? (boolean exclude-from-context?)]
                         (when-not (and (string? command)
                                        (seq (str/trim command)))
                           (throw (ex-info "bash requires a non-empty :command"
                                           {:type :kmet.app/bad-bash-command
                                            :command command})))
                         (locked (:ops entry)
                                 (fn []
                                   (let [handle (ensure-agent! entry)
                                         sess (session-of! entries sessions entry)
                                         cwd (entry-cwd entry)
                                         shell (or (runtime/shell handle) {})
                                         env (bash-session-env handle sess)
                                         pending? (runtime/turn-running? handle)
                                         bash-id (str "bash-" (random-uuid))
                                         signal (atom false)
                                         job {:id bash-id
                                              :command command
                                              :exclude-from-context? exclude?
                                              :signal signal
                                              :cancel-announced? (atom false)
                                              :abandoned? (atom false)
                                              :done (promise)
                                              :handle handle}
                                         started? (locked (:lock entry)
                                                          (fn []
                                                            (when-not @(:bash entry)
                                                              (reset! (:bash entry) job)
                                                              (emit! entry
                                                                     {:type :bash-start
                                                                      :bash-id bash-id
                                                                      :command command
                                                                      :exclude-from-context? exclude?
                                                                      :pending? pending?
                                                                      :cwd cwd}
                                                                     max-records)
                                                              true)))
                                         worker (fn []
                                                  (try
                                                    (binding [bash-tool/*cancel-signal* signal
                                                              bash-tool/*shell* shell
                                                              bash-tool/*session-env-fn* (constantly env)
                                                              tools-util/*cwd* cwd]
                                                      (session-event! entry :user-bash
                                                                      {:type :user-bash
                                                                       :command command
                                                                       :exclude-from-context? exclude?
                                                                       :cwd cwd}
                                                                      nil))
                                                    (let [result (bash-exec/execute-bash
                                                                  {:command command
                                                                   :cwd cwd
                                                                   :env env
                                                                   :shell-path (:shell-path shell)
                                                                   :command-prefix (:command-prefix shell)
                                                                   :on-chunk (fn [chunk]
                                                                               (when-not @(:abandoned? job)
                                                                                 (emit! entry
                                                                                        {:type :bash-output
                                                                                         :bash-id bash-id
                                                                                         :chunk chunk}
                                                                                        max-records)))
                                                                   :signal signal
                                                                   :spawn-hook nil
                                                                   :timeout interactive-bash-timeout-s})]
                                                      (finish-bash! entry job result))
                                                    (catch Throwable t
                                                      (debug/log "session registry: interactive bash failed: " t)
                                                      (finish-bash! entry job (bash-failure-result t)))))]
                                     (if-not started?
                                       {:started false :reason :busy}
                                       (do
                                         (concurrent/spawn worker)
                                         {:started true :bash-id bash-id})))))))
         persistable-create-opts session/persistable-create-opts
         merge-create-opts (fn [session create-opts]
                             (merge (or (:create-opts (:header session)) {})
                                    create-opts))
         stamp-create-opts (fn [session create-opts]
                             (if-let [opts (and (nil? (:create-opts (:header session)))
                                                (persistable-create-opts create-opts))]
                               (update session :header assoc :create-opts opts)
                               session))
         ;; A rekey either updates the same entry, relocates it, or merges it
         ;; into an entry already registered under the target id. A merge keeps
         ;; the live side (the moving agent wins when both are live) and joins
         ;; both subscriber sets.
         same-id-rekey! (fn [old-id session]
                          (if-let [entry (get @entries old-id)]
                            (let [updated (stamp-create-opts session (:create-opts entry))]
                              (swap! entries update old-id assoc
                                     :session updated
                                     :session-file (or (:file updated)
                                                       (:session-file entry))))
                            (add-entry session {}))
                          old-id)
         moved-entry (fn [base new-id session subscribers]
                       (let [sess (stamp-create-opts session (:create-opts base))]
                         (cond-> (assoc base
                                        :id new-id
                                        :session sess
                                        :session-file (or (:file sess)
                                                          (:session-file base))
                                        :records (atom [])
                                        :seqs (atom {})
                                        :pending (atom {})
                                        :flows (atom {})
                                        :bash (atom nil)
                                        :ui-state (atom (empty-output)))
                           (some? subscribers)
                           (assoc :subscribers (atom subscribers)))))
         ;; a move replaces the stream; an attached client's cursor belongs
         ;; to the old one, so tell it to resync instead of mistaking the new
         ;; stream's first seq for a replay
         notify-stream-reset! (fn [entry]
                                (when-let [record (protocol/wire-record
                                                   (protocol/with-session
                                                     {:type :stream-gap
                                                      :reset? true}
                                                     (:id entry)))]
                                  (broadcast! entry record nil)))
         relocate-entry! (fn [entry old-id new-id session]
                           (locked (:lock entry)
                                   (fn []
                                     (cancel-flows! entry :detached max-records nil)
                                     (deny-pending! entry max-records :detached)
                                     (let [moved (moved-entry entry new-id session nil)]
                                       ;; the listener closes over its entry map;
                                       ;; rebuild it or events keep the old id
                                       ;; and replay ring
                                       (rewire-listener! moved)
                                       (swap! entries (fn [m]
                                                        (-> m
                                                            (dissoc old-id)
                                                            (assoc new-id moved))))
                                       (notify-stream-reset! moved)
                                       new-id))))
         merge-entry! (fn [entry target old-id new-id session]
                        ;; the caller holds rekey-lock; the target's agent is
                        ;; returned for disposal after that lock is released
                        (locked (:lock entry)
                                (fn []
                                  (cancel-flows! entry :detached max-records nil)
                                  (deny-pending! entry max-records :detached)
                                  (locked (:lock target)
                                          (fn []
                                            (cancel-flows! target :detached max-records nil)
                                            (deny-pending! target max-records :detached)
                                            (let [source-handle @(:handle entry)
                                                  target-handle @(:handle target)
                                                  base (if (and (nil? source-handle)
                                                                (some? target-handle))
                                                         target
                                                         entry)
                                                  target-to-dispose
                                                  (when (and source-handle
                                                             target-handle
                                                             (not (identical? source-handle
                                                                              target-handle)))
                                                    target-handle)
                                                  subscribers (merge @(:subscribers target)
                                                                     @(:subscribers entry))]
                                              (when target-to-dispose
                                                ;; detach the target under the
                                                ;; lock; its agent goes after
                                                ;; the rekey lock is free
                                                (detach-handle! target))
                                              (let [moved (moved-entry base new-id session
                                                                       subscribers)]
                                                (rewire-listener! moved)
                                                (swap! entries (fn [m]
                                                                 (-> m
                                                                     (dissoc old-id)
                                                                     (assoc new-id moved))))
                                                (notify-stream-reset! moved)
                                                [new-id target-to-dispose])))))))
         rekey-entry! (fn [old-id session]
                        (let [id (:id session)
                              old-session (some-> (get @entries old-id) :session)
                              [new-id target-to-dispose]
                              (locking rekey-lock
                                (let [entry (get @entries old-id)]
                                  (cond
                                    (= old-id id)
                                    [(same-id-rekey! old-id session) nil]
                                    entry
                                    (if-let [target (get @entries id)]
                                      (merge-entry! entry target old-id id session)
                                      [(relocate-entry! entry old-id id session) nil])
                                    :else
                                    (do (add-entry session {})
                                        [id nil]))))]
                          (when target-to-dispose
                            (dispose-handle! target-to-dispose))
                          (when (not= old-id new-id)
                            (forget-projection! {:id old-id})
                            (when-let [forget (:forget! sessions)]
                              (when old-session (forget old-session))))
                          new-id))
         setting-dispatch (assoc (into {}
                                       (map (fn [op] [op (dispatch-op op true)]))
                                       (concat agent-registry/setting-ops
                                               agent-registry/session-ops))
                                  ;; a resource refresh applies to a live agent; it
                                  ;; must not create an idle one
                                 :refresh-resources! (dispatch-op :refresh-resources! false))
         reload-session! (fn [id]
                           (let [entry (find-entry entries id)
                                 handle @(:handle entry)]
                             (when (and handle (runtime/turn-running? handle))
                               (throw (ex-info "Wait for the current response to finish before reloading."
                                               {:type :kmet.app/turn-running})))
                             (let [all (vec (vals @entries))
                                   emit-lifecycle!
                                   (fn [e type event after]
                                     (session-event! e type event after)
                                     (when-not @(:handle e)
                                       (publish! e event max-records)))]
                               ;; Every session hears the shutdown before the extension host
                               ;; is reloaded, then the start after its world and prompt are
                               ;; re-derived — attached clients refresh their cached state
                               ;; and extensions restore state on every session, not only
                               ;; the connection that asked.
                               (doseq [e all]
                                 (emit-lifecycle! e :session-shutdown
                                                  {:type :session-shutdown :reason :reload}
                                                  nil))
                               (doseq [e all]
                                 (some-> (:world-cache e) (reset! nil))
                                 (some-> (:config-cache e) (reset! nil)))
                               (let [result (lifecycle/reload-process!)]
                                 (doseq [e all]
                                   (let [h @(:handle e)]
                                     (when h
                                       (lifecycle/refresh-session-world!
                                        h (session-of! entries sessions e))
                                       (when-let [op (get agents :refresh-loop-stages!)]
                                         (op h)))
                                     (emit-lifecycle!
                                      e :session-start {:type :session-start :reason :reload}
                                      (fn [ctx] (discover-resources! ctx :reload)))))
                                 (let [sess (session-of! entries sessions entry)
                                       config (or (some-> handle runtime/config)
                                                  (entry-config entry))
                                       pending (lifecycle/pending-fibers scope)]
                                   (cond-> (assoc result
                                                  :config config
                                                  :session (views/session-info sess)
                                                  :restart-required (boolean (seq pending)))
                                     (seq pending) (assoc :pending pending)))))))
         models-changed! (fn []
                           (models/load-models-config! (cfg/get-agent-dir))
                           (doseq [[_ entry] @entries]
                             (emit-state-change! entry :models))
                           nil)
         resources-view! (fn [id]
                           (let [entry (find-entry entries id)]
                             (views/resources-view @(:handle entry)
                                                   (entry-world entry))))
         set-resource! (fn [id {:keys [kind name value] resource-scope :scope}]
                         (let [entry (find-entry entries id)
                               res (or (some-> @(:handle entry) runtime/resources)
                                       (:resources (entry-world entry))
                                       (srce/get scope :resources))]
                           (when-not res
                             (throw (ex-info "the composition mounted no :resources service"
                                             {:type :kmet.app/no-resources-service})))
                           (case resource-scope
                             :global ((:set-global! res) kind name value)
                             :project ((:set-project! res) kind name value)
                             (throw (ex-info (str "unknown resource scope: "
                                                  (pr-str resource-scope))
                                             {:type :kmet.app/bad-resource-scope
                                              :scope resource-scope})))
                           ;; Global selection changes affect every session;
                           ;; a project change affects sessions sharing this cwd.
                           ;; Live handles refresh and publish :resources-change;
                           ;; idle entries drop their cache and publish it directly.
                           (let [cwd (when (= :project resource-scope)
                                       (entry-cwd entry))]
                             (doseq [[_ e] @entries
                                     :when (or (= :global resource-scope)
                                               (= cwd (entry-cwd e)))]
                               (some-> (:world-cache e) (reset! nil))
                               (if-let [handle @(:handle e)]
                                 (runtime/refresh-resources! handle [kind])
                                 (emit-session-event!
                                  e {:type :resources-change :types [kind]}))))
                           [kind]))
         save-setting! (fn [path value]
                         (cfg/save-setting! path value)
                         (when (= path [:http-transport])
                           (net-http/set-transport!
                            (cfg/get-http-transport {:http-transport value})))
                         (doseq [[_ entry] @entries]
                           (some-> (:world-cache entry) (reset! nil))
                           (some-> (:config-cache entry) (reset! nil))
                           (when-let [handle @(:handle entry)]
                             (when (instance? clojure.lang.IAtom (:config handle))
                               (when-let [current (runtime/config handle)]
                                 (runtime/set-config! handle (assoc-in current path value)))))
                           (emit-state-change! entry :config))
                         path)
         set-active-tools! (fn [id names]
                             (let [entry (find-entry entries id)]
                               (runtime/set-active-tools! (ensured id) names)
                               (emit-state-change! entry :active-tools)
                               nil))
         plan-session-import! (fn [id path]
                                (let [entry (find-entry entries id)
                                      sess (session-of! entries sessions entry)
                                      dest-dir (or (some-> (:file sess) fs/parent str)
                                                   (let [config (or (some-> @(:handle entry)
                                                                            runtime/config)
                                                                    (entry-config entry))]
                                                     (runtime/ensure-cwd-session-dir
                                                      (cfg/get-session-dir config)
                                                      (entry-cwd entry))))
                                      plan (session/plan-session-import path dest-dir)]
                                  (-> plan
                                      (dissoc :header)
                                      (assoc :missing-cwd
                                             (views/missing-cwd (:header plan))))))
         render-html! (fn [id]
                        (let [entry (find-entry entries id)
                              sess (session-of! entries sessions entry)
                              handle @(:handle entry)]
                          (if handle
                            (runtime/render-html handle)
                            (session-export/render-html sess))))
         command-ops (assoc setting-dispatch
                            :set-active-tools set-active-tools!
                            :send! (dispatch-op :send! true)
                            :submit! (dispatch-op :submit! true))
         command-move! (fn [id op & args]
                         (let [result (apply (get setting-dispatch op) id args)]
                           (when-let [sess (when (map? result) (:session result))]
                             (rekey-entry! id sess))
                           result))
         execute-command! (fn execute-command! [id text frontend world opts]
                            (let [entry (find-entry entries id)
                                  parsed (commands/find-command-line text frontend)]
                              (when-not (and parsed
                                             (commands/hub-command? (:command parsed)))
                                (throw (ex-info (str "Unknown hub command: "
                                                     (pr-str text))
                                                {:type :kmet.app/unknown-command
                                                 :message text})))
                              (let [c (:command parsed)
                                    handle (if (and (:handler c)
                                                    (not= false
                                                          (:requires-agent? c)))
                                             (ensured id)
                                             @(:handle entry))
                                    port (:ui (front-end-for))
                                    session-fn (fn []
                                                 (or (some-> @(:handle entry)
                                                             runtime/session)
                                                     (session-of! entries sessions entry)))
                                    hub {:session session-fn
                                         :session-info (fn []
                                                         (views/session-info
                                                          (session-fn)))
                                         :config (fn []
                                                   (or (some-> @(:handle entry)
                                                               runtime/config)
                                                       (entry-config entry)))
                                         :save-setting! save-setting!
                                         :call (fn [op & args]
                                                 (apply (get command-ops op)
                                                        id args))
                                         :move! (fn [op & args]
                                                  (apply command-move! id op args))
                                         :plan-import (fn [path]
                                                        (plan-session-import! id path))
                                         :render-html! (fn [] (render-html! id))
                                         :resources-view (fn [] (resources-view! id))
                                         :execute! (fn [text frontend world origin]
                                                     (execute-command!
                                                      id text frontend world
                                                      {:origin origin}))
                                         :session-before-tree!
                                         (fn [event]
                                           (session-event!
                                            entry :session-before-tree event nil))
                                         :set-resource! (fn [spec]
                                                          (set-resource! id spec))}]
                                (with-context
                                  entry
                                  (fn []
                                    (submission/execute-hub-command!
                                     text
                                     {:runtime handle
                                      :ui (ui-port/command-ui port)
                                      :frontend (or frontend :interactive)
                                      :world world
                                      :interaction (interaction-helper
                                                    entry (:origin opts))
                                      :hub hub
                                      :reload! #(reload-session! id)
                                      :models-changed! models-changed!}))))))]
     (merge
      {:create! (fn [{:keys [dir cwd create-opts]}]
                  (let [session ((:create! sessions)
                                 {:dir dir :cwd cwd
                                  :create-opts (persistable-create-opts create-opts)})]
                    (add-entry session create-opts)
                    session))
       :load! (fn [path & [create-opts]]
                (let [session ((:load sessions) path)]
                  (add-entry session (merge-create-opts session create-opts))
                  session))
       :resolve! (fn [id-or-path base-dir & [create-opts]]
                   (let [entry (get @entries id-or-path)
                         session (or (when entry
                                       (session-of! entries sessions entry))
                                     ((:get sessions) id-or-path)
                                     (when-let [path (session/resolve-session-path
                                                      id-or-path base-dir)]
                                       ((:load sessions) path))
                                     (unknown-session! id-or-path))]
                     (add-entry session (merge-create-opts session create-opts))
                     session))
       :rename-session! (fn [path name base-dir]
                          (let [path (session-path! path base-dir)
                                entry (entry-by-file entries path)
                                rename! (fn []
                                          (let [sanitized
                                                (session/sanitize-session-name name)]
                                            (if-let [handle (some-> entry :handle deref)]
                                              (runtime/set-session-name! handle sanitized)
                                              (let [sess (if entry
                                                           (session-of! entries sessions entry)
                                                           ((:load sessions) path))]
                                                (session/append-session-info! sess sanitized)
                                                (when entry
                                                  (publish!
                                                   entry
                                                   {:type :session-info-changed
                                                    :session-file (:file sess)
                                                    :name sanitized}
                                                   max-records))
                                                sanitized))))]
                            (if entry
                              (locked (:lock entry) rename!)
                              (rename!))))
       :delete-session! (fn [path base-dir]
                          (let [path (session-path! path base-dir)
                                entry (entry-by-file entries path)
                                delete! (fn []
                                          (if (and entry
                                                   (or (some? @(:handle entry))
                                                       (seq @(:subscribers entry))))
                                            {:ok false
                                             :method :unlink
                                             :error "cannot delete a live or attached session"}
                                            (try
                                              (let [sess (if entry
                                                           (session-of! entries sessions entry)
                                                           ((:load sessions) path))]
                                                ((:delete! sessions) sess)
                                                (forget-projection! sess)
                                                (when entry
                                                  (swap! entries dissoc (:id entry))))
                                              {:ok true}
                                              (catch Throwable t
                                                {:ok false
                                                 :method :unlink
                                                 :error (ex-message t)}))))]
                            (if entry
                              (locked (:lock entry) delete!)
                              (delete!))))
       :read-session-header (fn [path base-dir]
                              (when (and path (fs/regular-file? path))
                                (session-path! path base-dir)
                                (listing/read-session-header path)))
       :plan-session-import plan-session-import!
       :render-html! render-html!
       :resume-info (fn [id]
                      (let [entry (find-entry entries id)
                            sess (session-of! entries sessions entry)
                            handle @(:handle entry)
                            config (or (some-> handle runtime/config)
                                       (:config (:create-opts entry)))]
                        (when-let [argv (session-resume/resume-args sess config)]
                          {:session-id (:id sess)
                           :session-file (:file sess)
                           :session-dir (cfg/get-session-dir config)
                           :argv argv
                           :cwd (str (fs/absolutize
                                      (or (get-in sess [:header :cwd])
                                          (str (fs/cwd)))))})))
       :export! (fn [id {:keys [format path]}]
                  (let [entry (find-entry entries id)
                        sess (session-of! entries sessions entry)
                        handle @(:handle entry)]
                    (if (= :ednl format)
                      (do
                        (when (or (nil? path) (= "" (str path)))
                          (throw (ex-info "EDNL export needs a path"
                                          {:type :export-error
                                           :path path})))
                        (session-export/export-to-ednl! sess path))
                      (if handle
                        (runtime/export-html! handle {:path path})
                        (session-export/export-to-html!
                         sess
                         (cond-> {}
                           path (assoc :path path)
                           (nil? path) (assoc :cwd
                                              (or (session/session-cwd sess)
                                                  (str (fs/cwd))))))))))
       :adopt! (fn [session create-opts]
                 (let [session (stamp-create-opts session create-opts)]
                   (add-entry session create-opts)
                   session))
       :rekey! rekey-entry!
       :list (fn [base-dir]
               (mapv (fn [info]
                       (let [entry (get @entries (:id info))]
                         (cond-> info
                           entry (assoc :live? (some? @(:handle entry))
                                        :attached (count @(:subscribers entry))))))
                     (session/list-sessions-info base-dir)))
       :session (fn [id]
                  (session-of! entries sessions (find-entry entries id)))
       :entries (fn [id]
                  (let [entry (find-entry entries id)]
                    ((:entries sessions)
                     (session-of! entries sessions entry))))
       :handle (fn [id] @(:handle (find-entry entries id)))
       :state (fn [id]
                (snapshot (find-entry entries id)))
       :commands (fn [id frontend]
                   (let [entry (find-entry entries id)]
                     (views/commands-view @(:handle entry)
                                          (or frontend :rpc)
                                          (entry-world entry))))
       :loaded-resources (fn [id]
                           (let [entry (find-entry entries id)]
                             (assoc (views/loaded-resources-view @(:handle entry)
                                                                 (entry-world entry))
                                    :extensions (mapv extension-summary
                                                      (extensions/get-loaded-extensions)))))
       :system-prompt-options (fn [id]
                                (let [entry (find-entry entries id)
                                      handle @(:handle entry)]
                                  (views/system-prompt-options
                                   handle
                                   (entry-world entry)
                                   (if handle
                                     (runtime/config handle)
                                     (entry-config entry)))))
       :tools (fn [id]
                (views/tools-view @(:handle (find-entry entries id))))
       :resources resources-view!
       :ui-state (fn [id]
                   (let [entry (find-entry entries id)]
                     (output-snapshot @(:ui-state entry) (:id entry))))
       :set-resource! set-resource!
       :save-setting! save-setting!
       :set-active-tools set-active-tools!
       :set-entry-label! (fn [id entry-id label]
                           (let [entry (find-entry entries id)
                                 value (session-tree/set-label!
                                        (session-of! entries sessions entry)
                                        entry-id label)]
                             (emit-state-change! entry :session)
                             value))
       :execute-command! execute-command!
       :tree (fn [id]
               (views/tree-view
                (session-of! entries sessions (find-entry entries id))))
       :ensure! (fn [id]
                  (let [entry (find-entry entries id)]
                    (ensure-agent! entry)))
       :with-context (fn [id f]
                       (with-context (find-entry entries id) f))
       :start-flow! (fn
                      ([id run]
                       (start-hub-flow! (find-entry entries id) nil {} run))
                      ([id opts run]
                       (start-hub-flow! (find-entry entries id) nil opts run)))
       :cancel-flow! (fn [id flow-id & [reason]]
                       (cancel-flow! (find-entry entries id) flow-id
                                     (or reason :cancelled) max-records))
       :flows (fn [id]
                (flow-summaries (find-entry entries id)))
       :set-local-ui! (fn [ui]
                        (reset! local-ui ui)
                        (doseq [[_ entry] @entries]
                          (when-let [handle @(:handle entry)]
                            (front-end/publish! handle (front-end-for))))
                        nil)
       :reload! reload-session!
       :models-changed! models-changed!
       :session-start! (fn [id event]
                         (session-event!
                          (find-entry entries id) :session-start event
                          (fn [ctx]
                            (discover-resources!
                             ctx
                             (if (= :reload (:reason event))
                               :reload
                               :startup)))))
       :session-shutdown! (fn [id event]
                            (session-event! (find-entry entries id)
                                            :session-shutdown event nil))
       :session-before-tree! (fn [id event]
                               (session-event! (find-entry entries id)
                                               :session-before-tree event nil))
       :user-bash! (fn [id event]
                     (session-event! (find-entry entries id)
                                     :user-bash event nil))
       :start-bash! start-bash!
       :abort-bash! abort-bash!
       :attach! (fn [id subscriber {:keys [since]}]
                  (let [entry (find-entry entries id)
                        subscriber-id (subscriber-id! subscriber)
                        since (or since 0)]
                    (locked (:lock entry)
                            (fn []
                              (let [ring @(:records entry)
                                    replay (->> ring
                                                (filter (fn [{:keys [record origin]}]
                                                          (and (> (:seq record) since)
                                                               (delivery-visible?
                                                                origin subscriber-id))))
                                                (mapv :record))
                                    first-seq (some-> ring first :record :seq)
                                    pending (pending-records entry replay since
                                                             subscriber-id)
                                    snapshot (output-snapshot @(:ui-state entry)
                                                              (:id entry))]
                                (swap! (:subscribers entry) assoc subscriber-id subscriber)
                                (reset! (:last-active entry) (now-ms))
                                (doseq [record pending]
                                  ((:send! subscriber) record))
                                (doseq [record replay]
                                  ((:send! subscriber) record))
                                (when snapshot
                                  ((:send! subscriber) snapshot))
                                {:session (views/session-info
                                           (session-of! entries sessions entry))
                                 :seq (get @(:seqs entry) (:id entry) 0)
                                 :first-seq first-seq
                                 :replayed (+ (count pending) (count replay))
                                 :truncated? (boolean
                                              (and first-seq
                                                   (< since (dec first-seq))))})))))
       :detach! (fn [id subscriber-id]
                  (let [entry (find-entry entries id)]
                    (locked (:lock entry)
                            (fn []
                              (swap! (:subscribers entry) dissoc subscriber-id)
                              (if (empty? @(:subscribers entry))
                                (do
                                  (cancel-flows! entry :detached max-records nil)
                                  (deny-pending! entry max-records :detached))
                                (when subscriber-id
                                  (cancel-flows! entry :cancelled max-records
                                                 subscriber-id)
                                  (cancel-pending-by-origin!
                                   entry subscriber-id :cancelled max-records)))
                              nil))))
       :send! (dispatch-op :send! true)
       :submit! (dispatch-op :submit! true)
       :steer! (dispatch-op :steer! true)
       :follow-up! (dispatch-op :follow-up! true)
       :cancel! (dispatch-op :cancel! false)
       :when-idle (dispatch-op :when-idle false)
       :dispose! (fn [id]
                   (dispose-entry! (find-entry entries id))
                   nil)
       :reap! (fn [idle-ms]
                (if-not (pos? idle-ms)
                  []
                  (let [now (now-ms)]
                    (into []
                          (keep (fn [[id entry]]
                                  (locked (:lock entry)
                                          (fn []
                                            (when (and (empty? @(:subscribers entry))
                                                       (nil? @(:bash entry))
                                                       (>= (- now @(:last-active entry))
                                                           idle-ms))
                                              (if-let [handle @(:handle entry)]
                                                (when (and (not (runtime/turn-running? handle))
                                                           (not (runtime/compacting? handle)))
                                                  (dispose-entry! entry)
                                                  id)
                                                ;; An empty session that never reached
                                                ;; the log has nothing to reattach to.
                                                (let [file (entry-file entry)]
                                                  (when-not (and file (fs/exists? file))
                                                    (cancel-flows! entry :detached
                                                                   max-records nil)
                                                    (swap! entries dissoc id)
                                                    id))))))))
                          @entries))))
       :ask! (fn [ctx request]
               (if-let [entry (entry-by-ctx entries ctx)]
                 (let [id (str "req-" (random-uuid))
                       answer (promise)
                       record (cond-> {:type :request
                                       :id id
                                       :method :ask
                                       :tool-name (:tool-name request)
                                       :args (:args request)
                                       :tool-call-id (:tool-call-id request)}
                                (:reason request) (assoc :reason (:reason request))
                                (:call request) (assoc :call (:call request)))
                       signal (:signal request)
                       asked? (= :published
                                 (publish-pending!
                                  entry id
                                  {:answer answer :ui? false
                                   :scope :session}
                                  record max-records max-pending))]
                   (if asked?
                     (loop []
                       (cond
                         (realized? answer) @answer
                         (and signal @signal)
                         (do
                           (resolve-pending!
                            entry id
                            (constantly permissions/cancelled-answer)
                            :cancelled max-records)
                           @answer)
                         :else (do (Thread/sleep 20) (recur))))
                     (permissions/no-approver ctx request)))
                 (permissions/no-approver ctx request)))
       :request! (fn
                   ([id request]
                    (request-pending! (find-entry entries id) request {}
                                      max-records max-pending))
                   ([id request opts]
                    (request-pending! (find-entry entries id) request opts
                                      max-records max-pending)))
       :respond! (fn
                   ([session-id record]
                    (respond-request! entries session-id record nil max-records))
                   ([session-id record origin]
                    (respond-request! entries session-id record origin
                                      max-records)))
       :ui! (fn [id record]
              (let [entry (find-entry entries id)]
                (locked (:lock entry)
                        (fn []
                          (let [record (protocol/ui-request record)]
                            (swap! (:ui-state entry) apply-output record)
                            (emit! entry record max-records))))))}
      setting-dispatch))))

(defn- serve
  "The `:session-registry` row: the session-keyed runtime over the injected
   agent registry and session log, provided into the mount site's scope. The
   hub owns the slash-command catalog, so mounting the registry registers the
   hub commands once for every transport (in-process TUI and server)."
  [ctx _config]
  (let [scope (:parent ctx)]
    (builtins/register-hub-commands! (fn [] (or (root/ctx) scope)))
    (srce/provide! ctx :sessionRegistry
                   (service scope
                            (srce/get ctx :agents)
                            (srce/get ctx :sessions)
                            {:projections (srce/get ctx :projections)})
                   {:in scope})))

(srce/defplugin plugin
  {:name :session-registry
   :inject [:agents :sessions]
   :provide #{:sessionRegistry}
   :apply serve})
