(ns kmet.ui.test-client-guard
  "Guard: the TUI talks to the engine through `kmet.ui.client`, not through
   server-runtime, hub or concrete transport namespaces; the client seam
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
  '#{babashka.fs kmet.ai.models kmet.app.debug kmet.app.model-resolver
     kmet.app.protocol})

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
