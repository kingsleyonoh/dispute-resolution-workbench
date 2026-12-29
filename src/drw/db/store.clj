(ns drw.db.store
  (:require [drw.audit.recorder :as recorder])
  (:import [java.time Instant]
           [java.util Date]))

(defprotocol DomainStore
  (store-kind [this])
  (health-check! [this])
  (reset-domain! [this])
  (reset-tenants! [this seed-tenants])
  (seed-tenants-if-empty! [this seed-tenants])

  ;; Tenants
  (list-tenants [this])
  (get-tenant-by-id [this tenant-id])
  (get-tenant-by-slug [this slug])
  (get-tenant-by-prefix [this prefix])
  (put-tenant! [this tenant])

  ;; Counterparties
  (list-counterparties [this tenant-id])
  (get-counterparty [this tenant-id counterparty-id])
  (put-counterparty! [this entity])
  (delete-counterparty! [this tenant-id counterparty-id])
  (reassign-disputes-counterparty! [this tenant-id source-id target-id])

  ;; Disputes & immutable as-of history
  (list-disputes [this tenant-id])
  (get-dispute [this tenant-id dispute-id])
  (put-dispute! [this entity])
  (bulk-put-disputes! [this entities])
  (disputes-with-sla [this])
  (active-resolving-disputes [this])
  (dispute-history [this tenant-id dispute-id])
  (dispute-as-of [this tenant-id dispute-id as-of-date])
  (dispute-count [this])
  (open-dispute-count [this terminal-statuses])

  ;; Exceptions
  (list-exceptions [this tenant-id filters])
  (get-exception [this tenant-id exception-id])
  (put-exception! [this entity])

  ;; Correlations
  (list-correlations [this tenant-id filters])
  (get-correlation [this tenant-id correlation-id])
  (put-correlation! [this entity])

  ;; Ingestion Sources
  (list-ingestion-sources [this tenant-id])
  (get-ingestion-source [this tenant-id source-id])
  (get-ingestion-source-by-system [this tenant-id source-system])
  (put-ingestion-source! [this entity])
  (ingestion-source-count [this])

  ;; Ingestion Runs
  (list-ingestion-runs [this tenant-id filters])
  (put-ingestion-run! [this entity])

  ;; Playbooks
  (list-playbooks [this tenant-id filters])
  (get-playbook [this tenant-id playbook-id])
  (put-playbook! [this entity])

  ;; Reports
  (get-report [this tenant-id report-id])
  (put-report! [this entity])

  ;; Timeline (append-only)
  (append-timeline! [this entry])
  (list-timeline [this] [this tenant-id dispute-id])

  ;; Audit Log (append-only)
  (append-audit! [this event])
  (list-audit-log [this] [this tenant-id entity-kind])

  ;; Reference Sequences
  (next-reference-seq! [this tenant-id year])

  ;; SLA Breaches
  (claim-sla-breach! [this dispute-id sla-due-at])

  ;; Hub Deliveries (replay protection)
  (hub-delivery-seen? [this tenant-id delivery-id])
  (record-hub-delivery! [this tenant-id delivery-id])
  (claim-hub-delivery! [this tenant-id delivery-id])
  (release-hub-delivery! [this tenant-id delivery-id])
  (reset-hub-deliveries! [this]))

(defn- now-date []
  (Date/from (Instant/now)))

(defn- empty-domain-state []
  {:counterparties {}
   :disputes {}
   :dispute-history {}
   :exceptions {}
   :correlations {}
   :ingestion-sources {}
   :ingestion-runs {}
   :playbooks {}
   :reports {}
   :timeline []
   :audit-log []
   :reference-sequences {}
   :sla-breaches #{}
   :hub-deliveries #{}})

(defrecord MemoryStore [state* tenants*]
  DomainStore
  (store-kind [_] :memory)
  (health-check! [_] {:status :up :backend :memory})

  (reset-domain! [_]
    (reset! state* (empty-domain-state))
    :ok)

  (reset-tenants! [_ seed-tenants]
    (let [by-id (into {} (map (juxt :tenant/id identity)) seed-tenants)]
      (reset! tenants* by-id)
      :ok))

  (seed-tenants-if-empty! [_ seed-tenants]
    (swap! tenants*
           (fn [existing]
             (if (empty? existing)
               (into {} (map (juxt :tenant/id identity)) seed-tenants)
               existing)))
    :ok)

  ;; Tenants
  (list-tenants [_]
    (vec (vals @tenants*)))

  (get-tenant-by-id [_ tenant-id]
    (get @tenants* tenant-id))

  (get-tenant-by-slug [_ slug]
    (some #(when (= slug (:tenant/slug %)) %) (vals @tenants*)))

  (get-tenant-by-prefix [_ prefix]
    (when prefix
      (some #(when (= prefix (:tenant/api-key-prefix %)) %) (vals @tenants*))))

  (put-tenant! [_ tenant]
    (swap! tenants* assoc (:tenant/id tenant) tenant)
    tenant)

  ;; Counterparties
  (list-counterparties [_ tenant-id]
    (->> (vals (:counterparties @state*))
         (filter #(= tenant-id (:counterparty/tenant-id %)))
         vec))

  (get-counterparty [this tenant-id counterparty-id]
    (some #(when (= counterparty-id (:counterparty/id %)) %)
          (list-counterparties this tenant-id)))

  (put-counterparty! [_ entity]
    (swap! state* assoc-in [:counterparties (:counterparty/id entity)] entity)
    entity)

  (delete-counterparty! [_ tenant-id counterparty-id]
    (swap! state* update :counterparties
           (fn [m]
             (if (= tenant-id (get-in m [counterparty-id :counterparty/tenant-id]))
               (dissoc m counterparty-id)
               m)))
    :ok)

  (reassign-disputes-counterparty! [_ tenant-id source-id target-id]
    (swap! state* update :disputes
           (fn [disputes]
             (into {}
                   (map (fn [[id dispute]]
                          [id (if (and (= tenant-id (:dispute/tenant-id dispute))
                                       (= source-id (:dispute/counterparty-id dispute)))
                                (assoc dispute :dispute/counterparty-id target-id)
                                dispute)]))
                   disputes)))
    :ok)

  ;; Disputes
  (list-disputes [_ tenant-id]
    (->> (vals (:disputes @state*))
         (filter #(= tenant-id (:dispute/tenant-id %)))
         vec))

  (get-dispute [_ tenant-id dispute-id]
    (let [d (get-in @state* [:disputes dispute-id])]
      (when (= tenant-id (:dispute/tenant-id d)) d)))

  (put-dispute! [_ entity]
    (let [id (:dispute/id entity)
          recorded-at (now-date)]
      (swap! state*
             (fn [s]
               (-> s
                   (assoc-in [:disputes id] entity)
                   (update-in [:dispute-history id] (fnil conj [])
                              {:recorded-at recorded-at
                               :snapshot entity}))))
      entity))

  (bulk-put-disputes! [_ entities]
    (let [recorded-at (now-date)]
      (swap! state*
             (fn [s]
               (reduce (fn [acc entity]
                         (let [id (:dispute/id entity)]
                           (-> acc
                               (assoc-in [:disputes id] entity)
                               (update-in [:dispute-history id] (fnil conj [])
                                          {:recorded-at recorded-at
                                           :snapshot entity}))))
                       s
                       entities)))
      (count entities)))

  (disputes-with-sla [_]
    (vec (filter :dispute/sla-due-at (vals (:disputes @state*)))))

  (active-resolving-disputes [_]
    (->> (vals (:disputes @state*))
         (filter #(and (= :resolving (:dispute/status %))
                       (seq (:dispute/workflow-execution-id %))))
         vec))

  (dispute-history [_ tenant-id dispute-id]
    (->> (get-in @state* [:dispute-history dispute-id] [])
         (filter #(= tenant-id (get-in % [:snapshot :dispute/tenant-id])))
         vec))

  (dispute-as-of [this tenant-id dispute-id as-of-date]
    (let [as-of-ms (cond
                     (instance? Instant as-of-date) (.toEpochMilli ^Instant as-of-date)
                     (instance? Date as-of-date) (.getTime ^Date as-of-date)
                     (string? as-of-date) (.toEpochMilli (Instant/parse as-of-date))
                     :else (throw (ex-info "Unsupported timestamp value" {:value as-of-date})))]
      (->> (dispute-history this tenant-id dispute-id)
           (filter #(<= (.getTime ^Date (:recorded-at %)) as-of-ms))
           last
           :snapshot)))

  (dispute-count [_]
    (count (:disputes @state*)))

  (open-dispute-count [_ terminal-statuses]
    (count (remove #(contains? terminal-statuses (:dispute/status %))
                   (vals (:disputes @state*)))))

  ;; Exceptions
  (list-exceptions [_ tenant-id {:keys [source-system dispute-id]}]
    (->> (vals (:exceptions @state*))
         (filter #(= tenant-id (:exception/tenant-id %)))
         (filter #(or (nil? source-system)
                      (= source-system (:exception/source-system %))))
         (filter #(or (nil? dispute-id)
                      (= dispute-id (:exception/dispute-id %))))
         vec))

  (get-exception [_ tenant-id exception-id]
    (let [ex (get-in @state* [:exceptions exception-id])]
      (when (= tenant-id (:exception/tenant-id ex)) ex)))

  (put-exception! [_ entity]
    (swap! state* assoc-in [:exceptions (:exception/id entity)] entity)
    entity)

  ;; Correlations
  (list-correlations [_ tenant-id {:keys [status exception-id dispute-id]}]
    (->> (vals (:correlations @state*))
         (filter #(= tenant-id (:correlation/tenant-id %)))
         (filter #(or (nil? status) (= status (:correlation/status %))))
         (filter #(or (nil? exception-id)
                      (= exception-id (:correlation/new-exception-id %))))
         (filter #(or (nil? dispute-id)
                      (= dispute-id (:correlation/target-dispute-id %))))
         vec))

  (get-correlation [_ tenant-id correlation-id]
    (let [c (get-in @state* [:correlations correlation-id])]
      (when (= tenant-id (:correlation/tenant-id c)) c)))

  (put-correlation! [_ entity]
    (swap! state* assoc-in [:correlations (:correlation/id entity)] entity)
    entity)

  ;; Ingestion Sources
  (list-ingestion-sources [_ tenant-id]
    (->> (vals (:ingestion-sources @state*))
         (filter #(= tenant-id (:ingestion-source/tenant-id %)))
         vec))

  (get-ingestion-source [_ tenant-id source-id]
    (let [src (get-in @state* [:ingestion-sources source-id])]
      (when (= tenant-id (:ingestion-source/tenant-id src)) src)))

  (get-ingestion-source-by-system [_ tenant-id source-system]
    (some #(when (and (= tenant-id (:ingestion-source/tenant-id %))
                      (= source-system (:ingestion-source/source-system %)))
             %)
          (vals (:ingestion-sources @state*))))

  (put-ingestion-source! [_ entity]
    (swap! state* assoc-in [:ingestion-sources (:ingestion-source/id entity)] entity)
    entity)

  (ingestion-source-count [_]
    (count (:ingestion-sources @state*)))

  ;; Ingestion Runs
  (list-ingestion-runs [_ tenant-id {:keys [source-system status]}]
    (->> (vals (:ingestion-runs @state*))
         (filter #(= tenant-id (:ingestion-run/tenant-id %)))
         (filter #(or (nil? source-system)
                      (= source-system (:ingestion-run/source-system %))))
         (filter #(or (nil? status)
                      (= status (:ingestion-run/status %))))
         (sort-by :ingestion-run/started-at #(compare %2 %1))
         vec))

  (put-ingestion-run! [_ entity]
    (swap! state* assoc-in [:ingestion-runs (:ingestion-run/id entity)] entity)
    entity)

  ;; Playbooks
  (list-playbooks [_ tenant-id filters]
    (let [items (filter #(= tenant-id (:playbook/tenant-id %))
                        (vals (:playbooks @state*)))]
      (cond->> items
        (some? (:active? filters))
        (filter #(= (:active? filters) (:playbook/is-active %)))
        true vec)))

  (get-playbook [_ tenant-id playbook-id]
    (let [pb (get-in @state* [:playbooks playbook-id])]
      (when (= tenant-id (:playbook/tenant-id pb)) pb)))

  (put-playbook! [_ entity]
    (swap! state* assoc-in [:playbooks (:playbook/id entity)] entity)
    entity)

  ;; Reports
  (get-report [_ tenant-id report-id]
    (let [r (get-in @state* [:reports report-id])]
      (when (= tenant-id (:report/tenant-id r)) r)))

  (put-report! [_ entity]
    (swap! state* assoc-in [:reports (:report/id entity)] entity)
    entity)

  ;; Timeline
  (append-timeline! [_ entry]
    (swap! state* update :timeline conj entry)
    entry)

  (list-timeline [_]
    (:timeline @state*))

  (list-timeline [_ tenant-id dispute-id]
    (->> (:timeline @state*)
         (filter #(and (= tenant-id (:timeline/tenant-id %))
                       (= dispute-id (:timeline/dispute-id %))))
         vec))

  ;; Audit Log
  (append-audit! [_ event]
    (let [tx (recorder/audit-tx event)]
      (swap! state* update :audit-log into tx)
      tx))

  (list-audit-log [_]
    (:audit-log @state*))

  (list-audit-log [_ tenant-id entity-kind]
    (->> (:audit-log @state*)
         (filter #(and (= tenant-id (:audit/tenant-id %))
                       (or (nil? entity-kind)
                           (= entity-kind (:audit/entity-kind %)))))
         vec))

  ;; Reference Sequences
  (next-reference-seq! [_ tenant-id year]
    (let [k [tenant-id year]
          updated (swap! state* update-in [:reference-sequences k] (fnil inc 0))]
      (get-in updated [:reference-sequences k])))

  ;; SLA Breaches
  (claim-sla-breach! [_ dispute-id sla-due-at]
    (let [k [dispute-id sla-due-at]
          claimed (atom false)]
      (swap! state* update :sla-breaches
             (fn [breaches]
               (if (contains? breaches k)
                 breaches
                 (do (reset! claimed true) (conj breaches k)))))
      @claimed))

  ;; Hub Deliveries
  (hub-delivery-seen? [_ tenant-id delivery-id]
    (contains? (:hub-deliveries @state*) [tenant-id delivery-id]))

  (record-hub-delivery! [_ tenant-id delivery-id]
    (swap! state* update :hub-deliveries conj [tenant-id delivery-id])
    :ok)

  (claim-hub-delivery! [_ tenant-id delivery-id]
    (let [k [tenant-id delivery-id]
          claimed (atom false)]
      (swap! state* update :hub-deliveries
             (fn [deliveries]
               (if (contains? deliveries k)
                 deliveries
                 (do (reset! claimed true) (conj deliveries k)))))
      @claimed))

  (release-hub-delivery! [_ tenant-id delivery-id]
    (swap! state* update :hub-deliveries disj [tenant-id delivery-id])
    :ok)

  (reset-hub-deliveries! [_]
    (swap! state* assoc :hub-deliveries #{})
    :ok))

(defn new-memory-store
  ([] (new-memory-store []))
  ([seed-tenants]
   (let [store (->MemoryStore (atom (empty-domain-state)) (atom {}))]
     (when (seq seed-tenants)
       (reset-tenants! store seed-tenants))
     store)))
