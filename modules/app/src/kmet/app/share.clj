(ns kmet.app.share
  "Hub-side /share support: check the GitHub CLI and create a secret gist from
   the session's rendered HTML export. Runs in the hub process so an attached
   client's share reads the hub environment, not its own temp directory or gh."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [kmet.app.child-env :as child-env]
            [kmet.host.process :as process]))

(defn- kill-process!
  [p]
  (when-let [pid (try (-> p :proc .pid) (catch Exception _ nil))]
    (process/kill-process-tree! pid)))

(defn- run-gh
  "Run `gh ARGS` with the hub child environment, bounded by TIMEOUT-MS.
   Returns {:timeout? true} or {:timeout? false :exit n :out s :err s}."
  [args timeout-ms]
  (let [p (proc/process (into ["gh"] args)
                        {:out :string :err :string
                         :in (fs/file (if process/windows-os? "NUL" "/dev/null"))
                         :env (child-env/extra)})
        r (deref p timeout-ms ::timeout)]
    (if (= r ::timeout)
      (do (kill-process! p) {:timeout? true})
      (assoc (select-keys r [:exit :out :err]) :timeout? false))))

(defn gh-auth-status
  "The GitHub CLI auth state: :ok, :not-logged-in, :not-installed or
   :timed-out (pi: handleShareCommand)."
  []
  (try
    (let [{:keys [timeout? exit]} (run-gh ["auth" "status"] 10000)]
      (cond
        timeout? :timed-out
        (zero? (or exit 1)) :ok
        :else :not-logged-in))
    (catch Exception _ :not-installed)))

(defn- create-gist!
  "Write HTML to a hub temp file and create a secret gist; returns {:url}
   or {:error}."
  [html]
  (let [tmp-dir (or (System/getenv "TMPDIR")
                    (System/getProperty "java.io.tmpdir"))
        tmp (fs/create-temp-file {:prefix "kmet-share-" :suffix ".html"
                                  :dir tmp-dir})]
    (try
      (spit (str tmp) html :encoding "UTF-8")
      (let [{:keys [timeout? exit out err]}
            (run-gh ["gist" "create" "--public=false" (str tmp)] 60000)]
        (cond
          timeout? {:error "Gist creation timed out."}
          (zero? (or exit 1)) {:url (str/trim out)}
          :else {:error (str/trim err)}))
      (finally (fs/delete-if-exists tmp)))))

(defn share-html!
  "Share HTML as a secret gist from the hub: returns {:url} on success, or
   {:status :not-installed|:not-logged-in|:timed-out} / {:error msg}."
  [html]
  (case (gh-auth-status)
    :not-installed {:status :not-installed}
    :not-logged-in {:status :not-logged-in}
    :timed-out {:status :timed-out}
    :ok (create-gist! html)))
