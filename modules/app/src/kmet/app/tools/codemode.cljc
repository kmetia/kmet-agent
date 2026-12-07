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
  (str "Fresh Clojure SCI sandbox with the active tools bridged in; definitions do not persist.\n"
       "Files: (read \"p\") or (read \"p\" {:offset 1 :limit N :footer false :tail N}) (1-based line numbers); (write \"p\" text); (edit \"p\" old new) or (edit \"p\" pairs).\n"
       "Shell: (bash \"cmd\" {:timeout N}) -> output + status; a nonzero exit is normal. OPTS: :cwd, :max-lines, :as :map.\n"
       "Dense text: pass strings {\"name\" \"...\"} beside the code and read ($ \"name\"); use it for file content, edit old/new, or a shell script carrying backslashes, quotes, or newlines. Values take JSON escaping only.\n"
       "Aliases: fs, str, set, edn, walk, json (clojure.data.json), p (babashka.process); no require needed. HTTP: (fetch \"url\" {:as :json}) -> {:status :headers :body}.\n"
       "Tools: @(tools/call \"name\" args) settles with {:content :is-error :details :truncation :images}; @(tools/read {…}) is the per-tool shorthand, while (tools/call! …) is one call derefed, throwing when it fails; (tools/ok? r), (tools/text r) and (tools/error r) read a result. (tools/list) lists the callable tools with their descriptions and parameters; (tools/describe \"name\") returns one declaration. Inner results never enter the conversation.\n"
       "Batch independent reads, commands, and tests into one call; emitted text and form values are interleaved in order (earlier values one line each, the last full).\n"
       "Example: (emit {:spec (read \"SPEC-v2.txt\" {:offset 1 :limit 80}) :tests (bash \"bb test\" {:timeout 300 :max-lines 100})}).\n"
       "Form values and (emit v) are both reported; println is discarded. Prefer (slurp path), (spit path text), fs/*, and (p/sh ...) for whole-file and shell work. (emit-image path) attaches an image. Output is capped at 16 KiB/2000 lines; :max-output-bytes raises it to 50 KiB."))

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
   :prompt-snippet "Fresh Clojure sandbox with tools; one script per phase. Files: (read \"p\" {:offset 1 :limit N}), (write \"p\" text), (edit \"p\" old new) or (edit \"p\" pairs); shell: (bash \"cmd\" {:timeout N}); tools: @(tools/call \"name\" args). Batch independent reads/tests in one call; (emit v) adds full output; (tools/list)."
   :prompt-guidelines
   ["Use codemode for Clojure — including one-liners — instead of writing bb -e/bb -f scripts through bash, unless the code needs the project classpath or its tests."
    "Use codemode when a fresh context matters: definitions do not persist between calls."
    "Batch independent reads, commands, and tests into one codemode call: compose shell commands with &&/; in one (bash \"cmd1 && cmd2\" {:timeout N :max-lines N}), put several read/bash forms in one call, or emit a map of the values; not one call per file, command, or test suite."
    "Use codemode when a command's output would flood the context: compute inside the script and (emit) only the digest — counts, matches, the lines that matter — instead of chaining bash cat/head/rg; e.g. (bash \"rg pattern path\" {:max-lines 20 :as :map}) then (emit {:count N :matches [...]}); println is discarded (emit the digest, or end on the value you want reported)."
    "Inside a script prefer (slurp path), fs/* and (p/sh \"cmd\" \"arg\" {:out :string :err :string}) for local work over the bash and read tools — they return values, not rendered text — and call a tool only when its result is too large to read (a web fetch, an MCP call), emitting the filtered part: @(tools/call \"name\" args), or its per-tool var @(tools/read {…}). The bare read, write, edit and bash wrappers (also core/*) are available when you need the matching implementation's behavior."
    "Put dense text in the call's strings map and read it with ($ \"name\"); never tunnel backslashes, quotes or newlines through a Clojure string or a shell heredoc inside the code."
    "Use (fetch \"url\" {:as :json}) for HTTP; it returns {:status :headers :body}."
    "A multi-form call interleaves emitted text and values: earlier values one line each and the last in full. println is discarded."
    "When the answer is an image (a screenshot, a chart, a rendered page), attach it with (emit-image path) rather than describing it."]
   :parameters {:type "object"
                :properties
                {"code" {:type "string" :description "One Clojure script (one or more top-level forms), evaluated in order; definitions do not persist."}
                 "strings" {:type "object"
                            :additionalProperties {:type "string"}
                            :description "Named literal strings for this call, read inside the code as ($ \"name\"). Use for file content, edit old/new, or shell scripts carrying backslashes, quotes, or newlines; values take JSON escaping only."}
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
