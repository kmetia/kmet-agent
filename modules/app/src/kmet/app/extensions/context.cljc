(ns kmet.app.extensions.context
  "Per-extension isolated evaluation contexts: artifact/jar discovery,
   class seeding, the shared SCI base, loader construction (SCI and the
   Jolt native loader), and source evaluation. Private machinery of
   kmet.extensions — see there for the runtime contract."
  (:require [clojure.java.io :as io]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [babashka.fs :as fs]
            [kmet.app.jolt-compat]
            [sci.core :as sci]
            [kmet.app.libs.host :as host]
            [kmet.loader.core :as loader]
            [kmet.loader.sci-loader :as loader-sci]
            #?(:jolt [kmet.loader.jolt-loader :as loader-jolt]))) ; jolt

;; ─── Isolated extension contexts (sci) ───────────────────────────────────
;; Each extension evaluates inside its own sci context: a private namespace
;; registry plus a per-extension loader that serves (1) the extension's own
;; files, (2) the jars its deps.edn declares (the complete transitive
;; closure, resolved in-process via clojure.tools.deps), and (3) anything else on
;; the classpath. Global namespaces the extension may touch — kmet.extension
;; (the contract), clojure.*, babashka.*, the host FFI (babashka.ffi or
;; jolt.ffi), and the shared library layers
;; kmet.tui.* (pi: @earendil-works/pi-tui), kmet.host.*, kmet.net.* (generic
;; self-contained utilities), kmet.mcp.* (the MCP client) and the
;; kmet.reakt.*/kmet.hikap.* framework modules — are injected as shared
;; references, never re-evaluated, so
;; kmet's registries and protocols are not duplicated.
;; kmet.* namespaces outside that set (app internals) are not served at
;; all: re-evaluating them in a context would create context-local
;; copies of their registries, and sharing them would break the layer
;; boundary.

(def ^:private bb-imports
  "babashka's default imports (babashka.impl.classes/imports): the
   unqualified classnames lib sources may use."
  '{AbstractMethodError java.lang.AbstractMethodError
    Appendable java.lang.Appendable
    ArithmeticException java.lang.ArithmeticException
    AssertionError java.lang.AssertionError
    BigDecimal java.math.BigDecimal
    BigInteger java.math.BigInteger
    Boolean java.lang.Boolean
    Byte java.lang.Byte
    Callable java.util.concurrent.Callable
    Character java.lang.Character
    CharSequence java.lang.CharSequence
    Class java.lang.Class
    ClassCastException java.lang.ClassCastException
    ClassNotFoundException java.lang.ClassNotFoundException
    Comparable java.lang.Comparable
    Compiler clojure.lang.Compiler
    Double java.lang.Double
    Error java.lang.Error
    Exception java.lang.Exception
    ExceptionInInitializerError java.lang.ExceptionInInitializerError
    IndexOutOfBoundsException java.lang.IndexOutOfBoundsException
    IllegalArgumentException java.lang.IllegalArgumentException
    IllegalStateException java.lang.IllegalStateException
    Integer java.lang.Integer
    InterruptedException java.lang.InterruptedException
    Iterable java.lang.Iterable
    File java.io.File
    Float java.lang.Float
    Long java.lang.Long
    LinkageError java.lang.LinkageError
    Math java.lang.Math
    NullPointerException java.lang.NullPointerException
    Number java.lang.Number
    NumberFormatException java.lang.NumberFormatException
    Object java.lang.Object
    Runnable java.lang.Runnable
    Runtime java.lang.Runtime
    RuntimeException java.lang.RuntimeException
    Process java.lang.Process
    ProcessBuilder java.lang.ProcessBuilder
    SecurityException java.lang.SecurityException
    Short java.lang.Short
    StackOverflowError java.lang.StackOverflowError
    StackTraceElement java.lang.StackTraceElement
    String java.lang.String
    StringBuilder java.lang.StringBuilder
    System java.lang.System
    Thread java.lang.Thread
    ThreadLocal java.lang.ThreadLocal
    Thread$UncaughtExceptionHandler java.lang.Thread$UncaughtExceptionHandler
    Throwable java.lang.Throwable
    VirtualMachineError java.lang.VirtualMachineError
    ThreadDeath java.lang.ThreadDeath
    UnsupportedOperationException java.lang.UnsupportedOperationException})

(def bb-bundled-libs
  "Libraries babashka bundles whose evaluated Maven copy fails in an SCI
   extension context on bb — a native implementation backed by classes the
   GraalVM image does not register for reflection, or an SCI representation
   limit. Verified on bb 1.13.222: cheshire (Jackson reflection),
   clj-commons/clj-yaml (flatland defrecord over a protocol), http-kit
   (unregistered org.httpkit classes), selmer (java.sql.Time). Extensions
   should omit them from deps.edn — JSON uses kmet.net.json and HTTP uses
   kmet.net.http; YAML has no shared seam, though the app-internal
   kmet.app.yaml is reachable by reference like any loaded kmet.* namespace.
   Plain Maven libs bb happens to preload whose copies run fine, and libs
   injected as bundled ports under clojure.*/rewrite-clj/edamame
   (host-shared-name? handles those, see bundled-artifacts for the closure
   exclusion), are deliberately not listed."
  #{"cheshire/cheshire"
    "clj-commons/clj-yaml"
    "http-kit/http-kit"
    "selmer/selmer"})

(def ^:private host-ffi-namespace
  "The host FFI namespace extension contexts share by reference: babashka.ffi
   (bundled in babashka, the standalone org.babashka/ffi on the JVM) or
   jolt.ffi. Extension code selects it the way kmet's own platform code does:
   [#?(:jolt jolt.ffi :default babashka.ffi) :as ffi]."
  #?(:jolt 'jolt.ffi :default 'babashka.ffi))

(def ^:private missing-classname-re
  "Matches SCI's analysis error for an unregistered class:
   `Unable to resolve classname: fq.Name`."
  #"Unable to resolve classname: (\S+)")

(def ^:private missing-symbol-re
  "Matches SCI's analysis error for an unresolvable qualified symbol,
   `Unable to resolve symbol: Qualifier/member`, where the qualifier may
   itself be dotted: short-name statics surface here (`Thread/sleep` —
   the analyzer resolves the qualifier through :imports before it ever
   consults :classes), and so do BARE fully-qualified class names
   (`java.net.http.HttpTimeoutException` alone, as opposed to
   `fq.Name/member`), which carry no member part at all."
  #"Unable to resolve symbol: ([^/\s]+?)(?:/\S+)?$")

(defn- try-add-class!
  "Class/forName FQ-NAME and register it on CTX via sci/add-class!. True
   on success; false when the host cannot load the name (ClassNotFound,
   or a runtime-registered provider class like MessageDigest on Jolt).
   Both hosts load ordinary JDK classes by name; factory-made runtime
   classes (MessageDigest delegates) are NOT forName-loadable and stay on
   the explicit runtime-classes fallback below."
  [ctx fq-name]
  (try
    (sci/add-class! ctx (symbol fq-name) (Class/forName ^String fq-name))
    true
    (catch Throwable _ false)))

(defn- try-add-class-short!
  "Register a bb-imports short name (e.g. StringBuilder) as well as its
   FQ name. SCI resolves a SHORT type hint (`^StringBuilder`) through
   class->opts by the short symbol, falling back to the env :imports map
   — a fallback that is host-dependent. Registering both keys makes
   short hints resolve identically on bb and Jolt. Returns true when
   either registration succeeded."
  [ctx short-sym fq-name]
  (let [fq-ok? (try-add-class! ctx fq-name)]
    (when-let [^Class c (try (Class/forName ^String fq-name) (catch Throwable _ nil))]
      (try (sci/add-class! ctx short-sym c) (catch Throwable _ nil)))
    fq-ok?))

(def ^:private runtime-classes
  "Live Class objects for classes Class/forName cannot load: JDK factory
   methods return internal wrappers (e.g. MessageDigest/getInstance
   returns a $Delegate$CloneableDelegate) whose names are not loadable.
   Seeded per context after the bb-imports sweep (try-add-class! covers
   every ordinary class). Extend when another factory-made class is
   needed — ordinary classes need no entry here."
  (delay [(class (java.security.MessageDigest/getInstance "SHA-256"))
          (.getSuperclass (class (java.security.MessageDigest/getInstance "SHA-256")))]))

(defn- ns-path
  "The classpath path for NS-SYM: namespace-munged (dashes → underscores),
   dots as slashes — matching how jars and source dirs store files."
  [ns-sym]
  (str/replace (namespace-munge (str ns-sym)) "." "/"))

(def ^:private source-extensions
  "Source file suffixes probed (in order) for a strict ns-path lookup."
  [".cljc" ".clj" ".bb"])

(defn- entry-name-ok?
  "True when RAW (a jar entry name) is a safe relative path: not absolute,
   no .. segments. Normalizes \\ → / first (the zip spec allows both;
   mirrors kmet.app.libs.archive/entry-target)."
  [raw]
  (let [rel (str/replace (str raw) "\\" "/")]
    (not (or (str/blank? rel)
             (str/starts-with? rel "/")
             (some #(= ".." %) (str/split rel #"/"))))))

(defn jar-entry-source
  "The source string of ENTRY-NAME inside the zip at JAR-PATH, or nil.
   Opens and closes the ZipFile per call — no handles are held, so unload
   needs no cleanup. ZipFile, not JarFile: Jolt implements java.util.zip
   and not java.util.jar."
  [jar-path entry-name]
  (let [jar (java.util.zip.ZipFile. (str jar-path))]
    (try
      (when-let [entry (.getEntry jar ^String entry-name)]
        (when-not (.isDirectory entry)
          (with-open [is (.getInputStream jar entry)]
            (slurp is))))
      (finally (.close jar)))))

(defn- jar-entry-names
  "The set of safe relative entry names in the zip at JAR-PATH."
  [jar-path]
  (let [jar (java.util.zip.ZipFile. (str jar-path))]
    (try
      (into #{}
            (comp (map (fn [^java.util.zip.ZipEntry e] (.getName e)))
                  (map #(str/replace % "\\" "/"))
                  (filter entry-name-ok?))
            (enumeration-seq (.entries jar)))
      (finally (.close jar)))))

(defn jar-namespaces
  "The entry-name set + namespace-symbol set of the jar at JAR-PATH,
   collected once at load: {:entries #{...} :namespaces #{...}}. Namespace
   symbols reverse-map from the safe .clj/.cljc/.bb entry names."
  [jar-path]
  (let [entries (jar-entry-names jar-path)]
    {:entries entries
     :namespaces (into #{}
                       (comp (filter #(re-find #"\.(cljc|clj|bb)$" %))
                             (map #(str/replace % #"\.(cljc|clj|bb)$" ""))
                             (map #(str/replace % "_" "-"))
                             (map #(str/replace % "/" "."))
                             (map symbol))
                       entries)}))

(defn artifact-source
  "The source of NS-SYM in ARTIFACT (:dir/:jar/:resource-dir/:resource-file),
   or nil. Strict ns-path lookup: dirs probe <root>/<ns-path>.<ext> (direct
   fs probes need no follow-links handling — symlinked roots resolve through
   the fs); resource dirs probe the same path under the artifact's resource
   prefix; a resource file answers only its recorded entry namespace from the
   exact resource key; jars probe entry names through a per-call ZipFile.
   Returns {:source :display}."
  [{:keys [kind root prefix] :as artifact} ns-sym]
  (let [base (ns-path ns-sym)]
    (case kind
      :jar
      (some (fn [ext]
              (when-let [source (jar-entry-source root (str base ext))]
                {:source source :display (str root "!/" base ext)}))
            source-extensions)

      :resource-file
      (when (= ns-sym (:entry-ns artifact))
        (when-let [r (io/resource (:path artifact))]
          {:source (slurp r) :display (:path artifact)}))

      :resource-dir
      (some (fn [ext]
              (when-let [r (io/resource (str prefix "/" base ext))]
                {:source (slurp r) :display (str prefix "/" base ext)}))
            source-extensions)

      (some (fn [ext]
              (let [f (io/file (str root) (str base ext))]
                (when (.exists f)
                  {:source (slurp f) :display (str f)})))
            source-extensions))))

(defn deps-of-root
  "The :deps map from deps.edn of ARTIFACT (an artifact map — a :dir/:jar
   root or a :resource-dir prefix), or nil."
  [artifact]
  (let [f (case (:kind artifact)
            :resource-dir (io/resource (str (:prefix artifact) "/deps.edn"))
            :resource-file nil
            (let [f (io/file (str (:root artifact)) "deps.edn")]
              (when (.exists f) f)))]
    (when f
      (:deps (edn/read-string (slurp f))))))

(defn- track-cached-jar!
  "Track the JVM's cached JarFile for the archive at ROOT in JAR-FILES (a
   {root jar-file} atom) so `unload-extension!` can close it. Opening a
   `jar:` URL with the JDK's default caching pins the archive for the JVM's
   lifetime — on Windows the jar then cannot be deleted after unload. Jolt's
   jar: URLs open per call and cache nothing, so the branch is a no-op
   there."
  [jar-files root url]
  #?(:jolt nil
     :default
     (when (and jar-files (not (contains? @jar-files root)))
       (try
         (let [conn ^java.net.JarURLConnection (.openConnection ^java.net.URL url)]
           (swap! jar-files assoc root (.getJarFile conn)))
         (catch Exception _ nil)))))

(defn- extension-resource-fn
  "A clojure.java.io/resource replacement scoped to one extension artifact:
   own artifact first (dir: file URL when present; resource dir: the
   artifact's resource-prefix lookup; jar: jar:file:...!/entry URL when the
   entry exists), then the deps.edn closure jars, then the
   host classpath. Both arities ([path] [path loader] — the loader is
   ignored). Host slurp opens file: and jar: URLs via openStream, so
   extension code reads bundled resources with no extraction. JAR-INFO is
   the jar-namespaces map collected once at load (nil for dirs) — the zip
   is never re-enumerated per lookup. JAR-FILES registers the JDK's cached
   JarFile for the extension's own jar so unload can release it (see
   track-cached-jar!)."
  [artifact jar-info deps-resolver jar-files]
  (let [host-resource (deref #'clojure.java.io/resource)
        ;; Jolt PR #1123 fixed File.toURI and the file: URL opener on
        ;; Windows, so use the host's normal file URL spelling here too.
        jar-url (fn [root rel]
                  (java.net.URL.
                   (str "jar:" (.toURL (.toURI (io/file root))) "!/" rel)))
        own (fn [rel]
              (let [{:keys [kind root prefix]} artifact]
                (cond
                  (= :jar kind)
                  (when (contains? (:entries jar-info) rel)
                    (let [u (jar-url root rel)]
                      (track-cached-jar! jar-files root u)
                      u))

                  (= :resource-dir kind)
                  (host-resource (str prefix "/" rel))

                  (= :resource-file kind)
                  nil

                  :else
                  (let [f (io/file (str root) rel)]
                    (when (.exists f)
                      (io/as-url f))))))]
    (letfn [(find-it [path]
              (let [rel (str path)]
                (or (own rel)
                    (some (fn [entry]
                            (if (fs/directory? (str entry))
                              ;; a :local/root directory dep
                              (let [f (io/file (str entry) rel)]
                                (when (.exists f) (io/as-url f)))
                              (when (jar-entry-source entry rel)
                                (jar-url entry rel))))
                          (when deps-resolver (deps-resolver)))
                    (host-resource rel))))]
      (fn
        ([path] (find-it path))
        ([path _loader] (find-it path))))))

(defn- shared-var-map
  "The SCI namespace map for one host namespace: every public var copied
   to a sci.lang.Var via sci/copy-var* (ns-interns, not ns-publics —
   some load-bearing vars are private, e.g.
   clojure.spec.alpha/check-spec-asserts, and extensions resolve
   against the full interns surface anyway).
   Host Var objects cannot cross: bb's SCI namespaces already hold
   sci.lang.Vars (ns-interns works there by accident), but Jolt
   namespaces hold clojure.lang.Vars and SCI's analyzer calls
   vars/isMacro on the value (`No method isMacro` otherwise). copy-var*
   preserves :macro/:arglists/:doc metadata (macros keep expanding) and
   the live root (atoms stay deref'able, fns stay callable). Never
   deref: a deref'd fn loses macro metadata and a deref'd atom loses its
   identity."
  [ns-sym]
  (let [sci-ns (sci/create-ns ns-sym)]
    (into {}
          (keep (fn [[k v]]
                  ;; bb's clojure.repl/print-doc is a future, not a var —
                  ;; deref would block-then-cast. Only Vars cross.
                  (when (var? v)
                    [k (sci/copy-var* v sci-ns)])))
          (ns-interns ns-sym))))

(def ^:private bundled-extension-lib-predicate
  "Is namespace name N part of the fixed bundled extension set? The set's
   membership rule lives beside its enumeration (kmet.app.extensions.libs,
   bundled-library-namespace?); the lazy resolve keeps the set's libraries
   off the extension machinery's load path until a require actually names
   one (codemode resolves the same set for scripts)."
  (delay @(requiring-resolve 'kmet.app.extensions.libs/bundled-library-namespace?)))

(defn- kmet-name?
  "Is N in the kmet.* namespace space?"
  [n]
  (str/starts-with? (str n) "kmet."))

(defn- host-shared-name?
  "Is namespace name N one the host shares by reference? These are the
   host-owned families where re-evaluating source would duplicate a
   registry, protocol or port: kmet.* (every loaded app namespace), the
   clojure.*/babashka.* builtins, the host FFI and the fixed bundled
   third-party set (its ports included). Everything else follows the deps,
   source and classpath path, so a declared library version wins."
  [n]
  (let [sym (symbol n)]
    (or (kmet-name? n)
        (str/starts-with? n "clojure.")
        (str/starts-with? n "babashka.")
        (= sym host-ffi-namespace)
        (@bundled-extension-lib-predicate n))))

(defn- on-bare-thread
  "Run F on a bare thread and return its value. Inside a babashka SCI
   evaluation the namespace-registry functions are scoped to the SCI
   context; a bare thread (no conveyed bindings) sees the host's global
   namespaces. Exceptions are rethrown on the calling thread."
  [f]
  (let [result (atom ::pending)
        t (Thread. (fn [] (reset! result (try (f) (catch Throwable e e)))))]
    (.start t)
    (.join t)
    (let [v @result]
      (if (instance? Throwable v) (throw v) v))))

(defn- host-namespace-loaded?
  "Is NS-SYM a loaded host namespace? The source provider leaves a loaded
   host-shared name to share-host-namespace! instead of serving source for
   it; an unloaded clojure.*/babashka.*/bundled name can still resolve from
   its source or declared dependency."
  [ns-sym]
  (if (host/jolt?)
    (some? (find-ns ns-sym))
    (on-bare-thread #(some? (find-ns ns-sym)))))

(defn- shareable-host-name?
  "Is NS-SYM a host-shared name that is loaded on the host right now?"
  [ns-sym]
  (and (host-shared-name? (str ns-sym))
       (host-namespace-loaded? ns-sym)))

(def ^:private host-share-companions
  "Namespaces a shared host namespace's loaded macros expand into, which the
   SCI context must also have: rewrite-clj.zip/subedit-> expands to
   rewrite-clj.zip.subedit/subedit-node, and that namespace is not a require
   of the extension source. Keep this map beside the sharing seam."
  {'rewrite-clj.zip '[rewrite-clj.zip.subedit]})

(defn- share-host-namespace!
  "Install the loaded host namespace NS-SYM into the SCI context
   CTX by reference. The lookup and copy run as the host: each intern is
   copied with sci/copy-var* so vars, protocols, records and atoms keep
   their identity. The loader calls this when a require has no extension
   source and the name is one of the host-shared families (kmet.*,
   clojure.*/babashka.* builtins, the FFI and the bundled ports). Other
   third-party libraries stay on the deps/source path. A shared namespace's
   host-share-companions ride along, because a macro can expand into a sibling
   namespace that no require names. Host namespaces are shared, never
   released with the extension. Returns true when installed."
  [ctx ns-sym]
  (when (host-shared-name? (str ns-sym))
    (let [install! (fn []
                     (when-let [host-ns (find-ns ns-sym)]
                       (sci/add-namespace! ctx ns-sym (shared-var-map (ns-name host-ns)))
                       (doseq [companion (get host-share-companions ns-sym)]
                         (share-host-namespace! ctx companion))
                       true))]
      (if (host/jolt?) (install!) (on-bare-thread install!)))))

(defn ns-form-of-source
  "The (ns ...) form at the start of the SOURCE string, or nil when there
   is none (or it can't be read)."
  [source]
  (try
    (with-open [rdr (java.io.PushbackReader. (io/reader (.getBytes ^String source "UTF-8")))]
      (let [form (read rdr)]
        (when (and (list? form) (= 'ns (first form)))
          form)))
    (catch Exception _ nil)))

(defn- ns-clause
  "The (:require ...) / (:use ...) / (:require-macros ...) reference form of
   an ns form, or nil (ns forms: (ns name docstring? attr-map? & refs))."
  [ns-form clause-key]
  (some #(when (and (seq? %) (= clause-key (first %))) %)
        (filter #(not (or (string? %) (map? %))) (nnext ns-form))))

(defn- require-libspec-libs
  "The library symbols of an ns :require / :require-macros / :use clause
   (each libspec is a bare symbol or a [lib ...] vector)."
  [clause]
  (keep (fn [spec]
          (cond
            (symbol? spec) spec
            (and (vector? spec) (seq spec) (symbol? (first spec))) (first spec)
            :else nil))
        clause))

(defn jar-artifact?
  "True when ARTIFACT is a jar/zip artifact (both hosts keep those
   unexpanded: the archive root is the code root)."
  [artifact]
  (and artifact (= :jar (:kind artifact))))

(defn- jar-archive?
  "True when F is a regular .jar/.zip file path."
  [f path]
  (and (fs/regular-file? f)
       (let [lower (str/lower-case (str path))]
         (or (str/ends-with? lower ".jar")
             (str/ends-with? lower ".zip")))))

#?(:jolt
   (defn- temp-root
     "The platform temp dir for the single-file materialization cache:
      $TMPDIR first (Termux has no /tmp and babashka hardcodes
      java.io.tmpdir to /tmp; Jolt honors it, but the explicit lookup is
      the shared pattern), else java.io.tmpdir."
     []
     (or (System/getenv "TMPDIR") (System/getProperty "java.io.tmpdir"))))

(def default-loaders
  "The :loader value assumed when a manifest omits it (and the implicit
   declaration of a single-file extension): both backends, so the host's
   preference selects exactly the backend that existed before :loader —
   SCI on babashka, the native loader on Jolt."
  [:sci :jolt])

(defn- manifest-loaders
  "Validate and normalize MANIFEST's :loader value. Absent answers
   DEFAULT-LOADERS with :legacy? true (the caller warns); present must be a
   non-empty sequential collection of keywords — unknown kinds are kept
   (forward compatibility), duplicates dropped. Throws on a malformed
   value."
  [path manifest]
  (let [loaders (:loader manifest)]
    (cond
      (nil? loaders)
      {:declared-loaders default-loaders :legacy? true}

      (and (sequential? loaders)
           (seq loaders)
           (every? keyword? loaders))
      {:declared-loaders (vec (distinct loaders)) :legacy? false}

      :else
      (throw (ex-info (str "extension.edn :loader must be a non-empty vector of loader kinds, got: "
                           (pr-str loaders))
                      {:path path :manifest manifest})))))

(defn- manifest-info
  "Validate the manifest map M of the artifact at PATH (FALLBACK-NAME names
   it when :name is absent): {:name :plugin-sym :entry-ns :declared-loaders
   :legacy-loader? :meta}.

     {:plugin my.ext.core/plugin}   ; the namespace's plugin var

   `:plugin` names a **qualified** var holding a plugin map; its namespace is
   the entry namespace, so the strict-layout source check, the classpath
   seeding and the resource lookup all use it unchanged. The plugin map is
   the whole declaration — `:inject` lives there, and the manifest has no
   :entry/:init alternative. Throws on a bad :plugin or a malformed :loader,
   before any extension code evaluates."

  [path m fallback-name]
  (let [{:keys [declared-loaders legacy?]} (manifest-loaders path m)
        plugin-sym (:plugin m)]
    ;; the two removals first: a manifest being migrated has one of these and
    ;; no valid :plugin, and "got: nil" would not say what to write instead
    (when (contains? m :entry)
      (throw (ex-info (str "extension.edn has :entry — name the extension's plugin "
                           "var instead (:plugin my-ext.core/plugin)")
                      {:path path :manifest m})))
    (when (contains? m :inject)
      (throw (ex-info (str "extension.edn has :inject — the plugin map declares its "
                           "own :inject: drop the manifest key and name the var "
                           "(:plugin my-ext.core/plugin)")
                      {:path path :manifest m})))
    (when-not (and (symbol? plugin-sym) (namespace plugin-sym))
      (throw (ex-info (str "extension.edn :plugin must be a qualified var symbol "
                           "(my-ext.core/plugin), got: " (pr-str plugin-sym))
                      {:path path :manifest m})))
    {:name (or (:name m) fallback-name)
     :plugin-sym plugin-sym
     :entry-ns (symbol (namespace plugin-sym))
     :declared-loaders declared-loaders
     :legacy-loader? legacy?
     ;; opaque host metadata; nothing reads it at HEAD, and the loader
     ;; validates nothing here
     :meta (:meta m)}))

(defn- canonical-path
  "The canonical display/identity path of a filesystem artifact root F
   (symlinks resolved; unresolvable paths kept as normalized strings)."
  [f]
  (try
    (str (fs/canonicalize (io/file f)))
    (catch Exception _ (str (fs/normalize (io/file f))))))

(defn- jar-extension
  "Resolve a jar/zip artifact at ROOT (PATH names it for errors)."
  [root path]
  (when-not (contains? (jar-entry-names root) "extension.edn")
    (throw (ex-info (str "Extension archive " path " has no extension.edn")
                    {:path path})))
  (merge (manifest-info path (edn/read-string (jar-entry-source root "extension.edn"))
                        (fs/file-name (io/file root)))
         {:kind :jar
          :artifact {:kind :jar :root root}
          :path (canonical-path (io/file root))}))

(defn- dir-extension
  "Resolve a directory artifact at F (PATH names it for errors)."
  [f path]
  (let [manifest-file (io/file f "extension.edn")]
    (when-not (.exists manifest-file)
      (throw (ex-info (str "Extension dir " path " has no extension.edn")
                      {:path path})))
    (merge (manifest-info path (edn/read-string (slurp manifest-file))
                          (fs/file-name f))
           {:kind :dir
            :artifact {:kind :dir :root (str f)}
            :path (canonical-path f)})))

(defn- file-extension
  "Resolve a single-file extension at F. It has no manifest: the file's own
   namespace is the entry, and the plugin var is found there by name."
  [f]
  {:name (fs/file-name f)
   :kind :file
   :artifact nil
   :plugin-sym nil
   :entry-ns nil
   :declared-loaders default-loaders
   :legacy-loader? false
   :meta nil
   :file f
   :path (canonical-path f)})

(defn resolve-extension
  "Resolve PATH into {:name str :kind :file/:dir/:jar :artifact map-or-nil
   :plugin-sym symbol-or-nil :entry-ns symbol-or-nil :declared-loaders [kw ...]
   :legacy-loader? bool :meta map-or-nil :file io.File :path str}. :meta is
   the manifest's opaque host metadata (nil for a single file). :artifact ({:kind :dir/:jar
   :root str}) is the strict-layout root for manifest extensions; :plugin-sym
   is the manifest's `:plugin` var, whose namespace is :entry-ns;
   :declared-loaders is the manifest's :loader declaration (defaulted for
   legacy manifests). A directory must contain extension.edn; a jar must carry
   it at its root. A plain file is the entry itself (:entry-ns nil — its ns is
   read from the file at load) and implicitly supports both loaders. :path is
   the canonicalized display/identity path."
  [path]
  (let [f (io/file path)]
    (cond
      (jar-archive? f path)
      ;; both hosts keep the archive unexpanded: the jar path is the root
      ;; (Jolt's loader reads it through its central directory, babashka
      ;; probes its entries per call — see artifact-source).
      (jar-extension (str f) path)

      (.isDirectory f)
      (dir-extension f path)

      :else
      (file-extension f))))

(defn resolve-extension-descriptor
  "Resolve a bundled descriptor (kmet.app.extensions.bundled/artifacts) into
   the resolve-extension shape. Descriptor kinds :dir/:file/:jar are
   checkout artifacts and resolve exactly like paths (:root names them);
   :resource-dir reads its manifest from the resource prefix and carries a
   descriptor-supplied :native root when the host supports embedded roots;
   :resource-file reads its namespace from the resource and, when
   :native is supplied, carries that exact key for native source mapping.
   DESCRIPTOR's :path is the
   synthetic identity used for display and dedupe."
  [{:keys [kind root prefix path name native]}]
  (case kind
    (:dir :file :jar) (assoc (resolve-extension root) :bundled? true)

    :resource-dir
    (let [manifest-key (str prefix "/extension.edn")]
      (if-let [r (io/resource manifest-key)]
        (merge (manifest-info manifest-key (edn/read-string (slurp r)) name)
               {:kind :resource-dir
                :artifact (cond-> {:kind :resource-dir :prefix prefix}
                            native (assoc :native native))
                :path path
                :bundled? true})
        (throw (ex-info (str "Bundled extension resource missing: " manifest-key)
                        {:path path :resource manifest-key}))))

    :resource-file
    (if-let [r (io/resource path)]
      ;; the name is the resource's file name, not the manifest name: the
      ;; extension identity a user's own copy of the same single file would
      ;; carry (dedupe, D11); the manifest name stays the display name
      (let [source (slurp r)
            ns-form (ns-form-of-source source)
            entry-ns (when ns-form (second ns-form))]
        (when-not entry-ns
          (throw (ex-info (str "Bundled extension resource does not start with (ns ...): " path)
                          {:path path :resource path})))
        {:name (fs/file-name path)
         :kind :resource-file
         :meta nil
         :artifact (when native
                     {:kind :resource-file
                      :path path
                      :entry-ns entry-ns
                      :native native})
         :entry-ns entry-ns
         :declared-loaders default-loaders
         :legacy-loader? false
         :file r
         :path path
         :bundled? true})
      (throw (ex-info (str "Bundled extension resource missing: " path)
                      {:path path :resource path})))))

#?(:jolt
   (defn- closure-jars
     "The dependency source ROOTS for DEPS-MAP on Jolt — the equivalent of
      bb's jar closure. jolt.deps/resolve-deps (the tools.deps expansion
      engine, part of jolt's own core — it is in deps.edn :jolt/build :include
      because the static require scan cannot see this runtime require)
      fetches Maven/git deps and returns their jars (unexpanded — jolt loads
      a jar root through its central directory) plus :local/root paths; the
      source provider and the loader read both (see dep-source). Resolution
      failures throw, mirroring the bb branch. A jar is read in place, so
      unload releases it with the context like jars on bb."
     [deps-map]
     (let [resolve-deps (requiring-resolve 'jolt.deps/resolve-deps)
           base (System/getProperty "user.dir")
           roots (:roots (resolve-deps deps-map base))]
       (vec roots)))
   :default
   (do
     (def bundled-artifacts
       "Artifacts babashka ships — clojure + spec are always bundled, and
   rewrite-clj/edamame are bundled adapted ports (their Maven copies require
   clojure.tools.reader.impl.*, which bb does not ship) — excluded from
   extension closures, matching bb's add-deps classpath-overrides: a declared
   Maven copy (jolt needs one) still resolves, but bb serves the bundled port."
       #{"org.clojure/clojure"
         "org.clojure/spec.alpha"
         "org.clojure/core.specs.alpha"
         "rewrite-clj/rewrite-clj"
         "borkdude/edamame"})

     (defn- bundled-artifact?
       "True when ENTRY is a jar of one of the artifacts babashka ships (clojure
   + spec are always bundled), which must not be served to extension
   contexts — the SCI-incompatible Maven copies would be evaluated instead
   of bb's bundled ports. Matches the m2 layout: only the group is
   slash-munged, the artifact name keeps its dots (org.clojure/spec.alpha
   lives at repository/org/clojure/spec.alpha/). ENTRY is a host path — its
   separators are normalized, so Windows paths match too."
       [entry]
       (let [entry (str/replace entry "\\" "/")]
         (some (fn [ga]
                 (let [[g a] (str/split ga #"/" 2)]
                   (str/includes? entry (str "repository/" (str/replace g "." "/") "/" a "/"))))
               bundled-artifacts)))

     (defn- closure-jars
       "The complete transitive jar set for DEPS-MAP, computed in-process via
        clojure.tools.deps (bundled with babashka; the native resolver — no
        JVM) — no subprocess, no global classpath changes, nothing written
        outside ~/.m2. Resolution failures throw."
       [deps-map]
       (let [create-basis (requiring-resolve 'clojure.tools.deps/create-basis)
             ;; :root/:user/:project nil = no ambient deps.edn (the old
             ;; -Srepro/-Sdeps-file pairing); the repos are explicit because
             ;; nothing is inherited to supply the tools.deps defaults.
             basis (create-basis {:root nil :user nil :project nil
                                  :extra {:deps deps-map
                                          :mvn/repos {"central" {:url "https://repo1.maven.org/maven2/"}
                                                      "clojars" {:url "https://repo.clojars.org/"}}}})]
         (->> (:classpath-roots basis)
              (map str)
              (filter #(or (str/includes? % ".m2") (str/includes? % ".gitlibs")))
              (remove bundled-artifact?)
              vec)))))

(defonce ^:private jars-cache (atom {}))

(defn- jars-for
  "The jar set for DEPS-MAP, cached by the map across loads (reloads and
   extensions sharing the same deps reuse it; a deps.edn change is a new
   key and re-resolves)."
  [deps-map]
  (let [key (pr-str deps-map)]
    (or (get @jars-cache key)
        (let [jars (closure-jars deps-map)]
          (swap! jars-cache assoc key jars)
          jars))))

(defn make-deps-resolver
  "Memoized per-extension closure resolver: resolves the extension's jar
   set on the first call (load-extension! forces that call in host scope,
   before the SCI eval — see there), records it on the record's :jars (for
   introspection), reuses it after. nil when the extension has no deps.edn."
  [deps-map jars-atom]
  (when deps-map
    (let [resolved (volatile! nil)]
      (fn []
        (or @resolved
            (let [jars (jars-for deps-map)]
              (reset! jars-atom jars)
              (vreset! resolved jars)))))))

(defn- dep-source
  "The {:file :source} of NS-SYM inside one closure ENTRY of the
   extension's deps.edn resolution, or nil. Jars (both hosts — jolt.deps
   keeps Maven/git deps unexpanded) get per-call ZipFile probes; a
   :local/root directory gets a plain strict ns-path fs probe."
  [entry ns-sym]
  (let [base (ns-path ns-sym)]
    (if (fs/directory? (str entry))
      (some (fn [ext]
              (let [f (io/file (str entry) (str base ext))]
                (when (.exists f)
                  {:file (str f) :source (slurp f)})))
            source-extensions)
      (some (fn [ext]
              (when-let [source (jar-entry-source entry (str base ext))]
                {:file (str entry "!/" base ext) :source source}))
            source-extensions))))

(defn- resource-source
  "The source of NS-SYM from the classpath, or nil."
  [ns-sym]
  (let [base (ns-path ns-sym)]
    (some (fn [ext] (when-let [r (io/resource (str base ext))]
                      {:file (str r) :source (slurp r)}))
          source-extensions)))

(defn- register-source-classes!
  "Pre-register classes an evaluated SOURCE needs: scan the source text
   for fully-qualified static/ctor positions (`(fq.Name/...`, `(fq.Name.`),
   bare class positions (`(instance? fq.Name`), and type hints
   (`^StringBuilder`, `^java.io.InputStream` — hinted classes never appear
   in a callable position, so the scan collects them separately, resolving
   short hints through bb-imports). The loader's :eval-fn calls this for
   every source it evaluates, so the first internal-namespace use of an
   unseeded JDK class resolves on the first analysis pass. Short-name
   statics need no scan — the seed covers bb-imports. Same lazy forName as
   the entry path; unresolvable names are skipped (the analysis error
   surfaces them)."
  [ctx source]
  (let [text (str source)
        ctor-pat (re-pattern (str "\\(" "([a-z][a-z0-9_]*"
                                  "(?:\\.[a-zA-Z_][a-zA-Z0-9_]*)+)" "[/.]"))
        inst-pat (re-pattern (str "\\(instance\\?\\s+" "([a-z][a-z0-9_]*"
                                  "(?:\\.[a-zA-Z_][a-zA-Z0-9_]*)+)"))
        hint-pat (re-pattern "\\^[a-zA-Z_][a-zA-Z0-9_.]*\\s+")
        ;; NOTE: hint-pat has no capture group, so re-seq returns strings
        ;; (not vectors) — destructure as m, not [m] (a [m] destructure
        ;; binds the leading \^ Character and subs throws
        ;; "Character cannot be cast to String"). Trim the trailing
        ;; whitespace before the bb-imports lookup.
        ;; hints are collected as [short-or-nil fq] so the short alias is
        ;; registered too (see try-add-class-short!).
        hints (keep (fn [m]
                      (let [sym (str/trim (subs m 1))]
                        (if (str/includes? sym ".")
                          [nil sym]
                          (when-let [fq (get bb-imports (symbol sym))]
                            [(symbol sym) (str fq)]))))
                    (re-seq hint-pat text))]
    (doseq [[_ fq] (concat (re-seq ctor-pat text)
                           (re-seq inst-pat text))]
      (try-add-class! ctx fq))
    (doseq [[short fq] hints]
      (if short
        (try-add-class-short! ctx short fq)
        (try-add-class! ctx fq))))
  nil)

(defn- layout-checked-source
  "The source map for NS-SYM, after checking that its ns form declares the
   requested namespace. The strict-layout error names the file and expected
   path; a single-file extension uses the same check against its literal
   source."
  [ext-name ns-sym {:keys [source display]}]
  (let [ns-form (ns-form-of-source source)]
    (when-not (= ns-sym (second ns-form))
      (throw (ex-info (str "Extension " ext-name " strict layout violation: "
                           display " declares " (second ns-form)
                           ", expected " ns-sym)
                      {:extension ext-name :ns ns-sym}))))
  {:file display :source source})

(defn- own-source
  "The layout-checked own source for NS-SYM, or nil when the extension does
   not define it."
  [ext-name artifact literal ns-sym]
  (or (when-let [entry (and literal (get literal ns-sym))]
        (layout-checked-source ext-name ns-sym entry))
      (when-let [entry (and artifact (artifact-source artifact ns-sym))]
        (layout-checked-source ext-name ns-sym entry))))

(defn- make-source-fn
  "Per-extension namespace resolver for the loader's :sources: own
   artifact (or, for a single-file extension, its literal LITERAL source
   keyed by ns symbol), declared deps, then classpath sources for non-host
   names. kmet.* names and loaded host-shared names (builtins, FFI, bundled
   ports) are left to the loader's share hook, so they are never
   re-evaluated; a declared third-party dep still wins over a host copy.
   Undeclared non-bundled libraries fail with an actionable error.

   Every own-artifact source is layout-checked on load (not just the entry
   namespace): the source's (ns ...) must match the requested symbol, and a
   single-file extension's source must declare its own namespace."
  [ext-name artifact deps-resolver literal]
  (fn [ns-sym]
    (or (own-source ext-name artifact literal ns-sym)
        (when-let [entries (and deps-resolver (deps-resolver))]
          (some (fn [e] (dep-source e ns-sym)) entries))
        ;; A kmet.* name is left to the loader's share hook, never
        ;; re-evaluated from source: sharing vars by reference keeps
        ;; registries, protocols and atoms single. A loaded host-shared
        ;; clojure/babashka/bundled name is shared the same way; an
        ;; unloaded one may still resolve from source or a declared dep.
        (when-not (or (kmet-name? ns-sym)
                      (shareable-host-name? ns-sym))
          (or (resource-source ns-sym)
              (throw (ex-info
                      (str "Extension " ext-name " requires " ns-sym
                           " — not declared in deps.edn and not a babashka-bundled library")
                      {:extension ext-name :ns ns-sym})))))))

(defn- seed-context-classes!
  "Pre-register every bb-imports FQ name plus the runtime-classes (factory-made
   classes Class/forName cannot load) on CTX. Ordinary JDK classes resolve by
   name on both hosts, so this sweep makes the common System/File/Thread
   references first-try hits; anything else resolves lazily via
   eval-source-with-retry! / the load-fn path. Same call on both hosts."
  [ctx]
  (doseq [[short fq] bb-imports]
    (try-add-class-short! ctx short (str fq)))
  (doseq [^Class c @runtime-classes]
    (try
      (sci/add-class! ctx (symbol (.getName c)) c)
      (catch Throwable _ nil)))
  nil)

(defn load-themes-from-dir!
  "Apply THEME-DIR's theme files through the shared kmet.tui.theme library and
   return the themes that loaded. The theme store is an extension-ABI shared
   library — loaded on demand through requiring-resolve — and this
   namespace owns that call-time door, so
   plain app code (resource discovery in kmet.app.extensions.core) never
   requires kmet.tui.* at the ns level."
  [dir]
  ((requiring-resolve 'kmet.tui.theme/load-themes-from-dir) dir))

(defn unregister-theme!
  "Remove THEME from the shared theme store while NAME still holds it — the
   door for the teardown a contributed theme's owner records, so one owner's
   teardown cannot drop a later contributor's registration.
   Returns nil."
  [name theme]
  ((requiring-resolve 'kmet.tui.theme/unregister-theme!) name theme)
  nil)

;; ─── The shared base context (per-extension forks) ───────────────────────

(defn- reader-features
  "The reader-conditional features for SCI-evaluated extension and
   dependency sources: the HOST's own feature plus :clj. Jolt runs the SCI
   backend too (the declared :sci fallback), but a #?(:bb … :jolt …) branch
   must still select what the host selects natively — the features follow
   the host, not the backend."
  []
  (if (host/jolt?) #{:jolt :clj} #{:bb :clj}))

(defn- build-shared-context
  "The base SCI context every extension context forks from: the
   clojure.core file helpers SCI lacks, the bb imports and the runtime
   classes seeded. Host namespaces are not copied here; each fork installs
   a required host namespace on demand (share-host-namespace!)."
  []
  (let [ctx (sci/init {:namespaces {'clojure.core
                                    ;; slurp/spit/file-seq are absent from
                                    ;; SCI's builtin clojure.core — inject
                                    ;; the host fns so extensions can use them
                                    {'slurp (deref #'slurp)
                                     'spit (deref #'spit)
                                     'file-seq (deref #'file-seq)}}
                       :classes {:allow :all}
                       :imports bb-imports
                       :features (reader-features)})]
    (seed-context-classes! ctx)
    ctx))

(defonce ^:private shared-context-base
  ;; Built once; forks add their own environment deltas. Host namespaces are
  ;; shared per fork, never into this base.
  (delay (build-shared-context)))

(defn- shared-context
  "The base context every extension forks from (see build-shared-context)."
  []
  @shared-context-base)

(defn- missing-class-of
  "The class to register for an eval failure with message MSG, or nil.
   Three miss shapes: `Unable to resolve classname: fq.Name` (FQN —
   forName it directly); `Unable to resolve symbol: Short/method`
   (short-name static — resolve Short through bb-imports first); and
   `Unable to resolve symbol: fq.Name/member` (a dotted FQ qualifier in
   a class position such as instance? — forName the qualifier directly).
   Returns the FQ name or nil when the message is not a resolvable class
   miss."
  [msg]
  (or (second (re-find missing-classname-re (str msg)))
      (when-let [[_ qualifier] (re-find missing-symbol-re (str msg))]
        (if (str/includes? qualifier ".")
          qualifier
          (when-let [fq (get bb-imports (symbol qualifier))]
            (str fq))))))

(defn- eval-source-with-retry!
  "eval-string* SOURCE in CTX, registering lazily-missed classes until the
   source evaluates or a failure is not a resolvable class miss. SCI
   analyzes the whole source before evaluating, so one source can miss
   several classes in sequence (each retry surfaces the next); the loop
   caps at 100 registrations — past that the source is pathological and
   the last error propagates. Re-evaluation is safe: SCI keeps the
   partially-loaded namespaces in the context, so already-evaluated
   top-level forms re-evaluate idempotently (defs re-def, requires
   no-op). Tracked to avoid re-adding: each miss registers a new class,
   so the loop always makes progress."
  [ctx source]
  (loop [attempt 0]
    (let [result (try
                   (sci/eval-string* ctx source)
                   (catch Exception e e))]
      (if-not (instance? Throwable result)
        result
        (let [fq (missing-class-of (ex-message result))]
          (if (and fq (< attempt 100) (try-add-class! ctx fq))
            (recur (inc attempt))
            (throw result)))))))

(defn with-sci-io
  "Run THUNK with SCI's *out*/*err* bound to the host streams. babashka's
   SCI bundle binds them; on Jolt they start unbound, so extension code
   calling println/prn would fail (`.write` on an unbound var) — Jolt's
   :sci fallback binds them at the two boundaries SCI code runs behind:
   evaluation (eval-extension-source) and registered callbacks
   (loader-aware)."
  [thunk]
  #?(:jolt (sci/binding [sci/out *out* sci/err *err*] (thunk))
     :default (thunk)))

(defn- eval-extension-source
  "The loader's :eval-fn: evaluate one namespace SOURCE in its context —
   pre-register the classes the source references (the bb seed covers
   short names; this covers FQ ones appearing only in a callable
   position), eval with class-miss retry, then wrap failures with the
   source's display (entry and internal namespaces alike; an already
   wrapped nested failure is left alone)."
  [ctx {:keys [source file]}]
  (register-source-classes! ctx source)
  (try
    (with-sci-io #(eval-source-with-retry! ctx source))
    (catch Exception e
      (let [data (try (ex-data e) (catch Throwable _ nil))]
        (if (:extension-file data)
          (throw e)
          (throw (ex-info (str (ex-message e) " (" file ")")
                          (assoc data :extension-file file)
                          e)))))))

#?(:jolt
   (defn- materialize-single-file!
     "Write a single-file extension's SOURCE into a per-extension cache dir at
      the path its namespace names (dots as slashes, dashes munged) and answer
      that dir: the Jolt native reader is strict-layout, so a loose single file
      needs a home at its own path. Keyed by the source's content, so an
      edited extension re-materializes (see the key comment)."
     [ext-name ns-sym file source]
     ;; the key is the CONTENT, not the file name: several single-file probes
     ;; share a base name ("ext.clj") and, written in the same second, the same
     ;; mtime — a name+mtime key would serve one probe's source to another. A
     ;; changed source is a new key, so an edited extension re-materializes.
     (let [dir (str (fs/path (temp-root) "kmet-ext-src"
                             (str/replace
                              (str ext-name "-" (ns-path ns-sym) "-"
                                   (count source) "-" (hash source))
                              #"[^A-Za-z0-9._-]" "_")))
           target (str (fs/path dir (str (ns-path ns-sym) "."
                                         (or (fs/extension (str file)) "clj"))))]
       (fs/create-dirs (fs/parent target))
       ;; write-then-rename: the key IS the content, so a half-written file
       ;; left under a valid key would be read as that content by every later
       ;; load (and by a concurrent one in another process)
       (let [tmp (str target ".tmp")]
         (spit tmp source)
         (fs/move tmp target {:replace-existing true}))
       dir)))

(def ^:private own-source-extensions
  "Source suffixes an extension artifact may contain; .jolt is included so
   the Jolt layout check and the preload see it on every host."
  #{"clj" "cljc" "jolt" "bb"})

(defn- jar-source-entries
  "Source entries in JAR under PREFIX (empty for the whole artifact), limited
   to EXTS. DISPLAY-PREFIX prefixes the display path used in errors. The
   archive is opened once for the whole scan; each source is read from that
   handle instead of reopening the zip per entry."
  [jar prefix exts display-prefix]
  (with-open [zip (java.util.zip.ZipFile. (str jar))]
    (into []
          (keep (fn [^java.util.zip.ZipEntry e]
                  (let [name (str/replace (.getName e) "\\" "/")]
                    (when (and (not (.isDirectory e))
                               (entry-name-ok? name)
                               (str/starts-with? name prefix)
                               (contains? exts (fs/extension name)))
                      {:rel (subs name (count prefix))
                       :display (str display-prefix name)
                       :source (with-open [is (.getInputStream zip e)]
                                 (slurp is))}))))
          (enumeration-seq (.entries zip)))))

(defn- own-source-entries
  "The extension's own source files under ROOT (a directory or a jar
   archive): maps of {:rel path-below-root :display path-for-errors
   :source text} for every .clj/.cljc/.jolt/.bb entry the strict lookups
   in artifact-source would serve. Dep roots are deliberately not
   walked: they are external libraries."
  [root]
  (if (fs/directory? root)
    (for [f (->> (concat (fs/list-dir root) (fs/glob root "**/*"))
                 (filter fs/regular-file?)
                 distinct)
          ;; Slash-normalize the rel key: File/Path render with backslash on
          ;; Windows on both hosts now (jolt#1110 fixed the Jolt side),
          ;; while the loader's ns/resource names are "/"-spelled.
          :let [rel (str/replace
                     (str (fs/normalize (fs/relativize root (str f))))
                     "\\" "/")]
          :when (contains? own-source-extensions (fs/extension rel))]
      {:rel rel :display (str f) :source (slurp (str f))})
    (jar-source-entries root "" own-source-extensions (str root "!/"))))

(defn- jar-url-file
  "The archive file a jar: URL points into, or nil. Parse the URL spelling
   instead of calling JarURLConnection.getJarFileURL: babashka's native image
   does not allow that reflection call, which left a packaged resource-dir
   scan empty and its host requires un-preloaded."
  [url]
  (let [s (str url)
        sep (str/index-of s "!/")]
    (when (and (str/starts-with? s "jar:") sep)
      (try
        (io/file (java.net.URI. (subs s 4 sep)))
        (catch Exception _ nil)))))

(defn- resource-dir-entries
  "Own source entries for a resource-dir artifact PREFIX, from a classpath
   directory or jar entry. Returns {:rel :display :source} maps, or nil when
   the resource tree cannot be enumerated (an embedded host); the entry
   namespace still seeds the preload in that case."
  [prefix]
  (try
    (when-let [url (or (io/resource prefix)
                       (io/resource (str prefix "/extension.edn")))]
      (case (.getProtocol url)
        "file"
        (let [f (fs/path (str (io/file (.toURI url))))
              root (if (fs/directory? f) f (fs/parent f))]
          (own-source-entries root))
        "jar"
        (when-let [jar (jar-url-file url)]
          (jar-source-entries jar (str prefix "/")
                              own-source-extensions (str url "!/")))
        nil))
    (catch Throwable _ nil)))

(defn- extension-source-entries
  "Every own source the extension can load, plus whether the scan is
   complete: the literal map for a single file, the artifact tree for a
   dir/jar, the resource tree for a bundled artifact. A resource tree that
   cannot be enumerated still yields the entry namespace, but complete? is
   false so a failed kmet.* preload can be left to the loader instead of
   being mistaken for a missing host namespace."
  [artifact literal entry-ns]
  (cond
    literal
    {:entries (map (fn [[ns-sym {:keys [file source]}]]
                     {:rel (str ns-sym) :display file :source source})
                   literal)
     :complete? true}

    (= :resource-dir (:kind artifact))
    (if-let [entries (seq (resource-dir-entries (:prefix artifact)))]
      {:entries entries :complete? true}
      {:entries (when-let [entry (and entry-ns (artifact-source artifact entry-ns))]
                  [{:rel (str entry-ns) :display (:display entry) :source (:source entry)}])
       :complete? false})

    (= :resource-file (:kind artifact))
    {:entries (when-let [entry (and entry-ns (artifact-source artifact entry-ns))]
                [{:rel (str entry-ns) :display (:display entry) :source (:source entry)}])
     :complete? true}

    (:root artifact)
    {:entries (own-source-entries (:root artifact)) :complete? true}

    :else {:entries [] :complete? false}))

(defn- validate-source-layout!
  "Every own source's declared namespace must live at its strict ns path.
   The Jolt native reader cannot find a misplaced file (it never calls back
   into kmet), and the SCI path reports the same violation when it reads the
   requested namespace; checking the whole artifact up front gives both
   backends the same actionable load error."
  [ext-name entries]
  (doseq [{:keys [rel display source]} entries
          :let [ext (fs/extension rel)
                ns-form (ns-form-of-source source)]
          :when ns-form]
    (let [relative (subs rel 0 (- (count rel) (inc (count ext))))]
      (when-not (= relative (ns-path (second ns-form)))
        (throw (ex-info (str "Extension " ext-name " strict layout violation: "
                             display " declares " (second ns-form)
                             ", which the loader would look for at "
                             (ns-path (second ns-form)))
                        {:extension ext-name :ns (second ns-form)}))))))

(defn- preload-host-requires!
  "Require the host-shared namespaces an extension's own source files name,
   before its SCI context is built. Inside a babashka SCI evaluation the
   host registry is invisible and a host require would deadlock, so the
   extension's own ns forms are the dynamic list: every kmet.*, builtin,
   FFI and bundled require is loaded here, while declared third-party
   libraries stay on the deps/source path. Own internal namespaces are
   skipped. A kmet.* require that a complete scan knows is not an own
   namespace fails the extension load; an incomplete scan (an unenumerable
   resource tree) leaves it to the loader."
  [ext-name artifact literal entry-ns]
  (let [{:keys [entries complete?]} (extension-source-entries artifact literal entry-ns)
        _ (when (and complete? artifact (not= :resource-file (:kind artifact)))
            (validate-source-layout! ext-name entries))
        forms (keep #(ns-form-of-source (:source %)) entries)
        own (into #{} (keep second) forms)
        libs (distinct
              (mapcat #(mapcat (fn [key]
                                 (require-libspec-libs (ns-clause % key)))
                               [:require :require-macros :use])
                      forms))]
    (doseq [lib libs
            :when (and (not (contains? own lib))
                       (host-shared-name? (str lib)))]
      (try
        (require lib)
        (catch Throwable e
          ;; An incomplete scan cannot tell an extension-internal kmet.*
          ;; namespace from a missing host one; leave it to the loader. A
          ;; complete scan knows the difference, so a failed host require is
          ;; the extension's error.
          (when (and complete? (kmet-name? lib))
            (throw (ex-info (str "Extension " ext-name " requires " lib
                                 " — the host could not load it")
                            {:extension ext-name :ns lib}
                            e))))))))

(defn- create-sci-loader
  "The SCI backend's per-extension loader: a fork of the minimal base
   context carrying this extension's source provider, :load-fn, the host
   share-fn (share-host-namespace!) and, for artifact extensions, an
   artifact-scoped clojure.java.io/resource merged onto the fork. Host
   namespaces the extension's ns forms require were preloaded by
   preload-host-requires! and are shared by reference. Runs on babashka,
   the JVM and — for manifests declaring :sci without a native alternative
   — Jolt; the reader features follow the host (reader-features)."
  [ext artifact deps-resolver literal]
  ;; the extension's own resources shadow the host's inside the context: a
  ;; jar's entries and a declared dep's roots answer io/resource. The base
  ;; context carries the host lookup; the per-extension fn is merged per
  ;; namespace (sci/merge-opts), leaving the base and sibling forks alone.
  (let [ext-name (:name ext)
        resource-fn (when artifact
                      (extension-resource-fn
                       artifact
                       (when (jar-artifact? artifact) (jar-namespaces (:root artifact)))
                       deps-resolver
                       (:jar-files ext)))]
    (loader-sci/sci-loader
     {:id (str "ext:" ext-name)
      :sources (make-source-fn ext-name artifact deps-resolver literal)
      :share-fn share-host-namespace!
      :base (shared-context)
      :namespaces (when resource-fn
                    ;; the full host intern map plus the artifact-scoped
                    ;; resource lookup: a bare {:resource …} map would make
                    ;; SCI treat clojure.java.io as loaded and hide io/file
                    {'clojure.java.io
                     (assoc (shared-var-map 'clojure.java.io)
                            'resource resource-fn)})
      :sci-opts {:classes {:allow :all}
                 :imports bb-imports
                 :features (reader-features)}
      :eval-fn eval-extension-source})))

#?(:jolt
   (defn- create-jolt-loader
     "The native backend's per-extension loader: own sources from a directory
      root, a jar, an embedded directory root, or an exact embedded source
      mapping for a single file; plus the dep roots (jars load in place). The
      host view admits the host-shared families (kmet.* on demand, builtins,
      FFI and bundled ports); anything else stays on the extension's own
      roots/deps, so a declared third-party version is not shadowed. Own
      filesystem sources are validated up front because the native reader never
      calls back into kmet; bundled embedded artifacts are gated by bb
      check-bundled-extensions."
     [ext-name artifact deps-resolver literal]
     (let [native (:native artifact)
           mapped-file? (and native (= :resource-file (:kind artifact)))
           embedded? (boolean native)
           dep-roots (vec (when deps-resolver (deps-resolver)))
           root (cond
                  mapped-file? nil
                  embedded? native
                  artifact (:root artifact)
                  :else (let [[ns-sym {:keys [file source]}] (first literal)]
                          (materialize-single-file! ext-name ns-sym file source)))
           roots (into (if root [root] []) dep-roots)
           sources (when mapped-file?
                     {(str (:entry-ns artifact)) (:path artifact)})]
       (loader-jolt/classpath
        roots
        {:id (str "ext:" ext-name)
         :sources sources
         :parent (loader-jolt/host-view
                  (loader-jolt/root)
                  #{}
                  {:allow-loader? true
                   :also host-shared-name?})}))))

(defn host-loader-preference
  "Loader backends available on this host, most preferred first: Jolt has
   the native loader and falls back to SCI; babashka (and the JVM) has only
   the SCI backend."
  []
  (if (host/jolt?) [:jolt :sci] [:sci]))

(defn select-loader-kind
  "The backend to load an extension declaring DECLARED-LOADERS, or nil when
   this host offers none of them. The host's preference order decides (Jolt
   prefers its native loader over the SCI fallback), never the manifest's
   order — :loader is a compatibility set, not a ranking."
  [declared-loaders]
  (let [declared (set declared-loaders)]
    (first (filter declared (host-loader-preference)))))

(defn resource-kind?
  "True for the bundled resource artifact kinds — a built artifact's view
   of a directory/file extension."
  [kind]
  (contains? #{:resource-dir :resource-file} kind))

(defn forced-loader-kind
  "The loader-kind a bundled resource artifact must use, or nil when the
   manifest declares none. A resource descriptor carrying :native prefers
   Jolt's native loader — embedded roots are part of the Jolt floor
   (jolt/README.md) — and any descriptor without a native root, or a
   manifest that does not declare :jolt, falls back to the required :sci
   backend."
  [{:keys [kind artifact]} declared-loaders]
  (when (resource-kind? kind)
    (let [native #?(:jolt (if (:native artifact) :jolt :sci)
                    :default :sci)]
      (first (filter #(contains? (set declared-loaders) %)
                     [native :sci])))))

(defn create-loader
  "Build the isolated loader for one extension on the selected backend
   (LOADER-KIND :sci/:jolt — see select-loader-kind). Both backends share one
   access policy: every loaded host namespace resolves by reference, with no
   allow/deny list and no fixed app list. The extension's own ns forms name
   the host-shared namespaces to preload (preload-host-requires!); they
   differ in the mechanism — a source provider plus a require-time share hook
   under SCI, the host view as a dynamic delegate under the native Jolt
   loader — and in the extension sources and dep closure each serves."
  [loader-kind ext artifact deps-resolver literal]
  (let [entry-ns (or (:entry-ns ext)
                     (some-> (:plugin ext) namespace symbol)
                     (first (keys literal)))]
    (preload-host-requires! (:name ext) artifact literal entry-ns))
  #?(:jolt
     (case loader-kind
       :jolt (create-jolt-loader (:name ext) artifact deps-resolver literal)
       :sci (create-sci-loader ext artifact deps-resolver literal))
     :default
     (create-sci-loader ext artifact deps-resolver literal)))

(defn release-loader!
  "Unload L, then restore the host namespaces a native context evicted.
   Only the :jolt backend records evictions; the SCI backend is a no-op.
   Callers still own the jars the loader served."
  [l loader-kind]
  (try
    (loader/unload! l)
    (finally
      #?(:jolt (when (= :jolt loader-kind)
                 (loader-jolt/restore-evicted! l))
         :default nil))))

(defn var-source?
  "Is X a plugin var source: a host var, or a SCI backend var cell read
   inside an extension's own context. babashka's `var?` answers true for both;
   the JVM's only for the host kind, so callers use this instead."
  [x]
  (or (var? x) (instance? sci.lang.Var x)))

