(ns kmet.ui.test-client-guard
  "Guard: the TUI talks to the engine through `kmet.ui.client`, or through the
   explicit shared allowlist and documented Phase 2 local gaps held below,
   never through server-runtime, hub or concrete transport namespaces; the client seam
   itself is protocol-only, and neither UI sources nor the seam import
   host-specific socket classes. The in-process and socket clients are
   interchangeable transports behind `:client`."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [kmet.tasks.changed :as changed]))

(def ^:private forbidden-requires
  "Runtime, hub and concrete transport namespaces UI code must not require:
   the attached `:client` connection is the one boundary, and both transports
   are interchangeable behind it."
  '#{kmet.app.agents
     kmet.app.client
     kmet.app.client.socket
     kmet.app.client.socket-unix
     kmet.app.client.stream
     kmet.app.client.world
     kmet.app.events
     kmet.app.hub
     kmet.app.loop
     kmet.app.loop.driver
     kmet.app.loop.state
     kmet.app.loop.stages
     kmet.app.modes.server
     kmet.app.modes.server-unix
     kmet.app.session.backend
     kmet.app.session.lifecycle
     kmet.app.session.registry
     kmet.app.session.runtime
     kmet.app.session.store
     kmet.app.session.world
     kmet.app.session.submission
     kmet.app.session.tree
     kmet.app.session.views
     kmet.app.sessions})

(defn- ui-source-files
  "Every UI source file except the client seam itself."
  []
  (->> (fs/glob "modules/app/src/kmet/ui" "**/*.clj")
       (map str)
       (remove #(= "modules/app/src/kmet/ui/client.clj" %))
       sort))

(def ^:private client-file "modules/app/src/kmet/ui/client.clj")

(def ^:private client-allowed-requires
  "Shared, protocol-only namespaces the client seam may require. A new require
   here is a deliberate change to the seam, not an engine shortcut."
  '#{kmet.ai.models kmet.app.debug kmet.app.model-resolver
     kmet.app.protocol})

(def ^:private allowed-require-prefixes
  "Layers UI code may require without a per-namespace entry: standard
   libraries, the UI toolkits, the generic host/net libraries and the shared
   app helpers."
  ["clojure." "babashka." "kmet.tui." "kmet.reakt." "kmet.hikap."
   "kmet.ui." "kmet.host." "kmet.net." "kmet.app.libs."])

(def ^:private ui-shared-requires
  "Engine-side namespaces UI code may require because they are pure or
   documented shared libraries, never server runtime. Session lists, headers,
   resume commands and exports go through `kmet.ui.client`; server-runtime
   namespaces stay forbidden below."
  '#{kmet.ai.models
     kmet.ai.usage
     kmet.app.child-env
     kmet.app.compaction.core
     kmet.app.config
     kmet.app.debug
     kmet.app.invocation
     kmet.app.keybindings
     kmet.app.model-resolver
     kmet.app.program-resume
     kmet.app.skill-block
     kmet.app.tools.bash
     kmet.app.tools.bash-output
     kmet.app.tools.util
     kmet.app.ui-port
     kmet.srce.core})

(def ^:private ui-phase-2-local-requires
  "Stateful or local-file namespaces UI code still reaches while the Phase 2
   protocol parity audit (`todo.md`) closes them. Each value names the gap:
   these are explicit exceptions, not shared libraries — new entries need a
   gap reference and must not grow silently."
  '{kmet.ai.auth
    "local credential file library; /login and /logout placement: Phase 2 audit"
    kmet.ai.model-config
    "local models.edn account aliases: Phase 2 settings/model audit"
    kmet.app.commands
    "local command registry: Phase 2 extension commands/flags audit"
    kmet.app.commands.builtins
    "engine-portable commands registered locally: Phase 2 audit"
    kmet.app.extensions.core
    "local in-process extension host (local-only by design; session-affecting host placement is Phase 2)"
    kmet.app.extensions.layers
    "local composition patch editor (`kmet plugins`, restart-required by design)"
    kmet.app.extensions.rows
    "local extension reload/composition rows; hub /reload is Phase 2"
    kmet.app.packages
    "local package/resource loading: Phase 2 /reload and resource discovery"
    kmet.app.permissions
    "client-local approval surface for the attached TUI provider"
    kmet.app.project-context
    "loaded-resources panel/context files: Phase 2 resource discovery"
    kmet.app.prompts
    "local prompt registry: Phase 2 resource discovery"
    kmet.app.resources
    "local resource settings/stored-state checks: Phase 2 /config"
    kmet.app.root
    "local process root for /units: Phase 2 audit"
    kmet.app.session.core
    "pure session projections plus the local resume-selector fallback scan; attached clients use protocol listings/headers/plans/fork-from"
    kmet.app.skills
    "local skill registry: Phase 2 resource discovery"
    kmet.app.tools.bash-executor
    "interactive bash !/!! runs client-side: Phase 2 audit"
    kmet.app.tools.registry
    "local tool registry table for renderers/plugins: Phase 2 tool/renderer data"
    kmet.app.tools.shell
    "local shell refresh on /reload: Phase 2 /reload hub command"})

(def ^:private socket-import-prefixes
  "Host-specific socket packages neither UI code nor the client seam imports."
  ["java.net" "java.nio.channels" "javax.net"])

(defn- imported-classes
  "The fully-qualified classes PATH's ns form imports."
  [path]
  (let [form (changed/read-ns-form path)]
    (if (and (seq? form) (= 'ns (first form)))
      (vec
       (for [clause (drop 2 form)
             :when (and (seq? clause) (= :import (first clause)))
             spec (rest clause)
             class-name (if (symbol? spec)
                          [(str spec)]
                          (let [prefix (str (first spec))]
                            (map #(str prefix "." %) (rest spec))))]
         class-name))
      [])))

(defn- host-socket-import?
  [class-name]
  (boolean
   (some (fn [prefix]
           (or (= class-name prefix)
               (str/starts-with? class-name (str prefix "."))))
         socket-import-prefixes)))

(defn- required-kmet
  [path]
  (when-let [form (changed/read-ns-form path)]
    (when (and (seq? form) (= 'ns (first form)))
      (changed/ns-requires form))))

(deftest test-the-ui-uses-the-client-seam
  (testing "no UI namespace requires the engine directly"
    (let [files (ui-source-files)]
      (is (seq files) "no UI sources scanned")
      (doseq [f files
              :let [forbidden (filter forbidden-requires (required-kmet f))]
              :when (seq forbidden)]
        (is false (str f " requires " (vec (sort forbidden))
                       " — use kmet.ui.client instead"))))))

(defn- disallowed-requires
  "Required namespaces of PATH outside the shared allowlist and the
   documented Phase 2 local exceptions."
  [path]
  (remove (fn [dep]
            (or (some #(str/starts-with? (str dep) %) allowed-require-prefixes)
                (contains? ui-shared-requires dep)
                (contains? ui-phase-2-local-requires dep)))
          (required-kmet path)))

(deftest test-every-ui-require-is-explicitly-allowed
  (testing "UI namespaces require only the shared allowlist or the UI layers"
    (let [files (ui-source-files)]
      (is (seq files) "no UI sources scanned")
      (doseq [f files
              :let [extra (disallowed-requires f)]
              :when (seq extra)]
        (is false (str f " requires " (vec (sort extra))
                       " — route it through kmet.ui.client, add it to "
                       "ui-shared-requires if pure/shared, or add it to "
                       "ui-phase-2-local-requires with its gap reference"))))))

(deftest test-the-client-seam-is-protocol-only
  (testing "kmet.ui.client requires no server-runtime or socket internals"
    (let [required (required-kmet client-file)
          forbidden (filter forbidden-requires required)]
      (is (some? required) "client source not scanned")
      (is (empty? forbidden)
          (str client-file " requires " (vec (sort forbidden))
               " — every read and write goes through the attached protocol connection")))))

(deftest test-the-client-seam-requires-only-shared-namespaces
  (testing "the client seam has an explicit allowlist of shared requires"
    (let [required (set (required-kmet client-file))]
      (is (seq required) "client source not scanned")
      (is (empty? (remove client-allowed-requires required))
          (str client-file " requires "
               (vec (sort (remove client-allowed-requires required)))
               " — keep the seam protocol-only")))))

(deftest test-ui-sources-have-no-host-socket-code
  (testing "UI namespaces and the client seam import no host-specific socket classes"
    (let [files (cons client-file (ui-source-files))]
      (is (> (count files) 1) "no UI sources scanned")
      (doseq [f files
              :let [bad (filter host-socket-import? (imported-classes f))]
              :when (seq bad)]
        (is false (str f " imports host-specific socket classes " (vec bad)))))))
