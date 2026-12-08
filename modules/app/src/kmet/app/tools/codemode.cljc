(ns kmet.app.tools.codemode
  "The `codemode` tool — model-written Clojure in a per-call SCI sandbox with
   kmet's tools bridged in (design: docs/architecture.md § Tools and the script sandbox).

   Lifecycle: every call builds a fresh SCI context and discards it on
   return; the shared sandbox machinery (capabilities, the tools bridge,
   capture, the interrupt and the result assembly) lives in
   kmet.app.tools.script, so `eval` can run on a kept context. The tool
   declares no execution mode: its calls use the parallel batch, since a fresh
   context means definitions cannot outlive the call. A script's own
   `tools/call` fan-out stays concurrent too. The module is deliberately
   codemode's own: the tool record, its description and its row."
  (:require [clojure.string :as str]
            [kmet.app.tools.registry :as registry]
            [kmet.app.tools.script :as script]
            [kmet.app.tools.tool :as tool]
            [kmet.app.tools.util :as tool-util]
            [kmet.app.libs.text :as text]
            [kmet.srce.core :as srce]))

;; ─── Tool record ──────────────────────────────────────────────────────────

(def ^:private description
  "Fresh Clojure SCI sandbox with the active tools bridged in; definitions do not persist.\nFiles: (read \"p\" {:offset 1 :limit N :footer false :tail N}) (1-based); (write \"p\" text); (edit \"p\" old new) or (edit \"p\" pairs).\nShell: (bash \"cmd\" {:timeout N}) -> output + status; a nonzero exit is normal. OPTS: :cwd, :max-lines, :as :map.\nDense text: strings {\"name\" \"...\"}; ($ \"name\") reads one. Aliases: fs, str, set, edn, walk, json (data.json), p (process). HTTP: (fetch \"url\" {:as :json}).\nTools: @(tools/call \"name\" args) -> {:content :is-error :details :truncation :images}; @(tools/read {…}); (tools/call! …) throws; (tools/ok? r), (tools/text r), (tools/error r) read results; (tools/list); (tools/describe \"name\"). Inner results stay out of the conversation.\nValues are returned; (emit v) adds output.\nExample: (emit {:spec (read \"SPEC-v2.txt\" {:offset 1 :limit 80}) :tests (bash \"bb test\" {:timeout 300 :max-lines 100})}).")

(defn title
  "Quiet one-liner body for the codemode tool: `codemode $ ` and the first
   non-blank code line, shortened."
  [args]
  (when-let [code (tool-util/title-str-arg args :code)]
    (when-let [line (text/title-line code)]
      (str "codemode $ " line))))

(defn create-tool
  "Build the script Tool record. OPTS wires the registry seams (the
   `:tool/codemode` row builds the composition's record via `definition`;
   tests may build their own):
     :get-all-tools — 0-arg registry tool map (the model's tools)
     :get-contributed-tools — 0-arg extension-contributed sandbox tool map
                              (contributed sandbox sources; optional, defaults to none)
     :select-tools  — (fn [all {:keys [enabled contributed exclude]}]) — the
                      registry's surface filter, so a script's callable set
                      resolves exactly like the loop's schema
     :execute-tool  — (fn [name args opts]) dispatch"
  [{:keys [get-all-tools get-contributed-tools select-tools execute-tool]}]
  (tool/make-tool
   :name "codemode"
   :label "Codemode"
   :description description
   :prompt-snippet "Fresh Clojure sandbox with tools; one script per phase. Batch reads and (bash \"cmd\" {:timeout N}); (emit v) for output; (tools/list) for tools."
   :prompt-guidelines
   ["Use codemode for Clojure — including one-liners — instead of bb -e/bb -f, unless the code needs the project classpath or tests. Fresh context per call: definitions do not persist."
    "Batch one phase per call — reads, (bash \"cmd1 && cmd2\" {:timeout N :max-lines N}), tests, and (edit \"p\" pairs) — not one call per file, command, or test."
    "Keep output small: compute in the script and (emit) the digest (counts, matches, key lines), not cat/head/rg; bind intermediates; bounded reads and (bash \"cmd\" {:max-lines N :as :map}); earlier values print one line each and the last full; println is discarded. Output cap: 16 KiB/2000 lines, :max-output-bytes up to 50 KiB."
    "Prefer direct values: (slurp path), fs/*, (p/sh \"cmd\" \"arg\" {:out :string :err :string}), (bash \"cmd\" {:timeout N}); call tools with @(tools/call \"name\" args) or @(tools/read {…}) only when their result is too large to read. Bare read/write/edit/bash and core/* also work. For images, use (emit-image path), not a description."]
   :parameters {:type "object"
                :properties
                {"code" {:type "string" :description "Clojure script; forms run in order; definitions do not persist."}
                 "strings" {:type "object"
                            :additionalProperties {:type "string"}
                            :description "Named literals; ($ \"name\") reads one. Use for file content, edits, or shell text; JSON escaping only."}
                 "timeout" {:type "number" :description "Seconds; omit or 0 = no deadline."}
                 "max-output-bytes" {:type "number" :description "Max result bytes (default 16 KiB, max 50 KiB)."}}
                :required ["code"]}
   :execute (fn [args on-update signal ctx]
              (let [code (some-> (:code args) str)]
                (if (str/blank? code)
                  {:content "No code provided." :is-error true}
                  (script/run {:tool "codemode"
                               :code code
                               :strings (:strings args)
                               :split-forms? true
                               :timeout (:timeout args)
                               :limits (script/resolve-limits (:max-output-bytes args))
                               :signal signal
                               :ctx ctx
                               :on-update on-update
                               :get-all-tools get-all-tools
                               :get-contributed-tools get-contributed-tools
                               :select-tools select-tools
                               :execute-tool execute-tool}))))
   :streams? true
   :contextual? true
   ;; the script tool: the transcript keeps the Elapsed/Took tail line
   ;; (tool-execution :status) for its whole life
   :status true
   ;; No :execution-mode: calls share the workspace but use the parallel batch.
   ;; Definitions are call-local, so codemode code is not examined by the
   ;; classifier; the script's own tools/call fan-out is unaffected.
   :title title))

;; ─── The tool and its row ──────────────────────────────────────────────────

(defn definition
  "The `codemode` tool's record for HANDLE — the table it lists and dispatches
   through, so a script's callable surface is the table its own agent sees."
  [handle]
  (create-tool {:get-all-tools #(registry/get-all-tools handle)
                :get-contributed-tools #(registry/get-contributed-tools handle)
                :select-tools registry/select-tools
                :execute-tool #(registry/execute-tool handle %1 %2 %3)}))

(srce/defplugin plugin
  {:name :tool/codemode
   :inject [:tools]
   :apply (fn [ctx config]
            (registry/mount-tool! ctx (definition (srce/get ctx :tools)) config))})
