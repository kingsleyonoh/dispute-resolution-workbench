(ns drw.http.server
  (:require [clojure.string :as str]
            [drw.domain.state :as state]
            [drw.http.routes :as routes]
            [drw.jobs.contract-lifecycle-nats-consumer :as nats-consumer]
            [io.pedestal.http :as http]))

(defn service-map [cfg]
  {::http/routes (routes/routes cfg)
   ::http/type :jetty
   ::http/host (or (:host cfg) "0.0.0.0")
   ::http/port (:port cfg)
   ::http/join? false
   ::http/resource-path "/public"})

(defn- configure-store-for-server! [cfg]
  (cond
    (= :memory (:store-mode cfg))
    (do (state/use-memory!) false)

    (not (str/blank? (:database-url cfg)))
    (do (state/configure-postgres! cfg) true)

    :else
    false))

(defn- start-nats-consumer-if-configured! [cfg]
  (when-let [opts (:nats-consumer-opts cfg)]
    (nats-consumer/start-consumer! cfg opts)))

(defn- stop-nats-consumer-quietly! [handle]
  (when handle
    (try
      (nats-consumer/stop-consumer! handle)
      (catch Throwable _ nil))))

(defn start! [cfg]
  (let [owns-store? (configure-store-for-server! cfg)
        nats-handle (atom nil)]
    (try
      (reset! nats-handle (start-nats-consumer-if-configured! cfg))
      (let [srv (-> cfg
                    service-map
                    http/create-server
                    http/start)]
        (assoc srv
               ::owns-store? owns-store?
               ::nats-consumer @nats-handle))
      (catch Exception ex
        (stop-nats-consumer-quietly! @nats-handle)
        (when owns-store?
          (state/close-store!))
        (throw ex)))))

(defn stop! [server]
  (let [owns-store? (::owns-store? server)
        nats-handle (::nats-consumer server)]
    (try
      (http/stop server)
      (finally
        (stop-nats-consumer-quietly! nats-handle)
        (when owns-store?
          (state/close-store!))))))
