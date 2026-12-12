;; ---------------------------------------------------------
;; o11ylite.test-helpers.fake-webhook
;;
;; Ephemeral Alertmanager-compatible webhook receiver for integration tests.
;; Uses JDK's built-in HttpServer (zero dependencies). Records every POSTed
;; body, parsed, in arrival order.
;; ---------------------------------------------------------

(ns o11ylite.test-helpers.fake-webhook
  (:require
    [jsonista.core :as json])
  (:import
    [com.sun.net.httpserver HttpHandler HttpServer]
    [java.net InetSocketAddress]
    [java.util.concurrent Executors]))

;; ---------------------------------------------------------
;; HTTP Handler

(defn- -create-handler
  [received]
  (reify HttpHandler
    (handle
      [_ exchange]
      (let [body (slurp (.getRequestBody exchange))]
        (swap! received conj (json/read-value body json/keyword-keys-object-mapper))
        (.sendResponseHeaders exchange 200 -1)
        (.close (.getResponseBody exchange))))))

;; ---------------------------------------------------------
;; Server Lifecycle

(defn start-server
  "Start a receiver on an ephemeral port. Returns
   {:server :port :url :received}, where `received` is an atom holding a
   vector of parsed request bodies — each the Alertmanager `alerts` array
   of one POST, with keyword keys."
  []
  (let [received (atom [])
        server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        port (.getPort (.getAddress server))]
    (.setExecutor server (Executors/newFixedThreadPool 2))
    (.createContext server "/" (-create-handler received))
    (.start server)
    {:server server
     :port port
     :url (str "http://127.0.0.1:" port "/api/v1/alerts")
     :received received}))

(defn stop-server
  "Stop the fake webhook receiver."
  [{:keys [^HttpServer server]}]
  (.stop server 0))
