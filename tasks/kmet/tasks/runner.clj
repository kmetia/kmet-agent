(ns kmet.tasks.runner
  "Test runner for both hosts (babashka and jolt).

   Slow tests are marked with ^:slow on the deftest (tests that wait real
   wall-clock time: sleeps, terminal-query timeouts; real network calls; and
   subprocess spawns — bash tool, shell commands, git).
   `bb test` runs all tests except ^:slow ones; `bb test-ext` runs only the
   ^:slow tests; `bb test-jvm` / `bb test-ext-jvm` run the same two selections
   under JVM Clojure. All are selected at the individual test level — no whole
   namespaces are excluded.

   A deftest marked ^:bb-only exercises bb-only behavior (kmet.tasks.build's
   packaging, bb-bundled SCI ports, Maven deps resolution, the packed-clojure
   extension closure, curl --compressed — babashka.classpath and the bundled
   ports exist on babashka only): it runs under `bb test` and is skipped on
   the jolt and JVM hosts. The namespace still loads there (a load gap would
   report it unloaded), so calling a bb-only entry point off babashka surfaces
   as a fast ::bb-only ex-info from the guarded function, not a crash.

   The runner is TOLERANT per namespace: every test namespace is required
   inside a try. A namespace that cannot load under the host (a babashka-internal
   require, a JDK class gap, a java.time.* gap) is reported and skipped,
   and the remaining namespaces still run — but the
   run FAILS (exit 1): a skipped namespace means its tests never ran, and a
   green result would silently shrink the gate. This is what lets the same
   runner serve `bb test`, `jolt test` and the JVM tasks while the non-bb
   ports are staged. On a full run every unloadable namespace is listed with
   its load failure reason; on a filtered run the list holds only the
   requested namespaces that failed to load.

   Filters select tests: a plain var name (e.g. `test-tool-bash`), an ns/var
   pair (e.g. `kmet.app.loop.test-turn/my-test`), or a whole namespace
   (a known test ns, a dotted ns name, or ns/ with an empty var part).
   Whole-namespace filters select by slow?; var filters ignore slow?.

   Engine differences: on babashka, each test var runs with stdout/stderr
   captured (replayed on failure, discarded on pass) and the counters are
   per-run refs. Jolt's clojure.test port has no per-var ref counters and
   no host output capture — jolt counts into its own process-wide
   `clojure.test/counters` atom, which the runner reads as before/after
   deltas (see run-ns-vars-jolt). The ^:slow split and per-var filters
   work identically on both hosts: a namespace that loads has its vars
   selected by ^:slow metadata, and jolt's clojure.test/test-vars applies
   each namespace's :once/:each fixtures exactly like the bb engine."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :as t]
            [kmet.app.libs.host :as host]
            [kmet.tasks.modules :as modules]
            [kmet.test-tmp :as test-tmp]))

(def jolt?
  "True when running under the jolt host (its clojure.test port differs from
   babashka's: no ref-based per-run counters, no ^:slow split, its own
   process-wide counters and per-namespace fixtures/registry). The JVM host
   has Clojure's own clojure.test and shares babashka's engine branch."
  (host/jolt?))

(def babashka?
  "True on the babashka host — the only host whose runtime bundles
   babashka.classpath, the bb SCI ports and the Maven deps resolver the
   ^:bb-only tests exercise. Those vars are skipped on jolt and on the JVM."
  (host/babashka?))

(def ^:private test-registry
  "The derived test registry, split by host-scoped test roots (see
   kmet.tasks.modules/test-registry)."
  (modules/test-registry))

(def all-namespaces
  "Every test namespace, derived from the tree (kmet.tasks.modules/
   test-registry) — there is no hand-maintained registry to drift. The
   slow/fast split happens per test var via ^:slow metadata. A full run
   additionally skips the bb-only projects off bb (see runnable-namespaces);
   filtered runs still scan this whole list."
  (:all test-registry))

(def ^:private runnable-namespaces
  "The namespaces a full run walks. On Jolt and the JVM a project whose
   manifest :test-hosts is [:bb] contributes no selected vars; requiring its
   namespaces only to select none wastes Jolt compilation, so run-all-selected
   skips them. Filtered runs still scan all-namespaces."
  (if babashka?
    all-namespaces
    (let [bb-only (:bb-only test-registry)]
      (into [] (remove bb-only) all-namespaces))))

(defn- try-require
  "Require NS-SYM; returns nil on success, the throwable on failure."
  [ns-sym]
  (try (require ns-sym) nil
       (catch Throwable e e)))

(defn- load-failure-message
  "One-line reason NS-SYM failed to load (deepest cause message first)."
  [e]
  (loop [e e]
    (if-let [c (.getCause e)]
      (recur c)
      (or (.getMessage e) (str e)))))

(defn- ns-vars-of
  "Load NS-SYM and return {:vars [test vars]} on success, or
   {:vars [] :unloaded [NS-SYM message]} when it cannot load."
  [ns-sym]
  (if-let [e (try-require ns-sym)]
    {:vars [] :unloaded [ns-sym (load-failure-message e)]}
    {:vars (vals (ns-interns ns-sym))}))

(defn- test-var? [v slow?]
  (and (:test (meta v))
       ;; ^:bb-only vars run only under bb — jolt and the JVM host filter them
       ;; out of whole-namespace selection (var filters ignore bb-only, like
       ;; slow?)
       (or babashka? (not (:bb-only (meta v))))
       (if slow? (:slow (meta v)) (not (:slow (meta v))))))

(defn- var-matches-filter?
  "True when a test var matches any filter (plain name or ns/var)."
  [v filters]
  (let [vn (name (:name (meta v)))
        ns-full (str (:ns (meta v)))]
    (some #(or (= % vn)
               (= % (str ns-full "/" vn)))
          filters)))

(defn- split-filters
  "Split FILTERS into {:named [ns/var ...] :nss [ns ...] :plain [var ...]}.
   A bare filter naming a known test namespace (or containing a dot) is a
   whole-namespace request; anything else bare is a var name. An ns/var
   filter with an empty var part counts as a whole-namespace request."
  [filters]
  (let [known (set all-namespaces)]
    (reduce (fn [acc f]
              (let [f (str f)]
                (if-let [slash (str/index-of f "/")]
                  (let [var-part (subs f (inc slash))]
                    (if (seq var-part)
                      (update acc :named conj f)
                      (update acc :nss conj (subs f 0 slash))))
                  (if (or (contains? known (symbol f)) (str/includes? f "."))
                    (update acc :nss conj f)
                    (update acc :plain conj f)))))
            {:named [] :nss [] :plain []}
            filters)))

(defn- select-requested-nss
  "Load NSS whole-namespace requests, selecting vars by SLOW?."
  [nss slow?]
  (reduce (fn [acc ns-str]
            (let [ns-sym (symbol ns-str)
                  {vars :vars unloaded :unloaded} (ns-vars-of ns-sym)]
              (cond-> acc
                unloaded (update :unloaded conj unloaded)
                :always (update :vars into (filter #(test-var? % slow?)) vars))))
          {:vars [] :unloaded []}
          nss))

(defn- select-plain-filters
  "Scan namespaces in order for plain var-name FILTERS, stopping once every
   unmatched filter has answered. UNMATCHED is the set of plain names still
   seeking their first match; plain names matched by whole-namespace requests
   are already satisfied."
  [filters unmatched]
  (loop [nss all-namespaces
         remaining unmatched
         acc {:vars [] :unloaded []}]
    (if (or (nil? (first nss)) (empty? remaining))
      acc
      (let [ns-sym (first nss)
            {vars :vars unloaded :unloaded} (ns-vars-of ns-sym)
            matched (keep #(when (and (contains? remaining (name (:name (meta %))))
                                      (var-matches-filter? % filters))
                             (name (:name (meta %))))
                          vars)]
        (recur (rest nss)
               (apply disj remaining matched)
               (cond-> acc
                 unloaded (update :unloaded conj unloaded)
                 :always (update :vars into (filter #(var-matches-filter? % filters)) vars)))))))

(defn- select-named-filters
  "Load exactly the namespaces referenced by ns/var NAMED filters and return
   the matching vars. Like plain var filters, ns/var filters ignore slow?."
  [named]
  (reduce (fn [acc filter-str]
            (let [slash (str/index-of filter-str "/")
                  ns-sym (symbol (subs filter-str 0 slash))
                  var-name (subs filter-str (inc slash))
                  {vars :vars unloaded :unloaded} (ns-vars-of ns-sym)]
              (cond-> acc
                unloaded (update :unloaded conj unloaded)
                :always (update :vars into
                                (filter #(and (:test (meta %))
                                              (= var-name (name (:name (meta %))))))
                                vars))))
          {:vars [] :unloaded []}
          named))

(defn- select-vars
  "Load every namespace (or, with FILTERS, the ones needed to answer them)
   and return {:vars [matching test vars] :unloaded [[ns message] ...]}.
   A full run returns {:lazy? true :slow? ...} instead: run-all-selected
   requires each namespace when its turn comes, so the whole tree is not
   compiled up front. Unloadable namespaces are reported, never fatal.
   With no FILTERS the slow? flag selects ^:slow vs non-slow vars.
   Whole-namespace filters (a known test ns, a dotted ns name, or ns/ with
   an empty var part) select by slow?; var filters (plain names or ns/var)
   ignore slow?. The :unloaded list holds only explicitly requested
   namespaces (whole ns requests and ns/var filters) — namespaces scanned
   incidentally for plain var names are never reported. :filters echoes
   the raw FILTERS."
  ([slow?] (select-vars slow? nil))
  ([slow? filters]
   (if-not (seq filters)
     ;; A full run plans the tree instead of requiring it here:
     ;; run-all-selected loads each namespace just before its tests. Jolt
     ;; compiles every form at require time, and the eager pass used to load
     ;; extension test namespaces (all ^:bb-only on Jolt) before the native
     ;; extension loader test ran, making that load 3-4x slower.
     {:lazy? true :slow? slow? :vars [] :unloaded [] :filters []}
     (let [strs (map str filters)
           {:keys [named nss plain]} (split-filters strs)
           ns-sel (when (seq nss) (select-requested-nss nss slow?))
           satisfied (into #{} (map (fn [v] (name (:name (meta v)))) (:vars ns-sel)))
           still-plain (remove satisfied plain)
           plain-sel (when (seq still-plain) (select-plain-filters strs (set still-plain)))
           named-sel (when (seq named) (select-named-filters named))
           vars (vec (distinct (concat (:vars ns-sel) (:vars plain-sel) (:vars named-sel))))
           unloaded (vec (distinct (concat (:unloaded ns-sel) (:unloaded named-sel))))]
       {:vars vars :unloaded unloaded :filters (vec strs)}))))

(defn- plural
  "N + label, singular for 1."
  [n singular plural]
  (str n " " (if (= 1 n) singular plural)))

(defn- fmt-summary
  "One-line test summary with zero counts omitted."
  [n-test n-pass n-fail n-error]
  (str/join ", "
            (cond-> [(plural n-test "test" "tests")]
              (pos? (+ n-pass n-fail n-error))
              (conj (plural (+ n-pass n-fail n-error) "assertion" "assertions"))
              (pos? n-fail) (conj (plural n-fail "failure" "failures"))
              (pos? n-error) (conj (plural n-error "error" "errors")))))

(defn- fmt-duration
  "Format elapsed MICROSECONDS as a compact duration (µs, ms or s)."
  [us]
  (cond
    (< us 1000) (str (long us) " µs")
    (< us 1000000) (let [ms (/ us 1000.0)]
                     (if (< ms 10)
                       (format "%.1f ms" ms)
                       (str (long ms) " ms")))
    :else (format "%.1f s" (/ us 1000000.0))))

(defn- counter-deltas
  "Per-run deltas between the clojure.test counter maps BEFORE and AFTER."
  [before after]
  {:test (- (:test after) (:test before))
   :pass (- (:pass after) (:pass before))
   :fail (- (:fail after) (:fail before))
   :error (- (:error after) (:error before))})

(defn- capture-streams!
  "Point System/out and System/err at fresh byte streams; returns the
   saved originals and the writers to replay later."
  []
  (let [out-baos (java.io.ByteArrayOutputStream.)
        err-baos (java.io.ByteArrayOutputStream.)
        out-writer (java.io.OutputStreamWriter. out-baos "UTF-8")
        err-writer (java.io.OutputStreamWriter. err-baos "UTF-8")
        saved-out System/out
        saved-err System/err]
    (System/setOut (java.io.PrintStream. out-baos true "UTF-8"))
    (System/setErr (java.io.PrintStream. err-baos true "UTF-8"))
    {:saved-out saved-out :saved-err saved-err
     :out-writer out-writer :err-writer err-writer
     :out-baos out-baos :err-baos err-baos}))

(defn- restore-streams!
  "Restore System/out/err saved by capture-streams!."
  [{:keys [saved-out saved-err]}]
  (System/setOut saved-out)
  (System/setErr saved-err))

(defn- test-var-with-capture
  "Run one test var with stdout/stderr captured: replay the captured
   output when the var fails (so diagnostics from the code under test stay
   visible next to the failure report), discard it on success."
  [v]
  (let [{:keys [out-writer err-writer out-baos err-baos] :as streams}
        (capture-streams!)
        counters-before @t/*report-counters*]
    (try
      (binding [*out* out-writer
                *err* err-writer
                t/*test-out* out-writer]
        (t/test-var v))
      (let [{n-fail :fail n-error :error} (counter-deltas counters-before @t/*report-counters*)
            failed? (or (pos? n-fail) (pos? n-error))
            out (String. (.toByteArray out-baos) "UTF-8")
            err (String. (.toByteArray err-baos) "UTF-8")]
        (when failed?
          (when (seq out) (print out))
          (when (seq err) (binding [*out* *err*] (print err))))
        (flush))
      (finally
        (restore-streams! streams)))))

(defn- run-ns-vars
  "Run the selected vars of one namespace, applying its :once fixtures
   around the namespace and :each fixtures around every var, like
   clojure.test/test-ns. Prints a summary line with elapsed time.
   Each var runs with stdout/stderr captured (see test-var-with-capture).
   (bb's clojure.test/test-vars silently drops vars — we drive test-var
   directly, and jolt's port shares the shape.)"
  [ns-sym vars]
  (let [ns-obj (find-ns ns-sym)
        before @t/*report-counters*
        start-ns (System/nanoTime)
        once-fx (t/join-fixtures (:clojure.test/once-fixtures (meta ns-obj)))
        each-fx (t/join-fixtures (:clojure.test/each-fixtures (meta ns-obj)))]
    (println "\nTesting" (ns-name ns-obj))
    (binding [*ns* ns-obj]
      (once-fx
       (fn []
         (doseq [v vars]
           (each-fx (fn [] (test-var-with-capture v)))))))
    (let [{n-test :test n-pass :pass n-fail :fail n-error :error}
          (counter-deltas before @t/*report-counters*)
          elapsed-us (quot (- (System/nanoTime) start-ns) 1000)]
      (println (str "  " (fmt-summary n-test n-pass n-fail n-error)
                    " (" (fmt-duration elapsed-us) ")")))))

(def ^:private jolt-ns-timeout-ms
  "Per-namespace cap for the Jolt engine. Jolt runs are slower and burstier
   than babashka's — the subprocess suites (mcp-adapter's client and e2e
   suites spawn a fixture per case) legitimately run past 50 s here, and a
   loaded device stretches them further — so the cap absorbs the real work
   while still reporting and moving past a hung namespace."
  180000)

(defn- run-ns-vars-jolt
  "Run the selected vars of one namespace on jolt. Jolt's clojure.test port
   has no per-var ref counters and no host output capture; clojure.test/
   test-vars applies the ns's :once/:each fixtures and test-var through
   jolt's own process-wide counters atom. Prints the same per-namespace
   header/summary as the bb engine — header first, so the namespace's own
   (uncaptured here) output reads under its header.

   Jolt-specific: test-vars runs on a future with a per-namespace timeout.
   A namespace whose test infrastructure hangs on Jolt (JDK classes with
   missing methods — e.g. java.net.Socket's OutputStream only has write(int),
   not write(byte[]); or java.io.DataInputStream lacking a ctor — crash the
   helper thread and leave curl/threads blocked forever) would otherwise
   stall the whole run. The timeout lets the runner report and move on;
   future-cancel interrupts the worker thread."
  [ns-sym vars]
  (let [counters (var-get (requiring-resolve (quote clojure.test/counters)))
        before @counters
        start-ns (System/nanoTime)
        _ (println "\nTesting" (ns-name (find-ns ns-sym)))
        ;; future + deref-with-timeout so a hung namespace can't block forever.
        ;; deref returns the future's value (::ok or a Throwable) or ::timeout.
        f (future
            (try
              (t/test-vars vars)
              ::ok
              (catch Throwable e e)))
        deref-result (deref f jolt-ns-timeout-ms ::timeout)]
    (when (= ::timeout deref-result)
      (future-cancel f))
    (let [{n-test :test n-pass :pass n-fail :fail n-error :error}
          (counter-deltas before @counters)
          elapsed-us (quot (- (System/nanoTime) start-ns) 1000)]
      (cond
        (= ::timeout deref-result)
        (println (str "  TIMED OUT after " (fmt-duration (* 1000 jolt-ns-timeout-ms))
                      " — test infrastructure hung (likely a JDK class gap on Jolt)"))
        (instance? Throwable deref-result)
        (println (str "  ERROR: " (.getMessage deref-result)))
        :else
        (println (str "  " (fmt-summary n-test n-pass n-fail n-error)
                      " (" (fmt-duration elapsed-us) ")"))))))

(def ^:private agent-dir-watch
  "Files under the host agent dir that belong to the developer, not to the
   run: the mcp adapter's config, metadata cache and token store, the agent's
   settings and auth, and the composition patch. A test that writes one edits
   the machine it runs on — the adapter's config was once left holding a test
   fixture — so the runner watches them and fails the run that touches one."
  ["mcp.edn" "mcp-cache.edn" "mcp-oauth.edn" "settings.edn" "auth.edn"
   "accounts.edn" "patch.edn"])

(defn- host-agent-dir
  "The agent dir a run must not write (the host's own, KMET_CODING_AGENT_DIR
   honoured), or nil when it cannot be resolved — a host that cannot answer
   loses the guard, never the run."
  []
  (try
    ((requiring-resolve 'kmet.app.config/get-agent-dir))
    (catch Throwable _ nil)))

(defn- agent-dir-stamp
  "A cheap change stamp for the watched files under DIR: name → [size mtime].
   mtime has ns resolution on the hosts and the size catches a same-instant
   rewrite, which is all a guard needs — it is not a substitute for a hash."
  [dir]
  (into {}
        (keep (fn [f]
                (let [p (str (fs/path dir f))]
                  (when (fs/exists? p)
                    [f [(fs/size p) (fs/last-modified-time p)]]))))
        agent-dir-watch))

(defn- agent-dir-changes
  "The watched files whose stamp differs between BEFORE and AFTER — created,
   deleted or rewritten."
  [before after]
  (into []
        (keep (fn [f] (when (not= (get before f) (get after f)) f)))
        (sort (distinct (concat (keys before) (keys after))))))

(defn- run-groups
  "Run [ns-sym vars] groups in order, one namespace at a time so fixtures
   apply per ns. Engine-specific: bb runs each var with output capture and
   per-run ref counters (see run-ns-vars); jolt's port counts into its own
   process-wide `counters` atom and has no host output capture (see
   run-ns-vars-jolt).

   Returns {:counters {:test :pass :fail :error} :agent-dir-writes [[ns file]]}
   — the second is the host agent-dir files the run touched, attributed to the
   namespace that was running (see agent-dir-watch)."
  [groups]
  (let [dir (host-agent-dir)
        writes (atom [])
        run-ns (fn [ns-sym run]
                 (if-not dir
                   (run)
                   (let [before (agent-dir-stamp dir)
                         counters (run)]
                     (swap! writes into
                            (map #(vector ns-sym %)
                                 (agent-dir-changes before (agent-dir-stamp dir))))
                     counters)))]
    (if jolt?
      ;; jolt's counters atom is process-wide and cumulative — the aggregate
      ;; is the delta across the whole run (per-ns deltas come from
      ;; run-ns-vars-jolt's own before/after reads).
      (let [counter-atom (var-get (requiring-resolve (quote clojure.test/counters)))
            before @counter-atom]
        (doseq [[ns-sym ns-vars] groups]
          (run-ns ns-sym #(run-ns-vars-jolt ns-sym ns-vars)))
        {:counters (counter-deltas before @counter-atom)
         :agent-dir-writes @writes})
      {:counters (binding [t/*report-counters* (ref t/*initial-report-counters*)]
                   (doseq [[ns-sym ns-vars] groups]
                     (run-ns ns-sym #(run-ns-vars ns-sym ns-vars)))
                   @t/*report-counters*)
       :agent-dir-writes @writes})))

(defn- run-selected
  "Run selected test vars, grouped by namespace so fixtures apply per ns.
   See run-groups for the engine split and the return value."
  [vars]
  (run-groups (sort-by key (group-by (comp ns-name :ns meta) vars))))

(defn- run-all-selected
  "Run every test namespace in sorted order, requiring each one just before
   its turn. A full run must not require the whole tree up front: on Jolt
   the eager pass compiled the extension test namespaces (all ^:bb-only
   there) before test-session's native extension loader loaded the same
   sources, making that load 3-4x slower. Returns run-groups' map plus
   :unloaded."
  [slow?]
  (let [load-failures (atom [])
        groups (map (fn [ns-sym]
                      (let [{vars :vars unloaded :unloaded} (ns-vars-of ns-sym)]
                        (when unloaded
                          (swap! load-failures conj unloaded))
                        [ns-sym (filter #(test-var? % slow?) vars)]))
                    runnable-namespaces)]
    (assoc (run-groups (filter (comp seq second) groups))
           :unloaded @load-failures)))

(defn- report-unloaded
  "Print the unloadable-namespace list, prefixed by HEADER when given."
  ([unloaded] (report-unloaded unloaded "Namespaces that could not load (skipped — the run fails):"))
  ([unloaded header]
   (when (seq unloaded)
     (println (str "\n" header))
     (doseq [[ns-sym msg] unloaded]
       (println "  " ns-sym " — " msg)))))

(defn- report-no-match
  "Print why a filtered run matched no test vars. UNLOADED holds the
   requested namespaces that failed to load (nil when all requested
   namespaces loaded); FILTERS are the raw filter strings."
  [unloaded filters]
  (println (str "\nNo test vars matched: " (str/join " " (map str filters)) "."))
  (if (seq unloaded)
    (report-unloaded unloaded "Requested namespace(s) failed to load (no tests could run):")
    (println "No requested namespaces failed to load — no test vars matched the filter and the slow?/bb-only selection.")))

(defn- exit!
  "Exit the process with CODE. A seam: the runner tests redefine it to observe
   the status instead of killing the test process."
  [code]
  (System/exit code))

(defn- run-and-summarize
  "Run the selected test vars, print the summary, exit with status 0/1.
   SELECTION carries {:vars :unloaded :filters}; a full run instead carries
   {:lazy? true :slow? ...} and run-all-selected loads and runs each namespace
   when its turn comes. :unloaded holds the requested namespaces that failed
   to load (full run: every unloadable namespace). The skip report prints on a
   full run and on a filtered run that matched vars; a filtered run that
   matched no vars names the filters instead and, when a requested namespace
   failed to load, surfaces its reason. When MARK-VALIDATED? and everything
   passed, records the changed-files baseline (kmet.tasks.changed — bb only)."
  [{:keys [vars unloaded filters lazy? slow?]} mark-validated?]
  (let [start-ns (System/nanoTime)
        cache-vars (into {}
                         (for [sym '[kmet.ai.models/*use-models-cache*
                                     kmet.ai.image-models/*use-image-models-cache*]
                               :let [v (try (requiring-resolve sym)
                                            (catch Throwable _ nil))]
                               :when v]
                           [v false]))
        run-selection (fn []
                        (if lazy?
                          (run-all-selected slow?)
                          (run-selected vars)))
        run-result (if (and (not jolt?) (seq cache-vars))
                     (with-bindings cache-vars (run-selection))
                     (run-selection))
        {:keys [counters agent-dir-writes]} run-result
        unloaded (or (:unloaded run-result) unloaded)
        results counters
        n-tests (:test results)
        n-assertions (+ (:pass results) (:fail results) (:error results))
        total-us (quot (- (System/nanoTime) start-ns) 1000)
        fails (:fail results)
        errs (:error results)
        unloaded-count (count unloaded)]
    (when (or (empty? filters) (seq vars))
      (report-unloaded unloaded))
    (when (and (seq filters) (empty? vars))
      (report-no-match unloaded filters))
    (println (str "\nRan " n-tests " tests containing " n-assertions " assertions in "
                  (fmt-duration total-us) "."))
    (when (pos? (+ fails errs))
      (println (str (str/join ", " [(plural fails "failure" "failures")
                                    (plural errs "error" "errors")]) ".")))
    (when (seq agent-dir-writes)
      (println (str "\nTests wrote the host agent dir — point their state at a temp dir"
                    " (kmet.test-tmp) instead:"))
      (doseq [[ns-sym f] agent-dir-writes]
        (println (str "  " ns-sym " — " f))))
    (println "Results:" (str/join ", "
                                  (cond-> [(str (:pass results) " passed")]
                                    (pos? fails) (conj (str fails " failed"))
                                    (pos? errs) (conj (plural errs "error" "errors"))
                                    (pos? unloaded-count)
                                    (conj (str (plural unloaded-count "namespace" "namespaces")
                                               " failed to load"))
                                    (seq agent-dir-writes)
                                    (conj (plural (count agent-dir-writes)
                                                  "agent-dir write" "agent-dir writes")))))
    (when (and (not jolt?) mark-validated? (zero? (+ fails errs)) (empty? unloaded)
               (empty? agent-dir-writes))
      (try ((requiring-resolve 'kmet.tasks.changed/mark-validated!))
           (catch Throwable e
             (.println System/err
                       (str "warning: could not update changed-files baseline: "
                            (.getMessage e))))))
    ;; A namespace that could not load fails the run: its tests never ran, so
    ;; exit 0 would silently shrink the gate (a missing require once dropped a
    ;; whole namespace from an otherwise green run). A test that wrote the host
    ;; agent dir fails it for the same reason: it edited the developer's own
    ;; machine state, and a green exit would hide the leak.
    (exit! (if (or (pos? (+ fails errs)) (pos? unloaded-count) (seq agent-dir-writes)) 1 0))))

(defn- slow-flag
  "SLOW? as a boolean: the bb tasks pass the value (`bb test` false,
   `bb test-ext` true), a JVM command line passes the string
   \"false\"/\"true\"."
  [v]
  (cond
    (boolean? v) v
    (string? v) (= "true" (str/lower-case v))
    :else (boolean v)))

(defn run-ns-syms
  "Run the test vars of NS-SYMS matching SLOW? (true = ^:slow only, false =
   non-slow only), for `bb test-ext-changed` / `bb test-changed`."
  [ns-syms slow?]
  (let [{:keys [vars unloaded]} (select-requested-nss (map str ns-syms) slow?)]
    (run-and-summarize {:vars vars :unloaded unloaded} false)))

(defn- isolate-diagnostics!
  "Point the app's diagnostics logs into this run's scratch root
   (kmet.test-tmp): a test that reports an unhandled error must not append to
   the checkout's `logs/`, and the run's cleanup removes what it wrote.
   `kmet.app.debug` and the TUI's crash/debug logs read the system property
   before their own defaults, so no app namespace has to load here. A host
   that cannot set a property keeps the default."
  []
  (try
    (System/setProperty "kmet.log.dir" (str (test-tmp/root) "/logs"))
    (catch Throwable _ nil)))

(defn run-changed!
  "Run the test namespaces the changed files affect (kmet.tasks.changed),
   with SLOW? selecting ^:slow vs non-slow vars — the shared body of
   `test-changed` / `test-ext-changed` on every host (the JVM twins included;
   `bb.edn` calls this, and `-main`'s `--changed` flag). The require graph
   reaches direct and transitive test dependents, and the pairing convention
   keeps a test that drives its source through another namespace. Prints the
   nothing-to-run line and exits 0 when no test namespace is affected."
  [slow?]
  (isolate-diagnostics!)
  (let [nss ((requiring-resolve 'kmet.tasks.changed/affected-test-nss))]
    (if (seq nss)
      (run-ns-syms nss slow?)
      (println "No affected test namespaces — nothing to run."))))

(defn -main
  "Run the test suites.
   slow? selects ^:slow vs non-slow vars (`bb test` false, `bb test-ext`
   true; `jolt test` false, `jolt test-ext` true; the JVM tasks pass the same
   values as strings — see slow-flag). The split works on all three hosts
   because ^:slow var metadata survives jolt.
   `--changed` as the first remaining arg selects the test namespaces the
   changed files affect over the require graph, including transitive test
   dependents, instead of the full tree (`bb test-changed`; the JVM task
   `test-changed-jvm` is `-m kmet.tasks.runner false --changed`).
   Remaining args are filters: plain test var names (`bb test
   test-tool-bash`), ns/var pairs (`bb test-ext kmet.app.loop.test-turn/my-test`),
   or whole namespaces (`bb test kmet.tui.test-fuzzy`, or ns/ with a trailing
   slash). Whole-namespace filters select by slow?; var filters ignore slow?.
   The skip report lists unloadable namespaces (full run: all of them;
   filtered run: only the requested ones) with the load failure reason.
   A full run without filters records the changed-files baseline after a
   green result, so `bb test-changed` sees a clean slate.
   Every run watches the host agent dir (the mcp adapter's config, cache and
   token store, the agent's settings/auth, the composition patch) and fails,
   naming the namespace, when a test writes one: a green run must leave the
   developer's own machine state alone, and tests point their state at a temp
   dir (`kmet.test-tmp`) instead.
   ^:bb-only vars (bb-only behavior — kmet.tasks.build,
   bb-bundled SCI ports, Maven deps, the packed-clojure closure, curl --compressed)
   run under bb only: whole-namespace selection drops them on jolt and on the
   JVM; var filters ignore bb-only too, so an explicit request runs and
   reports the underlying ::bb-only error."
  [slow? & args]
  (test-tmp/begin-run!)
  (try
    (isolate-diagnostics!)
    (let [slow? (slow-flag slow?)
          args (vec args)]
      (if (= "--changed" (first args))
        (run-changed! slow?)
        (run-and-summarize (select-vars slow? (seq args)) (empty? args))))
    (finally (test-tmp/end-run!))))
