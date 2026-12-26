(ns kmet.ui.tui.interactive.resources
  "The loaded-resources sections shown by the interactive mode's
   LoadedResources component (pi: showLoadedResources)."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [kmet.app.config :as cfg]
            [kmet.app.project-context :as context]
            [kmet.app.skills :as skills]
            [kmet.app.prompts :as prompts]
            [kmet.app.extensions.core :as extensions]
            [kmet.app.libs.path :as path]
            [kmet.ui.client :as runtime]))

;; ─── Loaded resources (pi: showLoadedResources) ────────────────────────────

(defn- extension-state
  "The lifecycle suffix of a loaded extension, or nil when it is simply loaded:
   a pending `:inject` mount names the services it waits for, a failed one
   says its activation threw."
  [ext]
  (case (:fiber-state ext)
    :pending (str "pending: " (str/join ", " (map str (sort (:waiting-for ext)))))
    :failed "failed"
    nil))

(defn- extension-line
  "One extension's line in the expanded list: its path, plus what a pending or
   failed mount is doing."
  [ext]
  (str "  " (path/home-relative (:path ext))
       (case (:fiber-state ext)
         :pending "  [pending]"
         :failed (str "  [failed: "
                      (or (some-> (:error ext) ex-message) "activation threw")
                      "]")
         "")))

(defn build-loaded-resource-sections
  "Pi: showLoadedResources — one section per loaded resource group (Context,
   Skills, Prompts, Extensions). ENGINE, when given, supplies the hub session
   world's context paths, skills and prompts; without it the local process
   registries are used. Sections carry raw items; styling happens in the
   LoadedResources component render."
  ([] (build-loaded-resource-sections nil))
  ([engine]
   (let [hub (when engine (runtime/loaded-resources engine))
         context-files (if hub
                         (:context-files hub)
                         (mapv :path (context/load-project-context-files
                                      (cfg/get-agent-dir) (str (fs/cwd)))))
         skills (if hub (:skills hub) (skills/get-skills))
         templates (if hub (:prompts hub) (prompts/get-prompt-templates))
         extensions (extensions/get-loaded-extensions)
         sections (cond-> []
                    (seq context-files)
                    (conj {:name "Context"
                           :items (mapv path/home-relative context-files)
                           :expanded-items (mapv #(str "  " (path/home-relative %))
                                                 context-files)})
                    (seq skills)
                    (conj {:name "Skills"
                           :items (mapv :name skills)
                           :expanded-items (mapv (fn [s]
                                                   (str "  " (or (:file-path s)
                                                                 (:location s)
                                                                 (:name s))))
                                                 skills)})
                    (seq templates)
                    (conj {:name "Prompts"
                           :items (mapv #(str "/" (:name %)) templates)
                           :expanded-items (mapv (fn [t]
                                                   (str "  /" (:name t)))
                                                 templates)})
                    (seq extensions)
                    (conj {:name "Extensions"
                           :items (mapv (fn [e]
                                          (if-let [state (extension-state e)]
                                            (str (:name e) " (" state ")")
                                            (:name e)))
                                        extensions)
                           :expanded-items (mapv extension-line extensions)}))]
     sections)))
