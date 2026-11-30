(ns kmet.host.fs
  "Durable file writes for the app's state files: in-place UTF-8 writes and
   an atomic publish (temp file + rename), both retried briefly against
   Windows real-time AV, which opens a freshly written file to inspect it
   and holds its rename and delete until the scan ends.

   Why not spit? A publish needs its own rename: `publish!` writes a sibling
   temp and renames it over the target, while Jolt's spit (v0.8.24) and
   babashka's write the target in place. Using spit for the temp would add
   nothing to the byte-stream writer here, which writes explicit UTF-8
   rather than the host's default charset.

   The retry is kmet's own: it renames with fs/move
   (java.nio.file.Files/move on Jolt), which Jolt's own write paths do not
   cover. A rename landing while the AV handle is open fails with
   \"permission denied\" even though nothing is wrong with the paths — and
   the failed temp cannot be cleaned up either, the scanner holds it. Both
   publish steps are therefore retried on a short ladder before the write
   is allowed to fail. Publishing over an existing file copies its POSIX
   permissions onto the temp first, so an atomic replace does not loosen them.

   This namespace also owns the directory lock used by the EDN/config stores
   around read-modify-write and text-surgery persistence."
  (:require [clojure.java.io :as io]
            [babashka.fs :as fs]))

;; ─── File locking ──────────────────────────────────────────────────────────

(def ^:private lock-stale-ms 10000)
(def ^:private lock-acquire-attempts 50)
(def ^:private lock-acquire-delay-ms 20)

(defn- acquire-lock!
  [lock-path]
  (loop [attempt 1]
    (cond
      (try (fs/create-dir lock-path) true (catch Exception _ false)) :ok
      ;; Stale lock (mtime older than LOCK-STALE-MS): break it and retry —
      ;; the attempt counter MUST advance, or a single failed delete-tree
      ;; would loop forever on the calling thread (a frozen app with no
      ;; crash log; e.g. a lock dir left by a force-killed run that cannot
      ;; be deleted). Bounded either way below.
      (and (< attempt lock-acquire-attempts)
           (try (> (- (System/currentTimeMillis) (.toMillis (fs/last-modified-time lock-path)))
                   lock-stale-ms)
                (catch Exception _ false)))
      (do (fs/delete-tree lock-path)
          (Thread/sleep lock-acquire-delay-ms)
          (recur (inc attempt)))
      (< attempt lock-acquire-attempts)
      (do (Thread/sleep lock-acquire-delay-ms) (recur (inc attempt)))
      :else (throw (ex-info "Timed out acquiring file lock"
                            {:type :file-lock-timeout :path lock-path})))))

(defn with-file-lock
  "Run F with the lock at LOCK-PATH held (directory lock; stale locks older
   than 10s are broken)."
  [lock-path f]
  (acquire-lock! lock-path)
  (try (f)
       (finally (fs/delete-tree lock-path))))

(def ^:private write-retry-delays-ms
  "Backoff before each retried write (5 retries, ~0.8s in total): long
   enough for a scanner to release a small file, short enough that a real
   permission problem still surfaces promptly."
  [25 50 100 200 400])

(defn- retry-write!
  "Run F, retrying while it throws and delays remain from DELAYS (default
   write-retry-delays-ms). A returned value is final; when the delays run
   out the last failure is rethrown."
  ([f] (retry-write! f write-retry-delays-ms))
  ([f delays]
   (loop [delays delays]
     (let [err (try (f) nil (catch Exception e e))]
       (cond
         (nil? err) nil
         (seq delays) (do (Thread/sleep (first delays))
                          (recur (rest delays)))
         :else (throw err))))))

(defn- write-string!
  "Write TEXT to FILE as UTF-8, replacing its contents in place."
  [file text]
  (with-open [os (io/output-stream file)]
    (.write os (.getBytes text "UTF-8"))))

(defn append-line!
  "Append LINE to FILE as UTF-8 (FILE must exist). A failed attempt is
   retried only when it left FILE unchanged — a transient lock fails at open
   with nothing written, while a partial write (disk full) is left to the
   caller's crash repair rather than risking a duplicated line."
  [file line]
  (let [bytes (.getBytes line "UTF-8")]
    (loop [delays write-retry-delays-ms]
      (let [before (fs/size file)
            err (try (with-open [os (io/output-stream file :append true)]
                       (.write os bytes))
                     nil
                     (catch Exception e e))]
        (cond
          (nil? err) nil
          (not (and (seq delays) (= before (fs/size file)))) (throw err)
          :else (do (Thread/sleep (first delays))
                    (recur (rest delays))))))))

(defn- preserve-permissions!
  "Copy FILE's existing POSIX permissions onto TMP, best-effort. A missing
   FILE or a host without POSIX permissions leaves the temp alone."
  [file tmp]
  (try
    (when (fs/exists? file)
      (fs/set-posix-file-permissions tmp (fs/posix-file-permissions file)))
    (catch Exception _ nil)))

(defn publish!
  "Publish CONTENT to FILE atomically: create FILE's parent directories,
   write a sibling temp file, then rename it over FILE (pi: temp-file
   publication), retrying the transient refusals (see the ns docstring).
   An existing FILE's POSIX permissions are copied to the temp before the
   rename. OPTS:
     :prepare — (fn [tmp]) run with the temp path after the temp write and
                the permission copy, before the rename, for fixups on the
                final bytes (e.g. 0600 perms). Its throw is not retried.
   Returns nil."
  ([file content] (publish! file content nil))
  ([file content {:keys [prepare]}]
   (when-let [parent (fs/parent file)]
     (fs/create-dirs parent))
   (let [tmp (str file ".tmp")]
     (retry-write! #(write-string! tmp content))
     (preserve-permissions! file tmp)
     (when prepare (prepare tmp))
     (retry-write! #(fs/move tmp file {:replace-existing true})))
   nil))
