(ns kmet.test-front-end-policy
  "Guard: the process's user-scope resource policy is wired once by the
   composition, not repeated by each front end. `:bundle/minimal` mounts the
   hub-local `:global-resources` row, whose plugin calls
   `packages/load-global-resources!`; the modes and the TUI layout start no
   resource load of their own, the driver names the expansion chain the engine
   applies, and `/reload` keeps the reload path. The user scope owns where its
   packages and skill commands come from, so a front end that drops one stops
   loading skills or expanding skill commands without failing anything. This
   holds the wiring the way `kmet.test-seam-requires` holds the edges:
   statically, per call site.

   The handle front ends are what a front end is since landing 8: the layout
   reads the attached hub session and names no local resource load, and neither
   the TUI nor the interactive cluster requires the retired
   `kmet.app.session.driver` (deleted with the handle migration) — they read a
   handle and the shared lifecycle. The require graph has no edge from here to
   the front ends, so this runs in the full suite (`bb test`), not in the
   changed-file loop of a front-end edit."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :as t]
            [kmet.tasks.source-reader :as sr]))

(def ^:private front-end-sources
  "The front ends and the driver: no front end names the user-scope resource
   load (the `:global-resources` row owns it), while the driver names the
   expansion chain the engine applies."
  {"modules/app/src/kmet/ui/tui/interactive/layout.clj" 'packages/load-global-resources!
   "modules/app/src/kmet/app/modes/print.clj" 'packages/load-global-resources!
   "modules/app/src/kmet/app/modes/rpc.clj" 'packages/load-global-resources!
   "modules/app/src/kmet/app/modes/server.clj" 'packages/load-global-resources!})

(def ^:private reload-source
  "modules/app/src/kmet/app/session/lifecycle.clj")

(defn- ns-requires
  "The namespaces PATH's ns form requires."
  [path]
  (->> (tree-seq coll? seq (first (sr/read-forms path "front-end policy guard")))
       (filter vector?)
       (map first)
       (filter symbol?)
       set))

(defn- calls?
  "True when FORMS contains a call whose operator is SYMBOL."
  [forms symbol]
  (some (fn [form]
          (and (seq? form) (= symbol (first form))))
        (tree-seq coll? seq forms)))

(def ^:private tui-sources
  "The TUI's front-end files: the row/provider entry beside the provider
   directory, and everything in it. Both roots, because `fs/glob`'s walk of the
   directory does not include its sibling file — a require in the row would
   otherwise go unseen."
  ["modules/app/src/kmet/ui/tui.clj"
   "modules/app/src/kmet/ui/tui"])

(t/deftest the-tui-reads-a-handle-and-not-the-retired-engine
  (let [files (->> (mapcat (fn [root]
                             (if (fs/directory? root)
                               (map str (fs/glob root "**.clj"))
                               [root]))
                           tui-sources)
                   sort
                   distinct)]
    (t/is (seq files) "the TUI's sources are where the guard looks")
    (t/is (some #(str/ends-with? % "ui/tui.clj") files)
          "the row file is scanned, not just the provider directory")
    (t/is (some #(str/includes? % "/interactive/layout.clj") files)
          "and the interactive cluster is scanned")
    (doseq [path files]
      (t/is (not (contains? (ns-requires path) 'kmet.app.session.driver))
            (str path " requires the retired engine (deleted with the handle"
                 " migration) — the TUI reads a handle and the shared"
                 " lifecycle")))))

(t/deftest a-front-end-does-not-load-user-scope-resources
  (doseq [[path value] front-end-sources]
    (t/testing path
      (t/is (fs/exists? path) "the front end is where the table says")
      (t/is (not (calls? (sr/read-forms path "front-end policy guard") value))
            (str "it does not call " value " — the :global-resources row"
                 " owns the startup load")))))

(t/deftest the-global-resources-row-owns-the-startup-load
  (let [composed (edn/read-string (slurp "modules/app/src/kmet/app/profiles.edn"))
        rows (get-in composed [:bundles :bundle/minimal :rows])
        ids (mapv :id rows)
        row (first (filter #(= :global-resources (:id %)) rows))]
    (t/is (some? row) "the bundle carries the hub-local row")
    (t/is (= :local (:when row)) "it mounts only on the hub role")
    (t/is (true? (:defer row))
          "a diagnostic mount loads no process resources")
    (t/is (= 'kmet.app.packages/global-resources (:plugin row)))
    (t/is (> (.indexOf ids :global-resources) (.indexOf ids :extensions))
          "it mounts after the extension host row")
    (t/is (> (.indexOf ids :global-resources) (.indexOf ids :skills))
          "and after the registry rows it loads into"))
  (t/is (calls? (sr/read-forms "modules/app/src/kmet/app/packages.clj"
                               "front-end policy guard")
                'load-global-resources!)
        "the packages namespace's global-resources plugin calls the loader"))

(t/deftest reload-keeps-loading-the-user-scope-resources
  (t/is (calls? (sr/read-forms reload-source "front-end policy guard")
                'packages/load-global-resources!)
        "the hub /reload path still reloads the global resources"))

(t/deftest the-driver-names-the-expansion-chain
  (t/is (calls? (sr/read-forms "modules/app/src/kmet/app/loop/driver.clj"
                               "front-end policy guard")
                'packages/expand-input)
        "the handle factory names the expansion chain the engine applies"))
