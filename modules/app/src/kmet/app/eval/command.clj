(ns kmet.app.eval.command
  "The `/eval` slash command: the human-facing view of the eval library and
   the session's live-only definitions.

   Verbs: `list [pattern]`, `index <text>`, `describe <name>`, `drop <name>…`,
   `move <name> global|cwd`, `reload`, `sources` and
   `help [name|query|:source]`.
   The handler starts the session's live environment first when the service
   supports it, so `list`, `describe`, `sources`, `drop`, `move`, `help` and
   `index` normally run against the live sandbox. Services that cannot build
   an environment still fall back to the disk and source layer, prefixing an
   `Eval inactive` notice. `reload` rebuilds the session's sandbox from both
   library roots.
   Entries show their cwd/global scope (or `live`) and whether an entry is
   shadowed.
   Output is Markdown — headings, bullets and fenced code — rendered by the
   TUI's custom-message component.
   `/eval <name>` is a `describe` shorthand when the name is defined and is
   not a known verb. An eval source may contribute a verb through the
   service's `:source-commands` map; built-in names are reserved. The
   `kmet.app.eval.plugin` row registers this command and the eval tool
   together, so the row is the one switch for both.

   The verb list, its argument strings and its summaries live in
   `kmet.app.eval.command-verbs`; this namespace attaches handlers and renders
   the table. Adding a verb is one row plus its handler, and completion, help
   and the source-validation guard read the same row."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [kmet.app.commands :as commands]
            [kmet.app.eval.command-verbs :as command-verbs]
            [kmet.app.eval.files :as eval-files]
            [kmet.app.eval.format :as eval-format]
            [kmet.app.session.runtime :as runtime]
            [kmet.app.libs.text :as text]
            [kmet.srce.core :as srce]))

(defn- service [engine]
  (some-> (runtime/agent-ctx engine) (srce/get :eval)))

(defn- session [engine]
  (runtime/session engine))

(defn- cwd [engine]
  (or (runtime/cwd engine) "."))

(defn- split-verb
  "`\"index defn\"` → `[\"index\" \"defn\"]`; no args means `list`."
  [args]
  (let [args (str/trim (or args ""))]
    (if (str/blank? args)
      ["list" ""]
      (let [i (str/index-of args " ")]
        (if i
          [(subs args 0 i) (str/trim (subs args (inc i)))]
          [args ""])))))

(defn- kind-name [kind]
  (name (or kind :def)))

(defn- entry-path [cwd file]
  (if file (eval-files/display-path cwd file) "(no file)"))

(defn- scope-tag [{:keys [scope active]}]
  (str "(" (name (or scope :global))
       (when (false? active) ", shadowed") ")"))

(defn- inline-code
  "S as a Markdown code span. The renderer reads single-backtick spans only,
   so an internal backtick is shown as an apostrophe."
  [s]
  (str "`" (str/replace (str s) "`" "'") "`"))

(defn- code-block
  "S as a fenced Markdown code block tagged LANG. The renderer reads
   three-backtick fences, so a literal triple-backtick run in S is split with
   a zero-width space."
  [lang s]
  (str "```" lang "\n" (str/replace (str s) "```" "``\u200b`") "\n```"))

(defn- entry-line
  "One Markdown definition list item: name, kind, arglists, scope and the
   first docstring line. The file is omitted — the scope names its root."
  [{:keys [name kind arglists doc] :as entry}]
  (let [arg (some-> (eval-format/arglists-text arglists) str/trim not-empty)
        doc-line (eval-format/doc-line doc)]
    (str "- " (inline-code name)
         " · " (inline-code (kind-name kind))
         (when arg (str " " (inline-code arg)))
         " · " (inline-code (scope-tag entry))
         " — " (or doc-line "*no docstring*"))))

(defn- describe-text
  "The Markdown view of one `/eval describe` entry: its interface, file,
   source, parameters, and the docstring only when the entry has no source."
  [cwd {:keys [name kind doc arglists file source parameters] :as entry}]
  (let [arg (some-> (eval-format/arglists-text arglists) str/trim not-empty)
        has-source? (not (str/blank? (str source)))
        scope-label (eval-format/origin-label entry)
        doc (when (and (seq (str doc)) (not has-source?)) doc)]
    (str/join
     "\n\n"
     (remove nil?
             [(str "### " (inline-code name))
              (str (inline-code (kind-name kind))
                   (when arg (str " " (inline-code arg)))
                   " · " (inline-code scope-label))
              (str "**File:** "
                   (if file (inline-code (entry-path cwd file)) "*none*"))
              doc
              (when-let [lines (eval-format/parameter-lines parameters)]
                (str "**Parameters:**\n\n"
                     (str/join "\n" (map #(str "- " %) lines))))
              (when has-source? (code-block "clojure" source))]))))

(defn- describe-outcome
  "Resolve NAME for `/eval`: `{:text ...}` when it is defined, `{:not-found
   message}` when it is unknown, `{:error message}` for another failure, and
   `{:unavailable true}` when the service cannot describe."
  [svc sess cwd name]
  (if-let [describe (:describe svc)]
    (try
      {:text (describe-text cwd (describe {:session sess :cwd cwd :name name}))}
      (catch Exception e
        (let [message (or (ex-message e) (str e))]
          (if (= :eval/bad-request (:type (ex-data e)))
            {:not-found message}
            {:error message}))))
    {:unavailable true}))

(defn- name-match? [{:keys [name ns]} p]
  (or (str/includes? (str/lower-case (str name)) p)
      (str/includes? (str/lower-case (str ns)) p)))

(defn- filter-entries [entries pattern]
  (if (str/blank? pattern)
    entries
    (let [p (str/lower-case pattern)]
      (filter #(name-match? % p) entries))))

(defn- list-order
  "The user-facing order: saved global definitions, saved cwd definitions,
   then the session's live-only definitions."
  [entries live]
  (concat (sort-by (juxt #(if (= :global (:scope %)) 0 1) :name) entries)
          (sort-by :name (map #(assoc % :scope :live) live))))

(defn- failure-line
  "One Markdown failure bullet: the file, scope and error."
  [failure]
  (str "- " (inline-code (or (:file failure) (:name failure) (:source failure)
                             (:root failure) "?"))
       (when-let [scope (:scope failure)]
         (str " · " (inline-code (str "(" (name scope) ")"))))
       " — " (or (:error failure) "unknown error")))

(defn- list-text [entries failures]
  (let [entries (vec entries)
        n (count entries)]
    (str/join
     "\n\n"
     (concat
      ["### Eval library"
       (if (pos? n)
         (str/join "\n" (map entry-line entries))
         "*No eval definitions.*")]
      (when (pos? n)
        [(str "**" n " definition" (when (not= 1 n) "s") "**")])
      (when (seq failures)
        ["### Failures"
         (str/join "\n" (map failure-line failures))])))))

(defn- names-arg
  "Parse the names after `drop`: whitespace-separated, or EDN strings when a
   name contains spaces (a `defmethod` address, e.g. \"user/area :rect\")."
  [arg]
  (let [arg (str/trim arg)]
    (if (str/blank? arg)
      []
      (try
        (mapv str (edn/read-string (str "[" arg "]")))
        (catch Throwable _
          (remove str/blank? (str/split arg #"\s+")))))))

(defn- drop! [svc sess names cwd]
  (try
    ((:drop! svc) {:session sess :drop (vec names) :cwd cwd})
    (catch Exception e
      {:is-error true :content (or (ex-message e) (str e))})))

(defn- move-args
  "Parse `<name> global|cwd`, allowing a quoted defmethod address."
  [arg]
  (let [arg (str/trim arg)
        i (str/last-index-of arg " ")]
    (when (and i (pos? i))
      (let [names (names-arg (str/trim (subs arg 0 i)))]
        (when (= 1 (count names))
          [(first names) (str/trim (subs arg (inc i)))])))))

(defn- sources-text [svc cwd sess]
  (let [sources ((:sources svc) {:cwd cwd})
        entries (:entries ((:index svc) {:cwd cwd :session sess}))
        failures ((:failures svc))
        n (count entries)]
    (str/join
     "\n\n"
     (concat
      ["### Eval sources"
       (if (seq sources)
         (str/join "\n" (map eval-format/source-line sources))
         "*No registered eval sources.*")
       "### Eval library"
       (if (pos? n)
         (str/join "\n" (map entry-line entries))
         "*No eval definitions.*")]
      (when (pos? n)
        [(str "**" n " saved definition" (when (not= 1 n) "s") "**")])
      (when (seq failures)
        ["### Failures"
         (str/join "\n" (map failure-line failures))])))))

(defn- source-commands [svc cwd]
  (if-let [f (:source-commands svc)] (f {:cwd cwd}) {}))

(defn- display-verb [verb]
  (if (namespace verb)
    (str (namespace verb) "/" (name verb))
    (name verb)))

(defn- source-command-names
  "The call spellings of source-contributed verbs, in stable order."
  [commands]
  (map (comp display-verb key) (sort-by key commands)))

(defn- command-line
  "One `/eval` help row: the display command and its summary."
  [{:keys [summary] :as verb}]
  [(str "/eval " (command-verbs/usage verb)) summary])

(defn- did-you-mean
  "The refusal suffix naming the nearest `/eval` spellings, or an empty
   string when none is close."
  [word candidates]
  (if-let [near (seq (text/nearest-words word candidates))]
    (str " Did you mean "
         (str/join " or " (map (fn [candidate] (str "/eval " candidate)) near))
         "?")
    ""))

(defn- inactive-text [text]
  (str "**Eval inactive** — no live environment for this session. "
       "Saved definitions are read from disk; run an eval or "
       "`/eval reload` to build the sandbox.\n\n"
       text))

(defn- active? [svc sess]
  (if-let [active-fn (:active? svc)]
    (boolean (active-fn {:session sess}))
    false))

(defn- help-arg
  "Normalize a help target: a leading colon makes a keyword (`:mcp`, `:surface`),
   quotes make a string query, and anything else is a name or query string."
  [arg]
  (let [arg (str/trim arg)]
    (cond
      (str/starts-with? arg ":") (keyword (subs arg 1))
      (and (str/starts-with? arg "\"") (str/ends-with? arg "\""))
      (subs arg 1 (dec (count arg)))
      :else arg)))

(defn- command-lines [verbs]
  (str/join "\n" (map (fn [[cmd desc]]
                        (str "- " (inline-code cmd) " — " desc))
                      verbs)))

(defn- command-help-text [svc cwd]
  (let [verbs (mapv command-line command-verbs/verbs)
        contributed (map (fn [[verb {:keys [description]}]]
                           [(str "/eval " (display-verb verb))
                            (or description "")])
                         (sort-by key (source-commands svc cwd)))]
    (str/join
     "\n\n"
     (concat
      ["### /eval"
       (command-lines (conj verbs (command-line command-verbs/fallback)))
       "> A file shared by several definitions must be dropped together; a partial file is refused."]
      (when (seq contributed)
        ["**Source verbs**"
         (command-lines contributed)])))))

(defn- status-text [live? text]
  (if live? text (inactive-text text)))

(defn- list-command
  [{:keys [svc sess cwd live? arg ui]}]
  (let [{:keys [entries failures]} ((:index svc) {:cwd cwd :session sess})
        live-defs (if-let [live-fn (:live svc)]
                    (live-fn {:cwd cwd :session sess})
                    [])]
    (commands/call-ui ui :info "Eval"
                      (status-text live?
                                   (list-text (filter-entries (list-order entries live-defs) arg)
                                              failures)))))

(defn- help-command
  [{:keys [svc sess cwd live? arg ui]}]
  (let [help-fn (:help svc)]
    (cond
      (not (str/blank? arg))
      (cond
        (not live?)
        (commands/call-ui ui :warning
                          (str "Eval inactive — sandbox help needs a live environment. "
                               "Run an eval or `/eval reload` first."))

        help-fn
        (try
          (commands/call-ui ui :info "Eval" (help-fn {:session sess
                                                      :what (help-arg arg)}))
          (catch Exception e
            (commands/call-ui ui :warning (or (ex-message e) (str e)))))

        :else
        (commands/call-ui ui :warning "This eval service cannot show sandbox help."))

      (not live?)
      (commands/call-ui ui :info "Eval" (inactive-text (command-help-text svc cwd)))

      help-fn
      (try
        (commands/call-ui ui :info "Eval" (str (command-help-text svc cwd)
                                               "\n\n### Sandbox help\n\n"
                                               (help-fn {:session sess})))
        (catch Exception e
          (commands/call-ui ui :warning (or (ex-message e) (str e)))))

      :else
      (commands/call-ui ui :warning "This eval service cannot show sandbox help."))))

(defn- index-command
  [{:keys [svc sess live? arg ui]}]
  (cond
    (str/blank? arg)
    (commands/call-ui ui :warning "Usage: /eval index <text>")

    (not live?)
    (commands/call-ui ui :warning
                      (str "Eval inactive — `/eval index` searches the live environment. "
                           "Run an eval or `/eval reload` first."))

    (nil? (:index-text svc))
    (commands/call-ui ui :warning "This eval service cannot index the sandbox.")

    :else
    (try
      (commands/call-ui ui :info "Eval" ((:index-text svc) {:session sess :text arg}))
      (catch Exception e
        (commands/call-ui ui :warning (or (ex-message e) (str e)))))))

(defn- describe-command
  [{:keys [svc sess cwd live? arg ui]}]
  (if (str/blank? arg)
    (commands/call-ui ui :warning "Usage: /eval describe <name>")
    (let [{:keys [text not-found error unavailable]}
          (describe-outcome svc sess cwd arg)]
      (cond
        text (commands/call-ui ui :info "Eval" (status-text live? text))
        unavailable (commands/call-ui ui :warning
                                      "This eval service cannot describe definitions.")
        error (commands/call-ui ui :warning error)
        not-found (commands/call-ui ui :warning not-found)))))

(defn- drop-command
  [{:keys [svc sess cwd live? arg ui]}]
  (let [names (names-arg arg)]
    (cond
      (empty? names)
      (commands/call-ui ui :warning "Usage: /eval drop <name>…")

      (nil? sess)
      (commands/call-ui ui :warning "No active session.")

      :else
      (let [{:keys [is-error content]} (drop! svc sess names cwd)]
        (if is-error
          (commands/call-ui ui :warning content)
          (commands/call-ui ui :info "Eval" (status-text live? content)))))))

(defn- move-command
  [{:keys [svc sess cwd live? arg ui]}]
  (if-let [[name scope] (move-args arg)]
    (try
      (let [result ((:move! svc) {:session sess :name name :scope scope
                                  :cwd cwd})]
        (commands/call-ui ui :info "Eval" (status-text live? (:content result))))
      (catch Exception e
        (commands/call-ui ui :warning (or (ex-message e) (str e)))))
    (commands/call-ui ui :warning "Usage: /eval move <name> global|cwd")))

(defn- reload-command
  [{:keys [svc sess cwd ui]}]
  (if-let [reload (:reload! svc)]
    (let [{:keys [is-error content]}
          (try
            (reload {:session sess :cwd cwd})
            (catch Exception e
              {:is-error true :content (or (ex-message e) (str e))}))]
      (if is-error
        (commands/call-ui ui :warning content)
        (commands/call-ui ui :info "Eval" content)))
    (commands/call-ui ui :warning "This eval service cannot reload.")))

(defn- sources-command
  [{:keys [svc sess cwd live? ui]}]
  (commands/call-ui ui :info "Eval" (status-text live? (sources-text svc cwd sess))))

(defn- fallback-command
  [{:keys [svc sess cwd live? verb arg ui]}]
  (let [commands (source-commands svc cwd)]
    (if-let [cmd (get commands (keyword verb))]
      (try
        (let [output ((:run cmd) {:args arg :session sess :cwd cwd :service svc})]
          (when-not (str/blank? (str output))
            (commands/call-ui ui :info "Eval" (str output))))
        (catch Throwable t
          (commands/call-ui ui :warning (str "eval verb failed: "
                                             (or (ex-message t) (str t))))))
      (let [name (str/trim (str verb (when (seq arg) (str " " arg))))
            {:keys [text error]} (describe-outcome svc sess cwd name)
            candidates (concat command-verbs/all-names
                               (source-command-names commands))]
        (cond
          text (commands/call-ui ui :info "Eval" (status-text live? text))
          error (commands/call-ui ui :warning error)
          :else (commands/call-ui ui :warning
                                  (str "Unknown verb: " verb "."
                                       (did-you-mean verb candidates)
                                       " Try /eval help.")))))))

(def ^:private verb-handlers
  "The handler for each primary `/eval` verb. The table in
   `kmet.app.eval.command-verbs` owns the spellings; this map owns behavior."
  {"list" list-command
   "index" index-command
   "describe" describe-command
   "drop" drop-command
   "move" move-command
   "reload" reload-command
   "sources" sources-command
   "help" help-command})

(defn- ensure-live!
  "Build SESSION's eval environment through SVC's `:ensure!`, if supported.
   Returns nil on success or the failure message; a nil SESSION is skipped."
  [svc sess cwd]
  (when (and sess (:ensure! svc))
    (try
      ((:ensure! svc) {:session sess :cwd cwd})
      nil
      (catch Throwable t
        (or (ex-message t) (str t))))))

(defn handle
  "The `/eval` handler: `ctx` is the command context (`:runtime` engine and
   `:ui`), `args` the text after `/eval`. Starts the session's eval environment
   when the service supports it; disk-backed commands still fall back when no
   environment can be built."
  [{:keys [ui] engine :runtime} args]
  (let [svc (service engine)
        sess (session engine)
        [verb arg] (split-verb args)
        cwd (cwd engine)
        ensure-error (when (and svc (not= verb "reload"))
                       (ensure-live! svc sess cwd))
        ctx {:svc svc
             :sess sess
             :cwd cwd
             :live? (boolean (and (nil? ensure-error) (active? svc sess)))
             :verb verb
             :arg arg
             :ui ui}]
    (cond
      (nil? svc)
      (commands/call-ui ui :warning "The eval service is not available.")

      :else
      (do
        (when ensure-error
          (commands/call-ui ui :warning (str "Eval environment failed to start: " ensure-error)))
        (if-let [entry (command-verbs/find-verb verb)]
          (if-let [handler (get verb-handlers (:name entry))]
            (handler ctx)
            (commands/call-ui ui :warning (str "Unknown verb: " verb ". Try /eval help.")))
          (fallback-command ctx))))))

(def command
  "The `/eval` command record, mounted by the `:tool/eval` plugin with the
   eval tool. The argument hint and completions come from the same verb table
   the handler and help text read."
  {:name "eval"
   :description "List, index, describe, move, drop or reload eval definitions"
   :argument-hint command-verbs/argument-hint
   :get-argument-completions command-verbs/completions
   :handler handle})
