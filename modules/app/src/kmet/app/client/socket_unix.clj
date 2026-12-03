(ns kmet.app.client.socket-unix
  "The unix-domain transport for the protocol client.

   This lives in its own namespace because loading it is the capability check:
   the NIO unix API is not on every host kmet runs on, and the client resolves
   this namespace only when a caller asks for a unix socket. The contract is
   the client's transport shape: `:in`, `:out` and `:close!`, the same map a
   TCP connection yields."
  (:require [clojure.java.io :as io])
  (:import [java.net StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio.channels Channels SocketChannel]))

(defn available?
  "This host can open a unix-domain socket: the NIO classes resolve now, not
   only at the first member call."
  []
  (try
    (Class/forName "java.net.UnixDomainSocketAddress")
    (Class/forName "java.nio.channels.SocketChannel")
    true
    (catch Throwable _ false)))

(defn connect
  "A connection to the unix-domain socket at PATH."
  [path]
  (let [channel (SocketChannel/open StandardProtocolFamily/UNIX)]
    (.connect channel (UnixDomainSocketAddress/of (str path)))
    {:in (io/reader (Channels/newInputStream channel))
     :out (io/writer (Channels/newOutputStream channel))
     :close! (fn [] (try (.close channel) (catch Throwable _)))}))
