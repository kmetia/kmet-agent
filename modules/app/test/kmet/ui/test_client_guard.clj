(ns kmet.ui.test-client-guard
  "Guard: the TUI talks to the engine through `kmet.ui.client`, not through
   the engine's runtime, lifecycle, submission, event or registry namespaces."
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
