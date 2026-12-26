(ns kmet.app.session.world
  "The hub-derived world a session runs on: its settings config and its
   resources (skills, prompt templates, project context files and selection)
   derived from the session cwd.

   A connection brings only its cwd and explicit run overrides; the hub reads
   the global settings from the agent dir and the project settings from
   `<session-cwd>/.kmet/settings.edn`, resolves the enabled skills and prompt
   templates from that cwd's settings, auto dirs and packages, and layers the
   process registry's entries (extension contributions, programmatic
   registrations) under them. The derived config is never persisted: a session
   header keeps its explicit creation overrides, and loading the session
   re-derives the config from the current settings and cwd."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [kmet.app.config :as cfg]
            [kmet.app.packages :as packages]
            [kmet.app.project-context :as context]
            [kmet.app.prompts :as prompts]
            [kmet.app.registry :as registry]
            [kmet.app.resources :as app-resources]
            [kmet.app.skills :as skills]
            [kmet.srce.core :as srce]))

(defn- normalized-cwd
  "CWD as an absolute string, defaulting to the process cwd when blank/nil."
  [cwd]
  (let [s (str cwd)]
    (str (fs/absolutize (if (str/blank? s) (str (fs/cwd)) s)))))

(defn config-for
  "The settings config for a session in CWD with explicit CREATE-OPTS overrides.
   Reads the hub's global settings and CWD's `.kmet/settings.edn` (defaults <
   global < project < environment) without process auth/http side effects, then
   deep-merges an explicit `:config` override map from CREATE-OPTS when present.
   The run override keys (`:model`, `:provider`, ...) stay in CREATE-OPTS for
   the caller to apply with `kmet.app.config/apply-cli-overrides`."
  [cwd create-opts]
  (let [base (cfg/load-config :cwd (normalized-cwd cwd) :side-effects? false)
        explicit (:config create-opts)]
    (if (map? explicit)
      (cfg/deep-merge base explicit)
      base)))

(defn- unique-by-name
  "ITEMS without duplicate names, first occurrence first (resolution order is
   precedence order: project before user)."
  [items]
  (let [seen (volatile! #{})]
    (filterv (fn [{:keys [name]}]
               (if (contains? @seen name)
                 false
                 (do (vswap! seen conj name) true)))
             items)))

(defn- session-lists
  "The cwd resolution's enabled skill and prompt-template files for CWD."
  [cwd]
  (let [skill-paths (packages/session-resource-paths cwd :skills)
        prompt-paths (packages/session-resource-paths cwd :prompts)]
    {:skills (unique-by-name (skills/read-skill-files skill-paths))
     :prompts (unique-by-name (prompts/read-prompt-template-files prompt-paths))}))

(defn- layered-items
  "SESSION-ITEMS in front of GLOBAL for TAG (a live layered registry handle)."
  [tag items global owner]
  (let [primary (registry/atom-registry)]
    (doseq [item items]
      (registry/register! primary tag (:name item) item owner))
    (registry/layered primary global)))

(defn derive-world
  "The session world for CWD. OPTS may carry the agent ctx's registry handles
   (:tools :skills :prompts); the tool handle provides availability, and the
   skill/prompt handles provide the process registry entries (extension
   contributions, programmatic registrations) not named by the cwd resolution.

   Returns:
     :cwd             absolute cwd string
     :skills-handle   layered registry handle (cwd files over process registry)
     :prompts-handle  layered registry handle (cwd files over process registry)
     :context-files   AGENTS.md/CLAUDE.md files from the session cwd and agent dir
     :resources       `:resources` service value scoped to this world's cwd,
                      handles and selection
     :tools?          whether a tool registry handle was supplied

   Use `skills`, `prompts`, `enabled-skills` and `enabled-prompts` for the
   ordered lists."
  [cwd {:keys [tools skills prompts no-context-files?] :as _opts}]
  (let [cwd (normalized-cwd cwd)
        lists (session-lists cwd)
        skill-handle (layered-items :kmet/skill (:skills lists)
                                    (or skills (registry/current))
                                    [:session cwd :skills])
        prompt-handle (layered-items :kmet/prompt (:prompts lists)
                                     (or prompts (registry/current))
                                     [:session cwd :prompts])
        resources (app-resources/service
                   {:tools (or tools (registry/atom-registry))
                    :skills skill-handle
                    :prompts prompt-handle}
                   {:cwd cwd})]
    {:cwd cwd
     :skills-handle skill-handle
     :prompts-handle prompt-handle
     :context-files (when-not no-context-files?
                      (context/load-project-context-files (cfg/get-agent-dir) cwd))
     :resources resources
     :tools? (some? tools)}))

(defn derive-for-ctx
  "Derive the session world for CWD using CTX's `:tools`, `:skills` and
   `:prompts` registry handles (nil CTX or missing services fall back to the
   process/empty handles). OPTS accepts `:no-context-files?`."
  [ctx cwd {:keys [no-context-files?]}]
  (derive-world cwd {:tools (when ctx (srce/get ctx :tools))
                     :skills (when ctx (srce/get ctx :skills))
                     :prompts (when ctx (srce/get ctx :prompts))
                     :no-context-files? no-context-files?}))

(defn skills
  "The session world's effective skill maps in display order: the cwd
   resolution's files first, then live process registry registrations whose
   names the resolution does not hold."
  [world]
  (mapv second (registry/effective-entries (:skills-handle world) :kmet/skill)))

(defn prompts
  "The session world's effective prompt template maps in display order: the
   cwd resolution's files first, then live process registry registrations."
  [world]
  (mapv second (registry/effective-entries (:prompts-handle world) :kmet/prompt)))

(defn enabled-skills
  "The session world's skills enabled by its resource selection."
  [world]
  (app-resources/enabled (:resources world) :skill (skills world)))

(defn enabled-prompts
  "The session world's prompt templates enabled by its resource selection."
  [world]
  (app-resources/enabled (:resources world) :prompt (prompts world)))

(defn expand-input
  "TEXT with the session world's enabled skill commands and prompt templates
   expanded (the hub-side expansion chain)."
  [world text]
  (let [resources (:resources world)]
    (-> text
        (skills/expand-skill-command
         (when resources ((:enabled-names resources) :skill))
         (skills world))
        (prompts/expand-prompt-template (enabled-prompts world)))))
