(ns kmet.app.tools.host-classes
  "The host class table the script sandbox resolves: babashka's whole table,
   Jolt's modeled classes, and the JVM's explicit java.lang/java.io/java.util
   subset."
  (:require [kmet.app.debug :as debug]
            [kmet.app.libs.host :as host]))

(def ^:private sandbox-class-names
  "The JVM sandbox's explicit class surface: the java.lang core a script
   expects, the java.io/java.util types the tool's contract names, and
   nothing else. bb gets the whole host table (babashka.classes/all-classes),
   Jolt its modeled classes (jolt.host/all-classes), and the JVM has no such
   enumeration — SCI's own JVM defaults resolve only java.lang.Exception, so
   the JVM gets this list. Extend it when a script needs a new JDK type."
  '[java.lang.System java.lang.Thread java.lang.Runtime java.lang.Math
    java.lang.Object java.lang.String java.lang.StringBuilder
    java.lang.Character java.lang.Boolean java.lang.Byte java.lang.Short
    java.lang.Integer java.lang.Long java.lang.Float java.lang.Double
    java.lang.Number java.lang.CharSequence java.lang.Comparable
    java.lang.Iterable java.lang.Class java.lang.Enum java.lang.Cloneable
    java.lang.Throwable java.lang.Exception java.lang.RuntimeException
    java.lang.IllegalArgumentException java.lang.IllegalStateException
    java.lang.NumberFormatException java.lang.UnsupportedOperationException
    java.lang.IndexOutOfBoundsException java.lang.StackTraceElement
    java.io.File java.io.IOException java.io.Reader java.io.Writer
    java.io.InputStream java.io.OutputStream java.io.BufferedReader
    java.io.BufferedWriter java.io.StringReader java.io.StringWriter
    java.util.Date java.util.UUID java.util.List java.util.Map java.util.Set
    java.util.ArrayList java.util.HashMap java.util.HashSet java.util.Collections])

(defn- class-map-entries
  "The full- and simple-name entries for C, or nil when C cannot be named."
  [c]
  (try
    [[(symbol (.getName c)) c]
     [(symbol (.getSimpleName c)) c]]
    (catch Throwable t
      (debug/log "host class table: cannot name " c ": " t)
      nil)))

(defn host-class-map
  "symbol → Class under both its full and simple name, so
   System/Thread/java.io.*/Throwable/… resolve as in a babashka script. bb
   answers its whole class table, Jolt its modeled classes and the JVM the
   explicit java.lang/java.io/java.util subset."
  []
  (into {}
        (mapcat class-map-entries
                (cond
                  (host/jolt?) ((requiring-resolve 'jolt.host/all-classes))
                  (host/jvm?) (keep resolve sandbox-class-names)
                  :else (try
                          (let [all-classes (deref (requiring-resolve 'babashka.classes/all-classes))]
                            (all-classes))
                          (catch Throwable t
                            (debug/log "host class table unavailable: " t)
                            nil))))))

(defn class-surface
  "How much of the host's Java class table the sandbox resolves: :full
   (babashka's whole table, Jolt's modeled classes) or :subset (the JVM's
   explicit java.lang/io/util list)."
  []
  (if (host/jvm?) :subset :full))
