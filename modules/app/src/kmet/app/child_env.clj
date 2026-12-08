(ns kmet.app.child-env
  "Environment additions every child process of the app must merge.

   The entries today are the --agent-dir directory (a nested kmet must see the
   flag's profile) and the OSC 7577 token removal: the terminal authenticates
   the parent's resume report with that token, and a child that kept it could
   replace the command (or register one that later runs with the user's
   rights). A nil value removes the variable (babashka.process semantics).")

(def ^:private token-env "OSC7577_TOKEN")

(defonce ^:private extra-env (atom {}))

(defn set-extra!
  "Replace the environment fragment child processes merge. nil/{} clears it."
  [env]
  (reset! extra-env (or env {}))
  nil)

(defn extra
  "The environment fragment to merge into a child's :env."
  []
  @extra-env)

(defn set-entry!
  "Set one environment entry; a nil value removes that variable from the child."
  [k v]
  (swap! extra-env assoc k v)
  nil)

(defn remove-entry!
  "Stop carrying K in the child environment fragment."
  [k]
  (swap! extra-env dissoc k)
  nil)

(defn token
  "The terminal's OSC 7577 token, or nil."
  []
  (some-> (System/getenv token-env) not-empty))

(defn take-token!
  "Read the terminal's OSC 7577 token (or TOKEN in tests), mark it for removal
   from child environments, and return it. Called once by the process entry
   before any child can start."
  ([] (take-token! (token)))
  ([t]
   (if t
     (set-entry! token-env nil)
     (remove-entry! token-env))
   t))

(defn merge-opts
  "Merge the fragment into a babashka.process options map, keeping a caller's
   :env and letting the fragment win (the token removal must not be
   overridden)."
  [opts]
  (let [env (extra)]
    (if (seq env)
      (update opts :env #(merge % env))
      opts)))
