(ns kmet.app.session.bash-text
  "The provider-visible text of a bash session entry (pi: bashExecutionToText)."
  (:require [kmet.ai.message :as ai-message]))

(defn bash-entry-text
  "A bash session entry as the text a provider sees (pi: bashExecutionToText).
   A text block vector installed by a context edit wins over the derived
   command text (see kmet.app.session.core/append-context-edit!); an
   un-edited entry derives it from :command/:output where pi's tool messages
   already carry content."
  [{:keys [command output exit-code cancelled truncated full-output-path content]}]
  (if-some [edited (when (and (vector? content)
                              (some #(contains? #{:text "text"} (:type %)) content))
                     (ai-message/content-text content))]
    edited
    (let [output (or output "")
          base (str "Ran `" command "`\n"
                    (if (seq output)
                      (str "```\n" output "\n```")
                      "(no output)"))]
      (str base
           (when cancelled "\n\n(command cancelled)")
           (when (and (not cancelled) (some? exit-code) (not (zero? exit-code)))
             (str "\n\nCommand exited with code " exit-code))
           (when (and truncated full-output-path)
             (str "\n\n[Output truncated. Full output: " full-output-path "]"))))))
