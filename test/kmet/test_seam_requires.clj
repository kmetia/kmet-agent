(ns kmet.test-seam-requires
  "Guard: the app side of the kmet.ai seam. kmet.ai is a standalone library;
   the app reaches it only through the surface named here, and only the :llm
   row requires the dispatcher. The ai-internal seam checks live in the ai
   project."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :as t :refer [is]]
   [kmet.tasks.changed :as changed]))

(defn- source-files
  "Every Clojure source file under the app's source tree."
  []
  (->> (fs/glob "modules/app/src" "**/*.{clj,cljc}")
       (map str)
       sort))

(defn- ns-info
  "PATH's `{:ns <symbol> :requires #{<symbol>}}`, or nil for a file whose
   first form is not an ns form."
  [path]
  (when-let [form (changed/read-ns-form path)]
    (when (and (seq? form) (= 'ns (first form)))
      {:ns (second form) :requires (changed/ns-requires form)})))

(def ^:private app-visible-ai
  "The kmet.ai namespaces an app (or ui) namespace may require: the request
   behind `:llm`, the catalog and its generators, credentials, usage tallies,
   and the message shapes. The wire layer (kmet.ai.api.*, kmet.ai.wires) and
   the slot helper are the library's own — the app reaches a provider through
   the dispatcher, never by naming a builder."
  '#{kmet.ai.auth kmet.ai.image-model-gen kmet.ai.image-models kmet.ai.llm
     kmet.ai.message kmet.ai.model-config kmet.ai.model-gen kmet.ai.models
     kmet.ai.usage})

(t/deftest app-names-only-the-ai-surface
  ;; the mirror of the ai library's self-containment: a new wire helper belongs
  ;; behind a named function in the surface set above, not in an app
  ;; namespace's :require
  (doseq [f (source-files)
          :let [{:keys [ns requires]} (ns-info f)
                outside (remove app-visible-ai
                                (filter #(str/starts-with? (str %) "kmet.ai")
                                        requires))]
          :when (seq outside)]
    (is false (str f " (" ns ") requires " (vec outside)
                   " — the app names only the kmet.ai surface; a wire builder"
                   " is reached through kmet.ai.llm, not required"))))

(def ^:private llm-row-requirers
  "The one namespace that may require kmet.ai.llm: the `:llm` row's builtin.
   Every other app namespace reaches a provider through the `:llm` service, so
   a second require would be a second door to the dispatcher — and around the
   :convert-to-llm option the row attaches to every request."
  '#{kmet.app.llm})

(t/deftest only-the-llm-row-requires-the-dispatcher
  (let [requirers (->> (source-files)
                       (keep (fn [f]
                               (let [{:keys [ns requires]} (ns-info f)]
                                 (when (some #{'kmet.ai.llm} requires) ns))))
                       set)]
    (is (= llm-row-requirers requirers)
        (str "the dispatcher is named by " (vec (sort requirers))
             " — kmet.app.llm/plugin provides :llm, and that value is the"
             " app's one way to send a request"))))
