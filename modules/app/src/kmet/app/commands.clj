(ns kmet.app.commands
  "Slash command registry. Commands are maps:
     {:name string
      :description string
      :argument-hint optional string
      :frontend optional :interactive|:gui|… — nil means every front end
      :scope optional :hub|:frontend — :frontend keeps a view command local;
         nil/:hub is a hub-owned command (extension command or builtin handler)
      :requires-agent? optional false — a hub builtin that runs without creating
         the session's agent (`/units`)
      :get-argument-completions optional (fn [arg-prefix] -> items)
      :handler (fn [ctx args] ...)
      :extension-handler optional (fn [ctx args] ...)}
   Handlers receive the command context: :runtime (the
   kmet.app.session.runtime engine), :ui (the front end's command-UI value)
   and :frontend (the front-end kind). Engine work calls the runtime; output
   and view work go through the UI value. A hub command also receives
   `:interaction`, the small flow helper (`:start!` a multi-step flow whose
   run receives one-shot `:ask!`/`:open!` steps, `:cancel!`, `:cancel-all!`,
   `:flows`), `:reload!` and `:models-changed!` (reload models.edn and publish
   `:session-state-changed {:field :models}` to every session), plus `:world`
   (the connection's trust-boundary world). A hub builtin also receives `:hub`,
   the hub-operation facade (`:session`, `:session-info`, `:config`,
   `:save-setting!`, `:call`, `:move!`, `:plan-import`, `:render-html!`,
   `:resources-view`, `:execute!`, `:session-before-tree!`, `:set-resource!`).
   The shared UI capabilities are
   :message (fn [text]), :info (fn [label content]), :warning (fn [text]),
   :status (fn [text]), :notify (fn [text]), :set-title (fn []),
   :set-editor-text (fn [text]) and :restore-editor-text (fn [text]) — an
   engine-portable command uses only those and :runtime. A front end's own
   commands may read more from its value (the interactive mode puts its
   CoreState under :state).
   Handlers return nil; they act through the runtime and the UI value, never
   through an intent for the caller to interpret.
   The registry lives in the app root's store, under the `[:app :commands]`
   owner and the `[:kmet/command <name>]` key: a registration is visible to
   every front end and outlives an engine, and it is disposed with its owner
   rather than reset by hand. The extension ABI registers
   under its own owner path, so unload disposes what an extension added."
  (:require [clojure.string :as str]
            [kmet.app.registry :as registry]
            [kmet.srce.core :as srce]))

(def commands-owner
  "The app's command registry owner — the registry's address; unloading it
   takes every command it contributed."
  [:app :commands])

(def reserved-command-names
  "Command names a builtin owns. `/tools` is the session tool selector and
   `/config` the live resource selector, so an extension cannot register
   either and a builtin registration claims the name even when another owner
   got there first. Reserved names are the app's live selectors; their
   implementation is not an extension's to replace."
  #{"tools" "config"})

(defn- command-for
  "The command named NAME, or nil (see `kmet.app.registry/entry` for the
   owner rule)."
  [name]
  (registry/entry (registry/current) :kmet/command name))

(defn- command-names
  "Every effective command name in display order: owners in
   first-registration order, each owner's commands in its own registration
   order, each name once."
  []
  (mapv first (registry/effective-entries (registry/current) :kmet/command)))

(defn register-command!
  "Register (or replace by :name) a slash command in HANDLE — the process
   registry by default; a plugin passes the :commands service handle so the
   registration is a row effect. OWNER is the registration owner; an extension
   passes its own owner path (`kmet.app.extensions.core/extension-owner`) so
   unloading it takes the command with the owner. The registration is addressed
   by :name, so a command is always its own key. A name in
   `reserved-command-names` belongs to the app: registering it under another
   owner throws `:kmet.app.commands/reserved-command-name`. Returns the
   registry's deregister fn."
  ([cmd] (register-command! (registry/current) cmd commands-owner))
  ([cmd owner] (register-command! (registry/current) cmd owner))
  ([handle cmd owner]
   (when (and (contains? reserved-command-names (:name cmd))
              (not= owner commands-owner))
     (throw (ex-info (str "command /" (:name cmd) " is reserved for a builtin")
                     {:type ::reserved-command-name
                      :name (:name cmd)
                      :owner owner})))
   (registry/register! handle :kmet/command (:name cmd) cmd owner)))

(defn mount-command!
  "Mount CMD into CTX's :commands handle as this row's effect. OWNER is the
   registration owner; unmounting the row removes the command. Returns nil."
  [ctx cmd owner]
  (let [handle (srce/get ctx :commands)]
    (when-not handle
      (throw (ex-info (str "a command row needs the :commands service: "
                           (:name cmd))
                      {:type :kmet/no-command-service
                       :command (:name cmd)})))
    (srce/effect ctx
                 #(register-command! handle cmd owner)
                 (keyword "command" (:name cmd)))
    nil))

(defn unregister-command!
  "Remove a slash command by :name, whichever owner registered it,
   or — with OWNER — only that owner's registration (an extension dropping
   one of its own; another owner's same-name command survives). Returns nil."
  ([name] (unregister-command! name nil))
  ([name owner]
   (registry/deregister! (registry/current) :kmet/command name owner)
   nil))

(defn clear-commands!
  "Remove every command registration (mainly for tests). Returns nil."
  []
  (registry/clear! (registry/current) :kmet/command))

(defn call-ui
  "Call command-UI capability CAPABILITY on UI with ARGS when present; an
   absent capability is inert (a front end need not implement every output
   channel)."
  [ui capability & args]
  (when-let [f (get ui capability)]
    (apply f args)))

(defn command-line?
  "True when TEXT is a single-line command line: slash commands and bash
   bang-lines dispatch only when the whole input is one line (a pasted
   block whose first line starts with / or ! is a message, not a
   command)."
  [text]
  (not (str/includes? text "\n")))

(defn parse-command-line
  "Split a single-line slash-command TEXT into {:name NAME :args ARGS}, or
   nil when TEXT does not start with / or spans lines. NAME is the command
   without the slash; ARGS is the trimmed remainder (\"\" when absent)."
  [text]
  (when (and (str/starts-with? text "/") (command-line? text))
    (let [space (str/index-of text " ")]
      {:name (if space (subs text 1 space) (subs text 1))
       :args (if space (str/trim (subs text (inc space))) "")})))

(defn- available-to?
  "True when CMD runs on FRONTEND (a nil :frontend tag means every
   front end)."
  [frontend cmd]
  (or (nil? (:frontend cmd)) (= frontend (:frontend cmd))))

(defn- all-registered-commands
  "The effective registry, in display order: each name once, from the owner
   that took it (`command-for`). The tag is what keeps this to commands: the
   handle is per tag, so one owner holds commands and other registries without
   either seeing the other's names."
  []
  (mapv command-for (command-names)))

(defn get-commands
  "All registered slash commands, or those available to FRONTEND: a command
   with no :frontend tag is available to every front end, one with a tag
   only to that front end (dispatch and autocomplete filter by the
   installed capabilities)."
  ([] (all-registered-commands))
  ([frontend]
   (filterv #(available-to? frontend %) (all-registered-commands))))

(defn find-command
  "Look up a slash command by :name, or nil. With FRONTEND, only a command
   available to that front end is returned (a nil :frontend tag means every
   front end)."
  ([name]
   (command-for name))
  ([name frontend]
   (when-let [cmd (command-for name)]
     (when (available-to? frontend cmd) cmd))))

(defn frontend-only?
  "True when CMD is a front-end-only view command (`:scope :frontend`).
   Such a command stays in the client that renders its view; the hub never
   executes or advertises it."
  [cmd]
  (= :frontend (:scope cmd)))

(defn hub-command?
  "True when CMD is a hub-owned command: an extension command or a hub
   builtin handler, never a front-end-only view command. The hub registry
   runs these through the protocol's command check/executor."
  [cmd]
  (boolean (and cmd
                (not (frontend-only? cmd))
                (or (:extension-handler cmd) (:handler cmd)))))

(defn find-command-line
  "Parse one slash-command line TEXT and look it up, filtering by FRONTEND
   when given (a nil FRONTEND matches any command). Returns
   `{:name NAME :args ARGS :command CMD}` or nil when TEXT is not a command
   line or names no command."
  [text frontend]
  (when (string? text)
    (when-let [{:keys [name args]} (parse-command-line (str/trim text))]
      (when-let [cmd (if frontend
                       (find-command name frontend)
                       (find-command name))]
        {:name name :args args :command cmd}))))

(defn register-builtin!
  "Register CMD as an app builtin. A reserved name (see
   `reserved-command-names`) is the builtin's: any existing registration is
   removed first, so an extension cannot shadow it. Any other builtin yields
   to a command already registered (extensions load before builtins). Returns
   nil."
  [cmd]
  (let [name (:name cmd)
        reserved? (contains? reserved-command-names name)]
    (when (or reserved? (nil? (find-command name)))
      (when reserved? (unregister-command! name))
      (register-command! cmd commands-owner)
      nil)))
