(ns kmet.app.config
  "Configuration loading for kmet.
   Loads settings from ~/.kmet/agent/settings.edn and .kmet/settings.edn
   (project-local overrides)."
  (:require [clojure.string :as str]
            [babashka.fs :as fs]
            [kmet.ai.auth :as auth]
            [kmet.app.config-schema :as config-schema]
            [kmet.app.debug :as debug]
            [kmet.net.http :as http]
            [kmet.host.edn-store :as eds]))

;; ─── Defaults ───────────────────────────────────────────────────────────────

(def default-config
  {:provider :opencode-go
   :model "deepseek-v4.1-flash"
   :theme "dark"
   :session-dir "~/.kmet/sessions"
   ;; pi: auto-compaction is token-based against the context window
   :compact-token-threshold nil
   ;; pi: autoCompact — gates proactive compaction (overflow recovery stays on)
   :auto-compact true
   ;; pi: reserveTokens — tokens reserved for prompt + response
   :compact-reserve-tokens 16384
   :keep-recent-tokens 20000
   ;; pi: compaction.modelOverrides — per-model token budgets keyed by the
   ;; exact "provider/modelId"; each field falls back to the keys above
   :compact-model-overrides {}
   ;; pi: branchSummary — the summarized branch entries are budgeted to the
   ;; context window minus :reserve-tokens; :skip-prompt skips the
   ;; "Summarize branch?" question (default: no summary)
   :branch-summary {:reserve-tokens 16384 :skip-prompt false}
   :retry {:enabled true :max-retries 3 :base-delay-ms 2000
           :max-agent-delay-ms 60000}
   ;; loop guard: repeat-loop circuit breaker (tool-call + thinking)
   :loop-guard {:enabled false :threshold 3}
   :thinking-loop-guard-enabled false
   :models []
   :http-idle-timeout-ms 120000
   ;; Whole-request deadline: nil follows the idle timeout; 0 disables the
   ;; total deadline without affecting the separate per-byte idle timeout.
   :http-total-timeout-ms 0
   ;; outbound HTTP transport: :platform (default — babashka.http-client
   ;; where possible, curl fallback) or :curl (everything through curl)
   :http-transport :platform
   ;; pi: shellPath / shellCommandPrefix — a custom shell binary for bash
   ;; execution and a command prepended to every bash command (settings.edn)
   :shell-path nil
   :shell-command-prefix nil
   :show-cache-miss-notices false
   :show-reasoning-drop-notices false
   ;; Queue drain modes: steering takes all queued messages; follow-up takes
   ;; one at a time by default.
   :steering-mode :all
   :follow-up-mode :one-at-a-time
   ;; pi: outputPad | editorPaddingX | autocompleteMaxVisible
   :output-pad 1
   :editor-padding-x 0
   :autocomplete-max-visible 5
   ;; pi: treeFilterMode — default filter when opening /tree
   :tree-filter-mode :default
   ;; pi: terminal.showImages / terminal.imageWidthCells — inline image
   ;; display (terminal capability is consulted at render time)
   :terminal {:show-images true :image-width-cells 60}
   ;; pi: images.blockImages — true strips every image from provider calls
   ;; (transcript untouched; see kmet.app.loop.message/block-message-images)
   :images {:block-images false}
   ;; eval-only tool selection: only the `eval` tool is enabled; tool rows
   ;; and extension tools stay off, while eval verbs keep their own selection
   :eval-only false
   :system-prompt nil
   :append-system-prompt nil
   :thinking :off
   :extensions []
   :skills []
   :prompts []
   :themes []})

;; ─── Path expansion ────────────────────────────────────────────────────────

(def expand-path eds/expand-path)

;; ─── Deep merge & scope-relative paths ─────────────────────────────────────

(def ^:private path-keys
  "Config keys whose values are filesystem paths. Resolved relative to their
   scope dir (pi: paths in ~/.pi/agent/settings.json resolve relative to
   ~/.pi/agent; in .pi/settings.json relative to .pi)."
  #{:session-dir})

(def ^:private retired-dir-keys
  "Retired resource-dir keys (:extensions-dir etc.). The auto roots are
   fixed (pi: join(agentDir, type) + join(cwd, CONFIG_DIR_NAME, type));
   a settings file still carrying one gets a migration warning at load."
  #{:extensions-dir :skills-dir :prompts-dir :themes-dir})

(defn- warn-retired-dir-keys!
  "Warn once per retired :*-dir key found in the user/project settings maps
   (nil = file missing/unreadable, skipped). Points at the top-level
   resource entries that replace them."
  [user-config project-config]
  (doseq [[cfg scope] [[user-config "global"] [project-config "project"]]]
    (doseq [k (sort (filter #(contains? (or cfg {}) %) retired-dir-keys))]
      (binding [*out* *err*]
        (println (str "Warning: " (name k) " in " scope " settings is retired — "
                      "resource dirs are fixed (agent + .kmet); move the path "
                      "into a top-level :" (subs (name k) 0 (- (count (name k)) 4))
                      " entry."))))))

(def deep-merge eds/deep-merge)

;; load-config (below) applies the merged :http-transport and the shell
;; settings to their runtime knobs; the accessors live with the others below.
(declare get-agent-dir get-http-transport get-shell-path get-shell-command-prefix)

(defn- resolve-path
  "Resolve a path value relative to its scope dir. ~ and absolute paths pass
   through unchanged."
  [base-dir path]
  (let [s (str path)]
    (cond
      (str/starts-with? s "~") (expand-path s)
      (fs/absolute? s) s
      :else (str (fs/path base-dir s)))))

(defn- resolve-scope-paths
  "Resolve path values in a config map relative to base-dir; other values
   pass through. nil config → {}."
  [config base-dir]
  (reduce-kv (fn [acc k v]
               (assoc acc k (if (and (contains? path-keys k) (string? v))
                              (resolve-path base-dir v)
                              v)))
             {}
             (or config {})))

;; ─── Config loading ────────────────────────────────────────────────────────

(def ^:private getenv
  "Env lookup — indirected so tests can redef it without touching the real
   environment (babashka cannot set env vars)."
  (fn [k] (System/getenv k)))

(defn- warn-bad-resource-settings!
  "Warn (debug-only) about a malformed `:resources` map in SCOPE's raw
   settings. The selection service reads these maps directly, so the merged
   config's shape check cannot see them."
  [scope config]
  (let [resources (:resources config)]
    (when (and (debug/enabled?)
               (not (config-schema/validate-resource-settings? resources)))
      (binding [*out* *err*]
        (println "Warning: Wrong-shape" scope ":resources settings"
                 (pr-str (config-schema/explain-resource-settings resources)))))))

(defn- load-edn-file
  "Load an EDN map, returning nil if it doesn't exist or is invalid."
  [path]
  (eds/read-edn-map
   (eds/expand-path path)
   {:on-error (fn [p e]
                (binding [*out* *err*]
                  (println "Warning: Failed to load" p ":" (ex-message e))))}))

;; ─── Auth (Phase 3: kmet.ai.auth owns auth.edn + the env-var table) ──────

(defn get-api-key
  "API key for a provider (pi: getApiKey) — auth.edn credential first, then
   the provider's env vars in pi order. Delegates to kmet.ai.auth."
  [provider]
  (auth/resolve-api-key provider))

;; ─── Config loading continued ──────────────────────────────────────────────

(def ^:private valid-tree-filter-modes
  #{:default :no-tools :user-only :labeled-only :all})

(defn get-tree-filter-mode
  "Default /tree filter mode (pi: treeFilterMode). Invalid values fall back
   to :default."
  [config]
  (let [v (get config :tree-filter-mode :default)]
    (if (contains? valid-tree-filter-modes v) v :default)))

(defn get-editor-padding-x
  "Horizontal input-editor padding clamped to pi's 0..3 range
   (pi: editorPaddingX — default 0)."
  [config]
  (-> (get config :editor-padding-x 0) long (max 0) (min 3)))

(defn get-autocomplete-max-visible
  "Max visible autocomplete items clamped to pi's documented 3..20 range
   (pi: autocompleteMaxVisible — default 5)."
  [config]
  (-> (get config :autocomplete-max-visible 5) long (max 3) (min 20)))

(defn get-output-pad
  "Horizontal padding for boxed messages: 0 or 1 (pi: outputPad —
   default 1)."
  [config]
  (if (zero? (long (get config :output-pad 1))) 0 1))

(defn get-show-images
  "Whether images render inline in the terminal (pi: terminal.showImages —
   default true). Only consulted when the terminal reports image support;
   otherwise the render paths fall back to the text indicator."
  [config]
  (let [v (get-in config [:terminal :show-images])]
    (if (nil? v) true (boolean v))))

(defn get-image-width-cells
  "Preferred inline image width in terminal cells (pi:
   terminal.imageWidthCells — default 60, clamped to >= 1)."
  [config]
  (let [w (get-in config [:terminal :image-width-cells])]
    (if (number? w) (max 1 (long w)) 60)))

(defn get-block-images
  "Whether image blocks are stripped from provider calls — the transcript
   still shows them (pi: images.blockImages — default false). Read live per
   request by the agent loop, so a mid-session toggle takes effect on the
   next call."
  [config]
  (boolean (get-in config [:images :block-images])))

(def ^:private session-dir-override
  "The --session-dir value the process world installed for this hub, or nil."
  (atom nil))

(declare project-cwd)

(defn load-config
  "Load and merge configuration from user and project directories.
   Path values are resolved per scope before merging (global paths relative
   to the agent dir, project paths relative to .kmet), then deep-merged:
   defaults < user < project, with nested maps merged key-by-key (pi: project
   settings override global, nested objects merge). AGENT-DIR pins the scope
   dir for the global settings file, auth.edn, and models.edn
   (KMET_CODING_AGENT_DIR sandboxing); nil resolves via get-agent-dir.
   Warns once per retired :*-dir key present in a settings file.
   The merged map carries no :resources key: selection is scoped, and
   `read-resource-settings` hands `kmet.app.resources` both raw scope maps.
   The retired :default-tools and :enabled-tools keys do not reach the merged
   map either; the runtime reads the resources selection.
   :cwd pins the project scope directory (default: the bound *project-cwd*, else
   the process cwd). :project-settings? (default true) includes the project
   settings file; a hub base config passes false for the user scope only.
   :side-effects? (default true) loads auth and applies the http transport; a
   per-session config read passes false so it only reads settings and never
   mutates the process.
   Returns merged map."
  [& {:keys [no-env? no-settings? agent-dir cwd project-settings? side-effects?]
      :or {project-settings? true
           side-effects? true}}]
  (let [agent-dir (or agent-dir (get-agent-dir))
        project-root (or cwd (project-cwd))
        user-config (when-not no-settings?
                      (load-edn-file (str (fs/path agent-dir "settings.edn"))))
        project-config (when (and project-settings? (not no-settings?))
                         (load-edn-file (str (fs/path project-root ".kmet" "settings.edn"))))
        _ (when side-effects? (auth/load-auth! agent-dir))
        _ (warn-retired-dir-keys! user-config project-config)
        _ (warn-bad-resource-settings! "global" user-config)
        _ (warn-bad-resource-settings! "project" project-config)
        global-dir agent-dir
        project-dir (when project-settings?
                      (str (fs/absolutize (fs/path project-root ".kmet"))))
        ;; Only KMET_PROVIDER may override the settings provider; the
        ;; presence of an opencode-go credential must not silently select
        ;; that provider over an explicit settings.edn :provider.
        env-provider (when-not no-env?
                       (some-> (getenv "KMET_PROVIDER") keyword))
        env-model (getenv "KMET_MODEL")
        ;; :resources is scoped selection, not a mergeable value: the project
        ;; list is a delta over the global list, so a deep merge would replace
        ;; one type's list instead of layering it. The resources service reads
        ;; both raw scope maps (`read-resource-settings`); the merged config
        ;; carries no :resources key. The retired :default-tools /
        ;; :enabled-tools selection keys are dropped too: the runtime reads
        ;; kmet.app.resources, and no standalone screen edits the retired keys
        ;; any more (`kmet plugins` edits only composition rows).
        base (dissoc (deep-merge (resolve-scope-paths default-config global-dir)
                                 (resolve-scope-paths user-config global-dir)
                                 (resolve-scope-paths project-config project-dir))
                     :resources :default-tools :enabled-tools)
        with-env (cond-> base
                   env-provider (assoc :provider env-provider)
                   env-model (assoc :model env-model)
                   (not (str/blank? (str @session-dir-override)))
                   (assoc :session-dir @session-dir-override))]
    ;; Runtime knobs from the merged config (precedent: auth/load-auth!
    ;; above — load-config is the single choke point every entry mode
    ;; passes through, so the transport setting applies in interactive
    ;; and print mode alike).
    ;; Boundary validation: debug-only.
    (when (and (debug/enabled?) (not (config-schema/validate-config? with-env)))
      (binding [*out* *err*]
        (println "Warning: Wrong-shape config" (pr-str (config-schema/explain-config with-env)))))
    (when side-effects?
      (http/set-transport! (get-http-transport with-env)))
    with-env))

;; ─── Config accessors ──────────────────────────────────────────────────────

(defn get-provider [config]
  (:provider config))

(defn get-model [config]
  (:model config))

(defn set-session-dir-override!
  "Install DIR as this process's hub session root (`--session-dir`); nil
   clears it. The `:world` load calls this once at startup, so every config
   load, session world and connection defaults share the same hub root."
  [dir]
  (reset! session-dir-override dir)
  nil)

(defn get-session-dir
  "The base sessions directory: the config's :session-dir, or the hub's
   process override, or the default when the key is absent, nil or blank.
   A blank value is not a path — `(fs/path \"\" NAME)` drops the base and
   yields a relative NAME, so a run would create its sessions under whatever
   the process cwd happens to be."
  [config]
  (let [override @session-dir-override
        dir (if-not (str/blank? (str override))
              override
              (:session-dir config))]
    (expand-path (if (str/blank? (str dir))
                   (:session-dir default-config)
                   dir))))

(defn get-allowed-roots
  "The hub-owned path allowlist for a protocol client: the config's
   :allowed-roots entries (~ expanded, relative anchored at the process cwd),
   or the user's home directory and the process cwd when the key is absent or
   empty. Every returned path is absolute and normalized; a caller
   canonicalizes before comparing so a symlinked target cannot escape."
  [config]
  (let [roots (or (seq (:allowed-roots config))
                  [(str (fs/home)) (str (fs/cwd))])]
    (mapv #(str (fs/normalize (fs/absolutize (expand-path (str %))))) roots)))

(def ^:private agent-dir-env-var
  "Env var overriding the agent dir (pi: ENV_AGENT_DIR =
   <APP>_CODING_AGENT_DIR)."
  "KMET_CODING_AGENT_DIR")

(def ^:private default-agent-dir
  "The agent directory when neither the --agent-dir flag nor
   KMET_CODING_AGENT_DIR names one."
  (str (fs/path (fs/home) ".kmet" "agent")))

(def ^:private agent-dir-override
  "The --agent-dir value the process entry installed, or nil."
  (atom nil))

(defn- path-key
  "A comparison key for an agent-directory path: absolute, normalized, and
   case-folded on Windows (pi: getPathComparisonKey)."
  [path]
  (let [key (str (fs/normalize (fs/absolutize (fs/expand-home (str path)))))]
    (if (fs/windows?) (str/lower-case key) key)))

(defn set-agent-dir-override!
  "Install DIR as this process's agent directory; nil clears it. The entry
   point calls this once before dispatch, so every reader of get-agent-dir —
   settings, auth, models, packages and extension state — sees --agent-dir."
  [dir]
  (reset! agent-dir-override dir)
  nil)

(defn resolve-agent-dir
  "The effective agent directory from OVERRIDE (the --agent-dir value),
   ENV-VALUE (KMET_CODING_AGENT_DIR) and the default, in that order. A blank
   env value is unset; a ~ prefix expands against home; a relative value
   passes through (callers resolve it against the cwd)."
  [override env-value]
  (or override
      (let [s (some-> env-value str/trim)]
        (if (seq s)
          (expand-path s)
          default-agent-dir))))

(defn get-agent-dir
  "The global agent directory — the state root the app owns and hands to the
   layers below it: `kmet.ai` takes it as an argument (it resolves no default
   of its own), the extension api carries it as `:agent-dir`, and the packages,
   keybindings, themes and project context sit under it. Defaults to
   ~/.kmet/agent. The --agent-dir value the process entry installed wins, then
   KMET_CODING_AGENT_DIR, then the default (pi: --agent-dir > ENV_AGENT_DIR >
   getHomeAgentDir). The flag is installed once by `kmet.app.core/main`; see
   `resolve-agent-dir` for the path rules.

   Reads the override atom on every call: the entry installs it before the
   composition boots, so extension rows and patch/package resolution see it
   too. Do not cache the result at load (pi: never cache the agent dir)."
  []
  (resolve-agent-dir @agent-dir-override (getenv agent-dir-env-var)))

(defn uses-default-agent-dir?
  "True when the effective agent directory is the default, false when the
   --agent-dir flag or KMET_CODING_AGENT_DIR moved it (pi:
   usesDefaultAgentDir). The resume command names only a non-default
   directory."
  []
  (= (path-key (get-agent-dir)) (path-key default-agent-dir)))

;; ─── Settings persistence (pi: SettingsManager setters) ───────────────────
;; The config module reads settings.edn at load; these fns persist individual
;; fields back to the global file (pi: setHideThinkingBlock etc. write to
;; ~/.pi/agent/settings.json via SettingsManager.save).

(defn- read-settings-file
  "The parsed settings map at PATH, or nil when the file is missing,
   unreadable, or not a map."
  [path]
  (eds/read-edn-map path))

(defn global-settings-path
  "Path of the global settings file (~/.kmet/agent/settings.edn,
   KMET_CODING_AGENT_DIR-aware). Pass AGENT-DIR to pin the scope dir
   (KMET_CODING_AGENT_DIR sandboxing); nil resolves via get-agent-dir."
  ([] (global-settings-path nil))
  ([agent-dir] (str (fs/path (or agent-dir (get-agent-dir)) "settings.edn"))))

(def ^:dynamic *project-cwd*
  "The working directory whose `.kmet` is the project settings scope. nil uses
   the process cwd; the hub binds it per session so project settings, resources
   and context files come from that session's cwd."
  nil)

(defn project-cwd
  "The project working directory: the bound *project-cwd* or the process cwd."
  []
  (or *project-cwd* (fs/cwd)))

(defn project-settings-path
  "Path of the project settings file (.kmet/settings.edn, resolved against
   the project cwd)."
  []
  (str (fs/path (project-cwd) ".kmet" "settings.edn")))

(defn project-dir
  "The project settings directory (.kmet, resolved against the project cwd) —
   the base dir project-scoped package paths and resource entries resolve
   against (pi: join(cwd, CONFIG_DIR_NAME))."
  []
  (str (fs/path (project-cwd) ".kmet")))

;; ─── Composition layers ────────────────────────────────────────────────

(defn global-patch-path
  "Path of the global composition layer (~/.kmet/agent/patch.edn,
   KMET_CODING_AGENT_DIR-aware)."
  []
  (str (fs/path (get-agent-dir) "patch.edn")))

(defn project-patch-path
  "Path of the project composition layer (.kmet/patch.edn, resolved against
   the current working directory)."
  []
  (str (fs/path (fs/cwd) ".kmet" "patch.edn")))

(defn patch-paths
  "The user composition layers that apply to every profile, in application
   order: the agent dir's patch.edn, then the project's. A missing file is not
   a layer; an existing one is read and validated by the composition."
  []
  (filterv fs/exists? [(global-patch-path) (project-patch-path)]))

(defn save-setting!
  "Persist a setting to the global settings.edn (pi: SettingsManager.save —
   only the given field is merged into the current file content, nested keys
   merged leaf-wise). PATH is a key path (e.g. [:thinking-mode]); only
   that leaf is merged, so unrelated keys survive. Delegates to
   kmet.host.edn-store/save-edn-setting!."
  [path value]
  (eds/save-edn-setting! (global-settings-path) path value))

(defn save-project-setting!
  "Persist a setting to the project settings.edn (.kmet/settings.edn) with
   the same semantics as save-setting! (pi: SettingsManager project-scope
   setters). Creates the .kmet directory as needed."
  [path value]
  (eds/save-edn-setting! (project-settings-path) path value))

(defn remove-setting!
  "Remove PATH's leaf from the global settings.edn, pruning maps left empty;
   a missing file or path is a no-op. Unrelated settings survive."
  [path]
  (eds/remove-edn-setting! (global-settings-path) path))

(defn remove-project-setting!
  "Remove PATH's leaf from the project settings.edn, pruning maps left empty;
   a missing file or path is a no-op. Unrelated settings survive."
  [path]
  (eds/remove-edn-setting! (project-settings-path) path))

(defn read-global-settings-map
  "The parsed global settings map (~/.kmet/agent/settings.edn), or nil when
   the file is missing, unreadable, or not a map."
  []
  (read-settings-file (global-settings-path)))

(defn read-project-settings-map
  "The parsed project settings map (.kmet/settings.edn), or nil when the
   file is missing, unreadable, or not a map."
  []
  (read-settings-file (project-settings-path)))

(defn read-resource-settings
  "The raw `:resources` selection maps from both scopes as
   `{:global <map-or-nil> :project <map-or-nil>}`. They stay unmerged on
   purpose: the project map is a delta over the global one, so merging the two
   maps here would lose the scope each entry came from."
  []
  {:global (:resources (read-global-settings-map))
   :project (:resources (read-project-settings-map))})

(defn get-http-transport
  "Outbound HTTP transport mode (see kmet.net.http/set-transport!):
   :platform (default) — babashka.http-client where possible, curl
   fallback when proxy type requires it (SOCKS/https-scheme); :curl — every
   request through curl. Invalid values fall back to :platform."
  [config]
  (let [v (get config :http-transport :platform)]
    (if (contains? #{:platform :curl} v) v :platform)))

(defn get-shell-path
  "Custom shell binary for bash execution (pi: getShellPath — a Cygwin/
   Git-Bash override on Windows). A leading ~ expands; nil = the platform
   default (pi: getShellConfig — bash, /bin/bash, PATH, then sh)."
  [config]
  (some-> (:shell-path config) str expand-path))

(defn get-shell-command-prefix
  "Line prepended to every bash command (pi: getShellCommandPrefix, e.g.
   \"shopt -s expand_aliases\" for alias support); nil = none."
  [config]
  (:shell-command-prefix config))

(def thinking-modes
  "Thinking-block display modes (kmet deviation — pi has only the boolean
   hideThinkingBlock): :visible renders the whole block, :stream-last the
   label above the trailing lines of the block the model is still thinking
   (once the phase ends only the label remains), :hidden one label line."
  #{:visible :stream-last :hidden})

(defn get-thinking-mode
  "Thinking-block display mode: :visible (default) | :stream-last | :hidden.
   Missing and invalid values fall back to :visible."
  [config]
  (let [v (:thinking-mode config :visible)]
    (if (contains? thinking-modes v) v :visible)))

(defn set-thinking-mode!
  "Persist the thinking-block display mode to the global settings file
   (applied by Ctrl+T / app.thinking.toggle and the /settings row)."
  [mode]
  (save-setting! [:thinking-mode] mode))

(defn get-tool-display-mode
  "Tool display mode (kmet deviation — pi has only the boolean
   toolOutputExpanded): :collapsed (default) | :expanded | :quiet.
   Missing and invalid values fall back to :collapsed."
  [config]
  (let [v (:tool-display-mode config :collapsed)]
    (if (contains? #{:collapsed :expanded :quiet} v) v :collapsed)))

(defn set-tool-display-mode!
  "Persist the tool display mode to the global settings file
   (applied by Ctrl+O / app.tools.expand and the /settings row)."
  [mode]
  (save-setting! [:tool-display-mode] mode))

(defn get-enabled-models
  "Enabled model patterns for Ctrl+P cycling (pi: settingsManager
   enabledModels — same format as the --models flag). nil = all enabled."
  [config]
  (:enabled-models config))

(defn get-setting-live
  "Live top-level KEY from the global settings file, falling back to the
   CONFIG value (then DEFAULT) when absent — the in-memory config is a
   startup snapshot, so /settings rows re-read what they persisted
   (pi: the SettingsManager holds mutable settings)."
  ([config key] (get-setting-live config key nil))
  ([config key default]
   (let [fallback (get config key default)]
     (if-let [settings (read-global-settings-map)]
       (if (contains? settings key) (get settings key) fallback)
       fallback))))

(defn- env-flag
  "V as a boolean when set, else whether ENV-NAME is 1."
  [v env-name]
  (if (nil? v)
    (= (getenv env-name) "1")
    (boolean v)))

(defn get-config-setting
  "Top-level KEY from a hub-derived session CONFIG snapshot, falling back to
   DEFAULT. The hub updates a live session config on a settings write and
   broadcasts :session-state-changed, so this is the live value without a
   client-local settings file read."
  ([config key] (get-config-setting config key nil))
  ([config key default]
   (get config key default)))

(defn get-show-cache-miss-notices-snapshot
  "Whether to show transcript notices for significant prompt-cache misses,
   read from the hub session config snapshot (default false)."
  [config]
  (boolean (:show-cache-miss-notices config)))

(defn get-show-reasoning-drop-notices-snapshot
  "Whether to show notices when a provider withholds reasoning/thinking
   blocks, read from the hub session config snapshot (default false)."
  [config]
  (boolean (:show-reasoning-drop-notices config)))

(defn get-show-terminal-progress-snapshot
  "Whether to show the OSC 9;4 terminal progress indicator, read from the hub
   session config snapshot; an unset value falls back to the
   KMET_TERMINAL_PROGRESS=1 env default."
  [config]
  (env-flag (:show-terminal-progress config) "KMET_TERMINAL_PROGRESS"))

(defn get-clear-on-shrink-snapshot
  "Whether empty rows are cleared when content shrinks, read from the hub
   session config snapshot; an unset value falls back to the
   KMET_CLEAR_ON_SHRINK=1 env default."
  [config]
  (env-flag (get-in config [:terminal :clear-on-shrink])
            "KMET_CLEAR_ON_SHRINK"))

(defn get-enable-skill-commands-snapshot
  "Whether skills register as /skill:name commands, read from the hub session
   config snapshot (default true)."
  [config]
  (boolean (get config :enable-skill-commands true)))

(defn get-show-cache-miss-notices
  "Whether to show transcript notices for significant prompt-cache misses
   (pi: showCacheMissNotices — default false). Read live from the global
   settings file so a /settings toggle takes effect immediately; falls back
   to the CONFIG snapshot (project overrides) when the key is absent."
  [config]
  (boolean (get-setting-live config :show-cache-miss-notices)))

(defn get-show-reasoning-drop-notices
  "Whether to show transcript notices when a provider reports reasoning or
   thinking blocks it withheld from the replayed input (pi:
   notices.reasoningDrops — default false). Read live from the global
   settings file; falls back to the CONFIG snapshot when the key is absent."
  [config]
  (boolean (get-setting-live config :show-reasoning-drop-notices)))

(defn get-show-hardware-cursor
  "Whether the hardware terminal cursor is visible (pi: showHardwareCursor).
   An unset setting falls back to the KMET_HARDWARE_CURSOR=1 env default."
  [config]
  (env-flag (:show-hardware-cursor config) "KMET_HARDWARE_CURSOR"))

(defn set-show-hardware-cursor!
  "Persist the hardware-cursor flag (pi: settingsManager
   setShowHardwareCursor)."
  [enabled?]
  (save-setting! [:show-hardware-cursor] (boolean enabled?)))

(defn get-show-terminal-progress
  "Whether to show the OSC 9;4 terminal progress indicator (pi:
   showTerminalProgress — default false). Read live from the global settings
   file so a /settings toggle takes effect immediately; an unset setting
   falls back to the CONFIG snapshot, then the KMET_TERMINAL_PROGRESS=1 env
   default."
  [config]
  (env-flag (get-setting-live config :show-terminal-progress)
            "KMET_TERMINAL_PROGRESS"))

(defn set-show-terminal-progress!
  "Persist the terminal-progress flag (pi: settingsManager
   setShowTerminalProgress)."
  [enabled?]
  (save-setting! [:show-terminal-progress] (boolean enabled?)))

(defn get-clear-on-shrink
  "Whether empty rows are cleared when content shrinks (pi:
   terminal.clearOnShrink — default false). Read live from the global
   settings file so a /settings toggle takes effect immediately; an unset
   setting falls back to the CONFIG snapshot, then the
   KMET_CLEAR_ON_SHRINK=1 env default (the TUI's historical default)."
  [config]
  (env-flag (if-let [settings (read-global-settings-map)]
              (if (contains? (:terminal settings) :clear-on-shrink)
                (get-in settings [:terminal :clear-on-shrink])
                (get-in config [:terminal :clear-on-shrink]))
              (get-in config [:terminal :clear-on-shrink]))
            "KMET_CLEAR_ON_SHRINK"))

(defn set-clear-on-shrink!
  "Persist the clear-on-shrink flag (pi: settingsManager
   setClearOnShrink)."
  [enabled?]
  (save-setting! [:terminal :clear-on-shrink] (boolean enabled?)))

(defn get-enable-skill-commands
  "Whether skills register as /skill:name commands (pi: enableSkillCommands
   — default true). Read live from the global settings file so a /settings
   toggle takes effect the next time the autocomplete opens; falls back to
   the CONFIG snapshot."
  [config]
  (boolean (get-setting-live config :enable-skill-commands true)))

(defn set-enable-skill-commands!
  "Persist the skill-commands flag (pi: settingsManager
   setEnableSkillCommands)."
  [enabled?]
  (save-setting! [:enable-skill-commands] (boolean enabled?)))

(defn get-eval-only
  "Whether eval-only mode is on: only the `eval` tool is enabled, whatever
   the `:resources` tool selection, the tool rows or extension tools say.
   Eval verbs have their own `:resources` selection and are unaffected.
   Default false."
  [config]
  (boolean (get config :eval-only false)))

(defn get-enabled-models-live
  "Live :enabled-models patterns from the global settings file (pi: the
   SettingsManager holds mutable settings — kmet's in-memory config is a
   startup snapshot, so /scoped-models re-reads after a Ctrl+S persist).
   Falls back to the CONFIG value when the file is missing, unreadable, or
   lacks the key (project-level overrides survive)."
  [config]
  (if-let [settings (read-global-settings-map)]
    ;; the file wins only for keys it has — an absent key falls back to the
    ;; config (which may carry a project-level .kmet override); a present
    ;; nil (Ctrl+S all-enabled) reads as nil via get's stored value
    (get settings :enabled-models (:enabled-models config))
    (:enabled-models config)))

(defn set-enabled-models!
  "Persist the enabled-model patterns to the global settings file (pi:
   settingsManager.setEnabledModels). nil removes the filter — all models
   enabled."
  [patterns]
  (save-setting! [:enabled-models] patterns))

(defn set-default-model!
  "Persist the default model and provider to the global settings file (pi:
   settingsManager.setDefaultModelAndProvider). Called when the user picks
   a model via /model, the selector, or Ctrl+P cycling."
  [provider model-id]
  (save-setting! [:provider] provider)
  (save-setting! [:model] (str model-id)))

(defn get-retry-settings
  "Retry settings (pi: settings-manager retry block — enabled, maxRetries,
   baseDelayMs, maxAgentDelayMs). Returns {:enabled bool :max-retries n
   :base-delay-ms n :max-agent-delay-ms n}; the deep-merged config may carry
   a partial :retry map."
  [config]
  (let [retry (:retry config)]
    {:enabled (if (contains? retry :enabled) (:enabled retry) true)
     :max-retries (or (:max-retries retry) 3)
     :base-delay-ms (or (:base-delay-ms retry) 2000)
     :max-agent-delay-ms (or (:max-agent-delay-ms retry) 60000)}))

(defn get-retry-settings-live
  "Live :retry settings from the global settings file (the in-memory config
   is a startup snapshot — /settings re-reads after a same-session change,
   like get-enabled-models-live). Falls back to the CONFIG value when the
   file is missing, unreadable, or lacks :retry (project overrides)."
  [config]
  (get-retry-settings (if-let [settings (read-global-settings-map)]
                        ;; the file wins only for keys it has — an absent
                        ;; :retry falls back to the config (project override)
                        (assoc config :retry (get settings :retry (:retry config)))
                        config)))

;; ─── Compaction token settings (pi: getCompactionSettings) ───────────────

(defn get-cache-retention
  "Prompt-cache retention for every provider request (pi
   resolveCacheRetention): :long when KMET_CACHE_RETENTION reads \"long\",
   :none when it reads \"none\", else :short. kmet accepts :none in the
   environment as well as pi's :long — keeping caching on is the safe default,
   switching it off host-wide is the other thing an operator asks for. A
   per-call :cache-retention still wins (compaction summaries pass :none)."
  []
  (case (getenv "KMET_CACHE_RETENTION")
    "long" :long
    "none" :none
    :short))

(def ^:private compaction-token-defaults
  "pi: DEFAULT_COMPACTION_TOKEN_SETTINGS."
  {:reserve-tokens 16384 :keep-recent-tokens 20000})

(defn- valid-compaction-token?
  "pi: a non-negative safe integer (kmet values are integers, so the
   non-negative check suffices)."
  [v]
  (and (integer? v) (not (neg? v))))

(defn- invalid-compaction-setting!
  [label value expected]
  (throw (ex-info (str "Invalid " label " setting: " (pr-str value)
                       ". Expected " expected ".")
                  {:type :invalid-compaction-setting
                   :setting label
                   :value value})))

(defn- compaction-token-setting
  "One compaction token field for MODEL-KEY (pi:
   SettingsManager.getCompactionTokenSetting): the matching
   :compact-model-overrides entry's OVERRIDE-KEY, else the ordinary
   ORDINARY-KEY, else the built-in default. Non-nil invalid values error
   like pi — the ordinary field is validated even when the model entry
   provides a value, and the matching entry must be a map."
  [config model-key ordinary-key override-key]
  (let [ordinary (get config ordinary-key)
        entry (get (:compact-model-overrides config) model-key)
        override (get entry override-key)]
    (when (and (some? ordinary) (not (valid-compaction-token? ordinary)))
      (invalid-compaction-setting! (pr-str ordinary-key) ordinary
                                   "a non-negative integer"))
    (when (and (some? entry) (not (map? entry)))
      (invalid-compaction-setting! (str ":compact-model-overrides["
                                        (pr-str model-key) "]")
                                   entry "an object"))
    (when (and (some? override) (not (valid-compaction-token? override)))
      (invalid-compaction-setting! (str ":compact-model-overrides["
                                        (pr-str model-key) "]."
                                        (name override-key))
                                   override "a non-negative integer"))
    (cond
      (some? override) override
      (some? ordinary) ordinary
      :else (get compaction-token-defaults override-key))))

(defn get-compaction-settings
  "Effective compaction settings for PROVIDER/MODEL-ID (pi:
   settings-manager getCompactionSettings): :enabled mirrors :auto-compact
   (default true), and each token field resolves through the exact
   \"provider/modelId\" :compact-model-overrides entry, then the ordinary
   :compact-reserve-tokens / :keep-recent-tokens, then the built-in
   default. Returns {:enabled bool :reserve-tokens n :keep-recent-tokens n}."
  [config provider model-id]
  (let [model-key (str (name provider) "/" model-id)]
    {:enabled (boolean (get config :auto-compact true))
     :reserve-tokens (compaction-token-setting config model-key
                                               :compact-reserve-tokens :reserve-tokens)
     :keep-recent-tokens (compaction-token-setting config model-key
                                                   :keep-recent-tokens :keep-recent-tokens)}))

(defn get-branch-summary-settings
  "Branch-summary settings (pi: settings-manager branchSummary block —
   reserveTokens, skipPrompt). Returns {:reserve-tokens n :skip-prompt
   bool}; the deep-merged config may carry a partial :branch-summary map.
   reserveTokens is the token budget the summarized branch entries must fit
   into (pi: prepareBranchEntries — the model's context window minus this);
   skip-prompt skips the \"Summarize branch?\" question and defaults to no
   summary (pi: getBranchSummarySkipPrompt)."
  [config]
  (let [bs (:branch-summary config)]
    {:reserve-tokens (or (:reserve-tokens bs) 16384)
     :skip-prompt (boolean (:skip-prompt bs))}))

(defn get-branch-summary-settings-live
  "Live :branch-summary settings from the global settings file (the
   in-memory config is a startup snapshot — /settings re-reads after a
   same-session change). Falls back to the CONFIG value when the file is
   missing, unreadable, or lacks :branch-summary (project overrides)."
  [config]
  (get-branch-summary-settings (if-let [settings (read-global-settings-map)]
                                 (assoc config :branch-summary
                                        (get settings :branch-summary (:branch-summary config)))
                                 config)))

;; ─── Loop guard (repeat-loop circuit breaker) ────────────────────────────

(defn get-loop-guard-settings
  "Loop-guard settings (pi: no counterpart — kmet's repeat-loop circuit
   breaker; mirrors the :retry block shape). Returns {:enabled bool
   :threshold n}; the deep-merged config may carry a partial :loop-guard
   map. Threshold is clamped to >= 2 (a 1-call threshold would suppress
   the second occurrence of any repeated call — too aggressive)."
  [config]
  (let [lg (:loop-guard config)]
    {:enabled (if (contains? lg :enabled) (:enabled lg) false)
     :threshold (max 2 (or (:threshold lg) 3))}))

(defn get-loop-guard-settings-live
  "Live :loop-guard settings from the global settings file (the in-memory
   config is a startup snapshot — /settings re-reads after a same-session
   change, like get-retry-settings-live). Falls back to the CONFIG value
   when the file is missing, unreadable, or lacks :loop-guard (project
   overrides)."
  [config]
  (get-loop-guard-settings (if-let [settings (read-global-settings-map)]
                             ;; the file wins only for keys it has — an absent
                             ;; :loop-guard falls back to the config
                             (assoc config :loop-guard (get settings :loop-guard (:loop-guard config)))
                             config)))

;; ─── System prompt sources (pi: resolvePromptInput + discoverSystemPromptFile) ──

(defn- resolve-prompt-input
  "pi: resolvePromptInput — a value naming an existing file is read as
   content; anything else is used inline."
  [input]
  (when (seq input)
    (let [p (str input)]
      (if (fs/exists? p)
        (try (slurp p) (catch Exception _ p))
        p))))

(defn- prompt-file-candidates
  "Absolute candidate paths for a prompt file: project (.kmet) first, then
   the agent dir — pi checks the project before the agent dir."
  [filename]
  [(str (fs/path (fs/cwd) ".kmet" filename))
   (str (fs/path (get-agent-dir) filename))])

(defn- discover-prompt-file
  "First existing candidate for a prompt file, or nil."
  [filename]
  (some #(when (fs/exists? %) %) (prompt-file-candidates filename)))

(defn get-custom-prompt
  "Custom system prompt source (pi: systemPromptSource ??
   discoverSystemPromptFile, then resolvePromptInput): the :system-prompt
   config value (read as a file when it names an existing one), else
   .kmet/SYSTEM.md, else ~/.kmet/agent/SYSTEM.md.
   Deviations from pi: no project-trust gate."
  [config]
  (resolve-prompt-input (or (:system-prompt config)
                            (discover-prompt-file "SYSTEM.md"))))

(defn- discovered-append-input
  "The discovered APPEND_SYSTEM.md as a one-element source list, or nil."
  []
  (some-> (discover-prompt-file "APPEND_SYSTEM.md") vector))

(defn get-append-system-prompt
  "Append system prompt source (pi: appendSystemPromptSource ??
   discoverAppendSystemPromptFile): the :append-system-prompt config value —
   one source, or a collection of them, each read as a file when it names an
   existing one and joined with blank lines (pi resolves each append source
   before joining, so `--append-system-prompt a.md --append-system-prompt b.md`
   sends both files' text). An absent or nil (or blank string) value falls back
   to .kmet/APPEND_SYSTEM.md, then ~/.kmet/agent/APPEND_SYSTEM.md; a collection
   — even an empty one — is taken as given and suppresses discovery, the way
   pi's truthy source list does.
   Deviations from pi: no project-trust gate."
  [config]
  (let [declared (:append-system-prompt config)
        sources (cond
                  (or (nil? declared)
                      (and (string? declared) (str/blank? declared)))
                  (discovered-append-input)

                  (coll? declared) declared
                  :else [declared])
        text (str/join "\n\n" (keep resolve-prompt-input sources))]
    (not-empty text)))

(defn apply-cli-overrides
  "Apply CLI opts onto a config map (pi: CLI flags override settings).
   Handles :model, :provider, :thinking, :models (scoped list), :tools (the
   session tool selection: a plain allowlist or +name/-name entries over the
   effective persisted selection), :no-context-files (skip AGENTS.md/CLAUDE.md
   discovery for one run), :system-prompt (last wins), :session-dir, and
   :append-system-prompt (repeatable; each piece is resolved and they are
   joined with blank lines by `get-append-system-prompt`, like pi)."
  [config opts]
  (cond-> config
    (:model opts) (assoc :model (:model opts))
    (:provider opts) (assoc :provider (:provider opts))
    (:thinking opts) (assoc :thinking (:thinking opts))
    (:models opts) (assoc :models (:models opts))
    (:session-dir opts) (assoc :session-dir (:session-dir opts))
    (:tools opts) (assoc :tools (:tools opts))
    (:no-context-files opts) (assoc :no-context-files true)
    (:system-prompt opts) (assoc :system-prompt (:system-prompt opts))
    ;; repeatable: the pieces stay separate until
    ;; `get-append-system-prompt` resolves each one and joins, so a piece that
    ;; names a file is read rather than sent as its path
    (:append-system-prompt opts) (assoc :append-system-prompt
                                        (:append-system-prompt opts))))

(defn get-theme-name [config]
  (:theme config "dark"))

(defn auto-resource-dirs
  "The fixed auto-discovery roots for a resource type (pi: RESOURCE_TYPES +
   join(agentDir, type) + join(cwd, CONFIG_DIR_NAME, type)): the agent-dir
   dir and the project-local .kmet dir, existing dirs only, in pi load order
   (global first, so global wins name collisions). AGENT-DIR pins the global
   root (KMET_CODING_AGENT_DIR sandboxing); nil resolves via get-agent-dir."
  ([resource-type] (auto-resource-dirs resource-type nil))
  ([resource-type agent-dir]
   (let [roots [(str (fs/path (or agent-dir (get-agent-dir)) (name resource-type)))
                (str (fs/path (project-cwd) ".kmet" (name resource-type)))]]
     (filterv fs/directory? roots))))

;; ─── Initialization ─────────────────────────────────────────────────────────

(defn init!
  "Load config. Returns the loaded config map. Call once at startup.
   AGENT-DIR pins the scope dir (KMET_CODING_AGENT_DIR sandboxing); nil
   resolves via get-agent-dir. Themes are NOT loaded here — the TUI row
   loads the resolved theme paths (`kmet.ui.tui/load-themes!`), so settings
   toggles apply."
  ([] (init! nil))
  ([agent-dir]
   (let [agent-dir (or agent-dir (get-agent-dir))
         config (load-config :agent-dir agent-dir)]
     (fs/create-dirs (get-session-dir config))
     config)))
