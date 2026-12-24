(ns kmet.ui.test-client-guard
  "Guard: the TUI talks to the engine through `kmet.ui.client`, not through
   the engine's runtime, lifecycle, submission, event or registry namespaces;
   the client seam itself is protocol-only and carries no server-runtime or
   socket-transport dependency."
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [kmet.tasks.changed :as changed]))

(def ^:private engine-requires
  "Namespaces a TUI namespace must not require directly: the client adapter is
   the one seam, and it is allowed to require them."
  '#{kmet.app.agents
     kmet.app.events
     kmet.app.session.lifecycle
     kmet.app.session.runtime
     kmet.app.session.submission
     kmet.app.sessions})

(defn- ui-source-files
  "Every UI source file except the client seam itself."
  []
  (->> (fs/glob "modules/app/src/kmet/ui" "**/*.clj")
       (map str)
       (remove #(= "modules/app/src/kmet/ui/client.clj" %))
       sort))

(def ^:private client-forbidden
  "Server-runtime and transport internals `kmet.ui.client` must not require:
   every read and write is protocol data over the attached connection."
  '#{kmet.app.agents
     kmet.app.client.socket
     kmet.app.client.socket-unix
     kmet.app.events
     kmet.app.modes.server
     kmet.app.session.lifecycle
     kmet.app.session.registry
     kmet.app.session.runtime
     kmet.app.session.submission
     kmet.app.session.tree
     kmet.app.sessions})

(def ^:private client-file "modules/app/src/kmet/ui/client.clj")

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
              :let [forbidden (filter engine-requires (required-kmet f))]
              :when (seq forbidden)]
        (is false (str f " requires " (vec (sort forbidden))
                       " — use kmet.ui.client instead"))))))

(deftest test-the-client-seam-is-protocol-only
  (testing "kmet.ui.client requires no server-runtime or socket internals"
    (let [required (required-kmet client-file)
          forbidden (filter client-forbidden required)]
      (is (some? required) "client source not scanned")
      (is (empty? forbidden)
          (str client-file " requires " (vec (sort forbidden))
               " — every read and write goes through the attached protocol connection")))))
