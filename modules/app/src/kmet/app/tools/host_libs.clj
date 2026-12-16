(ns kmet.app.tools.host-libs
  "Host-bundled libraries the script sandbox copies when the host can require
   them, plus the host requires that must run before the sandbox base is built."
  (:require [clojure.string :as str]
            [kmet.app.debug :as debug]
            [kmet.app.libs.host :as host]))

(def roots
  "Libraries the host itself bundles for scripts and the sandbox copies when
   it can require them: cheshire/jsonista ship with babashka or Jolt, and
   clojure.core.reducers ships with Clojure and Jolt. Requiring is best-effort;
   a host that lacks one simply omits it from the surface."
  ["cheshire" "jsonista"])

(defn bundled?
  "Is namespace N one of the host-bundled libraries the sandbox may copy?"
  [n]
  (boolean (some #(str/starts-with? n (str % ".")) roots)))

(defn require-host-namespaces!
  "Host-require before value-sharing: babashka preloads babashka.fs/process,
   Jolt does not; on both non-JVM hosts the common script namespaces (cli,
   tasks) are required too, so the copy sees them. kmet.app.extensions.libs is
   the fixed bundled extension set (its requires are the enumeration), loaded
   here so the copy sees it. clojure.data.json is loaded for the json alias.
   Host-bundled libraries are best-effort: a host that lacks one omits it."
  []
  (require 'babashka.fs)
  (require 'babashka.process)
  ;; the common babashka script namespaces; Jolt vendors them, the JVM host
  ;; does not ship them (its :dev classpath has fs/process only).
  (when-not (host/jvm?)
    (require 'babashka.cli)
    (require 'babashka.tasks))
  (require 'kmet.app.extensions.libs)
  (require 'clojure.data.json)
  (doseq [n '[clojure.core.reducers cheshire.core jsonista.core]]
    (try (require n)
         (catch Throwable t
           (debug/log "host library not available: " n " (" (ex-message t) ")"))))
  nil)
