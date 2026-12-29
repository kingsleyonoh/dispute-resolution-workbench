(ns drw.domain.state
  (:require [clojure.string :as str]
            [drw.db.migrations :as migrations]
            [drw.db.postgres :as postgres]
            [drw.db.store :as store]
            [drw.fixtures :as fixtures]))

(defonce ^:private store-state* (atom {:store nil :datasource nil :closed? false}))

(defn close-store! []
  (locking store-state*
    (let [{:keys [datasource]} @store-state*]
      (reset! store-state* {:store nil :datasource nil :closed? true})
      (when datasource
        (postgres/stop-datasource! datasource))
      :ok)))

(defn use-memory!
  ([] (use-memory! (fixtures/load-tenants)))
  ([seed-tenants]
   (locking store-state*
     (close-store!)
     (let [mem (store/new-memory-store seed-tenants)]
       (reset! store-state* {:store mem :datasource nil :closed? false})
       mem))))

(defn use-postgres!
  ([ds] (use-postgres! ds {:auto-seed true}))
  ([ds {:keys [auto-seed] :or {auto-seed true}}]
   (locking store-state*
     (migrations/migrate! ds)
     (let [pg (postgres/new-postgres-store ds)
           prev-ds (:datasource @store-state*)]
       (when (not= false auto-seed)
         (store/seed-tenants-if-empty! pg (fixtures/load-tenants)))
       (when (and prev-ds (not (identical? prev-ds ds)))
         (postgres/stop-datasource! prev-ds))
       (reset! store-state* {:store pg :datasource nil :closed? false})
       pg))))

(defn configure-postgres! [cfg]
  (locking store-state*
    (close-store!)
    (let [ds (postgres/start-datasource! cfg)]
      (try
        (migrations/migrate! ds)
        (let [pg (postgres/new-postgres-store ds)]
          (when (not= false (:auto-seed cfg))
            (store/seed-tenants-if-empty! pg (fixtures/load-tenants)))
          (reset! store-state* {:store pg :datasource ds :closed? false})
          {:store pg :datasource ds})
        (catch Exception ex
          (postgres/stop-datasource! ds)
          (throw ex))))))

(defn init-from-env! []
  (locking store-state*
    (let [db-url (System/getenv "DATABASE_URL")]
      (if-not (str/blank? db-url)
        (:store (configure-postgres!
                 {:database-url db-url
                  :database-user (not-empty (System/getenv "DATABASE_USER"))
                  :database-password (not-empty (System/getenv "DATABASE_PASSWORD"))
                  :auto-seed (not= "false" (System/getenv "AUTO_SEED"))}))
        (use-memory!)))))

(defn active-store []
  (let [{:keys [store closed?]} @store-state*]
    (cond
      store store
      closed? (throw (ex-info "Domain store has been closed; re-initialize explicitly before use"
                              {:type :store/closed}))
      :else
      (locking store-state*
        (let [{:keys [store closed?]} @store-state*]
          (cond
            store store
            closed? (throw (ex-info "Domain store has been closed; re-initialize explicitly before use"
                                    {:type :store/closed}))
            :else (init-from-env!)))))))

(defn store-kind []
  (store/store-kind (active-store)))

(defn health-check! []
  (store/health-check! (active-store)))

(defn reset-store! []
  (store/reset-domain! (active-store)))

;; Counterparties
(defn list-counterparties [tenant-id]
  (store/list-counterparties (active-store) tenant-id))

(defn get-counterparty [tenant-id counterparty-id]
  (store/get-counterparty (active-store) tenant-id counterparty-id))

(defn put-counterparty! [entity]
  (store/put-counterparty! (active-store) entity))

(defn delete-counterparty! [tenant-id counterparty-id]
  (store/delete-counterparty! (active-store) tenant-id counterparty-id))

(defn reassign-disputes-counterparty! [tenant-id source-id target-id]
  (store/reassign-disputes-counterparty! (active-store) tenant-id source-id target-id))

;; Disputes & immutable as-of history
(defn list-disputes [tenant-id]
  (store/list-disputes (active-store) tenant-id))

(defn get-dispute [tenant-id dispute-id]
  (store/get-dispute (active-store) tenant-id dispute-id))

(defn put-dispute! [entity]
  (store/put-dispute! (active-store) entity))

(defn bulk-put-disputes! [entities]
  (store/bulk-put-disputes! (active-store) entities))

(defn disputes-with-sla []
  (store/disputes-with-sla (active-store)))

(defn active-resolving-disputes []
  (store/active-resolving-disputes (active-store)))

(defn dispute-history [tenant-id dispute-id]
  (store/dispute-history (active-store) tenant-id dispute-id))

(defn dispute-as-of [tenant-id dispute-id as-of-date]
  (store/dispute-as-of (active-store) tenant-id dispute-id as-of-date))

(defn dispute-count []
  (store/dispute-count (active-store)))

(defn open-dispute-count [terminal-statuses]
  (store/open-dispute-count (active-store) terminal-statuses))

;; Exceptions
(defn list-exceptions
  ([tenant-id] (list-exceptions tenant-id {}))
  ([tenant-id filters]
   (store/list-exceptions (active-store) tenant-id filters)))

(defn get-exception [tenant-id exception-id]
  (store/get-exception (active-store) tenant-id exception-id))

(defn put-exception! [entity]
  (store/put-exception! (active-store) entity))

;; Correlations
(defn list-correlations
  ([tenant-id] (list-correlations tenant-id {}))
  ([tenant-id filters]
   (store/list-correlations (active-store) tenant-id filters)))

(defn get-correlation [tenant-id correlation-id]
  (store/get-correlation (active-store) tenant-id correlation-id))

(defn put-correlation! [entity]
  (store/put-correlation! (active-store) entity))

;; Ingestion Sources
(defn list-ingestion-sources [tenant-id]
  (store/list-ingestion-sources (active-store) tenant-id))

(defn get-ingestion-source [tenant-id source-id]
  (store/get-ingestion-source (active-store) tenant-id source-id))

(defn get-ingestion-source-by-system [tenant-id source-system]
  (store/get-ingestion-source-by-system (active-store) tenant-id source-system))

(defn put-ingestion-source! [entity]
  (store/put-ingestion-source! (active-store) entity))

(defn ingestion-source-count []
  (store/ingestion-source-count (active-store)))

;; Ingestion Runs
(defn list-ingestion-runs [tenant-id filters]
  (store/list-ingestion-runs (active-store) tenant-id filters))

(defn put-ingestion-run! [entity]
  (store/put-ingestion-run! (active-store) entity))

;; Playbooks
(defn list-playbooks [tenant-id filters]
  (store/list-playbooks (active-store) tenant-id filters))

(defn get-playbook [tenant-id playbook-id]
  (store/get-playbook (active-store) tenant-id playbook-id))

(defn put-playbook! [entity]
  (store/put-playbook! (active-store) entity))

;; Reports
(defn get-report [tenant-id report-id]
  (store/get-report (active-store) tenant-id report-id))

(defn put-report! [entity]
  (store/put-report! (active-store) entity))

;; Timeline (append-only)
(defn append-timeline! [entry]
  (store/append-timeline! (active-store) entry))

(defn timeline
  ([] (store/list-timeline (active-store)))
  ([tenant-id dispute-id]
   (store/list-timeline (active-store) tenant-id dispute-id)))

;; Audit Log (append-only)
(defn append-audit! [event]
  (store/append-audit! (active-store) event))

(defn audit-log
  ([] (store/list-audit-log (active-store)))
  ([tenant-id entity-kind]
   (store/list-audit-log (active-store) tenant-id entity-kind)))

;; Reference Sequences
(defn next-reference-seq! [tenant-id year]
  (store/next-reference-seq! (active-store) tenant-id year))

;; SLA Breaches
(defn claim-sla-breach! [dispute-id sla-due-at]
  (store/claim-sla-breach! (active-store) dispute-id sla-due-at))

;; Hub Deliveries
(defn hub-delivery-seen? [tenant-id delivery-id]
  (store/hub-delivery-seen? (active-store) tenant-id delivery-id))

(defn record-hub-delivery! [tenant-id delivery-id]
  (store/record-hub-delivery! (active-store) tenant-id delivery-id))

(defn claim-hub-delivery! [tenant-id delivery-id]
  (store/claim-hub-delivery! (active-store) tenant-id delivery-id))

(defn release-hub-delivery! [tenant-id delivery-id]
  (store/release-hub-delivery! (active-store) tenant-id delivery-id))

(defn reset-hub-deliveries! []
  (store/reset-hub-deliveries! (active-store)))
