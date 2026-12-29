(ns kmet.app.tools.bash
  "Bash tool implementation — delegates to kmet.app.tools.bash-executor for execution.
   Pi: bash tool wraps createLocalBashOperations, same engine as ! commands.
   create-tool is pi's createBashTool/createShellToolDefinition — the
   `:tool/bash` row mounts (create-tool) itself, and extension-built bash tools
   are the same record.
   Streams live output via an optional on-update callback (pi: onUpdate)."
  (:require [kmet.app.tools.bash-executor :as bash-exec]
            [kmet.app.tools.bash-output :as bash-out]
            [kmet.app.tools.registry :as registry]
            [kmet.app.tools.tool :as tool]
            [kmet.app.tools.util :as tool-util]
            [kmet.host.concurrent :as concurrent]
            [kmet.srce.core :as srce]))

(defn title
  "Quiet one-liner body for the bash tool: the shell prompt `$ <cmd>`
   (matching the collapsed bash call line) — pure data, or nil when the
   command is missing/empty (the quiet branch falls back to the tool name).
   A leading `cd <session cwd> &&` is dropped: the shell already starts
   there, and the quiet line is the one place that hop is pure noise (the
   collapsed/expanded call line keeps the command verbatim). Nil-safe over
   partial streaming args."
  [args]
  (when-let [cmd (tool-util/title-str-arg args :command)]
    (str "$ " (tool-util/strip-cwd-cd-prefix cmd (tool-util/cwd)))))

(def ^:private update-throttle-ms 100)  ;; pi: BASH_UPDATE_THROTTLE_MS
(def ^:private max-live-bytes (* 50 1024))  ;; pi: DEFAULT_MAX_BYTES

(def ^:dynamic *cancel-signal*
  "Cancel-signal atom for bash execution (pi passes an AbortSignal to tool
   execute). Bound by kmet.app.loop around each agent run and by the interactive
   ! flow around the user-bash emit, so Escape cancels bash everywhere — the
   loop's own tool futures AND extension code (custom tool executes, event
   handlers) that calls execute-tool. nil outside those paths."
  nil)

(def ^:dynamic *session-env-fn*
  "0-arg fn returning the KMET_* session env map for the current run, or nil
   (pi: exposeSessionEnvironment + the execute ctx — see session-env). Bound
   by kmet.app.loop around each agent run and by the interactive ! flow; nil
   outside those paths. A fn, not a map: the values resolve per execution
   (pi reads ctx per call), so a mid-run model/thinking change is reflected."
  nil)

(def ^:dynamic *shell*
  "The run's `:shell` service value — `{:shell-path … :command-prefix …}` — or
   nil outside a run (pi: the shellPath/commandPrefix settings read at tool
   creation and in executeBash). Bound by kmet.app.loop around each agent run
   and by the hub's interactive ! worker, so a bash tool built once at load time (the
   built-in registry entry) runs with the settings of the agent that runs it:
   two agents in one process can run two shells, which the process atom this
   replaced could not say (docs/architecture.md § Service catalog)."
  nil)

(defn session-env
  "KMET_* session metadata for a bash command's environment (pi:
   resolveSpawnContext): KMET_SESSION_ID, KMET_SESSION_FILE (when the session
   is persisted), KMET_PROVIDER, KMET_MODEL, KMET_REASONING_LEVEL (including
   :off — pi sets it whenever a level is present). Keys whose value is absent
   are omitted; nil returns {}."
  [{:keys [session provider model thinking-level]}]
  (cond-> {}
    (:id session) (assoc "KMET_SESSION_ID" (str (:id session)))
    (:file session) (assoc "KMET_SESSION_FILE" (str (:file session)))
    (some? provider) (assoc "KMET_PROVIDER" (name provider))
    (some? model) (assoc "KMET_MODEL" (str model))
    (some? thinking-level) (assoc "KMET_REASONING_LEVEL" (name thinking-level))))

(def ^:private default-description
  ;; Pi: bashToolConfig description — the shellName/truncate-defaults
  ;; interpolation of core/tools/bash.ts.
  (str "Execute a bash command in the current working directory. "
       "Returns stdout and stderr. Output is truncated to last "
       bash-out/DEFAULT-MAX-LINES " lines or "
       (quot bash-out/DEFAULT-MAX-BYTES 1024)
       "KB (whichever is hit first). If truncated, full output "
       "is saved to a temp file. Optionally provide a timeout "
       "in seconds."))

(def ^:private session-env-guideline
  ;; Pi: bashToolSystemPromptContribution.guidelines (PI_* → KMET_*)
  "You can inspect KMET_* environment variables for current model and session details.")

(defn- truncation-footer
  "Pi's formatOutput footer: the model sees which slice of the output it got
   and where the full text lives. A byte cut through a single over-long line
   names the last-line size; a line cut names the line range; a byte cut on
   whole lines names the byte limit."
  [truncation full-output-path]
  (when (and truncation full-output-path)
    (let [total-lines (:total-lines truncation)
          output-lines (:output-lines truncation)
          start-line (+ (- total-lines output-lines) 1)
          end-line total-lines]
      (cond
        (:last-line-partial truncation)
        (str "\n\n[Showing last " (bash-out/format-size (:output-bytes truncation))
             " of line " end-line
             " (line is " (bash-out/format-size (:last-line-bytes truncation))
             "). Full output: " full-output-path "]")

        (= :lines (:truncated-by truncation))
        (str "\n\n[Showing lines " start-line "-" end-line " of " total-lines
             ". Full output: " full-output-path "]")

        :else
        (str "\n\n[Showing lines " start-line "-" end-line " of " total-lines
             " (" (bash-out/format-size bash-out/DEFAULT-MAX-BYTES) " limit)"
             ". Full output: " full-output-path "]")))))

(defn- truncation-details
  "The structured truncation details used by the eval :as :map result."
  [truncation full-output-path]
  {:total-lines (:total-lines truncation)
   :total-bytes (:total-bytes truncation)
   :shown-lines (:output-lines truncation)
   :output-bytes (:output-bytes truncation)
   :truncated-by (:truncated-by truncation)
   :last-line-partial (:last-line-partial truncation)
   :last-line-bytes (:last-line-bytes truncation)
   :max-bytes (:max-bytes truncation)
   :max-lines (:max-lines truncation)
   :full-output-path full-output-path})

(defn- result-map
  "The model-facing result of an executor RESULT (pi: formatOutput +
   appendStatus): empty command output shows \"(no output)\", a throw keeps its
   status (and partial output for abort/timeout), and truncation details
   survive when the tool returns rather than throws. STRUCTURED? adds the
   eval-only fields (:exit-code, :output, flags, and truncation details when
   truncated); the model-facing tool keeps its original shape."
  [result timeout structured?]
  (let [{:keys [output exit-code cancelled truncated truncation full-output-path
                timed-out failed timeout-seconds]} result
        footer (truncation-footer truncation full-output-path)
        common (when structured?
                 {:exit-code exit-code
                  :output (or output "")
                  :truncated? (boolean truncated)
                  :full-output-path full-output-path
                  :cancelled (boolean cancelled)
                  :timed-out (boolean timed-out)
                  :failed (boolean failed)})]
    (if cancelled
      ;; Pi: appendStatus — only adds \n\n separator when there is output
      (cond-> (merge common
                     {:content (str (when (seq (str output footer)) (str output footer "\n\n"))
                                    "Command aborted")
                      :is-error true})
        (and structured? truncated)
        (assoc :truncation (truncation-details truncation full-output-path)))
      (let [is-error (boolean (or timed-out failed (not= exit-code 0)))
            base (if (and (not (or timed-out failed)) (empty? output))
                   "(no output)"
                   output)
            status (cond
                     timed-out (str "Command timed out after "
                                    (or timeout-seconds timeout "?") " seconds")
                     ;; the failure text already carries the error
                     failed nil
                     (nil? exit-code) "Command terminated without an exit code"
                     (not= 0 exit-code) (str "Command exited with code " exit-code)
                     :else nil)
            content (if status
                      (str (when (seq (str base footer))
                             (str base footer "\n\n"))
                           status)
                      (str base footer))]
        (cond-> (merge common {:content content :is-error is-error})
          (and truncated (or structured? (not (or timed-out failed))))
          (assoc :truncation (truncation-details truncation full-output-path)))))))

(defn run-bash
  "Execute through the shared executor with the tool's spawn options (pi: the
   BashToolOptions an execute closure closes over). ARGS may carry :cwd,
   :max-lines and :max-bytes in addition to the tool's :command and :timeout."
  [args on-update {:keys [shell-args temp-file-prefix spawn-hook
                          expose-session-env? operations shell-path command-prefix
                          structured?]}]
  (let [;; an explicit tool option wins; otherwise the run's :shell service
        shell-path (or shell-path (:shell-path *shell*))
        command-prefix (or command-prefix (:command-prefix *shell*))
        {:keys [command timeout cwd max-lines max-bytes]} args
        live-chunks (atom [])  ;; whole decoded chunks — no mid-string truncation
        live-bytes (atom 0)
        last-update (atom 0)
        trim-live! (fn []
                     ;; Pi: OutputAccumulator rolling tail — drop leading chunks
                     ;; until the live buffer fits in max-live-bytes
                     (loop []
                       (when (and (> @live-bytes max-live-bytes) (seq @live-chunks))
                         (let [c (first @live-chunks)]
                           (swap! live-chunks subvec 1)
                           (swap! live-bytes - (bash-out/byte-length c))
                           (recur)))))
        send-update (fn []
                      (when (and on-update (pos? @live-bytes))
                        (let [now (concurrent/monotonic-ms)]
                          (when (>= (- now @last-update) update-throttle-ms)
                            (reset! last-update now)
                            (on-update {:content (apply str @live-chunks)
                                        :is-partial true})))))]
    (try
      (let [result (bash-exec/execute-bash
                    {:command command
                     :cwd (tool-util/resolve-tool-path
                           (or (some-> cwd str) (tool-util/cwd)))
                     :timeout timeout  ;; nil = no timeout (pi: optional, no default)
                     :signal *cancel-signal*  ;; agent-loop cancel (pi: AbortSignal)
                     :env (when (and expose-session-env? *session-env-fn*)
                            (*session-env-fn*))  ;; pi: resolveSpawnContext
                     :command-prefix command-prefix  ;; pi: commandPrefix
                     :shell-path shell-path  ;; pi: shellPath
                     :shell-args shell-args  ;; pi: ShellConfig args
                     :temp-file-prefix temp-file-prefix  ;; pi: tempFilePrefix
                     :spawn-hook spawn-hook  ;; pi: BashSpawnHook
                     :operations operations  ;; pi: BashOperations
                     :on-chunk (fn [chunk]
                                 (swap! live-chunks conj chunk)
                                 (swap! live-bytes + (bash-out/byte-length chunk))
                                 (trim-live!)
                                 (send-update))
                     :max-lines (or max-lines bash-out/DEFAULT-MAX-LINES)
                     :max-bytes (or max-bytes bash-out/DEFAULT-MAX-BYTES)})]
        (result-map result timeout structured?))
      (catch Exception e
        (let [message (str (ex-message e))]
          (cond-> {:content message :is-error true}
            structured?
            (merge {:output message
                    :exit-code nil
                    :truncated? false
                    :cancelled false
                    :timed-out false
                    :failed true})))))))

(defn create-tool
  "Build a bash Tool record (pi: createBashTool/createShellToolDefinition —
   the `:tool/bash` row mounts (create-tool), the same record an extension
   builds). OPTS mirrors pi's
   BashToolOptions plus the tool-facing fields:
     :name                — tool name (default \"bash\"; registering that name
                            replaces the built-in tool)
     :label               — display label (default \"bash\")
     :description         — provider-facing description (default: pi's)
     :command-prefix      — command prepended to every command (pi: commandPrefix;
                            default: the run's :shell service)
     :shell-path          — custom shell binary (pi: shellPath; default: the
                            run's :shell service)
     :shell-args          — explicit argv template for the shell binary
                            (pi: ShellConfig args) — the command is appended
                            as the final argv element; overrides the
                            platform heuristics (cmd /c, WSL -s, sh -c)
     :temp-file-prefix    — name prefix of the spill file a truncated output
                            is saved to (pi: tempFilePrefix; default
                            'kmet-bash-')
     :spawn-hook          — (fn [{:keys [command cwd env]}] → same map) run
                            before spawn, after the KMET_* session env is
                            injected (pi: BashSpawnHook)
     :expose-session-env? — inject the run's KMET_* session env and the prompt
                            guideline (default true, pi:
                            exposeSessionEnvironment)
     :operations          — custom executor (pi: BashOperations)
   The closure keeps the built-in streaming contract (:streams? — a
   (fn [args on-update]) execute)."
  ([] (create-tool {}))
  ([{:keys [name label description command-prefix shell-path shell-args temp-file-prefix
            spawn-hook expose-session-env? operations]}]
   (let [expose-session-env? (if (some? expose-session-env?) expose-session-env? true)]
     (tool/make-tool
      :name (or name "bash")
      :label (or label "bash")
      :description (or description default-description)
      :prompt-snippet "Execute bash commands (ls, grep, find, etc.)"
      ;; pi: promptGuidelines are the contribution's, gated on
      ;; exposeSessionEnvironment (bashToolConfig.promptGuidelines)
      :prompt-guidelines (when expose-session-env? [session-env-guideline])
      :params {:command {:type :string :description "Shell command to execute"}
               :timeout {:type :number :description "Timeout in seconds (optional, no default timeout)" :optional? true}}
      :constrained-sampling {:type :json-schema :strict :prefer}
      :execute (fn [args & [on-update]]
                 (run-bash args on-update
                           {:command-prefix command-prefix
                            :shell-path shell-path
                            :shell-args shell-args
                            :temp-file-prefix temp-file-prefix
                            :spawn-hook spawn-hook
                            :expose-session-env? expose-session-env?
                            :operations operations}))
      :streams? true
      ;; the runner tool: the transcript keeps the Elapsed/Took tail line
      ;; (tool-execution :status) for its whole life
      :status true
      :title title))))

;; ─── The tool and its row ────────────────────

(def definition
  "The `bash` tool's record — what the `:tool/bash` row mounts."
  (create-tool))

(srce/defplugin plugin
  {:name :tool/bash
   :inject [:tools]
   :apply (fn [ctx config] (registry/mount-tool! ctx definition config))})
