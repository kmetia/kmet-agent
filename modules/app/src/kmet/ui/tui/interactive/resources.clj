(ns kmet.ui.tui.interactive.resources
  "The loaded-resources sections shown by the interactive mode's
   LoadedResources component (pi: showLoadedResources). The sections come from
   the hub session world through `kmet.ui.client/loaded-resources`; an attached
   client reads no local skill/prompt/context registries."
  (:require [clojure.string :as str]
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
   failed mount is doing. The hub projection carries :error as its message
   string."
  [ext]
  (let [e (:error ext)
        error-message (if (string? e) e (some-> e ex-message))]
    (str "  " (path/home-relative (:path ext))
         (case (:fiber-state ext)
           :pending "  [pending]"
           :failed (str "  [failed: "
                        (or error-message "activation threw")
                        "]")
           ""))))

(defn build-loaded-resource-sections
  "Pi: showLoadedResources — one section per loaded resource group (Context,
   Skills, Prompts, Extensions), read from the hub session world through
   ENGINE's attached client. Sections carry raw items; styling happens in the
   LoadedResources component render. A nil engine yields empty sections; an
   engine without an attached client fails the read."
  ([] (build-loaded-resource-sections nil))
  ([engine]
   (let [hub (when engine (runtime/loaded-resources engine))
         context-files (vec (:context-files hub))
         skills (vec (:skills hub))
         templates (vec (:prompts hub))
         extensions (vec (:extensions hub))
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
