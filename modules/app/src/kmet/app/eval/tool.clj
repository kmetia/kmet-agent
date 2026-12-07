(ns kmet.app.eval.tool
  "The `eval` tool: model-written Clojure in the agent session's persistent
   SCI environment (`kmet.app.eval`). Unlike `codemode`, the environment is
   kept across calls, so a definition from one call is visible to the next.
   The tool declares no execution mode: the loop examines each call's code
   before executing a batch, and a batch containing a verb definition runs in
   source order, so that visibility never depends on which future wins the
   session's call lock. Every successful definition is written to the agent
   home's eval library — the session cwd's scope by default, the global scope
   when requested — and loaded by every session; a new session or a restart
   sees both layers. The
   fresh-context, output-economy tool stays `codemode`.

   The shared `read`, `write`, `edit` and `bash` verbs (also
   available as `core/...`) are the file and shell surface. The sandbox has no
   `tools` namespace: an eval call cannot invoke any tool. The
   `kmet.app.eval.plugin` row owns this tool and the `/eval` slash command, so
   the two are registered and disposed together."
  (:require [clojure.string :as str]
            [kmet.app.tools.script :as script]
            [kmet.app.tools.session-recall :as session-recall]
            [kmet.app.tools.tool :as tool]
            [kmet.app.tools.util :as tool-util]
            [kmet.app.libs.text :as text]
            [kmet.srce.core :as srce]))

(defn title
  "Quiet one-liner body for the eval tool: `eval $ ` and the first non-blank
   code line, shortened."
  [args]
  (when-let [code (tool-util/title-str-arg args :code)]
    (when-let [line (text/title-line code)]
      (str "eval $ " line))))

(defn execute
  "Evaluate the call in this agent's `:eval` service. The service comes from
   the run's ctx (`:srce-ctx`), so the tool is usable only inside a run; a
   direct extension call reports the missing service instead of starting a
   process-wide environment. Every call carries code; library definitions are
   managed with the sandbox's `save`, `forget` and `move` verbs."
  [{:keys [code timeout max-output-bytes strings]} on-update signal ctx]
  (let [code (some-> code str)]
    (if (str/blank? code)
      {:content "No code provided." :is-error true}
      (if-let [service (some-> (:srce-ctx ctx) (srce/get :eval))]
        (try
          ((:eval! service) {:code code
                             :timeout timeout
                             :limits (script/resolve-limits max-output-bytes)
                             :signal signal
                             :on-update on-update
                             :ctx ctx
                             :strings strings
                             :session-recall
                             (when-let [sess (:session-record ctx)]
                               (fn [params]
                                 (session-recall/run-recall
                                  sess (session-recall/normalize-params params))))
                             :cwd (or (:cwd ctx) (tool-util/cwd))})
          (catch Exception e
            {:content (str "Error evaluating: " (ex-message e)) :is-error true}))
        {:content "eval needs an agent's :eval service; call it as a tool in a run."
         :is-error true}))))

(def definition
  "The `eval` tool's record — one of the `:tool/eval` row's two effects."
  (tool/make-tool
   :name "eval"
   :label "Eval"
   :description "Persistent Babashka/Clojure SCI REPL in the agent session; definitions persist across calls and are saved to the eval library.\nFiles: (read \"p\") or (read \"p\" {:offset 1 :limit N :footer false :tail N}) (1-based line numbers); (write \"p\" text); (edit \"p\" old new) or (edit \"p\" pairs); (glob \"p\"); (grep \"p\").\nShell: (bash \"cmd\" {:timeout N}) -> output + status; a nonzero exit is normal. OPTS: :cwd, :max-lines, :as :map.\nDense text: pass strings {\"name\" \"...\"} beside the code and read ($ \"name\"); use it for file content, edit old/new, or a shell script carrying backslashes, quotes, or newlines. Values take JSON escaping only.\nAliases: fs, str, set, edn, walk, json (clojure.data.json), p (babashka.process); no require needed. HTTP: (fetch \"url\" {:as :json}) -> {:status :headers :body}.\nTools: none; an eval call cannot invoke tools — use codemode for tool calls. Discovery: (help) lists the verbs and saved definitions; (help 'name) one contract; (help \"query\") a ranked search; (help :surface) the host surface; (help :source-id) a mounted source's catalog.\nBatch independent reads, commands, and tests into one call; emitted text and form values are interleaved in order (earlier values one line each, the last full).\nExample: (emit {:spec (read \"SPEC-v2.txt\" {:offset 1 :limit 80}) :tests (bash \"bb test\" {:timeout 300 :max-lines 100})}).\nSaved: documented defs auto-write; (save 'name \"doc\") keeps live-only; documented redefs update their file.\nForm values and (emit v) are both reported; println is discarded. Prefer (slurp path), (spit path text), fs/*, and (p/sh ...) for whole-file and shell work. (emit-image path) attaches an image. Output is capped at 16 KiB/2000 lines; :max-output-bytes raises it to 50 KiB."
   :prompt-snippet "Persistent Babashka/Clojure SCI REPL; one script per phase. Files: (read \"p\" {:offset 1 :limit N}), (write \"p\" text), (edit \"p\" old new) or (edit \"p\" pairs); shell: (bash \"cmd\" {:timeout N}); tools: none; (help). Batch independent reads/tests in one call; (emit v) adds full output; definitions persist."
   :prompt-guidelines
   ["Use eval for Clojure — including one-liners — instead of writing bb -e/bb -f scripts through bash, unless the code needs the project classpath or its tests."
    "Use eval when a persistent context matters: definitions persist between calls and are saved to the eval library."
    "Discover verbs with (help): bare (help) is the index, (help 'name) one contract, (help \"query\") a ranked search, (help :surface) the host surface, and (help :source-id) a mounted source's catalog."
    "Batch independent reads, commands, and tests into one eval call: compose shell commands with &&/; in one (bash \"cmd1 && cmd2\" {:timeout N :max-lines N}), put several read/bash forms in one call, or emit a map of the values; not one call per file, command, or test suite."
    "Use eval when a command's output would flood the context: compute inside the script and (emit) only the digest — counts, matches, the lines that matter — instead of chaining bash cat/head/rg; e.g. (bash \"rg pattern path\" {:max-lines 20 :as :map}) then (emit {:count N :matches [...]}); println is discarded (emit the digest, or end on the value you want reported)."
    "Inside a script prefer (slurp path), fs/* and (p/sh \"cmd\" \"arg\" {:out :string :err :string}) for local work over the bash and read tools — they return values, not rendered text. Eval cannot call tools; use codemode when a tool call is needed. The bare read, write, edit and bash wrappers (also core/*) are available when you need the matching implementation's behavior."
    "Put dense text in the call's strings map and read it with ($ \"name\"); never tunnel backslashes, quotes or newlines through a Clojure string or a shell heredoc inside the code."
    "Use (fetch \"url\" {:as :json}) for HTTP; it returns {:status :headers :body}."
    "A multi-form call interleaves emitted text and values: earlier values one line each and the last in full. println is discarded."
    "When the answer is an image (a screenshot, a chart, a rendered page), attach it with (emit-image path) rather than describing it."]
   :parameters {:type "object"
                :properties
                {"code" {:type "string"
                         :description "One Clojure script (one or more top-level forms), evaluated in order; definitions persist in the session and are saved to the eval library."}
                 "strings" {:type "object"
                            :additionalProperties {:type "string"}
                            :description "Named literal strings for this call, read inside the code as ($ \"name\"). Use for file content, edit old/new, or shell scripts carrying backslashes, quotes, or newlines; values take JSON escaping only."}
                 "timeout" {:type "number"
                            :description "Seconds; omit or 0 = no deadline."}
                 "max-output-bytes" {:type "number"
                                     :description "Max result bytes (default 16 KiB, max 50 KiB)."}}
                :required ["code"]}
   :execute execute
   :streams? true
   :contextual? true
   :status true
   :serial-group :eval
   :title title))
