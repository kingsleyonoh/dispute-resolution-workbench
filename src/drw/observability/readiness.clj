(ns drw.observability.readiness
  (:require [drw.domain.ingestion-sources :as ingestion]
            [drw.domain.state :as state]
            [drw.tenants.store :as tenants]))

(defn- tenant-ids [cfg]
  (mapv :tenant/id (or (:tenant-source cfg)
                       (tenants/list-tenants))))

(defn- enabled? [source]
  (:ingestion-source/is-enabled source))

(defn- interval-ms [source]
  (* 1000 (long (get-in source [:ingestion-source/config
                                :poll-interval-seconds]
                        600))))

(defn- fresh? [now source]
  (let [last-success (:ingestion-source/last-successful-pull-at source)]
    (and last-success
         (<= (- (.getTime now) (.getTime last-success))
             (* 2 (interval-ms source))))))

(defn source-status [now source]
  {:source_system (name (:ingestion-source/source-system source))
   :enabled (enabled? source)
   :ready (or (not (enabled? source)) (fresh? now source))
   :last_successful_pull_at
   (some-> (:ingestion-source/last-successful-pull-at source) str)})

(defn- store-check []
  (try
    (let [res (state/health-check!)]
      {:ready (= :up (:status res))
       :backend (name (or (:backend res) :unknown))})
    (catch Exception ex
      {:ready false
       :error (.getMessage ex)})))

(defn ready-summary [cfg opts]
  (let [now (or (:now opts) (java.util.Date.))
        db (store-check)
        sources (if (:ready db)
                  (mapcat #(ingestion/list-sources % cfg) (tenant-ids cfg))
                  [])
        statuses (mapv #(source-status now %) sources)
        ready? (and (:ready db) (every? :ready statuses))]
    {:status (if ready? "ready" "not_ready")
     :ready ready?
     :checks {:app true
              :store db
              :adapters statuses}}))
