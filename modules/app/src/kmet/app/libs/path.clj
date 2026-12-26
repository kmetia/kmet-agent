(ns kmet.app.libs.path
  "Shared helpers for filesystem exploration used by opt-in search tools."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]))

(def ^:private max-traverse-files
  "Traversal cap shared with the retired builtin (10k files)."
  10000)

(defn safe-file-seq
  "Like file-seq with symlink-cycle protection, a max-files cap and `.git`
   skipped — a repo's object store is never source-search material."
  [dir-path]
  (let [visited (atom #{})]
    (take max-traverse-files
          (filter fs/regular-file?
                  (tree-seq
                   (fn [f]
                     (and (fs/directory? f)
                          (not= ".git" (fs/file-name f))
                          (let [cp (fs/canonicalize f)]
                            (when-not (contains? @visited cp)
                              (swap! visited conj cp)
                              true))))
                   (fn [d] (fs/list-dir d))
                   (fs/file dir-path))))))

(defn resolve-tool-path-ctx
  "Resolve PATH against the runtime working directory carried in tool CTX.
   Absolute paths pass through; missing ctx or :cwd falls back to the
   process cwd."
  [ctx path]
  (let [p (str (or path "."))]
    (if (fs/absolute? p)
      p
      (str (fs/normalize
            (fs/path (or (:cwd ctx) (System/getProperty "user.dir")) p))))))

(defn home-relative
  "PATH with the user's home directory folded to `~` (the display form tool
   output and pickers use). Only an absolute string inside home folds — a
   relative path, a blank value, a non-string or a sibling whose name merely
   starts with the home string passes through unchanged. The folded part is
   `/`-separated on every platform, and home itself renders as `~`."
  [path]
  (if-not (and (string? path) (not (str/blank? path)) (fs/absolute? path))
    path
    (let [home (fs/absolutize (str (fs/home)))
          abs (fs/absolutize path)]
      (if (or (= abs home) (fs/starts-with? abs home))
        (let [rel (str/replace (str (fs/relativize home abs))
                               fs/file-separator "/")]
          (if (empty? rel) "~" (str "~/" rel)))
        path))))

(defn display-path
  "A path for a tool result line: relative to CWD when inside it, `~/...` under
   home, else absolute. Separators are `/` on every platform."
  [cwd file]
  (let [file (fs/normalize (fs/absolutize file))
        cwd (fs/normalize (fs/absolutize cwd))]
    (if (fs/starts-with? file cwd)
      (let [rel (str/replace (str (fs/relativize cwd file))
                             fs/file-separator "/")]
        (if (str/blank? rel) "." rel))
      (home-relative (str file)))))

(defn parse-path-argument
  "Pi: getPathCommandArgument — strip surrounding quotes, else take the
   first whitespace-delimited token. Returns nil when there is no argument —
   a quoted but empty argument counts as none, so /export falls back to its
   default path and /import to its usage line. Shared by /export and /import."
  [args]
  (let [args (str/trim args)]
    (when (seq args)
      (let [first-char (first args)
            token (if (contains? #{\" \'} first-char)
                    (when-let [end (str/index-of args first-char 1)]
                      (subs args 1 end))
                    (let [ws (str/index-of args " ")]
                      (if ws (subs args 0 ws) args)))]
        (when (seq (str/trim (str token))) token)))))

(defn resolve-folder
  "Resolve a /new folder argument ARG against BASE: nil or blank returns
   BASE, a leading ~ expands to home, and a relative path joins BASE. The
   result is an absolute, normalized directory string."
  [base arg]
  (let [base (str base)
        arg (some-> arg str str/trim)
        path (if (str/blank? arg)
               base
               (let [expanded (fs/expand-home arg)]
                 (if (fs/absolute? expanded)
                   (str expanded)
                   (str (fs/path base expanded)))))]
    (str (fs/normalize (fs/absolutize path)))))

(defn- folder-completion-parts
  "Parse a folder argument PREFIX into its quoted flag, typed directory prefix
   and remaining directory-name prefix."
  [prefix]
  (let [prefix (or prefix "")
        quoted? (str/starts-with? prefix "\"")
        raw (if quoted? (subs prefix 1) prefix)
        raw (if (fs/windows?) (str/replace raw "\\" "/") raw)
        raw (if (= raw "~") "~/" raw)
        slash (str/last-index-of raw "/")
        dir-part (if slash (subs raw 0 (inc slash)) "")
        name-prefix (if slash (subs raw (inc slash)) raw)]
    {:quoted? quoted?
     :dir-part dir-part
     :name-prefix name-prefix}))

(defn folder-completion-dir
  "The directory a folder argument PREFIX searches, resolved against BASE."
  [base prefix]
  (resolve-folder base (:dir-part (folder-completion-parts prefix))))

(defn folder-completions
  "Autocomplete items for a folder argument typed as PREFIX, resolving
   relative paths against BASE. Lists only directories, with a trailing / on
   the value and label; ~/, absolute, ./, and ../ forms keep their typed
   prefix, and a value containing whitespace is quoted. Returns nil when no
   directory matches."
  [base prefix]
  (let [{:keys [quoted? dir-part name-prefix]} (folder-completion-parts prefix)
        search-dir (resolve-folder (str base) dir-part)
        entries (try (fs/list-dir search-dir)
                     (catch Exception _ nil))
        lower-prefix (str/lower-case name-prefix)
        items (->> entries
                   (filter fs/directory?)
                   (map fs/file-name)
                   (filter #(str/starts-with? (str/lower-case %) lower-prefix))
                   (sort-by str/lower-case)
                   (mapv (fn [name]
                           (let [path (str dir-part name "/")
                                 value (if (or quoted? (str/includes? path " "))
                                         (str "\"" path "\"")
                                         path)]
                             {:value value :label (str name "/")}))))]
    (when (seq items) items)))

