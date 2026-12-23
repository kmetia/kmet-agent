(ns kmet.extensions.atif.core
  "Opt-in ATIF trajectory writer (Harness Leaderboard `trajectory: atif`).

   Enable it with a composition row; `:path` names the output file (or pass
   `--atif PATH` on the command line after enabling the row):

     {:id :ext/atif :plugin :ext/atif
      :config {:path /logs/agent/trajectory.json :agent-version 0.6.4}}

   Each translated event publishes the complete trajectory atomically, so the
   file is valid JSON after the first user message and grows with every
   assistant message and tool result."
  (:require [clojure.string :as str]
            [kmet.extension :as ext]
            [kmet.extensions.atif.trajectory :as trajectory]
            [kmet.host.fs :as hfs]
            [kmet.net.json :as json]
            [kmet.srce.core :as srce]))

(defn- write-document! [path state]
  (when-let [doc (trajectory/document state)]
    (hfs/publish! path (json/generate-string doc))))

(defn- configured-path [api]
  (let [path (or (:path (:config api))
                 (ext/get-flag api "atif"))]
    (when (and (string? path) (not (str/blank? path)))
      path)))

(defn- event-handler [state api]
  (fn [event ctx]
    (let [old @state
          new (trajectory/apply-event old event ctx)]
      (when (not= old new)
        (reset! state new)
        (when-let [path (configured-path api)]
          (write-document! path new))))))

(defn- init [api]
  (let [state (atom (trajectory/init (or (:config api) {})))
        handler (event-handler state api)]
    (doseq [event-type [:message-start :message-end :tool-execution-end]]
      (ext/on-event api event-type handler))
    nil))

(srce/defplugin plugin
  {:name :ext/atif
   :apply (fn [_ctx api]
            (ext/register-flag! api "atif" {:type :string})
            (init api)
            nil)})
