(ns kmet.app.modes.server-unix
  "The unix-domain transport for `kmet.app.modes.server`.

   This lives in its own namespace because **loading it is the capability
   check**. `java.net.UnixDomainSocketAddress` and the NIO channel API are not
   on every host kmet runs on — a Jolt build before 0.8.32 has neither — so the
   server resolves this namespace only when it is about to open a unix socket
   and falls back to TCP loopback when the load fails. A static require would
   take the whole mode row down on the hosts that cannot serve one.

   The contract is the server's transport shape, so the rest of the row never
   learns which kind of socket it is talking to: `:accept` yields the client's
   `{:in :out :close!}` — the same map a TCP client socket yields — and
   `:close!` ends the listener and unlinks the path."
  (:require [babashka.fs :as fs]
            [clojure.java.io :as io])
  (:import [java.net StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio.channels Channels ServerSocketChannel]))

(defn available?
  "This host can open a unix-domain socket: the NIO classes resolve *now*, not
   only at the first member call. The probe is a `Class/forName` and not the
   namespace load, because a host may accept the import and fail on first use —
   Jolt loads this file with the imports unresolved, so loading it proves
   nothing."
  []
  (try
    (Class/forName "java.net.UnixDomainSocketAddress")
    (Class/forName "java.nio.channels.ServerSocketChannel")
    true
    (catch Throwable _ false)))

(defn open
  "A transport listening on the unix-domain socket at PATH.

   The path is absolutized, its parent directories are created, and a file
   already at it is removed before binding: a socket left behind by a crashed
   server must not make the next one refuse to start. A *regular* file at the
   path is refused by name instead — `--socket` must never delete somebody's
   file because they named it. While the listener is open an accept failure
   throws; after close, accept answers nil. `:socket` is the path it bound
   (the `:listening` record announces it), and `:port` is absent — there is no
   port to announce. The bound socket is chmod'd owner-only (`rw-------`):
   possession of the path never grants another user the right to connect
   without the process token."
  [path]
  (let [path (str (fs/absolutize path))
        _ (when-let [parent (fs/parent path)] (fs/create-dirs parent))
        _ (when (fs/regular-file? path)
            (throw (ex-info (str "refusing to replace a regular file with a unix socket: " path)
                            {:type :kmet.app/socket-path-occupied :path path})))
        _ (fs/delete-if-exists path)
        server (ServerSocketChannel/open StandardProtocolFamily/UNIX)
        closed? (atom false)]
    (.bind server (UnixDomainSocketAddress/of path))
    (fs/set-posix-file-permissions path "rw-------")
    {:kind :unix
     :socket path
     :closed? (fn [] @closed?)
     :accept (fn []
               (try
                 (when-let [peer (.accept server)]
                   {:in (io/reader (Channels/newInputStream peer))
                    :out (io/writer (Channels/newOutputStream peer))
                    :close! (fn [] (try (.close peer) (catch Exception _)))})
                 (catch Exception e
                   (if @closed? nil (throw e)))))
     :close! (fn []
               (reset! closed? true)
               (try (.close server) (catch Exception _))
               (fs/delete-if-exists path))}))
