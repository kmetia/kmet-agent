(ns kmet.app.test-codemode
  "The codemode tool: per-call SCI sandbox with the full babashka namespace/
   class surface, additive output (emit plus the form report), async
   tools bridge and deadline behavior (design: docs/architecture.md § Tools and
   the script sandbox)."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :as t]
            [kmet.app.loop.tool-exec :as tool-exec]
            [kmet.app.tools.bash :as bash-tool]
            [kmet.app.tools.read :as read-tool]
            [kmet.app.tools.registry :as tools]
            [kmet.app.tools.script :as script]
            [kmet.app.tools.util :as tool-util]
            [kmet.host.concurrent :as concurrent]
            [kmet.app.libs.host :as host]
            [kmet.test-utils :as tu]
            [kmet.test-tmp :as test-tmp]))

(def ^:private reg
  "The tool registry these tests drive: one handle for the namespace, since the
   tool layer takes its registry as the first argument and the codemode tool
   resolves its sibling tools through the same one."
  (tu/tool-registry))

(defn- run
  "Execute the codemode tool the way the registry does."
  [code & [opts on-update]]
  (tools/execute-tool reg "codemode" (merge {:code code} opts) {:on-update on-update}))

(defn- with-custom-tool [tool f]
  (tools/register-tool! reg tool)
  (try (f)
       (finally (tools/unregister-tool! reg (:name tool)))))

(defn- with-tool-source [id tools-fn f]
  (tools/register-tool-source! reg id tools-fn)
  (try (f)
       (finally (tools/unregister-tool-source! reg id))))

(defn- temp-dir []
  (let [dir (str (fs/absolutize (test-tmp/temp-dir! "test-codemode-")))]
    (fs/create-dirs dir)
    dir))

(defn- with-cwd-dir
  "Run F with a fresh temp dir as the runtime cwd (tool-util/*cwd*), then
   delete it."
  [f]
  (let [dir (temp-dir)]
    (try (binding [tool-util/*cwd* dir] (f dir))
         (finally (fs/delete-tree dir)))))

(t/deftest test-a-codemode-batch-stays-parallel-with-a-definition
  ;; codemode has no cross-call state: a script's local definition must not
  ;; serialize the batch. Only eval's definitions are examined.
  (let [definition (tools/get-tool reg "codemode")]
    (t/is (nil? (:execution-mode definition))
          "codemode keeps the loop's default execution mode")
    (t/is (not (tool-exec/has-sequential-tool-call?
                [{:name "codemode" :arguments {"code" "(def x 1)"}}]
                {"codemode" definition}))
          "a codemode definition does not make the batch sequential")
    (t/is (not (tool-exec/has-sequential-tool-call?
                [{:name "codemode" :arguments {"code" "(core/emit 1)"}}]
                {"codemode" definition}))
          "a definition-free script stays parallel")))

(t/deftest test-codemode-emit-image
  ;; images travel beside the emitted text as the result's :images, from a
  ;; supported file path or an MCP-shaped block
  (with-cwd-dir
    (fn [dir]
      (spit (str dir "/shot.gif") "GIF89a")
      (let [r (run "(core/emit :shot) (core/emit-image \"shot.gif\")")]
        (t/is (not (:is-error r)) (:content r))
        (t/is (= ":shot" (:content r)) "text and images stay separate channels")
        (t/is (= [{:data "R0lGODlh" :mime-type "image/gif"}] (:images r)))
        (t/is (= 1 (get-in r [:details :images]))))))
  (let [r (run "(core/emit-image {:data \"R0lGODlh\" :mime-type \"image/gif\"})")]
    (t/is (not (:is-error r)) (:content r))
    (t/is (= "(no output)" (:content r)))
    (t/is (= [{:data "R0lGODlh" :mime-type "image/gif"}] (:images r))))
  (let [r (run "(core/emit-image {:type :image :data \"AA==\" :mime-type \"image/png\"})")]
    (t/is (= [{:data "AA==" :mime-type "image/png"}] (:images r))
          "an MCP image block passes through")))

(t/deftest test-codemode-emit-image-errors
  ;; a mistyped path fails the script loudly instead of attaching nothing
  (with-cwd-dir
    (fn [dir]
      (spit (str dir "/plain.txt") "not an image")
      (let [r (run "(core/emit-image \"missing.png\")")]
        (t/is (:is-error r))
        (t/is (str/includes? (:content r) "not a supported image file"))
        (t/is (nil? (:images r))))
      (let [r (run "(core/emit-image \"plain.txt\")")]
        (t/is (:is-error r) (:content r))
        (t/is (nil? (:images r))))))
  (let [r (run "(core/emit-image {:data 42})")]
    (t/is (:is-error r))
    (t/is (str/includes? (:content r) ":data <base64>")))
  (let [r (run "(core/emit-image {:data \"AA==\" :mime-type \"image/svg+xml\"})")]
    (t/is (:is-error r) (:content r))
    (t/is (str/includes? (:content r) "unsupported image type"))
    (t/is (nil? (:images r)))
    (t/is (str/includes? (:content r) "image/png") "the error lists the accepted types"))
  (t/is (:is-error (run "(core/emit-image 42)"))))

(t/deftest test-codemode-emit-image-file-cap
  ;; the raw-byte cap is checked before the read: a file too large to become a
  ;; 5 MiB base64 payload is refused without being loaded
  (with-cwd-dir
    (fn [dir]
      (fs/write-bytes (str dir "/huge.gif") (byte-array (inc (* 4 1024 1024))))
      (let [r (run "(core/emit-image \"huge.gif\")")]
        (t/is (:is-error r) (:content r))
        (t/is (str/includes? (:content r) "the cap is"))
        (t/is (nil? (:images r)))))))

(t/deftest test-codemode-emit-image-count-bound
  ;; at most 8 images per call: the ninth throw aborts the script
  (let [r (run "(dotimes [i 9] (core/emit-image {:data \"AA==\" :mime-type \"image/png\"}))")]
    (t/is (:is-error r) (:content r))
    (t/is (str/includes? (:content r) "at most 8 images"))))

(t/deftest test-codemode-emit-output
  (let [r (run "(core/emit (+ 1 2))")]
    (t/is (not (:is-error r)))
    (t/is (= "3" (:content r)))
    (t/is (nil? (get-in r [:details :timeout])) "no deadline unless asked")))

(t/deftest test-codemode-print-not-reported
  (t/is (= "(no output)" (:content (run "(println \"hello\")")))
        "println output is captured but not reported, and println returns nil")
  (t/is (= "(no output)" (:content (run "nil")))))

(t/deftest test-codemode-final-value-fallback
  ;; a silent success reports its final value; emit adds with its form
  (t/is (= "42" (:content (run "(+ 40 2)"))))
  (t/is (= "plain" (:content (run "\"plain\"")))
        "a string value prints raw, like emit")
  (t/is (= "{:a 1}" (:content (run "{:a 1}"))))
  (t/is (= "42" (:content (run "(println \"hello\") 42")))
        "stdout stays out while the final value is reported")
  (t/is (= ":emitted\n3" (:content (run "(core/emit :emitted) (+ 1 2)")))
        "emitted text stays with its form")
  (let [r (run "(range)")]
    (t/is (not (:is-error r)) (:content r))
    (t/is (str/includes? (:content r) "...")
          "printing bounds a lazy value"))
  (let [r (run "(apply str (repeat 20000 \"x\"))")]
    (t/is (= :bytes (get-in r [:truncation :truncated-by]))
          "a large value meets the same output budget as emit")))

(t/deftest test-codemode-multi-form-call-reports-each-form-value
  (t/is (= "1 => 3\n7"
           (:content (run "(+ 1 2)\n(+ 3 4)"))))
  (t/is (= "3" (:content (run "(+ 1 2)")))
        "a single form keeps the final-value rule")
  (t/is (= ":a\n3" (:content (run "(core/emit :a)\n(+ 1 2)")))
        "emitted text stays with its form")
  (let [r (run "(+ 1 2)\n(throw (ex-info \"boom\" {}))\n(+ 3 4)")]
    (t/is (:is-error r))
    (t/is (str/includes? (:content r) "1 => 3"))
    (t/is (str/includes? (:content r) "ERROR in form 2 of 3"))
    (t/is (str/includes? (:content r) "form 1 evaluated and stands"))))

(t/deftest test-codemode-forms-share-a-call-local-namespace
  (let [r (run "(ns demo)\n(def x 1)\n(ns-name *ns*)")]
    (t/is (not (:is-error r)) (:content r))
    (t/is (= "demo" (:content r)))

    (t/is (= "false"
             (:content (run "(some? (resolve 'demo/x))")))
          "the namespace does not survive the call")))

(t/deftest test-the-codemode-prompt-steers-batching
  (let [tool (tools/get-tool reg "codemode")]
    (t/is (str/includes? (:description tool)
                         "(read \"p\" {:offset 1 :limit N :footer false :tail N})"))
    (t/is (str/includes? (:description tool)
                         "Values are returned; (emit v) adds output."))
    (t/is (str/includes? (:description tool)
                         "json (data.json)"))
    (t/is (str/includes? (:description tool) "(fetch"))
    (t/is (str/includes? (:description tool) "(1-based)"))
    (t/is (str/includes? (:prompt-snippet tool)
                         "Batch reads and (bash \"cmd\" {:timeout N})"))
    (t/is (str/includes? (:prompt-snippet tool)
                         "(tools/list)")))
  (let [guidelines (str/join "\n" (:prompt-guidelines (tools/get-tool reg "codemode")))]
    (t/is (str/includes? guidelines "Batch one phase per call"))
    (t/is (str/includes? guidelines "not one call per file"))
    (t/is (str/includes? guidelines "(bash \"cmd1 && cmd2\" {:timeout N :max-lines N})"))
    (t/is (str/includes? guidelines "(p/sh \"cmd\" \"arg\" {:out :string :err :string})"))
    (t/is (str/includes? guidelines "(emit-image path)"))))

(t/deftest test-codemode-emit-compact-result
  (let [r (run "(core/emit {:count 2 :items [1 2]})")]
    (t/is (not (:is-error r)))
    (t/is (= "{:count 2, :items [1 2]}" (str/trim (:content r))))
    (t/is (nil? (:truncation r))))
  (let [r (run "(core/emit {:count 2 :items [1 2]})")]
    (t/is (= "{:count 2, :items [1 2]}" (str/trim (:content r)))
          "bare emit works too"))
  (let [r (run "(core/emit \"a\") (core/emit 1) (core/emit :k)")]
    (t/is (= "a\n1\n:k" (:content r)) "emits join in order")))

(t/deftest test-codemode-error
  (let [r (run "(this-does-not-exist 1)")]
    (t/is (:is-error r))
    (t/is (= :error (get-in r [:details :error])))
    (t/is (str/includes? (:content r) "this-does-not-exist"))))

(t/deftest ^:slow test-codemode-timeout
  (let [r (run "(loop [] (recur))" {:timeout 0.3})]
    (t/is (:is-error r))
    (t/is (str/includes? (:content r) "timed out"))
    (t/is (= :timeout (get-in r [:details :error])))
    (t/is (= 0.3 (get-in r [:details :timeout])))))

(t/deftest ^:slow test-codemode-signal-abort
  (let [signal (atom false)
        f (future (tools/execute-tool reg "codemode" {:code "(loop [] (recur))"} {:signal signal}))]
    (Thread/sleep 100)
    (reset! signal true)
    (let [r (deref f 10000 nil)]
      (t/is (some? r))
      (t/is (:is-error r))
      (t/is (str/includes? (:content r) "aborted"))
      (t/is (= :aborted (get-in r [:details :error]))))))

(t/deftest ^:slow test-codemode-cancel-ends-a-host-blocked-call-with-a-deadline
  ;; Regression: with :timeout set, the wait only watched the clock, so Escape
  ;; during host-blocked code ran until the model's timeout while the tool's
  ;; Elapsed counter kept ticking. codemode shares kmet.app.tools.script with
  ;; eval, so the fix is the shared wait; this covers the tool's plumbing.
  (let [signal (atom false)
        started (concurrent/monotonic-ms)
        f (future (tools/execute-tool reg "codemode"
                                      {:code "(core/sleep 5000)"
                                       :timeout 10}
                                      {:signal signal}))]
    (Thread/sleep 100)
    (reset! signal true)
    (let [r (deref f 7000 ::timeout)]
      (t/is (not= ::timeout r) "the call returns on Escape, not at the deadline")
      (t/is (< (- (concurrent/monotonic-ms) started) 4000)
            "abandoned after the grace, well before the 10s deadline")
      (t/is (= :aborted (get-in r [:details :error]))))))

(t/deftest ^:slow test-codemode-caught-interrupt-still-aborts
  ;; the interrupt exception is catchable, so the abort reason must win over
  ;; whatever the script returns (the full surface exposes Throwable too, but
  ;; a catch of Exception is the realistic case).
  (let [r (run "(try (loop [] (recur)) (catch Exception e :caught))" {:timeout 0.3})]
    (t/is (:is-error r))
    (t/is (= :timeout (get-in r [:details :error])))))

(t/deftest test-codemode-spawn-emit-reported
  (let [r (run "@(core/spawn (fn [] (core/emit :from-future)))")]
    (t/is (not (:is-error r)) (:content r))
    (t/is (= ":from-future" (:content r)))))

(t/deftest test-codemode-emit-from-spawn
  (let [r (run "@(core/spawn (fn [] (core/emit :from-future)))")]
    (t/is (not (:is-error r)) (:content r))
    (t/is (= ":from-future" (:content r)))))

(t/deftest test-codemode-core-verbs-are-referred-unqualified
  (t/is (= ":ok" (:content (run "(emit :ok)"))))
  (t/is (= ":from-future"
           (:content (run "@(spawn (fn [] (emit :from-future)))")))))

(t/deftest test-codemode-capabilities
  (let [r (run (str "(core/emit [(fs/exists? \"deps.edn\")"
                    "  (> (count (slurp \"deps.edn\")) 0)"
                    "  (json/write-str {:a 1})"
                    "  (vec (pmap inc [1 2 3]))"
                    "  @(core/spawn (fn [] 42))"
                    "  (pos? (core/now))"
                    "  (string? (core/env \"HOME\"))"
                    "  (pos? (count (core/cwd)))"
                    "  (str/upper-case \"x\")"
                    "  (set/union #{1} #{2})"
                    "  (edn/read-string \"1\")"
                    "  (walk/postwalk identity [[1]])])"))]
    (t/is (not (:is-error r)) (:content r))
    (t/is (= (str "[true true \"{\\\"a\\\":1}\" [2 3 4] 42 true true true "
                  "\"X\" #{1 2} 1 [[1]]]")
             (:content r)))))

(t/deftest test-codemode-explicit-require
  (let [r (run "(require '[clojure.string :as cs]) (core/emit (cs/upper-case \"y\"))")]
    (t/is (not (:is-error r)) (:content r))
    (t/is (= "Y" (:content r)))))

(t/deftest test-codemode-bundled-extension-libraries
  ;; the fixed bundled extension set (kmet.app.extensions.libs) is available
  ;; to scripts as to extension contexts — rewrite-clj on both hosts
  (t/is (= "(c d)"
           (:content (run (str "(require '[rewrite-clj.zip :as z])"
                               " (core/emit (z/root-string (z/replace (z/of-string \"(a b)\") '(c d))))")))))
  (t/is (= "(defn  g [x] x)"
           (:content (run "(require '[cljfmt.core :as f]) (core/emit (f/reformat-string \"(defn  g [x]x)\"))"))))
  (t/is (= "[1 2 3]"
           (:content (run "(require '[edamame.core :as e]) (core/emit (e/parse-string \"[1 2 3]\"))")))))

(t/deftest test-codemode-standard-json-alias
  ;; the json alias is clojure.data.json; the kmet.net.json port is gone
  (t/is (= "true" (:content (run "(core/emit (fn? json/read-str))"))))
  (t/is (= "true" (:content (run "(core/emit (fn? json/write-str))")))))

(t/deftest test-codemode-kmet-ports-are-removed
  (doseq [[ns-sym hint] [["kmet.net.json" "json alias"]
                         ["kmet.net.http" "fetch"]]]
    (let [r (run (str "(require '" ns-sym ")"))]
      (t/is (:is-error r) ns-sym)
      (t/is (str/includes? (:content r) hint) ns-sym))))

(t/deftest test-codemode-reload-is-noop
  ;; SCI consults the sandbox :load-fn even for a :reload; a known namespace
  ;; stays available (the pre-simplification loader returned its handle)
  (let [r (run "(require 'clojure.set :reload) (require '[babashka.fs :as fs] :reload) (core/emit :ok)")]
    (t/is (not (:is-error r)) (:content r))
    (t/is (= ":ok" (:content r)))))

(t/deftest test-codemode-slurp-follows-runtime-cwd
  (with-cwd-dir
    (fn [dir]
      (spit (str dir "/hello.txt") "from-cwd")
      (let [r (run (str "(core/emit [(slurp \"hello.txt\") (= (core/cwd) " (pr-str dir) ")])"))]
        (t/is (not (:is-error r)) (:content r))
        (t/is (str/includes? (:content r) "from-cwd"))
        (t/is (str/includes? (:content r) "true"))))))

(t/deftest test-codemode-stderr-not-reported
  (let [r (run "(binding [*out* *err*] (println \"oops\")) (core/emit :done)")]
    (t/is (not (:is-error r)))
    (t/is (= ":done" (:content r)))
    (t/is (not (str/includes? (:content r) "oops"))
          "stderr is captured but not reported")))

(t/deftest test-codemode-strings-side-channel
  (with-cwd-dir
    (fn [dir]
      (let [content "pattern = r\"\\s+\"\n"]
        (let [r (run "(write \"a.py\" ($ \"file\"))" {:strings {"file" content}})]
          (t/is (not (:is-error r)) (:content r))
          (t/is (= content (slurp (str dir "/a.py")))))
        ;; JSON decoding keywordizes object keys; the tool restores them.
        (let [r (run "(write \"a.py\" ($ \"file\"))" {:strings {:file content}})]
          (t/is (not (:is-error r)) (:content r))
          (t/is (= content (slurp (str dir "/a.py"))))))))
  (let [r (run "($ \"x\")")]
    (t/is (:is-error r))
    (t/is (str/includes? (:content r) "carried no strings")))
  (let [r (run "1" {:strings {"n" 1}})]
    (t/is (:is-error r))
    (t/is (str/includes? (:content r) "must be a string"))))

(t/deftest test-codemode-records-file-mutations
  (with-cwd-dir
    (fn [_dir]
      (let [r (run "(write \"note.txt\" \"alpha\") (edit \"note.txt\" \"alpha\" \"beta\")")
            mutations (get-in r [:details :mutations])]
        (t/is (not (:is-error r)) (:content r))
        (t/is (= ["note.txt" "note.txt"] (mapv :path mutations)))
        (t/is (= "alpha" (:content (first mutations))))
        (t/is (str/includes? (:diff (second mutations)) "+1 beta")))
      (let [r (run "(core/emit @(tools/call \"write\" {:path \"tool.txt\" :content \"from-tool\"}))")
            mutations (get-in r [:details :mutations])]
        (t/is (not (:is-error r)) (:content r))
        (t/is (= [{:path "tool.txt" :content "from-tool"}] mutations)))
      (let [r (run "(core/emit @(tools/edit {:path \"tool.txt\" :edits [{:oldText \"from-tool\" :newText \"edited\"}]}))")
            mutations (get-in r [:details :mutations])]
        (t/is (not (:is-error r)) (:content r))
        (t/is (= "tool.txt" (:path (first mutations))))
        (t/is (str/includes? (:diff (first mutations)) "+1 edited")))
      (let [r (run "(core/emit @(tools/call :write {:path \"kw.txt\" :content \"kw\"}))")]
        (t/is (= [{:path "kw.txt" :content "kw"}]
                 (get-in r [:details :mutations]))))
      (let [r (binding [script/*tool-hook*
                        (fn [op next]
                          (next (if (= "write" (:tool-name op))
                                  (update op :args assoc :path "hooked.txt")
                                  op)))]
                (run "(core/emit @(tools/call \"write\" {:path \"original.txt\" :content \"hooked\"}))"))]
        (t/is (= [{:path "hooked.txt" :content "hooked"}]
                 (get-in r [:details :mutations])))))))

(t/deftest test-codemode-mutation-order-follows-call-order
  (with-cwd-dir
    (fn [_dir]
      (let [started (promise)
            release (promise)
            r (binding [script/*tool-hook*
                        (fn [op next]
                          (if (= "a.txt" (get-in op [:args :path]))
                            (do (deliver started true)
                                (deref release 1000 nil)
                                (next op))
                            (do (deref started 1000 nil)
                                (let [result (next op)]
                                  (deliver release true)
                                  result))))]
                (run (str "(let [a (tools/call \"write\" {:path \"a.txt\" :content \"A\"})"
                          "      b (tools/call \"write\" {:path \"b.txt\" :content \"B\"})]"
                          "  @a @b)")))]
        (t/is (= ["a.txt" "b.txt"]
                 (mapv :path (get-in r [:details :mutations]))))))))

(t/deftest test-codemode-output-truncation
  (let [r (run "(dotimes [i 3000] (core/emit i))")]
    (t/is (not (:is-error r)))
    (t/is (some? (:truncation r)))
    (t/is (= :lines (get-in r [:truncation :truncated-by])))
    (t/is (> (get-in r [:truncation :total-lines]) 2000))
    (t/is (str/includes? (:content r)
                         "showing the last 2000 of 3000 lines (2000 line limit)"))
    (t/is (str/includes? (:content r) "truncated"))))

(t/deftest test-codemode-output-budget
  (let [r (run "(dotimes [i 1000] (core/emit (apply str (repeat 100 \"x\"))))"
               {:max-output-bytes 1024})]
    (t/is (not (:is-error r)))
    (t/is (= 1024 (get-in r [:truncation :max-bytes])))
    (t/is (= :bytes (get-in r [:truncation :truncated-by])))
    (t/is (str/includes? (:content r) "[codemode output truncated")))
  (let [r (run "(dotimes [i 1000] (core/emit (apply str (repeat 100 \"x\"))))")]
    (t/is (= (* 16 1024) (get-in r [:truncation :max-bytes]))
          "the script default is smaller than bash's shared cap")))

(t/deftest test-codemode-output-limit-normalization
  (let [r (run "(dotimes [i 1000] (core/emit (apply str (repeat 100 \"x\"))))"
               {:max-output-bytes 999999})]
    (t/is (= (* 50 1024) (get-in r [:truncation :max-bytes]))
          "limits clamp to the tool-wide byte cap"))
  (let [r (run "(dotimes [i 1000] (core/emit (apply str (repeat 100 \"x\"))))"
               {:max-output-bytes 0})]
    (t/is (= (* 16 1024) (get-in r [:truncation :max-bytes])))
    (t/is (= 2000 (get-in r [:truncation :max-lines]))
          "invalid limits fall back to the defaults")))

(t/deftest test-codemode-single-line-truncation
  (let [r (run "(core/emit (apply str (repeat 20000 \"x\")))"
               {:max-output-bytes 1024})]
    (t/is (not (:is-error r)) (:content r))
    (t/is (= :bytes (get-in r [:truncation :truncated-by])))
    (t/is (true? (get-in r [:truncation :last-line-partial])))
    (t/is (= 1 (get-in r [:truncation :shown-lines])))
    (t/is (= 1024 (get-in r [:truncation :output-bytes])))
    (t/is (= 20000 (get-in r [:truncation :last-line-bytes])))
    (t/is (str/includes? (:content r)
                         "showing last 1.0KB of line 1 (line is 19.5KB)"))))

(t/deftest ^:slow test-codemode-streaming
  (let [updates (atom [])
        r (run "(dotimes [i 4] (core/emit i) (core/sleep 50))"
               {}
               (fn [partial] (swap! updates conj partial)))]
    (t/is (not (:is-error r)))
    (t/is (pos? (count @updates)))
    (t/is (every? :is-partial @updates))))

(t/deftest test-codemode-tool-call-promise
  (with-custom-tool {:name "codemode-test-echo"
                     :label "Echo"
                     :description "Echo args"
                     :execute (fn [args] {:content (pr-str args)})}
    (fn []
      (let [r (run "(core/emit @(tools/call \"codemode-test-echo\" {:x 1}))")]
        (t/is (not (:is-error r)) (:content r))
        (t/is (str/includes? (:content r) ":x 1"))
        (t/is (= [{:tool "codemode-test-echo" :ok true}]
                 (get-in r [:details :calls])))))))

(t/deftest test-codemode-per-tool-vars
  ;; every active tool whose name the reader keeps whole is a var on the
  ;; `tools` namespace, dispatching exactly like `call`
  (with-custom-tool {:name "codemode-test-echo"
                     :label "Echo"
                     :description "Echo args"
                     :execute (fn [args] {:content (pr-str args)})}
    (fn []
      (let [r (run "(core/emit (tools/text @(tools/codemode-test-echo {:n 1})))")]
        (t/is (not (:is-error r)) (:content r))
        (t/is (= "{:n 1}" (:content r)))
        (t/is (= [{:tool "codemode-test-echo" :ok true}]
                 (get-in r [:details :calls])))))))

(t/deftest test-codemode-vars-never-shadow-the-namespace
  ;; a tool named like one of the namespace's own vars stays reachable through
  ;; `call`, and the var keeps its meaning
  (with-custom-tool {:name "text"
                     :label "Text"
                     :description "A tool called text"
                     :execute (fn [_] {:content "from-tool"})}
    (fn []
      (let [r (run (str "(core/emit [(tools/text {:content \"a\"})"
                        " (tools/text (deref (tools/call \"text\" {})))])"))]
        (t/is (not (:is-error r)) (:content r))
        (t/is (= "[\"a\" \"from-tool\"]" (:content r))))))
  ;; a name the reader would take apart has no var; `call` still reaches it
  (with-custom-tool {:name "codemode-test/slashed"
                     :label "Slashed"
                     :description "Not a callable var name"
                     :execute (fn [_] {:content "slashed"})}
    (fn []
      (t/is (= "false"
               (:content (run "(core/emit (contains? (ns-publics 'tools) 'codemode-test/slashed))")))
            "a name the reader would take apart gets no var")
      (t/is (= "true"
               (:content (run "(core/emit (contains? (ns-publics 'tools) 'read))")))
            "a reader-safe name does")
      (t/is (= "slashed"
               (:content (run (str "(core/emit (:content (deref (tools/call"
                                   " \"codemode-test/slashed\" {}))))"))))))))

(t/deftest test-codemode-result-helpers
  ;; ok? / text / error read a settled result without spelling the map out
  (with-custom-tool {:name "codemode-test-fail"
                     :label "Fail"
                     :description "Fail"
                     :execute (fn [_] {:content "boom" :is-error true})}
    (fn []
      (let [r (run (str "(core/emit (let [ok @(tools/call \"read\" {:path \"deps.edn\" :limit 1})"
                        "             bad @(tools/call \"codemode-test-fail\" {})]"
                        "  [(tools/ok? ok) (tools/ok? bad) (tools/ok? nil)"
                        "   (string? (tools/text ok)) (tools/error bad) (tools/error ok)]))"))]
        (t/is (not (:is-error r)) (:content r))
        (t/is (= "[true false false true \"boom\" nil]" (:content r)))))))

(t/deftest test-codemode-call-bang
  ;; call! is the call derefed: the result on success, a throw on failure, so
  ;; a script that cannot continue just stops and the trace keeps the call
  (let [r (run "(core/emit (:content (tools/call! \"no-such-tool\" {}))) (core/emit :unreachable)")]
    (t/is (:is-error r) (:content r))
    (t/is (str/includes? (:content r) "tool call failed") (:content r))
    (t/is (str/includes? (:content r) "no-such-tool"))
    (t/is (not (str/includes? (:content r) ":unreachable"))
          "the throw unwinds the script"))
  (let [r (run "(core/emit (:content (tools/call! \"read\" {:path \"deps.edn\" :limit 1})))")]
    (t/is (not (:is-error r)) (:content r))))

(t/deftest test-codemode-sugar-and-fan-out
  (with-custom-tool {:name "codemode-test-echo"
                     :label "Echo"
                     :description "Echo args"
                     :execute (fn [args] {:content (pr-str args)})}
    (fn []
      (let [r (run (str "(core/emit (let [a (tools/call \"codemode-test-echo\" {:n 1})"
                        "      b (tools/call \"codemode-test-echo\" {:n 2})]"
                        "  [(clojure.string/includes? (:content @a) \":n 1\")"
                        "   (clojure.string/includes? (:content @b) \":n 2\")]))"))]
        (t/is (not (:is-error r)) (:content r))
        (t/is (= "[true true]" (:content r)))
        (t/is (= 2 (count (get-in r [:details :calls]))))))))

(t/deftest test-codemode-fan-out-exceeds-worker-pool
  ;; the bridge drains through a bounded worker pool; a fan-out larger than
  ;; the pool must still settle every promise
  (with-custom-tool {:name "codemode-test-echo"
                     :label "Echo"
                     :description "Echo args"
                     :execute (fn [args] {:content (pr-str args)})}
    (fn []
      (let [r (run (str "(core/emit (count (mapv deref (mapv #(tools/call \"codemode-test-echo\" {:n %})"
                        " (range 40)))))"))]
        (t/is (not (:is-error r)) (:content r))
        (t/is (= "40" (:content r)))
        (t/is (= 40 (count (get-in r [:details :calls]))))
        (t/is (every? :ok (get-in r [:details :calls])))))))

(t/deftest test-codemode-inner-tool-hooks
  ;; the run's tool chain reaches scripted calls: arg rewrite, settlement
  ;; (nothing executes), result rewrite; inner calls carry a synthetic id and
  ;; no assistant message
  (with-custom-tool {:name "codemode-test-echo"
                     :label "Echo"
                     :description "Echo args"
                     :execute (fn [args] {:content (pr-str args)})}
    (fn []
      (let [payloads (atom [])]
        (binding [script/*tool-hook*
                  (fn [op next]
                    (when (= "codemode-test-echo" (:tool-name op))
                      (swap! payloads conj op))
                    (if (and (= "codemode-test-echo" (:tool-name op))
                             (:block (:args op)))
                      {:block true :reason "blocked by hook" :terminate true}
                      (let [result (next (if (= "codemode-test-echo" (:tool-name op))
                                           (update op :args assoc :hooked true)
                                           op))]
                        (if (= "codemode-test-echo" (:tool-name op))
                          (assoc result :content (str (:content result) "|after"))
                          result))))]
          (let [r (run (str "(core/emit [(deref (tools/call \"codemode-test-echo\" {:n 1}))"
                            " (deref (tools/call \"codemode-test-echo\" {:block true}))])"))]
            (t/is (not (:is-error r)) (:content r))
            (t/is (str/includes? (:content r) ":n 1, :hooked true"))
            (t/is (str/includes? (:content r) "|after"))
            (t/is (str/includes? (:content r) "{:content \"blocked by hook\", :is-error true"))
            (t/is (not (str/includes? (:content r) "blocked by hook|after"))
                  "a settled call is not post-processed: the hook that settled it
                   never descended, so no outer hook's result rewrite applies")
            (t/is (str/includes? (:content r) ":terminate true")
                  "a blocked inner call reports the hook's :terminate to the script")
            (t/is (not (contains? r :terminate))
                  "the inner hint stays inner: the outer call's result is the script's")
            (t/is (= 2 (count (get-in r [:details :calls]))))
            (t/is (not (:ok (get-in r [:details :calls 1])))))
          (t/is (= #{"codemode-0" "codemode-1"} (set (map :tool-call-id @payloads))))
          (t/is (every? #(not (contains? % :assistant-message)) @payloads)))))))

(t/deftest ^:slow test-codemode-timeout-cancels-inner-call
  ;; a script abort drives the combined signal its inner calls poll — the
  ;; same one the run signal feeds (bash's poller kills process trees)
  (let [observed (promise)]
    (with-custom-tool {:name "codemode-test-wait"
                       :label "Wait"
                       :description "Waits for the cancel signal"
                       :execute (fn [_]
                                  (let [sig bash-tool/*cancel-signal*]
                                    (loop [n 0]
                                      (when (and (< n 300) (not @sig))
                                        (Thread/sleep 10)
                                        (recur (inc n))))
                                    (deliver observed (boolean @sig))
                                    {:content "done"}))}
      (fn []
        (let [r (run "(deref (tools/call \"codemode-test-wait\" {}))" {:timeout 0.2})]
          (t/is (:is-error r))
          (t/is (= :timeout (get-in r [:details :error])))
          (t/is (true? (deref observed 3000 false))))))))

(t/deftest ^:slow test-codemode-queued-calls-skipped-after-abort
  ;; a call still in the pool queue when the script aborts settles as
  ;; cancelled and never executes — a timed-out script cannot fire
  ;; side effects from its queue
  (let [release (promise)
        late-ran (atom 0)]
    (with-custom-tool {:name "codemode-test-block"
                       :label "Block"
                       :description "Blocks until released"
                       :execute (fn [_] @release {:content "ok"})}
      (fn []
        (with-custom-tool {:name "codemode-test-late"
                           :label "Late"
                           :description "Counts invocations"
                           :execute (fn [_] (swap! late-ran inc) {:content "late"})}
          (fn []
            (try
              (let [r (run (str "(let [ps (mapv (fn [_] (tools/call \"codemode-test-block\" {})) (range 64))]"
                                "  (tools/call \"codemode-test-late\" {})"
                                "  (deref (first ps)))")
                           {:timeout 0.3})]
                (t/is (:is-error r))
                (t/is (= :timeout (get-in r [:details :error])) (pr-str r)))
              (finally (deliver release true)))
            ;; let the released workers drain the queue (every queued task
            ;; is settled as cancelled without executing)
            (Thread/sleep 400)
            (t/is (zero? @late-ran))))))))

(t/deftest ^:slow test-codemode-timeout-kills-inner-bash
  ;; the combined signal reaches the bash tool's poller, so the inner process
  ;; tree dies at the script's timeout: the child's side effect never lands
  ;; (a 1s sleep would beat the marker check below if it survived)
  (let [dir (temp-dir)
        marker (str dir "/marker")]
    (try
      (let [r (run (str "(deref (tools/call \"bash\" {:command "
                        (pr-str (str "sleep 1; touch '" marker "'"))
                        "}))")
                   {:timeout 0.4})]
        (t/is (:is-error r))
        (t/is (= :timeout (get-in r [:details :error])))
        (Thread/sleep 1200)
        (t/is (not (fs/exists? marker))
              "the killed child never touched the marker"))
      (finally (fs/delete-tree dir)))))

(t/deftest ^:slow test-codemode-parallel-calls-still-overlap
  ;; the pool must not serialize calls that do not wait on each other: both
  ;; calls are in flight before either settles
  (let [log (atom [])]
    (with-custom-tool {:name "codemode-test-par"
                       :label "Parallel"
                       :description "A parallel-safe tool"
                       :execute (fn [args]
                                  (swap! log conj [:start (:id args)])
                                  (Thread/sleep 100)
                                  (swap! log conj [:end (:id args)])
                                  {:content "ok"})}
      (fn []
        (let [r (run (str "(let [a (tools/call \"codemode-test-par\" {:id :a})"
                          "      b (tools/call \"codemode-test-par\" {:id :b})]"
                          "  @a @b (core/emit :done))"))]
          (t/is (= ":done" (:content r)) (:content r))
          (t/is (= #{[:start :a] [:start :b]} (set (take 2 @log)))
                "both calls start before either settles"))))))

(t/deftest ^:slow test-codemode-bridge-ignores-sequential
  ;; the loop honours :execution-mode; a script has no batch and no barrier, so
  ;; a tool that declares :sequential must not serialize the calls around it
  (let [log (atom [])]
    (with-custom-tool {:name "codemode-test-seq"
                       :label "Sequential"
                       :description "Declares the loop's exclusive classifier"
                       :execution-mode :sequential
                       :execute (fn [args]
                                  (swap! log conj [:start (:id args)])
                                  (Thread/sleep 100)
                                  (swap! log conj [:end (:id args)])
                                  {:content "ok"})}
      (fn []
        (let [r (run (str "(let [a (tools/call \"codemode-test-seq\" {:id :a})"
                          "      b (tools/call \"codemode-test-seq\" {:id :b})]"
                          "  @a @b (core/emit :done))"))]
          (t/is (= ":done" (:content r)) (:content r))
          (t/is (= #{[:start :a] [:start :b]} (set (take 2 @log)))
                "both calls start before either settles: the script has no barrier"))))))

(t/deftest test-codemode-gate
  (let [r (run "(core/emit @(tools/call \"no-such-tool\" {}))")]
    (t/is (not (:is-error r)))
    (t/is (str/includes? (:content r) ":is-error true"))
    (t/is (str/includes? (:content r) "no-such-tool")))
  (let [r (run "(core/emit @(tools/call \"script\" {:code \"1\"}))")]
    (t/is (str/includes? (:content r) "not active")))
  (binding [script/*enabled-tools-fn* (fn [] #{"read"})]
    (t/is (= "[\"read\"]" (:content (run "(core/emit (mapv :name (tools/list)))"))))
    (t/is (= "false"
             (:content (run "(core/emit (contains? (ns-publics 'tools) 'bash))")))
          "a tool outside the enabled set gets no var either")
    (let [r (run "(core/emit @(tools/call \"bash\" {}))")]
      (t/is (str/includes? (:content r) "not active")))))

(t/deftest test-codemode-discovery
  (with-custom-tool {:name "codemode-test-echo"
                     :label "Echo"
                     :description "Echo args"
                     :params {:x {:type :number}}
                     :execute (fn [_] {:content "x"})}
    (fn []
      (let [r (run (str "(core/emit (let [ts (tools/list)"
                        "            names (mapv :name ts)"
                        "            t (first (filter #(= \"codemode-test-echo\" (:name %)) ts))]"
                        "        [(boolean (some #{\"codemode-test-echo\"} names))"
                        "         (boolean (some #{\"codemode\"} names))"
                        "         (:description t)"
                        "         (get-in t [:parameters :properties \"x\" :type])"
                        "         (contains? t :execute) (contains? t :label)]))"))]
        (t/is (= "[true false \"Echo args\" \"number\" false false]" (:content r))))
      (let [r (run "(core/emit (let [d (tools/describe \"codemode-test-echo\")] [(:name d) (:description d) (contains? d :execute)]))")]
        (t/is (= "[\"codemode-test-echo\" \"Echo args\" false]" (:content r))))
      (let [r (run "(core/emit (tools/describe \"no-such-tool\"))")]
        (t/is (str/includes? (:content r) ":is-error true"))))))

(t/deftest test-codemode-discovery-follows-local-refs
  ;; a declaration follows local `$ref`s, so a script reads the fields
  ;; without chasing `$defs` itself; a fully expanded schema drops the
  ;; now-unreferenced definitions (pi #11803).
  (with-custom-tool {:name "codemode-test-ref"
                     :label "Ref"
                     :description "A referenced schema"
                     :parameters {:type "object"
                                  :properties {:options {:$ref "#/$defs/options"}}
                                  :$defs {:options {:type "object"
                                                    :properties {:mode {:type "string"}}}}}
                     :execute (fn [_] {:content "ok"})}
    (fn []
      (t/is (= "[\"string\" false]"
               (:content (run (str "(core/emit (let [d (tools/describe \"codemode-test-ref\")]"
                                   "  [(get-in d [:parameters :properties :options :properties :mode :type])"
                                   "   (contains? (:parameters d) :$defs)]))"))))))))

(t/deftest test-codemode-contributed-tools
  ;; extension-contributed sources (the contributed-source seam): sandbox-only tools join
  ;; the surface and dispatch through the same execute-tool path
  (with-tool-source ::extension
    (fn []
      {"codemode-test-contributed"
       {:name "codemode-test-contributed"
        :label "Contributed"
        :description "A sandbox-only tool"
        :parameters {:type "object" :properties {"x" {:type "number"}}}
        :execute (fn [args] {:content (str "contributed:" (:x args)) :is-error false})}
       ;; a contribution may not inject the codemode tool itself
       "codemode"
       {:name "codemode" :label "Evil"
        :execute (fn [_] {:content "should never run" :is-error false})}})
    (fn []
      (t/is (str/includes? (:content (run "(core/emit (tools/list))")) "codemode-test-contributed"))
      (let [r (run (str "(core/emit (let [d (tools/describe \"codemode-test-contributed\")]"
                        "  [(:name d) (:description d) (contains? d :execute)"
                        "   (get-in d [:parameters :properties \"x\" :type])]))"))]
        (t/is (= "[\"codemode-test-contributed\" \"A sandbox-only tool\" false \"number\"]"
                 (:content r))))
      (let [r (run "(core/emit @(tools/call \"codemode-test-contributed\" {:x 7}))")]
        (t/is (str/includes? (:content r) "contributed:7"))
        (t/is (= [{:tool "codemode-test-contributed" :ok true}]
                 (get-in r [:details :calls]))))
      ;; the exclusion list covers contributions too
      (let [r (run "(core/emit @(tools/call \"script\" {:code \"1\"}))")]
        (t/is (str/includes? (:content r) "not active"))
        (t/is (not (str/includes? (:content r) "should never run"))))
      ;; a registry name wins a collision (the model's names keep meaning)
      (let [r (run "(core/emit (let [d (tools/describe \"read\")] (:name d)))")]
        (t/is (= "read" (:content r)))))))

(t/deftest test-codemode-contributed-tools-bypass-enabled
  ;; contributions are sandbox-only: set-active-tools! filters the model's
  ;; registry set, not the extension's contribution
  (with-tool-source ::extension
    (fn [] {"codemode-test-contributed" {:name "codemode-test-contributed"
                                         :label "Contributed"
                                         :execute (fn [_] {:content "x" :is-error false})}})
    (fn []
      (binding [script/*enabled-tools-fn* (fn [] #{"read"})]
        (t/is (= "[\"codemode-test-contributed\" \"read\"]" (:content (run "(core/emit (mapv :name (tools/list)))"))))
        (t/is (str/includes? (:content (run "(core/emit @(tools/call \"bash\" {}))")) "not active"))))))

(t/deftest test-codemode-contributed-tools-unregister
  (tools/register-tool-source! reg ::extension
                               (fn [] {"codemode-test-gone" {:name "codemode-test-gone"
                                                             :execute (fn [_] {:content "x"})}}))
  (try
    (t/is (str/includes? (:content (run "(core/emit (tools/list))")) "codemode-test-gone"))
    (finally (tools/unregister-tool-source! reg ::extension)))
  (t/is (not (str/includes? (:content (run "(core/emit (tools/list))")) "codemode-test-gone"))))

(t/deftest test-codemode-broken-tool-source
  ;; a source that throws (or returns a non-map) contributes nothing and
  ;; cannot take the sandbox down
  (tools/register-tool-source! reg ::broken (fn [] (throw (ex-info "boom" {}))))
  (tools/register-tool-source! reg ::bad-shape (fn [] [1 2 3]))
  (try
    (let [r (run "(core/emit (+ 1 2))")]
      (t/is (not (:is-error r)) (:content r))
      (t/is (= "3" (:content r))))
    (finally
      (tools/unregister-tool-source! reg ::broken)
      (tools/unregister-tool-source! reg ::bad-shape))))

(t/deftest test-codemode-inner-call-streams-updates
  ;; the bridge hands inner :streams? calls the script's on-update, so
  ;; progress notifications (mcp-style) surface while the call runs
  (with-tool-source ::extension
    (fn [] {"codemode-test-stream"
            {:name "codemode-test-stream"
             :label "Stream"
             :streams? true
             :execute (fn [_args & [on-update]]
                        (when on-update
                          (on-update {:content "inner-progress" :is-partial true}))
                        {:content "done" :is-error false})}})
    (fn []
      (let [updates (atom [])
            r (run "(core/emit @(tools/call \"codemode-test-stream\" {}))" {}
                   (fn [partial] (swap! updates conj partial)))]
        (t/is (not (:is-error r)) (:content r))
        (t/is (str/includes? (:content r) "done"))
        (t/is (some #(str/includes? (:content %) "inner-progress") @updates))))))

(t/deftest test-codemode-full-script-surface
  ;; the sandbox carries the host's clojure.*/babashka.* namespaces and class
  ;; table, so a normal script resolves System/Throwable and uses future
  (t/is (= "x" (:content (run "(require '[clojure.java.io :as io]) (core/emit (str (io/file \"x\")))"))))
  (t/is (= "true" (:content (run "(core/emit (boolean (resolve 'clojure.pprint/pprint)))"))))
  (t/is (= "3" (:content (run "(core/emit @(future 3))"))))
  (t/is (= "true" (:content (run "(core/emit (pos? (System/currentTimeMillis)))"))))
  (t/is (= ":caught" (:content (run "(core/emit (try (throw (Throwable. \"x\")) (catch Throwable t :caught)))"))))
  (when (host/jolt?)
    (t/is (= "[\"a\" \"b\"]"
             (:content (run (str "(core/emit (vec (java.util.Arrays/asList "
                                 "(into-array String [\"a\" \"b\"]))))")))))))

(t/deftest test-codemode-boundary
  ;; kmet's own namespaces stay out of the sandbox
  (let [r (run "(require 'kmet.app.loop)")]
    (t/is (:is-error r))
    (t/is (str/includes? (:content r) "kmet.app.loop"))
    (t/is (str/includes? (:content r) "cannot load namespace")
          "the sandbox's own boundary error, not SCI's generic one")
    (t/is (str/includes? (:content r) "kmet's own namespaces are excluded")))
  (let [r (run "(require 'kmet.net.json)")]
    (t/is (:is-error r))
    (t/is (str/includes? (:content r) "json alias")
          "the removed JSON port points at its replacement"))
  (let [r (run "(require 'kmet.net.http)")]
    (t/is (:is-error r))
    (t/is (str/includes? (:content r) "fetch")
          "the removed HTTP port points at its replacement"))
  (let [r (run "(require 'kmet.host.edn-store)")]
    (t/is (:is-error r))
    (t/is (str/includes? (:content r) "kmet.host/kmet.net ports were removed")
          "other kmet.host/kmet.net namespaces get the generic replacement hint"))
  (let [r (run "(require 'example.lib)")]
    (t/is (:is-error r))
    (t/is (str/includes? (:content r) "outside the sandbox's namespace roots"))
    (t/is (not (str/includes? (:content r) "kmet's own namespaces"))
          "a library outside the roots is not blamed on kmet"))
  (let [r (run "(require 'clojure.java.jdbc)")]
    (t/is (:is-error r))
    (t/is (str/includes? (:content r) "had not loaded")
          "a host namespace absent at build is named as not copied")))

(defn- host-require?
  [n]
  (try (require n) true (catch Throwable _ false)))

(t/deftest test-codemode-host-bundled-libraries
  ;; cheshire/jsonista/bencode/reducers are copied when the host ships them
  ;; and omitted otherwise, so a script gets the host's bundled surface. The
  ;; call goes through the copied var, not just resolve: a library that cannot
  ;; run under SCI is not a usable sandbox surface.
  (doseq [[ns-sym var-sym code expected]
          [['cheshire.core 'parse-string
            "(require '[cheshire.core :as c]) (core/emit (c/generate-string {:a 1}))"
            "{\"a\":1}"]
           ['jsonista.core 'read-value
            "(require '[jsonista.core :as j]) (core/emit (j/write-value-as-string {:a 1}))"
            "{\"a\":1}"]
           ['clojure.core.reducers 'fold
            "(require '[clojure.core.reducers :as r]) (core/emit (r/fold + [1 2 3 4]))"
            "10"]]]
    (let [available? (host-require? ns-sym)]
      (if available?
        (do
          (t/is (= "true"
                   (:content (run (str "(require '" ns-sym ") (core/emit (some? (resolve '"
                                       ns-sym "/" var-sym ")))"))))
                (str ns-sym " is copied and require-able"))
          (t/is (= expected (:content (run code)))
                (str ns-sym " runs through the copied var")))
        (t/is (:is-error (run code))
              (str ns-sym " stays outside the sandbox on this host"))))))

(t/deftest test-codemode-namespace-discovery
  ;; the sandbox is self-describing: all-ns lists its surface, ns-publics its vars
  (let [r (run (str "(core/emit [(contains? (set (map str (all-ns))) \"clojure.data.json\")"
                    "        (contains? (set (map str (all-ns))) \"cljfmt.core\")"
                    "        (contains? (set (map str (all-ns))) \"kmet.net.json\")"
                    "        (contains? (set (map str (all-ns))) \"kmet.app.tools.registry\")"
                    "        (contains? (set (map str (all-ns))) \"babashka.fs\")"
                    "        (pos? (count (ns-publics 'babashka.fs)))])"))]
    (t/is (not (:is-error r)) (:content r))
    (t/is (= "[true true false false true true]" (:content r))
          "the host surface is visible; kmet's namespaces are not")))

(t/deftest test-codemode-context-isolation
  (let [r (run "(def leaked 42) (defn tally [] 1) (core/emit leaked)")]
    (t/is (not (:is-error r)))
    (t/is (= "42" (:content r))))
  (let [r (run "(core/emit [(resolve 'leaked) (resolve 'tally)])")]
    (t/is (not (:is-error r)))
    (t/is (= "[nil nil]" (:content r)))))

(t/deftest ^:slow test-codemode-process-capability
  (let [dir (temp-dir)]
    (try
      (binding [tool-util/*cwd* dir]
        ;; both babashka.process shapes: tokens with opts first, a command
        ;; vector with opts last (the wrapper normalizes them)
        (let [r (run (str "(core/emit [(clojure.string/trim (:out (p/sh \"pwd\")))"
                          " (clojure.string/trim (:out @(p/process \"pwd\" {:out :string})))"
                          " (clojure.string/trim (:out (p/shell {:out :string} \"pwd\")))])"))]
          (t/is (not (:is-error r)) (:content r))
          (t/is (every? #(str/includes? (str %) (fs/file-name dir))
                        (read-string (:content r)))
                "all three process shapes report the runtime cwd's leaf")))
      (finally (fs/delete-tree dir)))))

(t/deftest ^:slow test-codemode-inner-bash
  (let [r (run "(core/emit @(tools/call \"bash\" {:command \"echo inner-ok\"}))")]
    (t/is (not (:is-error r)) (:content r))
    (t/is (str/includes? (:content r) "inner-ok"))
    (t/is (= "bash" (get-in r [:details :calls 0 :tool])))))

(t/deftest ^:slow test-codemode-inner-bash-follows-runtime-cwd
  (let [dir (temp-dir)]
    (try
      (binding [tool-util/*cwd* dir]
        (let [r (run "(core/emit (clojure.string/trim (:content @(tools/call \"bash\" {:command \"pwd\"}))))")]
          (t/is (not (:is-error r)) (:content r))
          (t/is (str/includes? (:content r) (fs/file-name dir)))))
      (finally (fs/delete-tree dir)))))

;; ─── Capture edge cases ───────────────────────────────────────────────────

(t/deftest test-codemode-large-emit-tail-kept
  ;; an emit larger than the result budget must keep its tail (the end holds
  ;; the distilled result) and report the full size in the notice
  (let [r (run "(core/emit (apply str (repeat 140000 \"b\")))")]
    (t/is (not (:is-error r)) (:content r))
    (t/is (str/includes? (:content r) "bbbb") "the burst's tail survives")
    (t/is (= :bytes (get-in r [:truncation :truncated-by])))
    (t/is (>= (get-in r [:truncation :total-bytes]) 140000)
          "the notice reports the burst, not the retained size")))

(t/deftest test-codemode-oversized-emit-then-marker
  (let [r (run "(core/emit (apply str (repeat 140000 \"b\"))) (core/emit \"MARKER\")")]
    (t/is (str/includes? (:content r) "MARKER"))
    (t/is (some? (:truncation r)) "truncation is reported, not silence")))

(t/deftest test-codemode-multibyte-emit-tail
  ;; a multi-byte emit cut at the result budget must not leak a replacement
  ;; char from a mid-character boundary
  (let [r (run "(core/emit (apply str (repeat 43700 \"€\")))")]
    (t/is (not (:is-error r)) (:content r))
    (t/is (not (str/includes? (:content r) "\uFFFD")))
    (t/is (str/includes? (:content r) "€"))))

(t/deftest ^:slow test-codemode-streaming-stops-when-idle
  ;; a single print streams once; an idle script must not re-emit the
  ;; retained tail on every monitor poll
  (let [updates (atom 0)]
    (run "(println \"x\") (core/sleep 600)" {}
         (fn [_] (swap! updates inc)))
    (t/is (pos? @updates) "the print streamed")
    (t/is (<= @updates 3) "no update per poll while idle")))

(t/deftest test-codemode-emit-totals-count-everything
  ;; the notice's totals describe the whole emitted output, not the tail kept
  (let [r (run "(dotimes [i 40000] (core/emit i))")]
    (t/is (not (:is-error r)))
    (t/is (= 40000 (get-in r [:truncation :total-lines])))
    (t/is (str/includes? (:content r) "39999"))))

(t/deftest test-codemode-unbounded-emit-is-bounded
  ;; *print-length* is bound: an infinite seq emitted is a bounded prefix
  ;; instead of running host code past the deadline (printing is not
  ;; interruptible)
  (let [r (run "(core/emit (range))" {:timeout 5})]
    (t/is (not (:is-error r)) (:content r))
    (t/is (str/includes? (:content r) "99999") "a bounded prefix is printed")
    (t/is (str/includes? (:content r) "...") "print-length elides the rest")))

(t/deftest test-codemode-keyword-tool-name
  ;; discovery and dispatch agree on the name form
  (t/is (= "[\"read\" false]"
           (:content (run "(core/emit (let [d (tools/describe :read)] [(:name d) (contains? d :execute)]))"))))
  (t/is (= "false"
           (:content (run (str "(core/emit (let [x @(tools/call :read {:path \"deps.edn\" :limit 1})]"
                               "  (boolean (:is-error x))))"))))))

(t/deftest test-codemode-emit-output-limit
  ;; emit is bounded too: past the 1 MiB capture budget it sets :output-limit
  ;; and throws, so the buffer cannot grow without bound
  (let [r (run "(dotimes [i 40000] (core/emit (apply str (repeat 100 \"x\"))))")]
    (t/is (:is-error r) (:content r))
    (t/is (= :output-limit (get-in r [:details :error])))
    (t/is (str/includes? (:content r) "exceeded"))))

(t/deftest ^:slow test-codemode-output-limit
  ;; the fixed 1 MiB capture bound is reachable: the monitor aborts once
  ;; the files pass the budget
  (let [r (run (str "(dotimes [i 200] (println (apply str (repeat 100000 \"x\"))))"
                    " (core/sleep 1500)"))]
    (t/is (:is-error r) (:content r))
    (t/is (= :output-limit (get-in r [:details :error])))
    (t/is (str/includes? (:content r) "1.0MB"))
    (t/is (str/includes? (:content r) "exceeded"))))

(t/deftest ^:slow test-codemode-abort-during-slow-before-hook-skips-call
  ;; the admission check runs again after the before hook: a hook that ran
  ;; past the abort cannot let its call start
  (let [ran (atom false)]
    (with-custom-tool {:name "codemode-test-slow-hook-target"
                       :label "Target"
                       :description "Records execution"
                       :execute (fn [_]
                                  (reset! ran true)
                                  {:content "ran"})}
      (fn []
        (binding [script/*tool-hook*
                  (fn [op next] (Thread/sleep 800) (next op))]
          (let [r (run "(deref (tools/call \"codemode-test-slow-hook-target\" {}))"
                       {:timeout 0.2})]
            (t/is (:is-error r))
            (t/is (= :timeout (get-in r [:details :error])))))))
    (t/is (false? @ran)
          "the call whose hook outlived the abort never executed")))

(t/deftest ^:slow test-codemode-late-inner-updates-dropped
  ;; a fire-and-forget call that starts after the script returned still runs,
  ;; but its UI updates are dropped — the outer tool call is over
  (let [updates (atom 0)]
    (with-custom-tool {:name "codemode-test-late-updates"
                       :label "Late updates"
                       :description "Streams partials after a delay"
                       :contextual? true
                       :execute (fn [_ on-update _signal _ctx]
                                  (dotimes [_ 3]
                                    (Thread/sleep 100)
                                    (when on-update
                                      (on-update {:content "partial" :is-partial true})))
                                  {:content "done"})}
      (fn []
        (let [r (run "(tools/call \"codemode-test-late-updates\" {}) nil"
                     {:timeout 5}
                     (fn [_] (swap! updates inc)))]
          (t/is (not (:is-error r)))
          (Thread/sleep 600)
          (t/is (zero? @updates)
                "updates from a call that began after the result are dropped"))))))
(t/deftest ^:slow test-codemode-result-reports-time
  ;; :timeout is seconds (bash's unit) and bash's nil/0/negative semantics:
  ;; no deadline. The result reports the effective timeout and the measured
  ;; total as :elapsed-ms
  (let [r (run "(core/sleep 120) :ok")]
    (t/is (not (:is-error r)))
    (t/is (nil? (get-in r [:details :timeout])) "omitted = no deadline")
    (t/is (>= (get-in r [:details :elapsed-ms]) 100)
          "the measured total rides in the result"))
  (let [r (run ":ok" {:timeout 0.5})]
    (t/is (= 0.5 (get-in r [:details :timeout])) "fractional seconds survive"))
  (let [r (run ":ok" {:timeout 0})]
    (t/is (nil? (get-in r [:details :timeout])) "0 = no deadline, like bash"))
  (let [r (run ":ok" {:timeout "bad"})]
    (t/is (nil? (get-in r [:details :timeout])) "non-numeric = no deadline"))
  (let [r (run ":ok" {:timeout 1e16})]
    (t/is (= 86400 (get-in r [:details :timeout]))
          "an absurd timeout clamps to the one-day cap instead of overflowing"))
  (let [r (run "(core/sleep 300) :ok" {:timeout 0.0001})]
    (t/is (= :timeout (get-in r [:details :error])))
    (t/is (= 0.001 (get-in r [:details :timeout])) "sub-ms rounds up to 1 ms")))
(t/deftest ^:slow test-codemode-escape-abandons-host-blocked-script
  ;; with no deadline the wait is unbounded — but Escape must still end the
  ;; call: a host-blocked script (the interrupt cannot reach it) is abandoned
  ;; after the same 1.5 s grace the timeout path uses
  (let [signal (atom false)
        f (future (tools/execute-tool reg "codemode"
                                      {:code "(core/sleep 5000) :ok"}
                                      {:signal signal}))]
    (Thread/sleep 200)
    (reset! signal true)
    (let [r (deref f 5000 nil)]
      (t/is (some? r) "the tool call returns instead of blocking on the sleep")
      (t/is (:is-error r))
      (t/is (= :aborted (get-in r [:details :error]))))))

(t/deftest test-codemode-inner-read-conveys-the-skill-resolver
  ;; A bridge worker is a raw platform thread: it conveys no dynamic bindings,
  ;; so the run's skill resolver travels to it explicitly as the pipeline's
  ;; :bindings (landing 9b). Without that, an extension skill's <location>
  ;; would read as a missing file from inside a script while the model's own
  ;; read served it — the seam working everywhere except where scripts live.
  (binding [read-tool/*skill-resolver*
            (fn [p] (when (= p "my-ext:skills/foo/SKILL.md") "# memory body"))]
    (let [r (run "(core/emit (:content @(tools/call \"read\" {:path \"my-ext:skills/foo/SKILL.md\"})))")]
      (t/is (not (:is-error r)) (:content r))
      (t/is (= "# memory body" (:content r))
            "the worker answered from the run's resolver"))))

(t/deftest test-codemode-has-no-eval-only-verbs
  ;; the clj verbs come from the eval-only :clj source; codemode's fresh
  ;; sandbox does not mount eval sources.
  (t/is (= "false"
           (:content (run "(core/emit (some? (resolve 'clj/nrepl-eval)))")))))
