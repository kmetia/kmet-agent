(ns kmet.app.commands.session
  "Hub-owned session-affecting slash commands.

   These commands run on the hub over the session registry: session moves
   (`/new`, `/resume`, `/fork`, `/clone`, `/tree`, `/import`), model and
   thinking actions (`/model`, `/thinking`), session output (`/session`,
   `/share`) and `/followup`. Selection and settings forms (`/tools`,
   `/scoped-models`, `/config`, `/settings`) live in
   `kmet.app.commands.settings`. Multi-step actions use the registry's
   one-shot interaction flows (`:interaction`), so the same commands run for
   in-process and attached TUI clients; front-end view commands (`/help`,
   `/hotkeys`, `/quit`, `/copy`, `/theme`) stay local to the TUI."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [kmet.ai.models :as models]
            [kmet.app.client.world :as client-world]
            [kmet.app.commands :as commands]
            [kmet.app.commands.common :refer [ask-select ask-value
                                              hub-call hub-config hub-move
                                              hub-save hub-session model-full-id
                                              safe! short-id start-flow!]]
            [kmet.app.config :as cfg]
            [kmet.app.libs.path :as path]
            [kmet.app.model-resolver :as resolver]
            [kmet.app.session.core :as session]
            [kmet.app.session.listing :as listing]
            [kmet.app.session.runtime :as runtime]
            [kmet.app.session.submission :as submission]
            [kmet.app.share :as share]))

;; ── command context helpers ───────────────────────────────────────────────

(defn- turn-running? [runtime]
  (boolean (and runtime (runtime/turn-running? runtime))))

(defn- compacting? [runtime]
  (boolean (and runtime (runtime/compacting? runtime))))

(defn- resolve-against [base path]
  (let [expanded (fs/expand-home (str path))]
    (if (fs/absolute? expanded)
      (str (fs/absolutize expanded))
      (str (fs/absolutize (fs/path (str base) expanded))))))

(defn- path-base [ctx]
  (let [runtime (:runtime ctx)
        world (:world ctx)]
    (or (:cwd (when (map? world) world))
        (when runtime (runtime/cwd runtime))
        (str (fs/cwd)))))

(defn- resolve-model-ids [ids]
  (vec (keep (fn [id]
               (when (string? id)
                 (when-let [slash (str/index-of id "/")]
                   (models/get-model (keyword (subs id 0 slash))
                                     (subs id (inc slash))))))
             ids)))

(defn- session-models [runtime]
  (let [ids (when runtime (runtime/scoped-models runtime))]
    (if (seq ids)
      (resolve-model-ids ids)
      (vec (models/get-available)))))

;; ── /session ──────────────────────────────────────────────────────────────

(defn- format-tokens [n]
  (let [n (long (or n 0))]
    (cond
      (< n 1000) (str n)
      (< n 10000) (str (format "%.1f" (/ (double n) 1000.0)) "k")
      (< n 1000000) (str (Math/round (double (/ n 1000))) "k")
      (< n 10000000) (str (format "%.1f" (/ (double n) 1000000.0)) "M")
      :else (str (Math/round (double (/ n 1000000))) "M"))))

(defn- tool-usage-text
  "Per-tool result-token attribution for /session: each tool's call count and
   estimated result tokens (chars/4), highest token count first, with a total
   line. Nil when the session has no tool results."
  [sess]
  (let [{:keys [total] :as usage} (session/tool-usage sess)]
    (when (pos? (:calls total 0))
      (let [rows (sort-by (comp - :tokens val) (dissoc usage :total))
            width (apply max (map (fn [[tool _]] (count (name tool))) rows))
            label (fn [tool] (format (str "%-" (+ width 2) "s") (str tool ":")))
            row (fn [tool {:keys [calls tokens]}]
                  (str "  " (label tool) calls " calls, "
                       (format-tokens tokens) " tokens"))]
        (str "Tool Results (estimated)\n"
             (str/join "\n" (map (fn [[tool stats]] (row tool stats)) rows))
             "\n" (row "Total" total) "\n")))))

(defn- session-info-text [sess]
  (let [stats (session/get-session-stats sess)
        name (session/get-session-name sess)
        {:keys [input output cache-read cache-write]} (:tokens stats)
        prompt-tokens (+ input cache-read cache-write)
        cache-total (+ cache-read cache-write)
        breakdown (session/usage-breakdown sess)
        tool-usage (tool-usage-text sess)]
    (str "Session Info\n\n"
         (when (seq name) (str "Name: " name "\n"))
         "File: " (:file stats) "\n"
         "ID: " (:id stats) "\n\n"
         "Messages\n"
         "Total: " (:total-messages stats) "\n"
         "User: " (:user-messages stats) "\n"
         "Assistant: " (:assistant-messages stats) "\n"
         "Tools: " (:tool-calls stats) " calls, " (:tool-results stats) " results\n\n"
         "Tokens\n"
         "Input: " prompt-tokens "\n"
         (when (pos? cache-total)
           (str "  Cached: " cache-read
                " (" (format "%.1f" (* 100 (/ (double cache-read) (max 1 prompt-tokens)))) "%)\n"
                "  Uncached: " (+ input cache-write)
                (when (pos? cache-write) (str " (" cache-write " written to cache)"))
                "\n"))
         "Output: " output "\n"
         "Total: " (:total (:tokens stats)) "\n"
         (when tool-usage (str "\n" tool-usage))
         (when (pos? (:cost stats))
           (str "\nCost\n"
                "Total: $" (format "%.3f" (:cost stats))
                (when (> (count breakdown) 1)
                  (apply str (for [b breakdown]
                               (str "\n  " (:key b) ": $" (format "%.3f" (:cost b))
                                    " (" (format-tokens (:tokens b)) " tokens)"))))
                "\n")))))

(defn- handle-session [{:keys [ui] :as ctx} _]
  (if-let [sess (hub-session ctx)]
    (commands/call-ui ui :info "Session" (session-info-text sess))
    (commands/call-ui ui :info "Session" "No active session.")))

;; ── /model ───────────────────────────────────────────────────────────────

(defn- apply-model! [ctx model explicit-level]
  (let [clamped (hub-call ctx :switch-model-by-id!
                          (:provider model) (:id model) explicit-level)
        level (if (keyword? clamped) clamped explicit-level)]
    (commands/call-ui (:ui ctx) :info "Model"
                      (str "Switched to " (model-full-id model)
                           (when (and level (not= :off level))
                             (str " (thinking " (name level) ")"))))))

(defn- model-items [models current]
  (let [current-id (when current (model-full-id current))
        sorted (sort-by (juxt #(if (= (model-full-id %) current-id) 0 1)
                              (comp str :provider)
                              :id)
                        models)]
    (mapv (fn [m]
            (let [id (model-full-id m)]
              (cond-> {:value id :label id}
                (:name m) (assoc :description
                                 (str (:name m)
                                      (when (= id current-id) " · current")))
                (= id current-id) (assoc :default? true))))
          sorted)))

(defn- show-model-selector! [ctx flow models current search-note]
  (let [items (model-items models current)]
    (if (empty? items)
      (commands/call-ui (:ui ctx) :info "Model"
                        "No models available. Configure a provider first (/login).")
      (when-let [chosen (ask-select flow
                                    (cond-> {:title "Select model"
                                             :items items}
                                      current
                                      (assoc :default (model-full-id current))
                                      search-note
                                      (assoc :message search-note)))]
        (when-let [m (some #(when (= chosen (model-full-id %)) %) models)]
          (apply-model! ctx m nil))))))

(defn- handle-model [{:keys [ui] :as ctx} args]
  (let [runtime (:runtime ctx)
        current (when runtime (runtime/model-record runtime))
        models (session-models runtime)
        arg (str/trim (str (or args "")))]
    (cond
      (empty? models)
      (commands/call-ui ui :info "Model"
                        "No models available. Configure a provider first (/login).")

      (seq arg)
      (let [{:keys [model thinking-level]} (resolver/resolve-model-reference arg models)]
        (if model
          (safe! ctx "Model" #(apply-model! ctx model thinking-level))
          (start-flow! ctx "Model"
                       (fn [flow]
                         (let [needle (str/lower-case arg)
                               supported (filterv (fn [m]
                                                    (or (str/includes? (str/lower-case (model-full-id m)) needle)
                                                        (str/includes? (str/lower-case (str (:name m))) needle)))
                                                  models)
                               picks (if (seq supported) supported models)]
                           (show-model-selector!
                            ctx flow picks current
                            (str "No model matched " (pr-str arg) ".")))))))

      :else
      (start-flow! ctx "Model"
                   (fn [flow]
                     (show-model-selector! ctx flow models current nil))))))

;; ── /thinking ────────────────────────────────────────────────────────────

(def ^:private level-descriptions
  {:off "No reasoning"
   :minimal "Very brief reasoning (~1k tokens)"
   :low "Light reasoning (~2k tokens)"
   :medium "Moderate reasoning (~8k tokens)"
   :high "Deep reasoning (~16k tokens)"
   :xhigh "Extra-high reasoning (~32k tokens)"
   :max "Maximum reasoning"})

(defn- available-levels [runtime]
  (if-let [model (when runtime (runtime/model-record runtime))]
    (vec (models/get-supported-thinking-levels model))
    [:off]))

(defn- apply-thinking! [ctx level persist?]
  (hub-call ctx :set-thinking-level! level)
  (when persist?
    (hub-save ctx [:thinking] level))
  (commands/call-ui (:ui ctx) :info "Thinking"
                    (str (if persist? "Default thinking level: " "Thinking level: ")
                         (name level))))

(defn- handle-thinking [ctx args]
  (let [runtime (:runtime ctx)
        ui (:ui ctx)
        levels (available-levels runtime)
        current (when runtime (runtime/thinking-level runtime))
        default (let [v (cfg/get-config-setting (hub-config ctx) :thinking :off)]
                  (if (keyword? v) v :off))
        arg (str/trim (str (or args "")))]
    (if (seq arg)
      (let [wanted (str/lower-case arg)
            level (first (filter #(= (name %) wanted) levels))]
        (if level
          (safe! ctx "Thinking" #(apply-thinking! ctx level true))
          (commands/call-ui ui :warning
                            (str "Unknown thinking level " (pr-str arg)
                                 ". Available levels: "
                                 (str/join ", " (map name levels)) "."))))
      (if (<= (count levels) 1)
        (commands/call-ui ui :info "Thinking"
                          "Current model does not support thinking")
        (start-flow!
         ctx "Thinking"
         (fn [flow]
           (when-let [level (ask-select
                             flow
                             {:title "Thinking Level"
                              :items (mapv (fn [l]
                                             (cond-> {:value l
                                                      :label (name l)
                                                      :description (str (get level-descriptions l "")
                                                                        (when (= l default)
                                                                          " · default"))}
                                               (= l current) (assoc :default? true)))
                                           levels)
                              :default current})]
             (safe! ctx "Thinking" #(apply-thinking! ctx level false)))))))))

;; ── /followup ────────────────────────────────────────────────────────────

(defn- run-hub-command!
  [ctx text]
  (when-let [execute! (get-in ctx [:hub :execute!])]
    (execute! text :interactive (:world ctx) (get-in ctx [:interaction :origin]))))

(def ^:private local-view-command-names
  "Client-side view commands that `/followup` cannot execute on the hub."
  #{"help" "hotkeys" "quit" "copy" "theme"})

(defn- handle-followup [{:keys [ui runtime] :as ctx} args]
  (let [text (str/trim (str (or args "")))]
    (if (str/blank? text)
      (commands/call-ui ui :info "Follow-up" "Usage: /followup <message>")
      (cond
        (compacting? runtime)
        (if (submission/extension-command? text)
          (submission/execute-extension-command!
           text (runtime/extension-agent-context runtime))
          (when-let [q (:queue-compaction-message! runtime)]
            (q text :follow-up)))

        (turn-running? runtime)
        (do (hub-call ctx :send! text {:target :next-turn})
            (commands/call-ui ui :status "Queued follow-up message"))

        :else
        (let [parsed (commands/parse-command-line text)
              found (commands/find-command-line text :interactive)
              cmd (:command found)
              local-only-name (when (and parsed
                                         (nil? cmd)
                                         (contains? local-view-command-names
                                                    (:name parsed)))
                                (:name parsed))]
          (cond
            (or (and cmd (commands/frontend-only? cmd))
                local-only-name)
            (commands/call-ui
             ui :warning
             (str "/" (or (:name found) local-only-name)
                  " is a local view command and cannot run as a follow-up."))

            (and cmd (commands/hub-command? cmd))
            (run-hub-command! ctx text)

            parsed
            (hub-call ctx :submit! text {:expand? true})

            :else
            (hub-call ctx :submit! text {})))))))

;; ── /new, /clone, /fork, /resume, /import ────────────────────────────────

(defn- handle-new [{:keys [ui world] :as ctx} args]
  (let [sess (hub-session ctx)
        arg (path/parse-path-argument args)
        base (path-base ctx)
        cwd (path/resolve-folder base arg)]
    (safe! ctx "New"
           (fn []
             (client-world/check-cwd! world cwd)
             (let [create-opts (merge (:create-opts (when (map? world) world))
                                      (get-in sess [:header :create-opts]))
                   result (hub-move ctx :new-session!
                                    (cond-> {:cwd cwd}
                                      (seq create-opts)
                                      (assoc :create-opts create-opts)))]
               (when (and result (not (:cancelled result)))
                 (commands/call-ui ui :set-editor-text "")
                 (commands/call-ui ui :info "New" "Started a new session.")))))))

(defn- handle-clone [{:keys [ui runtime] :as ctx} _]
  (cond
    (turn-running? runtime)
    (commands/call-ui ui :info "Clone"
                      "Wait for the current response to finish before cloning.")

    :else
    (safe! ctx "Clone"
           (fn []
             (let [result (hub-move ctx :clone!)]
               (case (:error result)
                 :no-session
                 (commands/call-ui ui :info "Clone" "No active session.")

                 :no-leaf
                 (commands/call-ui ui :info "Clone" "Nothing to clone yet.")

                 :not-persisted
                 (commands/call-ui ui :info "Clone"
                                   "Wait for the first assistant response before cloning.")

                 :clone-failed
                 (commands/call-ui ui :info "Clone" "Failed to clone session.")

                 (if (:cancelled result)
                   (commands/call-ui ui :info "Clone"
                                     "Clone cancelled by an extension.")
                   (let [id (get-in result [:session :id])]
                     (commands/call-ui ui :info "Clone"
                                       (str "Cloned to new session "
                                            (subs (str id) 0 (min 8 (count (str id))))
                                            "."))))))))))

(defn- fork-messages [sess]
  (->> @(:entries sess)
       (filter #(= :user (:role %)))
       (keep (fn [e]
               (let [t (session/session-entry-text e)]
                 (when (seq t)
                   {:id (:id e) :text t}))))
       vec))

(defn- handle-fork [{:keys [ui runtime] :as ctx} _]
  (let [sess (hub-session ctx)
        info (when sess (when-let [f (get-in ctx [:hub :session-info])] (f)))
        messages (when sess (fork-messages sess))]
    (cond
      (nil? sess)
      (commands/call-ui ui :info "Fork" "No active session.")

      (false? (:persisted? info))
      (commands/call-ui ui :info "Fork"
                        "Wait for the first assistant response before forking.")

      (empty? messages)
      (commands/call-ui ui :info "Fork" "No messages to fork from.")

      (turn-running? runtime)
      (commands/call-ui ui :info "Fork"
                        "Wait for the current response to finish before forking.")

      :else
      (start-flow!
       ctx "Fork"
       (fn [flow]
         (let [n (count messages)
               items (mapv (fn [i {:keys [id text]}]
                             {:value id
                              :label (str/trim (str/replace (str text) #"\n" " "))
                              :description (str "Message " (inc i) " of " n)})
                           (range) messages)]
           (when-let [entry-id (ask-select flow {:title "Fork from Message"
                                                 :message "Select a user message to copy the active path up to that point into a new session"
                                                 :items items})]
             (safe!
              ctx "Fork"
              (fn []
                (let [result (hub-move ctx :fork! entry-id)
                      entry (some #(when (= entry-id (:id %)) %) messages)]
                  (cond
                    (= :unknown-entry (:error result))
                    (commands/call-ui ui :info "Fork" "Invalid entry for forking.")

                    (= :fork-failed (:error result))
                    (commands/call-ui ui :info "Fork" "Failed to create forked session.")

                    (:cancelled result)
                    (commands/call-ui ui :info "Fork"
                                      "Fork cancelled by an extension.")

                    :else
                    (do
                      (when entry
                        (commands/call-ui ui :set-editor-text (:text entry)))
                      (let [id (get-in result [:session :id])]
                        (commands/call-ui ui :info "Fork"
                                          (str "Forked to new session "
                                               (short-id id) ".")))))))))))))))

(defn- cwd-key [path]
  (when (some? path)
    (let [p (str (fs/absolutize (fs/expand-home (str path))))]
      (try (str (fs/canonicalize p))
           (catch Throwable _ p)))))

(defn- scoped-sessions
  "The hub's stored sessions scoped to CWD under session base DIR."
  [base-dir cwd]
  (if cwd
    (let [wanted (cwd-key cwd)
          same-cwd? (fn [info]
                      (let [c (:cwd info)]
                        (and (some? c)
                             (or (= cwd c) (= wanted (cwd-key c))))))]
      (->> (distinct [(session/session-dir-for-cwd base-dir cwd)
                      (session/legacy-session-dir-for-cwd base-dir cwd)])
           (mapcat #(session/list-sessions-info %))
           distinct
           (filter same-cwd?)
           (sort-by #(long (or (:modified %) 0)) >)
           vec))
    (session/list-sessions-info base-dir)))

(defn- stored-session-info!
  "Validate stored session PATH against the connection world (including its
   recorded cwd) and report the missing cwd to prompt for."
  [ctx path check what]
  (let [world (:world ctx)
        path (check world path what)
        header (listing/read-session-header path)]
    (client-world/check-session-cwd! world (get-in header [:cwd]))
    {:path path
     :missing-cwd (when-let [cwd (get-in header [:cwd])]
                    (when (and (seq (str cwd))
                               (nil? (session/session-cwd {:header header})))
                      (str cwd)))}))

(defn- switch-to-path! [ctx path verb]
  (safe! ctx verb
         (fn []
           (let [result (hub-move ctx :resume-session! path)]
             (if (:cancelled result)
               (commands/call-ui (:ui ctx) :info verb (str verb " cancelled"))
               (commands/call-ui
                (:ui ctx) :info verb
                (str verb " " (short-id (get-in result [:session :id])) ".")))))))

(defn- fork-missing-cwd! [ctx path verb]
  (safe! ctx verb
         (fn []
           (let [result (hub-move ctx :fork-from! path)]
             (if (:cancelled result)
               (commands/call-ui (:ui ctx) :info verb (str verb " cancelled"))
               (commands/call-ui
                (:ui ctx) :info verb
                (str "Forked into new session "
                     (short-id (get-in result [:session :id])) ".")))))))

(defn- ask-missing-cwd [ctx flow missing]
  (ask-select
   flow
   {:title (str "Session cwd does not exist: " missing)
    :items [{:value :continue
             :label (str "Continue in " (path-base ctx) " (asks again next time)")}
            {:value :fork
             :label (str "Fork into " (path-base ctx) " (new session ID, original kept)")}
            {:value :cancel :label "Cancel"}]}))

(defn- resume-missing-cwd! [ctx flow path missing verb]
  (case (ask-missing-cwd ctx flow missing)
    :fork (fork-missing-cwd! ctx path verb)
    :continue (switch-to-path! ctx path verb)
    (commands/call-ui (:ui ctx) :info verb (str verb " cancelled"))))

(defn- resume-sessions [sessions-dir cwd]
  (let [scoped (vec (scoped-sessions sessions-dir cwd))]
    (if (seq scoped)
      scoped
      (vec (session/list-sessions-info sessions-dir)))))

(defn- resume-session-item [current s]
  (cond-> {:value (:path s)
           :label (or (:name s) (:first-message s) "Session")
           :description (str (short-id (:id s))
                             " · " (:message-count s)
                             " messages"
                             (when (= (:path s) current) " · current"))}
    (= (:path s) current) (assoc :default? true)))

(defn- handle-resume [ctx _]
  (let [ui (:ui ctx)
        runtime (:runtime ctx)
        world (:world ctx)
        base-dir (cfg/get-session-dir (hub-config ctx))
        cwd (or (when runtime (runtime/cwd runtime))
                (:cwd (when (map? world) world))
                (str (fs/cwd)))]
    (if (turn-running? runtime)
      (commands/call-ui ui :info "Resume"
                        "Wait for the current response to finish before resuming.")
      (start-flow!
       ctx "Resume"
       (fn [flow]
         (let [sessions (resume-sessions base-dir cwd)
               current (:file (hub-session ctx))]
           (if (empty? sessions)
             (commands/call-ui ui :info "Resume" "No sessions found.")
             (when-let [chosen (ask-select
                                flow
                                {:title "Resume Session"
                                 :items (mapv #(resume-session-item current %)
                                              sessions)})]
               (let [{:keys [path missing-cwd]}
                     (stored-session-info! ctx chosen
                                           client-world/check-session-file!
                                           "resume :path")]
                 (if missing-cwd
                   (resume-missing-cwd! ctx flow path missing-cwd "Resumed session")
                   (switch-to-path! ctx path "Resumed session")))))))))))

(defn- handle-import [ctx args]
  (let [ui (:ui ctx)
        runtime (:runtime ctx)
        arg (path/parse-path-argument args)]
    (cond
      (nil? arg)
      (commands/call-ui ui :info "Import" "Usage: /import <path>")

      (turn-running? runtime)
      (commands/call-ui ui :info "Import"
                        "Wait for the current response to finish before importing.")

      :else
      (safe!
       ctx "Import"
       (fn []
         (let [source (resolve-against (path-base ctx) arg)
               {:keys [path]}
               (stored-session-info! ctx source
                                     client-world/check-import-path!
                                     "import :path")
               plan ((get-in ctx [:hub :plan-import]) path)]
           (start-flow!
            ctx "Import"
            (fn [flow]
              (let [run-import!
                    (fn []
                      (safe!
                       ctx "Import"
                       (fn []
                         (let [result (hub-move ctx :import-session! (:source plan))]
                           (if (:cancelled result)
                             (commands/call-ui ui :info "Import" "Import cancelled")
                             (commands/call-ui
                              ui :info "Import"
                              (str "Session imported from: " (:source result))))))))
                    on-missing
                    (fn []
                      (case (ask-missing-cwd ctx flow (:missing-cwd plan))
                        :continue (run-import!)
                        :fork (fork-missing-cwd! ctx (:source plan) "Import")
                        (commands/call-ui ui :info "Import" "Import cancelled")))]
                (when (ask-value flow
                                 {:kind :confirm
                                  :title "Import session"
                                  :message (str "Replace current session with "
                                                (:source plan) "?")
                                  :default true})
                  (if (:missing-cwd plan)
                    (on-missing)
                    (run-import!))))))))))))

;; ── /tree ────────────────────────────────────────────────────────────────

(def ^:private tree-settings-roles
  "Entry roles hidden in the default /tree view (pi: isSettingsEntry)."
  #{:label :context-edit :custom :model-change :thinking-level-change
    :session_info})

(def ^:private tree-back-sentinel
  "Input value the TUI uses for escape back to the summary choice, since a
   cancelled interaction answer ends the whole flow."
  "\u0000kmet/tree-back")

(defn- tree-has-text-content? [entry]
  (let [c (:content entry)]
    (cond
      (string? c) (not (str/blank? c))
      (sequential? c) (boolean (some #(and (= :text (:type %))
                                           (not (str/blank? (str (:text %)))))
                                     c))
      :else false)))

(defn- tree-error-or-aborted? [entry]
  (let [sr (:stop-reason entry)]
    (and (some? sr) (not= :stop sr) (not= :end-turn sr) (not= :tool-use sr))))

(defn- tree-node-visible?
  "pi applyFilter mode predicate for /tree: default hides bookkeeping
   entries; no-tools also hides tool results; user-only/labeled-only narrow;
   all shows everything except assistant tool-call-only noise. NODE is the
   tree node, ENTRY the original session entry (content/stop-reason)."
  [node entry mode leaf-id]
  (let [role (:role node)
        label (or (:label node) (:label entry))]
    (and (not (and (= :assistant role)
                   (not= (:id node) leaf-id)
                   (not (tree-has-text-content? entry))
                   (not (tree-error-or-aborted? entry))))
         (case mode
           :user-only (= :user role)
           :no-tools (and (not (contains? tree-settings-roles role))
                          (not= :tool role))
           :labeled-only (some? label)
           :all true
           (not (contains? tree-settings-roles role))))))

(defn- flatten-tree
  ([nodes mode leaf-id entries-by-id]
   (flatten-tree nodes 0 [] mode leaf-id entries-by-id))
  ([nodes depth acc mode leaf-id entries-by-id]
   (reduce (fn [acc node]
             (let [entry (get entries-by-id (:id node) node)
                   visible? (tree-node-visible? node entry mode leaf-id)
                   node (cond-> node
                          (and (nil? (:label node)) (:label entry))
                          (assoc :label (:label entry)))
                   acc (if visible?
                         (conj acc (assoc node :depth depth))
                         acc)]
               (flatten-tree (:children node) (if visible? (inc depth) depth)
                             acc mode leaf-id entries-by-id)))
           acc nodes)))

(defn- tree-entry-item [{:keys [id role label summary depth]}]
  (let [preview (str (when (seq summary) (str " — " summary)))]
    {:value id
     :label (str (apply str (repeat depth "  "))
                 (if (keyword? role) (name role) (str role))
                 (when (seq label) (str " [" label "]"))
                 " " (short-id id))
     :description (when (seq preview) (str/trim preview))}))

(declare run-tree-navigation!)

(defn- complete-tree-navigation!
  [ctx old-leaf target-leaf summary-result user-text effective-label
   from-extension?]
  (hub-call ctx :branch-session!
            {:old-leaf old-leaf
             :target-leaf target-leaf
             :summary-result summary-result
             :label effective-label
             :from-extension? from-extension?})
  (when (seq user-text)
    (commands/call-ui (:ui ctx) :restore-editor-text user-text))
  (commands/call-ui (:ui ctx) :info "Tree"
                    (if summary-result
                      "Navigated to the selected point (branch summarized)."
                      "Navigated to the selected point.")))

(defn- ask-summary-choice
  "Ask whether to summarize the abandoned branch. ::back returns to the tree
   (TUI escape via :cancel-value); ::cancelled ends the flow."
  [ctx flow]
  (if (:skip-prompt (cfg/get-branch-summary-settings-live (hub-config ctx)))
    :none
    (let [result ((:ask! flow)
                  {:kind :select
                   :title "Summarize branch?"
                   :items [{:value :none :label "No summary"}
                           {:value :summarize :label "Summarize"}
                           {:value :custom :label "Summarize with custom prompt"}]
                   :cancel-value :back})
          value (:value result)]
      (cond
        (not= :answered (:reason result)) ::cancelled
        (true? (:cancelled (:answer result))) ::cancelled
        (= :back value) ::back
        (#{:none :summarize :custom} value) value
        :else ::back))))

(defn- ask-custom-instructions [flow]
  (let [result ((:ask! flow)
                {:kind :input
                 :title "Custom branch summarization instructions"
                 :cancel-value tree-back-sentinel})
        value (:value result)]
    (cond
      (not= :answered (:reason result)) ::cancelled
      (true? (:cancelled (:answer result))) ::cancelled
      (= tree-back-sentinel value) ::back
      :else value)))

(defn- branch-summary-progress-cancelled?
  "True when the progress step was answered with cancel or closed cancelled."
  [step]
  (let [answer (:answer step)]
    (and (realized? answer)
         (let [reply @answer]
           (and (map? reply)
                (or (true? (:cancelled reply))
                    (= :cancel (:value reply))))))))

(defn- run-branch-summary!
  "Run the hub branch-summary operation while a cancellable progress step is
   published to clients. Escape/cancel sets the flow signal to abort the LLM
   call; the progress step is dismissed when the call settles."
  [ctx flow entries custom-instructions replace?]
  (let [step ((:open! flow)
              {:kind :wait
               :title "Summarizing branch"
               :view :branch-summary
               :actions [{:id :cancel :label "Cancel"
                          :value :cancel :default? true}]})]
    (if (:closed? step)
      (hub-call ctx :branch-summary! entries custom-instructions
                (:signal flow) replace?)
      (let [result (promise)]
        (future
          (try
            (deliver result
                     (hub-call ctx :branch-summary! entries
                               custom-instructions
                               (:signal flow) replace?))
            (catch Throwable t
              (deliver result {:error (or (ex-message t) (str t))}))))
        (loop []
          (cond
            (realized? result)
            (do ((:dismiss! step))
                @result)

            (branch-summary-progress-cancelled? step)
            (do (reset! (:signal flow) true)
                ((:dismiss! step))
                @result)

            :else
            (do (Thread/sleep 20)
                (recur))))))))

(defn- summarize-branch!
  "Generate a branch summary through the hub. Returns ::cancelled or the
   summary result."
  [ctx flow entries custom-instructions replace? ext-result]
  (let [ui (:ui ctx)]
    (cond
      (seq (:summary ext-result))
      {:summary (:summary ext-result) :usage (:usage ext-result)}

      :else
      (let [result (run-branch-summary! ctx flow entries
                                        custom-instructions replace?)]
        (cond
          (:aborted result)
          (do (commands/call-ui ui :info "Tree"
                                "Branch summarization cancelled — branch unchanged.")
              ::cancelled)

          (:error result)
          (do (commands/call-ui ui :warning (str (:error result)))
              ::cancelled)

          (nil? result)
          (do (commands/call-ui ui :info "Tree"
                                "Branch summarization failed — branch unchanged.")
              ::cancelled)

          :else result)))))

(defn- run-tree-navigation!
  "Run the summary prompt and branch navigation for ENTRY. ::back returns to
   the tree selector with ENTRY selected; nil completes or cancels the flow."
  [ctx flow entry]
  (loop []
    (let [choice (ask-summary-choice ctx flow)
          custom (when (= :custom choice)
                   (ask-custom-instructions flow))]
      (cond
        (= ::back choice) ::back
        (= ::cancelled choice) nil
        (= ::back custom) (recur)
        (= ::cancelled custom) nil
        :else
        (let [custom-instructions (when (= :custom choice) custom)
              sess (hub-session ctx)
              old-leaf @(:leaf-id sess)
              target-leaf (if (= :user (:role entry)) (:parent-id entry) (:id entry))
              entries (session/branch-summary-entries sess old-leaf (:id entry))
              user-text (when (= :user (:role entry))
                          (session/session-entry-text entry))
              wants-summary (not= :none choice)
              prep {:target-id (:id entry)
                    :old-leaf-id old-leaf
                    :common-ancestor-id (session/common-ancestor-id
                                         sess old-leaf (:id entry))
                    :entries-to-summarize entries
                    :user-wants-summary wants-summary
                    :custom-instructions custom-instructions
                    :replace-instructions false
                    :label nil}
              ext-result (or ((get-in ctx [:hub :session-before-tree!]) prep) {})
              custom-instructions (or (:custom-instructions ext-result)
                                      custom-instructions)
              replace? (if (contains? ext-result :replace-instructions)
                         (:replace-instructions ext-result)
                         false)
              effective-label (when (contains? ext-result :label)
                                (:label ext-result))
              ext-summary? (boolean (seq (:summary ext-result)))
              summary-result
              (cond
                (:cancel ext-result)
                (do (commands/call-ui (:ui ctx) :info "Tree"
                                      "Navigation cancelled by an extension.")
                    ::cancelled)

                (or (not wants-summary) (empty? entries)) nil
                ext-summary? {:summary (:summary ext-result)
                              :usage (:usage ext-result)}
                :else (summarize-branch! ctx flow entries custom-instructions
                                         replace? ext-result))]
          (when-not (= ::cancelled summary-result)
            (complete-tree-navigation! ctx old-leaf target-leaf summary-result
                                       user-text effective-label
                                       (boolean (and ext-summary? summary-result)))))))))

(defn- open-tree-selection!
  "Ask the tree interaction step for a visible entry id. INITIAL-SELECTED
   restores the highlight after returning from the summary prompt."
  [ctx flow initial-selected]
  (let [sess (hub-session ctx)
        current @(:leaf-id sess)
        mode (cfg/get-tree-filter-mode (hub-config ctx))
        entries-by-id (into {} (map (juxt :id identity)) @(:entries sess))
        nodes (flatten-tree (session/get-tree sess) mode current
                            entries-by-id)
        items (mapv (fn [node]
                      (let [item (tree-entry-item node)]
                        (if (= (:id node) current)
                          (assoc item :description
                                 (str "current leaf"
                                      (when-let [d (:description item)]
                                        (str " · " d))))
                          item)))
                    nodes)]
    (ask-select flow
                (cond-> {:title "Session Tree"
                         :items items
                         :view :tree}
                  (some? initial-selected) (assoc :default initial-selected)
                  (not= :default mode)
                  (assoc :message (str "Filter: " (name mode)))))))

(defn- handle-tree [ctx _]
  (let [ui (:ui ctx)
        runtime (:runtime ctx)
        sess (hub-session ctx)]
    (cond
      (turn-running? runtime)
      (commands/call-ui ui :info "Tree"
                        "Wait for the current response to finish before navigating the tree.")

      (nil? sess)
      (commands/call-ui ui :info "Tree" "No active session.")

      (empty? (session/get-tree sess))
      (commands/call-ui ui :info "Tree" "Session is empty.")

      :else
      (start-flow!
       ctx "Tree"
       (fn [flow]
         (loop [initial-selected nil]
           (when-let [target-id (open-tree-selection! ctx flow initial-selected)]
             (let [sess (hub-session ctx)
                   entry (some #(when (= target-id (:id %)) %) @(:entries sess))
                   current @(:leaf-id sess)]
               (cond
                 (nil? entry) nil

                 (= target-id current)
                 (commands/call-ui ui :info "Tree" "Already at this point.")

                 (turn-running? runtime)
                 (commands/call-ui
                  ui :info "Tree"
                  "Wait for the current response to finish before navigating the tree.")

                 :else
                 (let [outcome (safe! ctx "Tree"
                                      #(run-tree-navigation! ctx flow entry))]
                   (when (= ::back outcome)
                     (recur target-id))))))))))))

;; ── /share ───────────────────────────────────────────────────────────────

(defn- share-reply [result]
  (cond
    (= :timeout result) {:label "Share" :content "Gist creation timed out."}
    (= :not-installed (:status result))
    {:label "Share"
     :content "GitHub CLI (gh) is not installed. Install it from https://cli.github.com/"}
    (= :not-logged-in (:status result))
    {:label "Share"
     :content "GitHub CLI is not logged in. Run 'gh auth login' first."}
    (= :timed-out (:status result))
    {:label "Share" :content "GitHub CLI did not respond (timed out)."}
    (:error result)
    {:label "Share" :content (str "Failed to create gist: " (:error result))}
    :else
    {:label "Share" :content (str "Share URL: " (:url result))}))

(defn- share-flow-running? [ctx]
  (when-let [flows (get-in ctx [:interaction :flows])]
    (boolean (some #(= :share (:kind %)) (flows)))))

(defn- handle-share [ctx _]
  (let [ui (:ui ctx)
        sess (hub-session ctx)
        html-fn (get-in ctx [:hub :render-html!])]
    (cond
      (nil? sess)
      (commands/call-ui ui :info "Share" "No active session.")

      (share-flow-running? ctx)
      (commands/call-ui ui :info "Share" "A share is already in progress.")

      :else
      (start-flow!
       ctx "Share" {:kind :share}
       (fn [_flow]
         (safe! ctx "Share"
                (fn []
                  (let [result (try
                                 (share/share-html! (html-fn))
                                 (catch Throwable e
                                   {:error (or (ex-message e) (str e))}))
                        {:keys [label content]} (share-reply result)]
                    (commands/call-ui ui :info label content)))))))))

;; ── registration ─────────────────────────────────────────────────────────

(defn- register-command! [cmd]
  (commands/register-builtin!
   (merge {:frontend :interactive
           :scope :hub}
          cmd)))

(defn register-commands!
  "Register the hub-owned session-affecting interactive commands on the
   process command registry."
  []
  (register-command!
   {:name "new"
    :description "Start a new session"
    :argument-hint "[folder]"
    :handler handle-new})
  (register-command!
   {:name "resume"
    :description "Browse past sessions"
    :handler handle-resume})
  (register-command!
   {:name "fork"
    :description "Create a new fork from a previous user message"
    :handler handle-fork})
  (register-command!
   {:name "clone"
    :description "Duplicate the current session at the current position"
    :handler handle-clone})
  (register-command!
   {:name "tree"
    :description "Navigate session tree (switch branches)"
    :handler handle-tree})
  (register-command!
   {:name "import"
    :description "Import and resume a session from a file"
    :argument-hint "<path>"
    :handler handle-import})
  (register-command!
   {:name "share"
    :description "Share session as a secret GitHub gist"
    :requires-agent? false
    :handler handle-share})
  (register-command!
   {:name "session"
    :description "Show session info and stats"
    :requires-agent? false
    :handler handle-session})
  (register-command!
   {:name "model"
    :description "Switch model"
    :argument-hint "<provider:model[:thinking]>"
    :handler handle-model})
  (register-command!
   {:name "thinking"
    :description "Set thinking level"
    :argument-hint "<level>"
    :handler handle-thinking})
  (register-command!
   {:name "followup"
    :description "Queue a follow-up message (like Alt+Enter)"
    :argument-hint "<message>"
    :handler handle-followup})
  nil)
