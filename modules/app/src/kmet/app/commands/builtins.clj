(ns kmet.app.commands.builtins
  "Engine-portable builtin slash commands: they run against the command
   ctx's :runtime — a front end's agent handle — and the shared command-UI
   capabilities (:message, :info, :warning, :set-title), so any front end
   can dispatch them. A front end with no local agent supplies the optional
   :remote operations (continue, session, name, compaction, agent ctx)
   instead. The interactive mode registers its view-bound commands itself
   (kmet.ui.tui.interactive.builtins)."
  (:require [clojure.string :as str]
            [kmet.app.client.world :as client-world]
            [kmet.app.debug :as debug]
            [kmet.app.commands :as commands]
            [kmet.app.commands.auth :as auth-commands]
            [kmet.app.commands.session :as session-commands]
            [kmet.app.commands.settings :as settings-commands]
            [kmet.app.loop.state :as loop-state]
            [kmet.app.root :as root]
            [kmet.app.session.core :as session]
            [kmet.app.session.export :as session-export]
            [kmet.app.session.runtime :as runtime]
            [kmet.app.libs.path :as path]
            [kmet.app.inspect :as inspect]))

(defn- handle-continue
  [{:keys [ui remote] engine :runtime} _]
  (if remote
    (cond
      ((:turn-running? remote))
      (commands/call-ui ui :info "Continue" "Wait for the current response to finish before continuing.")

      ((:compacting? remote))
      (commands/call-ui ui :info "Continue" "Wait for the in-progress compaction to finish before continuing.")

      ((:empty-context? remote))
      (commands/call-ui ui :info "Continue" "No conversation to continue.")

      :else
      (do (debug/log "/continue command")
          ((:continue! remote))))
    (let [agent-state (runtime/agent-state engine)]
      (cond
        ;; A run may have ended in :error (network failure, retries exhausted)
        ;; — that's exactly when /continue is useful, so only actively-running
        ;; states refuse. Both the UI turn flag (set synchronously on submit)
        ;; and the agent status (:thinking/:executing, set by the run future)
        ;; are checked.
        (or (runtime/turn-running? engine)
            (contains? #{:thinking :executing} @(:status agent-state)))
        (commands/call-ui ui :info "Continue" "Wait for the current response to finish before continuing.")

        @(:compacting? agent-state)
        (commands/call-ui ui :info "Continue" "Wait for the in-progress compaction to finish before continuing.")

        (empty? (loop-state/get-context agent-state))
        (commands/call-ui ui :info "Continue" "No conversation to continue.")

        :else
        (do (debug/log "/continue command")
            ;; The handle's :send! starts with no message, which is what
            ;; /continue means. A front end always hands its commands a handle;
            ;; without one there is no run to continue.
            (if-let [send! (:send! engine)]
              (send! nil {:target :next-turn})
              (commands/call-ui ui :warning "This front end cannot continue the session.")))))))

(defn- handle-name
  [{:keys [ui remote] engine :runtime} args]
  (let [sess (if remote ((:session remote)) (runtime/session engine))]
    (cond
      (nil? sess)
      (commands/call-ui ui :message "No active session.")

      (seq args)
      (let [sanitized (if remote
                        ((:set-session-name! remote) args)
                        (runtime/set-session-name! engine args))]
        (commands/call-ui ui :set-title)
        (when-not (= args sanitized)
          ;; pi: warn when normalization changed the input
          (commands/call-ui ui :warning (str "Session name was normalized from " (pr-str args)
                                             " to " (pr-str sanitized))))
        (commands/call-ui ui :info "Name" (str "Session name set: " sanitized)))

      :else
      (if-let [current (session/get-session-name sess)]
        (commands/call-ui ui :info "Name" (str "Session name: " current))
        (commands/call-ui ui :warning "Usage: /name <name>")))))

(defn- export-path
  "Write SESS as FORMAT. A remote front end must supply `:export!`; a
   remote handle without one fails instead of silently writing on the client.
   A hub command carries the connection `:world`, so an explicit target path
   is checked against the hub's trust boundary before writing."
  [remote engine sess format arg world]
  (if remote
    (if-let [export! (:export! remote)]
      (export! {:format format :path arg})
      (throw (ex-info "this remote front end has no server-side export"
                      {:type :kmet.app/unsupported-export
                       :format format})))
    (let [target (if (and world (some? arg))
                   (client-world/check-export-path! world arg)
                   arg)]
      (if (= :ednl format)
        (session-export/export-to-ednl! sess target)
        (runtime/export-html! engine {:path target})))))

(defn- handle-export
  [{:keys [ui remote world] engine :runtime} args]
  (let [sess (if remote ((:session remote)) (runtime/session engine))
        arg (path/parse-path-argument args)
        arg-lower (str/lower-case (or arg ""))]
    (cond
      (nil? sess)
      (commands/call-ui ui :info "Export" "No active session.")

      (str/ends-with? arg-lower ".jsonl")
      (commands/call-ui ui :info "Export" "JSONL export is not supported — kmet sessions are EDNL. Use /export <path.ednl> or /export <path.html>.")

      :else
      (try
        (let [format (if (str/ends-with? arg-lower ".ednl") :ednl :html)
              path (export-path remote engine sess format arg world)]
          (commands/call-ui ui :info "Export" (str "Session exported to: " path)))
        (catch Exception e
          (commands/call-ui ui :info "Export" (str "Failed to export session: "
                                                   (or (ex-message e) (str e)))))))))

(defn- parse-compact-args
  "Parse /compact's arguments: a leading keep:N is a structured cut option;
   the rest is custom instructions. keep:N alone is valid; a malformed
   keep: prefix is reported instead of being passed as prose."
  [args]
  (let [arg (str/trim (or args ""))]
    (cond
      (empty? arg)
      {:custom-instructions nil :keep-user-turns nil}

      (not (str/starts-with? (str/lower-case arg) "keep:"))
      {:custom-instructions arg :keep-user-turns nil}

      :else
      (if-let [[_ n rest] (re-matches #"(?i)keep:(\d+)(?:\s+(?s)(.*))?" arg)]
        (let [keep (parse-long n)
              instructions (let [r (str/trim (or rest ""))]
                             (when (seq r) r))]
          (if (some? keep)
            {:custom-instructions instructions :keep-user-turns keep}
            {:error "Usage: /compact [keep:N] [instructions]"}))
        {:error "Usage: /compact [keep:N] [instructions]"}))))

(defn- handle-compact
  [{:keys [ui remote] engine :runtime} args]
  (let [{:keys [custom-instructions keep-user-turns error]} (parse-compact-args args)]
    (if error
      (commands/call-ui ui :warning (str "Compact: " error))
      ;; A front end always hands its commands a handle; the handle owns the
      ;; deferred-compaction queue a running prompt fills.
      (if-let [request (if remote
                         (:request-compaction! remote)
                         (:request-compaction! engine))]
        (try
          (case (request custom-instructions
                         {:keep-user-turns keep-user-turns
                          :on-complete
                          (fn [result]
                            (when-not (= :aborted result)
                              ;; pi: handleCompactCommand ignores the thrown
                              ;; compaction error — compaction_end surfaces it
                              ;; (showError for manual); the completion reply
                              ;; is only for success and nothing-to-compact.
                              (commands/call-ui ui :info "Compact"
                                                (if result
                                                  "Session compacted."
                                                  "Nothing to compact (session too small)."))))})
            ;; A run in flight defers the compaction (kmet's cancel is cooperative,
            ;; so compacting under a live run would race it — pi instead aborts the
            ;; run first).
            :scheduled
            (commands/call-ui ui :info "Compact"
                              "Compaction scheduled — it will run when the current response finishes.")

            :compacting
            (commands/call-ui ui :info "Compact" "Compaction already in progress.")

            ;; :started — the completion reply arrives through :on-complete
            nil)
          (catch Exception e
            (commands/call-ui ui :warning
                              (str "Compact: " (or (ex-message e) (str e))))))
        (commands/call-ui ui :warning "This front end cannot compact the session.")))))

(defn- handle-units
  "Show the process's unit tree: one flat line per ctx and per mounted fiber,
   with a pending fiber's `waiting-for` and a failed one's error, and each
   fiber's state, `inject`, `provides` and effect labels (`kmet.app.inspect`).

   ROOT-CTX-FN returns the ctx to render and is read per invocation, so a root
   booted after registration is the one rendered. It is the **process root**,
   not the command's agent: the rows `/units` exists to show are mounts under
   the root (the same tree `--dump-state` prints), while an agent's ctx holds
   what a preset composed on it. An engine with no root behind it renders its
   own agent ctx — the most specific tree a bare engine can answer."
  [root-ctx-fn {:keys [ui remote] engine :runtime} _]
  (commands/call-ui ui :info "Units"
                    (inspect/units (or (root-ctx-fn)
                                       (if remote ((:agent-ctx remote)) (runtime/agent-ctx engine))))))

(defn register-runtime-commands!
  "Register the engine-portable, hub-owned builtins on the app root. A
   front end calls this with its builtin registration and ROOT-CTX-FN, the
   process root ctx `/units` renders — read per invocation, so a root booted
   after registration is the one rendered. The commands carry `:scope :hub`
   and are exposed through `get-commands`; `/units` runs without creating an
   agent (`:requires-agent? false`)."
  [root-ctx-fn]
  (commands/register-builtin!

   {:name "units"
    :description "List the ctx tree: mounted units, their state and what they wait for"
    :scope :hub
    :requires-agent? false
    :handler (partial handle-units root-ctx-fn)})
  (commands/register-builtin!

   {:name "continue"
    :description "Continue where the agent left off (e.g. after a network error)"
    :scope :hub
    :handler handle-continue})
  (commands/register-builtin!

   {:name "name"
    :description "Set session display name"
    :argument-hint "<name>"
    :scope :hub
    :handler handle-name})
  (commands/register-builtin!

   {:name "export"
    :description "Export session to HTML or EDNL (JSONL is not supported)"
    :argument-hint "<path.html|path.ednl>"
    :scope :hub
    :handler handle-export})
  (commands/register-builtin!

   {:name "compact"
    :description "Manually compact the session context"
    :argument-hint "[keep:N] [instructions]"
    :scope :hub
    :handler handle-compact})
  (auth-commands/register-commands!))

(defn- handle-reload
  "Reload the hub's settings, extensions, resources, catalogs and every
   session's world/prompt through the registry; report the outcome."
  [{:keys [ui reload!]} _]
  (if reload!
    (try
      (let [result (reload!)]
        (if (:restart-required result)
          (commands/call-ui ui :warning
                            (str "Reloaded; restart required for pending rows: "
                                 (str/join ", " (map #(or (:name %) "unnamed")
                                                     (:pending result)))))
          (commands/call-ui ui :info "Reload"
                            "Reloaded settings, extensions, resources and session prompts.")))
      (catch Exception e
        (commands/call-ui ui :warning (str "Reload: " (or (ex-message e) (str e))))))
    (commands/call-ui ui :warning "This front end cannot reload the process.")))

(defn register-hub-commands!
  "Register every hub-owned slash command: the portable runtime builtins,
   the session-affecting interactive commands and `/reload`. ROOT-CTX-FN
   answers `/units`; the 1-arity reads the process root. A hub composition
   calls this once when its session registry mounts, so the hub catalog is
   authoritative and client-side registries hold only view commands."
  ([] (register-hub-commands! root/ctx))
  ([root-ctx-fn]
   (register-runtime-commands! root-ctx-fn)
   (session-commands/register-commands!)
   (settings-commands/register-commands!)
   (commands/register-builtin!
    {:name "reload"
     :description "Reload settings, extensions, resources and every session's world"
     :scope :hub
     :requires-agent? false
     :handler handle-reload})
   nil))
