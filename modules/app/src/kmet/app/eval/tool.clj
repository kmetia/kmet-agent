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
   :description "Persistent Babashka/Clojure SCI REPL; definitions persist and are saved to the eval library.\nFiles: (read \"p\" {:offset 1 :limit N :footer false :tail N}) (1-based); (write \"p\" text); (edit \"p\" old new) or (edit \"p\" pairs); (glob \"p\") lists files and dirs (dirs end with /); (grep \"p\").\nShell: (bash \"cmd\" {:timeout N}) -> output + status; a nonzero exit is normal. OPTS: :cwd, :max-lines, :as :map.\nDense text: strings {\"name\" \"...\"}; ($ \"name\") reads one. Aliases: fs, str, set, edn, walk, json (data.json), p (process). HTTP: (fetch \"url\" {:as :json}).\nTools: none; use codemode. Discovery: (help) index; (help 'name) contract; (help \"query\") search; (help :surface) host; (help :source-id) expands a mounted source catalog; an unmatched keyword searches.\nSaved: documented defs auto-write; (save 'name \"doc\") keeps live-only; documented redefs update their file.\nValues are returned; (emit v) adds output.\nExample: (emit {:spec (read \"SPEC-v2.txt\" {:offset 1 :limit 80}) :tests (bash \"bb test\" {:timeout 300 :max-lines 100})})."
   :prompt-snippet "Persistent Clojure/SCI REPL; one script per phase. Batch reads and (bash \"cmd\" {:timeout N}); (emit v) for output; (help) for verbs, (help :source-id) for a source catalog; definitions persist."
   :prompt-guidelines
   ["Use eval for Clojure — including one-liners — instead of bb -e/bb -f, unless the code needs the project classpath or tests. It is a persistent REPL: definitions persist and save to the eval library."
    "Discover verbs with (help): (help) index; (help 'name) contract; (help \"query\") search; (help :surface) host; the index names each mounted source once — expand its catalog with (help :source-id), e.g. (help :mcp) or (help :clj); an unmatched keyword searches."
    "Batch one phase per call — reads, (bash \"cmd1 && cmd2\" {:timeout N :max-lines N}), tests, and (edit \"p\" pairs) — not one call per file, command, or test."
    "Keep output small: compute in the script and (emit) the digest (counts, matches, key lines), not cat/head/rg; bind intermediates; bounded reads and (bash \"cmd\" {:max-lines N :as :map}); earlier values print one line each and the last full; println is discarded. Output cap: 16 KiB/2000 lines, :max-output-bytes up to 50 KiB."
    "Prefer direct values: (slurp path), fs/*, (p/sh \"cmd\" \"arg\" {:out :string :err :string}), (bash \"cmd\" {:timeout N}). No tools namespace: use codemode for tool calls. Bare read/write/edit/bash and core/* also work. For images, use (emit-image path), not a description."]
   :parameters {:type "object"
                :properties
                {"code" {:type "string"
                         :description "Clojure script; forms run in order; definitions persist and save to the eval library."}
                 "strings" {:type "object"
                            :additionalProperties {:type "string"}
                            :description "Named literals; ($ \"name\") reads one. Use for file content, edits, or shell text; JSON escaping only."}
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
