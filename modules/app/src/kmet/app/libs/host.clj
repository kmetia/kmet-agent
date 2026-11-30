(ns kmet.app.libs.host
  "Which runtime hosts this kmet process, plus the portable runtime predicates
   that paper over host differences.

   kmet runs on babashka, on Jolt, and on the Clojure JVM (`bb
   start-jvm`): Jolt defines the clojure.core/*jolt-version* var and
   babashka sets the babashka.version system property; a process with
   neither marker is the JVM.
   UI surfaces that name or badge the host (the welcome header logo, the
   footer's К mark) share this one detection instead of repeating it, and
   platform-specific branches (the terminal backend pick, app seams) share
   windows?. finite? is the same kind of shim: Double/isFinite is unshimmed
   on Jolt, so the isNaN/isInfinite statics compose it portably. stdout-tty?
   asks System/console on every host; Jolt answers it like the JVM on POSIX
   from v0.8.28, and on Windows once jolt#1967 is in the running build."
  (:require [babashka.fs :as fs]))

(defn jolt?
  "True on the Jolt host: jolt defines clojure.core/*jolt-version*;
   babashka does not."
  []
  (boolean (find-var 'clojure.core/*jolt-version*)))

(defn babashka?
  "True on the Babashka host: bb sets the \"babashka.version\" system
   property; the JVM does not, and Jolt defines *jolt-version* instead."
  []
  (some? (System/getProperty "babashka.version")))

(defn jvm?
  "True on the Clojure JVM host — neither Babashka nor Jolt (`bb start-jvm`
   runs the app there)."
  []
  (and (not (jolt?)) (not (babashka?))))

(defn windows?
  "True when the OS is Windows — the predicate the tree's platform branches
   share (babashka.fs/windows?, which answers from `os.name` on both hosts).
   macOS/Linux/Android are the false case, so a Unix-only branch can test
   `(not (windows?))`."
  []
  (fs/windows?))

(defn stdout-tty?
  "True when standard output is attached to a terminal (pi:
   process.stdout.isTTY) — the condition behind the exit resume hint, so a
   redirected stdout never collects it. Every host answers from
   System/console, which is non-nil exactly when stdin and stdout are
   attached; Jolt has matched the JVM on POSIX since v0.8.28 and on Windows
   once jolt#1967 is in the running build. A Jolt build without that fix
   answers false on Windows."
  []
  (some? (System/console)))

(defn runtime-name
  "Name of the hosting runtime: \"jolt\", \"babashka\", or \"clojure\" (the
   JVM host that `bb start-jvm` starts)."
  []
  (cond
    (jolt?) "jolt"
    (babashka?) "babashka"
    :else "clojure"))

(defn mark
  "Single-letter runtime mark for compact UI badges (the footer's Кб/Кј/Кц):
   the Cyrillic transliteration of the runtime name's initial — \"б\" on
   babashka, \"ј\" on Jolt, \"ц\" on the Clojure JVM — so the badge stays
   pure Cyrillic beside the footer's К."
  []
  (cond
    (jolt?) "ј"
    (babashka?) "б"
    :else "ц"))

(defn finite?
  "True when V is a finite number (portable replacement for
   Double/isFinite — composes the isNaN/isInfinite statics)."
  [v]
  (and (number? v)
       (let [d (double v)]
         (not (or (Double/isNaN d) (Double/isInfinite d))))))

