(ns kmet.app.jolt-compat
  "Jolt compatibility that must load before `sci.core`.

   The pinned SCI branch (`host-protocols-via-metadata`) calls
   `clojure.core/find-protocol-method` while loading
   `sci.impl.host-protocols`. Jolt lacks that var; it dispatches protocol
   methods through `clojure.core/protocol-dispatch`. `install!` interns a
   `find-protocol-method` shim on Jolt so the SCI namespace analyzes, and is
   a no-op on babashka (which uses its bundled SCI) and the JVM (which has
   the var). Every kmet namespace that requires `sci.core` requires this
   namespace first."
  (:require [kmet.app.libs.host :as host]))

(defn install!
  "Install the Jolt `clojure.core/find-protocol-method` shim. Idempotent and
   a no-op on hosts that already have it. Returns true when it installed the
   shim, else nil."
  []
  (when (and (host/jolt?)
             (nil? (find-var 'clojure.core/find-protocol-method)))
    (let [dispatch (resolve 'clojure.core/protocol-dispatch)]
      (intern 'clojure.core
              'find-protocol-method
              (fn [protocol method-key _x]
                (fn [this & args]
                  (dispatch (str (:name protocol)) (name method-key) this args)))))
    true))

(install!)
