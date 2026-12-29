(ns drw.core
  (:gen-class)
  (:require [drw.config :as config]))

(defn- register-shutdown-hook! [stop-fn server]
  (.addShutdownHook
   (Runtime/getRuntime)
   (Thread.
    ^Runnable
    (fn []
      (try
        (stop-fn server)
        (catch Throwable ex
          (binding [*out* *err*]
            (println "Error during server shutdown:" (.getMessage ex))))))
    "drw-shutdown-hook")))

(defn -main [& _args]
  (let [cfg (config/load-config)
        start! (requiring-resolve 'drw.http.server/start!)
        stop! (requiring-resolve 'drw.http.server/stop!)]
    (println "Dispute Resolution Workbench starting on port" (:port cfg))
    (let [server (start! cfg)]
      (register-shutdown-hook! stop! server)
      server)))
