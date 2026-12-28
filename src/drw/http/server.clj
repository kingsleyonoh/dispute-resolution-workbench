(ns drw.http.server
  (:require [clojure.string :as str]
            [drw.domain.state :as state]
            [drw.http.routes :as routes]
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

(defn start! [cfg]
  (let [owns-store? (configure-store-for-server! cfg)]
    (try
      (let [srv (-> cfg
                    service-map
                    http/create-server
                    http/start)]
        (assoc srv ::owns-store? owns-store?))
      (catch Exception ex
        (when owns-store?
          (state/close-store!))
        (throw ex)))))

(defn stop! [server]
  (let [owns-store? (::owns-store? server)]
    (try
      (http/stop server)
      (finally
        (when owns-store?
          (state/close-store!))))))
