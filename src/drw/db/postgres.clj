(ns drw.db.postgres
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [drw.audit.recorder :as recorder]
            [drw.db.store :as store]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs])
  (:import [com.zaxxer.hikari HikariConfig HikariDataSource]
           [java.net URI]
           [java.sql Timestamp]
           [java.time Instant]
           [java.util Date UUID]
           [org.postgresql.util PGobject]))

(defn- query-param [query key]
  (when-not (str/blank? query)
    (some (fn [part]
            (let [[k v] (str/split part #"=" 2)]
              (when (= key k) v)))
          (str/split query #"&"))))

(defn parse-jdbc-config [cfg]
  (let [raw-url (:database-url cfg)]
    (when (str/blank? raw-url)
      (throw (ex-info "DATABASE_URL is required" {:env "DATABASE_URL"})))
    (let [stripped (cond
                     (str/starts-with? raw-url "jdbc:") (subs raw-url 5)
                     (str/starts-with? raw-url "postgres://")
                     (str "postgresql://" (subs raw-url (count "postgres://")))
                     :else raw-url)
          uri (URI. stripped)
          user-info (.getUserInfo uri)
          [uri-user uri-pass] (when-not (str/blank? user-info)
                                (str/split user-info #":" 2))
          query (.getRawQuery uri)
          user (or (:database-user cfg)
                   (not-empty (System/getenv "DATABASE_USER"))
                   uri-user
                   (query-param query "user")
                   "drw")
          password (or (:database-password cfg)
                       (not-empty (System/getenv "DATABASE_PASSWORD"))
                       uri-pass
                       (query-param query "password")
                       "drw")
          host (.getHost uri)
          port (if (= -1 (.getPort uri)) 5432 (.getPort uri))
          path (.getPath uri)
          jdbc-url (if (and (str/starts-with? raw-url "jdbc:") (str/blank? user-info))
                     raw-url
                     (str "jdbc:postgresql://" host ":" port path
                          (when-not (str/blank? query) (str "?" query))))]
      {:jdbc-url jdbc-url
       :username user
       :password password
       :maximum-pool-size (or (:database-pool cfg) 10)})))

(defn start-datasource! [cfg]
  (let [{:keys [jdbc-url username password maximum-pool-size]}
        (parse-jdbc-config cfg)
        hc (doto (HikariConfig.)
             (.setJdbcUrl jdbc-url)
             (.setUsername username)
             (.setPassword password)
             (.setMaximumPoolSize (int maximum-pool-size))
             (.setMinimumIdle (int (min 2 maximum-pool-size)))
             (.setConnectionTimeout 10000)
             (.setPoolName "drw-postgres-pool"))]
    (HikariDataSource. hc)))

(defn stop-datasource! [ds]
  (when (instance? HikariDataSource ds)
    (.close ^HikariDataSource ds)))

(defn- ->ts [v]
  (cond
    (nil? v) nil
    (instance? Timestamp v) v
    (instance? Date v) (Timestamp/from (.toInstant ^Date v))
    (instance? Instant v) (Timestamp/from ^Instant v)
    (string? v) (Timestamp/from (Instant/parse v))
    :else (throw (ex-info "Unsupported timestamp value" {:value v}))))

(defn- ts->date [v]
  (cond
    (nil? v) nil
    (instance? Timestamp v) (Date/from (.toInstant ^Timestamp v))
    (instance? Instant v) (Date/from ^Instant v)
    (instance? Date v) v
    (string? v) (Date/from (Instant/parse v))
    :else v))

(defn- ->iso-string [v]
  (cond
    (nil? v) nil
    (instance? Instant v) (.toString ^Instant v)
    (instance? Timestamp v) (.toString (.toInstant ^Timestamp v))
    (instance? Date v) (.toString (.toInstant ^Date v))
    (string? v) v
    :else (throw (ex-info "Unsupported timestamp value" {:value v}))))

(defn- kw->str [v]
  (cond
    (nil? v) nil
    (keyword? v) (name v)
    :else (str v)))

(defn- str->kw [v]
  (when (some? v)
    (if (keyword? v) v (keyword (str v)))))

(defn- ->uuid [v]
  (cond
    (nil? v) nil
    (uuid? v) v
    (string? v) (when-not (str/blank? v) (UUID/fromString v))
    :else (UUID/fromString (str v))))

(defn- json-write-val [v]
  (cond
    (uuid? v) (str v)
    (instance? Date v) (.toString (.toInstant ^Date v))
    (instance? Instant v) (.toString ^Instant v)
    (keyword? v) (name v)
    :else v))

(defn- ->jsonb [v]
  (when (some? v)
    (doto (PGobject.)
      (.setType "jsonb")
      (.setValue (json/write-str v :value-fn (fn [_k val] (json-write-val val)))))))

(defn- parse-jsonb [v & {:keys [key-fn] :or {key-fn keyword}}]
  (when (some? v)
    (let [raw (if (instance? PGobject v) (.getValue ^PGobject v) (str v))]
      (when-not (str/blank? raw)
        (json/read-str raw :key-fn key-fn)))))

(defn- hydrate-error [v]
  (let [parsed (parse-jsonb v :key-fn keyword)]
    (if (map? parsed)
      (cond-> parsed
        (string? (:reason parsed)) (update :reason keyword)
        (string? (:status parsed)) (update :status keyword))
      parsed)))

(def ^:private qopts {:builder-fn rs/as-unqualified-lower-maps})

(defn- row->tenant [r]
  (when r
    {:tenant/id (:id r)
     :tenant/name (:name r)
     :tenant/slug (:slug r)
     :tenant/api-key-hash (:api_key_hash r)
     :tenant/api-key-prefix (:api_key_prefix r)
     :tenant/legal-name (:legal_name r)
     :tenant/full-legal-name (:full_legal_name r)
     :tenant/display-name (:display_name r)
     :tenant/address (:address r)
     :tenant/registration (:registration r)
     :tenant/contact (:contact r)
     :tenant/wordmark-url (:wordmark_url r)
     :tenant/brand-primary-hex (:brand_primary_hex r)
     :tenant/locale (:locale r)
     :tenant/timezone (:timezone r)
     :tenant/is-active (boolean (:is_active r))
     :tenant/created-at (ts->date (:created_at r))}))

(defn- row->counterparty [r]
  (when r
    {:counterparty/id (:id r)
     :counterparty/tenant-id (:tenant_id r)
     :counterparty/canonical-name (:canonical_name r)
     :counterparty/normalized-name (:normalized_name r)
     :counterparty/kind (str->kw (:kind r))
     :counterparty/tax-id (:tax_id r)
     :counterparty/country-code (:country_code r)
     :counterparty/external-refs (parse-jsonb (:external_refs r) :key-fn keyword)
     :counterparty/created-at (ts->date (:created_at r))}))

(defn- row->dispute [r]
  (when r
    {:dispute/id (:id r)
     :dispute/tenant-id (:tenant_id r)
     :dispute/reference (:reference r)
     :dispute/counterparty-id (:counterparty_id r)
     :dispute/title (:title r)
     :dispute/description (:description r)
     :dispute/status (str->kw (:status r))
     :dispute/category (str->kw (:category r))
     :dispute/severity (str->kw (:severity r))
     :dispute/monetary-impact-cents (long (or (:monetary_impact_cents r) 0))
     :dispute/currency (:currency r)
     :dispute/sla-due-at (ts->date (:sla_due_at r))
     :dispute/assigned-user-id (:assigned_user_id r)
     :dispute/assigned-at (ts->date (:assigned_at r))
     :dispute/workflow-execution-id (:workflow_execution_id r)
     :dispute/created-at (ts->date (:created_at r))
     :dispute/created-by (str->kw (:created_by r))
     :dispute/created-by-user-id (:created_by_user_id r)
     :dispute/resolution-summary (:resolution_summary r)
     :dispute/resolved-at (ts->date (:resolved_at r))}))

(defn dispute->snapshot-map [entity]
  {:id (str (:dispute/id entity))
   :tenant_id (str (:dispute/tenant-id entity))
   :reference (:dispute/reference entity)
   :counterparty_id (some-> (:dispute/counterparty-id entity) str)
   :title (:dispute/title entity)
   :description (:dispute/description entity)
   :status (kw->str (:dispute/status entity))
   :category (kw->str (:dispute/category entity))
   :severity (kw->str (:dispute/severity entity))
   :monetary_impact_cents (long (or (:dispute/monetary-impact-cents entity) 0))
   :currency (:dispute/currency entity)
   :sla_due_at (->iso-string (:dispute/sla-due-at entity))
   :assigned_user_id (some-> (:dispute/assigned-user-id entity) str)
   :assigned_at (->iso-string (:dispute/assigned-at entity))
   :workflow_execution_id (:dispute/workflow-execution-id entity)
   :created_at (->iso-string (:dispute/created-at entity))
   :created_by (kw->str (:dispute/created-by entity))
   :created_by_user_id (some-> (:dispute/created-by-user-id entity) str)
   :resolution_summary (:dispute/resolution-summary entity)
   :resolved_at (->iso-string (:dispute/resolved-at entity))})

(defn- snapshot-map->dispute [m]
  (when m
    {:dispute/id (->uuid (:id m))
     :dispute/tenant-id (->uuid (:tenant_id m))
     :dispute/reference (:reference m)
     :dispute/counterparty-id (->uuid (:counterparty_id m))
     :dispute/title (:title m)
     :dispute/description (:description m)
     :dispute/status (str->kw (:status m))
     :dispute/category (str->kw (:category m))
     :dispute/severity (str->kw (:severity m))
     :dispute/monetary-impact-cents (long (or (:monetary_impact_cents m) 0))
     :dispute/currency (:currency m)
     :dispute/sla-due-at (ts->date (:sla_due_at m))
     :dispute/assigned-user-id (->uuid (:assigned_user_id m))
     :dispute/assigned-at (ts->date (:assigned_at m))
     :dispute/workflow-execution-id (:workflow_execution_id m)
     :dispute/created-at (ts->date (:created_at m))
     :dispute/created-by (str->kw (:created_by m))
     :dispute/created-by-user-id (->uuid (:created_by_user_id m))
     :dispute/resolution-summary (:resolution_summary m)
     :dispute/resolved-at (ts->date (:resolved_at m))}))

(defn- row->exception [r]
  (when r
    {:exception/id (:id r)
     :exception/dispute-id (:dispute_id r)
     :exception/tenant-id (:tenant_id r)
     :exception/source-system (str->kw (:source_system r))
     :exception/source-ref (:source_ref r)
     :exception/source-url (:source_url r)
     :exception/kind (str->kw (:kind r))
     :exception/entity-id (:entity_id r)
     :exception/counterparty-id (:counterparty_id r)
     :exception/category (str->kw (:category r))
     :exception/raw-payload (:raw_payload r)
     :exception/monetary-impact-cents (long (or (:monetary_impact_cents r) 0))
     :exception/currency (:currency r)
     :exception/observed-at (ts->date (:observed_at r))
     :exception/ingested-at (ts->date (:ingested_at r))}))

(defn- row->correlation [r]
  (when r
    {:correlation/id (:id r)
     :correlation/tenant-id (:tenant_id r)
     :correlation/new-exception-id (:new_exception_id r)
     :correlation/target-dispute-id (:target_dispute_id r)
     :correlation/score (double (:score r))
     :correlation/rationale (:rationale r)
     :correlation/status (str->kw (:status r))
     :correlation/decided-by-user-id (:decided_by_user_id r)
     :correlation/decided-at (ts->date (:decided_at r))
     :correlation/created-at (ts->date (:created_at r))}))

(defn- row->ingestion-source [r]
  (when r
    {:ingestion-source/id (:id r)
     :ingestion-source/tenant-id (:tenant_id r)
     :ingestion-source/source-system (str->kw (:source_system r))
     :ingestion-source/display-name (:display_name r)
     :ingestion-source/is-enabled (boolean (:is_enabled r))
     :ingestion-source/config (or (parse-jsonb (:config r) :key-fn keyword) {})
     :ingestion-source/cursor (:cursor r)
     :ingestion-source/last-successful-pull-at (ts->date (:last_successful_pull_at r))
     :ingestion-source/last-error (hydrate-error (:last_error r))}))

(defn- row->ingestion-run [r]
  (when r
    {:ingestion-run/id (:id r)
     :ingestion-run/tenant-id (:tenant_id r)
     :ingestion-run/source-system (str->kw (:source_system r))
     :ingestion-run/status (str->kw (:status r))
     :ingestion-run/exceptions-attempted (int (or (:exceptions_attempted r) 0))
     :ingestion-run/exceptions-stored (int (or (:exceptions_stored r) 0))
     :ingestion-run/exceptions-skipped (int (or (:exceptions_skipped r) 0))
     :ingestion-run/exceptions-rejected (int (or (:exceptions_rejected r) 0))
     :ingestion-run/source-refs (vec (or (parse-jsonb (:source_refs r) :key-fn identity) []))
     :ingestion-run/started-at (ts->date (:started_at r))
     :ingestion-run/finished-at (ts->date (:finished_at r))
     :ingestion-run/cursor (:cursor r)
     :ingestion-run/error (hydrate-error (:error r))}))

(defn- row->playbook [r]
  (when r
    {:playbook/id (:id r)
     :playbook/tenant-id (:tenant_id r)
     :playbook/code (:code r)
     :playbook/display-name (:display_name r)
     :playbook/description (or (:description r) "")
     :playbook/workflow-engine-workflow-id (:workflow_engine_workflow_id r)
     :playbook/required-inputs-schema (or (:required_inputs_schema r) "{}")
     :playbook/is-active (boolean (:is_active r))}))

(defn- row->report [r]
  (when r
    (cond-> {:report/id (:id r)
             :report/tenant-id (:tenant_id r)
             :report/dispute-id (:dispute_id r)
             :report/kind (str->kw (:kind r))
             :report/status (str->kw (:status r))
             :report/tenant-snapshot (:tenant_snapshot r)
             :report/source-filters (:source_filters r)
             :report/generated-by-user-id (:generated_by_user_id r)
             :report/generated-at (ts->date (:generated_at r))}
      (some? (:storage_path r)) (assoc :report/storage-path (:storage_path r))
      (some? (:content_sha256 r)) (assoc :report/content-sha256 (:content_sha256 r))
      (some? (:failed_at r)) (assoc :report/failed-at (ts->date (:failed_at r)))
      (some? (:error r)) (assoc :report/error (:error r)))))

(defn- row->timeline [r]
  (when r
    {:timeline/id (:id r)
     :timeline/dispute-id (:dispute_id r)
     :timeline/tenant-id (:tenant_id r)
     :timeline/kind (str->kw (:kind r))
     :timeline/actor-kind (str->kw (:actor_kind r))
     :timeline/actor-id (:actor_id r)
     :timeline/body (:body r)
     :timeline/occurred-at (ts->date (:occurred_at r))}))

(defn- row->audit [r]
  (when r
    {:audit/id (:id r)
     :audit/tenant-id (:tenant_id r)
     :audit/actor-kind (str->kw (:actor_kind r))
     :audit/actor-id (:actor_id r)
     :audit/action (:action r)
     :audit/entity-kind (str->kw (:entity_kind r))
     :audit/entity-id (:entity_id r)
     :audit/before-state (:before_state r)
     :audit/after-state (:after_state r)
     :audit/occurred-at (ts->date (:occurred_at r))}))

(defn- upsert-tenant-tx! [tx tenant]
  (jdbc/execute!
   tx
   ["INSERT INTO tenants
     (id, name, slug, api_key_hash, api_key_prefix, legal_name, full_legal_name,
      display_name, address, registration, contact, wordmark_url,
      brand_primary_hex, locale, timezone, is_active, created_at)
     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
     ON CONFLICT (id) DO UPDATE SET
       name = EXCLUDED.name,
       slug = EXCLUDED.slug,
       api_key_hash = EXCLUDED.api_key_hash,
       api_key_prefix = EXCLUDED.api_key_prefix,
       legal_name = EXCLUDED.legal_name,
       full_legal_name = EXCLUDED.full_legal_name,
       display_name = EXCLUDED.display_name,
       address = EXCLUDED.address,
       registration = EXCLUDED.registration,
       contact = EXCLUDED.contact,
       wordmark_url = EXCLUDED.wordmark_url,
       brand_primary_hex = EXCLUDED.brand_primary_hex,
       locale = EXCLUDED.locale,
       timezone = EXCLUDED.timezone,
       is_active = EXCLUDED.is_active"
    (->uuid (:tenant/id tenant))
    (:tenant/name tenant)
    (:tenant/slug tenant)
    (:tenant/api-key-hash tenant)
    (:tenant/api-key-prefix tenant)
    (:tenant/legal-name tenant)
    (:tenant/full-legal-name tenant)
    (:tenant/display-name tenant)
    (:tenant/address tenant)
    (:tenant/registration tenant)
    (:tenant/contact tenant)
    (:tenant/wordmark-url tenant)
    (:tenant/brand-primary-hex tenant)
    (:tenant/locale tenant)
    (:tenant/timezone tenant)
    (boolean (if (contains? tenant :tenant/is-active) (:tenant/is-active tenant) true))
    (->ts (or (:tenant/created-at tenant) (Date/from (Instant/now))))]))

(defn- upsert-dispute-tx! [tx entity]
  (when (jdbc/execute-one!
         tx
         ["INSERT INTO disputes
           (id, tenant_id, reference, counterparty_id, title, description, status,
            category, severity, monetary_impact_cents, currency, sla_due_at,
            assigned_user_id, assigned_at, workflow_execution_id, created_at,
            created_by, created_by_user_id, resolution_summary, resolved_at)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
           ON CONFLICT (id) DO UPDATE SET
             reference = EXCLUDED.reference,
             counterparty_id = EXCLUDED.counterparty_id,
             title = EXCLUDED.title,
             description = EXCLUDED.description,
             status = EXCLUDED.status,
             category = EXCLUDED.category,
             severity = EXCLUDED.severity,
             monetary_impact_cents = EXCLUDED.monetary_impact_cents,
             currency = EXCLUDED.currency,
             sla_due_at = EXCLUDED.sla_due_at,
             assigned_user_id = EXCLUDED.assigned_user_id,
             assigned_at = EXCLUDED.assigned_at,
             workflow_execution_id = EXCLUDED.workflow_execution_id,
             resolution_summary = EXCLUDED.resolution_summary,
             resolved_at = EXCLUDED.resolved_at
           WHERE disputes.tenant_id = EXCLUDED.tenant_id
           RETURNING id"
          (->uuid (:dispute/id entity))
          (->uuid (:dispute/tenant-id entity))
          (:dispute/reference entity)
          (->uuid (:dispute/counterparty-id entity))
          (:dispute/title entity)
          (or (:dispute/description entity) "")
          (kw->str (:dispute/status entity))
          (kw->str (:dispute/category entity))
          (kw->str (:dispute/severity entity))
          (long (or (:dispute/monetary-impact-cents entity) 0))
          (:dispute/currency entity)
          (->ts (:dispute/sla-due-at entity))
          (->uuid (:dispute/assigned-user-id entity))
          (->ts (:dispute/assigned-at entity))
          (:dispute/workflow-execution-id entity)
          (->ts (or (:dispute/created-at entity) (Date/from (Instant/now))))
          (kw->str (or (:dispute/created-by entity) :user))
          (->uuid (:dispute/created-by-user-id entity))
          (:dispute/resolution-summary entity)
          (->ts (:dispute/resolved-at entity))]
         qopts)
    (jdbc/execute!
     tx
     ["INSERT INTO dispute_history (dispute_id, tenant_id, recorded_at, snapshot)
       VALUES (?, ?, ?, ?)"
      (->uuid (:dispute/id entity))
      (->uuid (:dispute/tenant-id entity))
      (->ts (Date/from (Instant/now)))
      (->jsonb (dispute->snapshot-map entity))])))

(defrecord PostgresStore [ds]
  store/DomainStore
  (store-kind [_] :postgres)

  (health-check! [_]
    (let [row (jdbc/execute-one! ds ["SELECT 1 AS ok"] qopts)]
      {:status :up :backend :postgres :result (:ok row)}))

  (reset-domain! [_]
    (jdbc/execute!
     ds
     ["TRUNCATE TABLE
         counterparties, disputes, dispute_history, exceptions, correlations,
         ingestion_sources, ingestion_runs, playbooks, reports,
         timeline_entries, audit_log, reference_sequences, sla_breaches,
         hub_deliveries
       RESTART IDENTITY"])
    :ok)

  (reset-tenants! [_ seed-tenants]
    (jdbc/with-transaction [tx ds]
      (jdbc/execute! tx ["TRUNCATE TABLE tenants"])
      (doseq [tenant seed-tenants]
        (upsert-tenant-tx! tx tenant)))
    :ok)

  (seed-tenants-if-empty! [_ seed-tenants]
    (jdbc/with-transaction [tx ds]
      (let [cnt (:cnt (jdbc/execute-one! tx ["SELECT COUNT(*) AS cnt FROM tenants"] qopts))]
        (when (zero? (long (or cnt 0)))
          (doseq [tenant seed-tenants]
            (upsert-tenant-tx! tx tenant)))))
    :ok)

  ;; Tenants
  (list-tenants [_]
    (mapv row->tenant
          (jdbc/execute! ds ["SELECT * FROM tenants ORDER BY created_at, id"] qopts)))

  (get-tenant-by-id [_ tenant-id]
    (when tenant-id
      (row->tenant
       (jdbc/execute-one! ds ["SELECT * FROM tenants WHERE id = ?" (->uuid tenant-id)] qopts))))

  (get-tenant-by-slug [_ slug]
    (when-not (str/blank? slug)
      (row->tenant
       (jdbc/execute-one! ds ["SELECT * FROM tenants WHERE slug = ?" slug] qopts))))

  (get-tenant-by-prefix [_ prefix]
    (when-not (str/blank? prefix)
      (row->tenant
       (jdbc/execute-one! ds ["SELECT * FROM tenants WHERE api_key_prefix = ?" prefix] qopts))))

  (put-tenant! [_ tenant]
    (jdbc/with-transaction [tx ds]
      (upsert-tenant-tx! tx tenant))
    tenant)

  ;; Counterparties
  (list-counterparties [_ tenant-id]
    (mapv row->counterparty
          (jdbc/execute!
           ds
           ["SELECT * FROM counterparties WHERE tenant_id = ? ORDER BY created_at, id"
            (->uuid tenant-id)]
           qopts)))

  (get-counterparty [_ tenant-id counterparty-id]
    (when (and tenant-id counterparty-id)
      (row->counterparty
       (jdbc/execute-one!
        ds
        ["SELECT * FROM counterparties WHERE tenant_id = ? AND id = ?"
         (->uuid tenant-id) (->uuid counterparty-id)]
        qopts))))

  (put-counterparty! [_ entity]
    (jdbc/execute!
     ds
     ["INSERT INTO counterparties
       (id, tenant_id, canonical_name, normalized_name, kind, tax_id,
        country_code, external_refs, created_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT (id) DO UPDATE SET
         canonical_name = EXCLUDED.canonical_name,
         normalized_name = EXCLUDED.normalized_name,
         kind = EXCLUDED.kind,
         tax_id = EXCLUDED.tax_id,
         country_code = EXCLUDED.country_code,
         external_refs = EXCLUDED.external_refs
       WHERE counterparties.tenant_id = EXCLUDED.tenant_id"
      (->uuid (:counterparty/id entity))
      (->uuid (:counterparty/tenant-id entity))
      (:counterparty/canonical-name entity)
      (:counterparty/normalized-name entity)
      (kw->str (:counterparty/kind entity))
      (:counterparty/tax-id entity)
      (:counterparty/country-code entity)
      (->jsonb (:counterparty/external-refs entity))
      (->ts (or (:counterparty/created-at entity) (Date/from (Instant/now))))])
    entity)

  (delete-counterparty! [_ tenant-id counterparty-id]
    (jdbc/execute!
     ds
     ["DELETE FROM counterparties WHERE tenant_id = ? AND id = ?"
      (->uuid tenant-id) (->uuid counterparty-id)])
    :ok)

  (reassign-disputes-counterparty! [_ tenant-id source-id target-id]
    (jdbc/with-transaction [tx ds]
      (let [affected (mapv row->dispute
                           (jdbc/execute!
                            tx
                            ["UPDATE disputes
                              SET counterparty_id = ?
                              WHERE tenant_id = ? AND counterparty_id = ?
                              RETURNING *"
                             (->uuid target-id) (->uuid tenant-id) (->uuid source-id)]
                            qopts))
            now (->ts (Date/from (Instant/now)))]
        (doseq [d affected]
          (jdbc/execute!
           tx
           ["INSERT INTO dispute_history (dispute_id, tenant_id, recorded_at, snapshot)
             VALUES (?, ?, ?, ?)"
            (->uuid (:dispute/id d))
            (->uuid (:dispute/tenant-id d))
            now
            (->jsonb (dispute->snapshot-map d))]))))
    :ok)

  ;; Disputes
  (list-disputes [_ tenant-id]
    (mapv row->dispute
          (jdbc/execute!
           ds
           ["SELECT * FROM disputes WHERE tenant_id = ? ORDER BY created_at, id"
            (->uuid tenant-id)]
           qopts)))

  (get-dispute [_ tenant-id dispute-id]
    (when (and tenant-id dispute-id)
      (row->dispute
       (jdbc/execute-one!
        ds
        ["SELECT * FROM disputes WHERE tenant_id = ? AND id = ?"
         (->uuid tenant-id) (->uuid dispute-id)]
        qopts))))

  (put-dispute! [_ entity]
    (jdbc/with-transaction [tx ds]
      (upsert-dispute-tx! tx entity))
    entity)

  (bulk-put-disputes! [_ entities]
    (jdbc/with-transaction [tx ds]
      (doseq [entity entities]
        (upsert-dispute-tx! tx entity)))
    (count entities))

  (disputes-with-sla [_]
    (mapv row->dispute
          (jdbc/execute!
           ds
           ["SELECT * FROM disputes WHERE sla_due_at IS NOT NULL ORDER BY sla_due_at, id"]
           qopts)))

  (active-resolving-disputes [_]
    (mapv row->dispute
          (jdbc/execute!
           ds
           ["SELECT * FROM disputes
             WHERE status = 'resolving'
               AND workflow_execution_id IS NOT NULL
               AND workflow_execution_id <> ''
             ORDER BY created_at, id"]
           qopts)))

  (dispute-history [_ tenant-id dispute-id]
    (->> (jdbc/execute!
          ds
          ["SELECT version_id, recorded_at, snapshot
            FROM dispute_history
            WHERE tenant_id = ? AND dispute_id = ?
            ORDER BY version_id ASC"
           (->uuid tenant-id) (->uuid dispute-id)]
          qopts)
         (mapv (fn [r]
                 {:version-id (:version_id r)
                  :recorded-at (ts->date (:recorded_at r))
                  :snapshot (snapshot-map->dispute
                             (parse-jsonb (:snapshot r) :key-fn keyword))}))))

  (dispute-as-of [_ tenant-id dispute-id as-of-date]
    (when-let [r (jdbc/execute-one!
                  ds
                  ["SELECT snapshot
                    FROM dispute_history
                    WHERE tenant_id = ? AND dispute_id = ? AND recorded_at <= ?
                    ORDER BY recorded_at DESC, version_id DESC
                    LIMIT 1"
                   (->uuid tenant-id) (->uuid dispute-id) (->ts as-of-date)]
                  qopts)]
      (snapshot-map->dispute (parse-jsonb (:snapshot r) :key-fn keyword))))

  (dispute-count [_]
    (long (or (:cnt (jdbc/execute-one! ds ["SELECT COUNT(*) AS cnt FROM disputes"] qopts)) 0)))

  (open-dispute-count [_ terminal-statuses]
    (let [terms (mapv kw->str terminal-statuses)
          placeholders (str/join ", " (repeat (count terms) "?"))
          sql (if (seq terms)
                (str "SELECT COUNT(*) AS cnt FROM disputes WHERE status NOT IN (" placeholders ")")
                "SELECT COUNT(*) AS cnt FROM disputes")]
      (long (or (:cnt (jdbc/execute-one! ds (into [sql] terms) qopts)) 0))))

  ;; Exceptions
  (list-exceptions [_ tenant-id {:keys [source-system dispute-id]}]
    (let [clauses ["tenant_id = ?"]
          params [(->uuid tenant-id)]
          [clauses params] (if source-system
                             [(conj clauses "source_system = ?")
                              (conj params (kw->str source-system))]
                             [clauses params])
          [clauses params] (if dispute-id
                             [(conj clauses "dispute_id = ?")
                              (conj params (->uuid dispute-id))]
                             [clauses params])
          sql (str "SELECT * FROM exceptions WHERE "
                   (str/join " AND " clauses)
                   " ORDER BY ingested_at, id")]
      (mapv row->exception (jdbc/execute! ds (into [sql] params) qopts))))

  (get-exception [_ tenant-id exception-id]
    (when (and tenant-id exception-id)
      (row->exception
       (jdbc/execute-one!
        ds
        ["SELECT * FROM exceptions WHERE tenant_id = ? AND id = ?"
         (->uuid tenant-id) (->uuid exception-id)]
        qopts))))

  (put-exception! [_ entity]
    (jdbc/execute!
     ds
     ["INSERT INTO exceptions
       (id, dispute_id, tenant_id, source_system, source_ref, source_url,
        kind, entity_id, counterparty_id, category, raw_payload,
        monetary_impact_cents, currency, observed_at, ingested_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT (id) DO UPDATE SET
         dispute_id = EXCLUDED.dispute_id,
         source_url = EXCLUDED.source_url,
         entity_id = EXCLUDED.entity_id,
         counterparty_id = EXCLUDED.counterparty_id,
         category = EXCLUDED.category,
         raw_payload = EXCLUDED.raw_payload,
         monetary_impact_cents = EXCLUDED.monetary_impact_cents,
         currency = EXCLUDED.currency
       WHERE exceptions.tenant_id = EXCLUDED.tenant_id"
      (->uuid (:exception/id entity))
      (->uuid (:exception/dispute-id entity))
      (->uuid (:exception/tenant-id entity))
      (kw->str (:exception/source-system entity))
      (:exception/source-ref entity)
      (:exception/source-url entity)
      (kw->str (:exception/kind entity))
      (:exception/entity-id entity)
      (->uuid (:exception/counterparty-id entity))
      (kw->str (:exception/category entity))
      (:exception/raw-payload entity)
      (long (or (:exception/monetary-impact-cents entity) 0))
      (:exception/currency entity)
      (->ts (:exception/observed-at entity))
      (->ts (or (:exception/ingested-at entity) (Date/from (Instant/now))))])
    entity)

  ;; Correlations
  (list-correlations [_ tenant-id {:keys [status exception-id dispute-id]}]
    (let [clauses ["tenant_id = ?"]
          params [(->uuid tenant-id)]
          [clauses params] (if status
                             [(conj clauses "status = ?")
                              (conj params (kw->str status))]
                             [clauses params])
          [clauses params] (if exception-id
                             [(conj clauses "new_exception_id = ?")
                              (conj params (->uuid exception-id))]
                             [clauses params])
          [clauses params] (if dispute-id
                             [(conj clauses "target_dispute_id = ?")
                              (conj params (->uuid dispute-id))]
                             [clauses params])
          sql (str "SELECT * FROM correlations WHERE "
                   (str/join " AND " clauses)
                   " ORDER BY created_at, id")]
      (mapv row->correlation (jdbc/execute! ds (into [sql] params) qopts))))

  (get-correlation [_ tenant-id correlation-id]
    (when (and tenant-id correlation-id)
      (row->correlation
       (jdbc/execute-one!
        ds
        ["SELECT * FROM correlations WHERE tenant_id = ? AND id = ?"
         (->uuid tenant-id) (->uuid correlation-id)]
        qopts))))

  (put-correlation! [_ entity]
    (jdbc/execute!
     ds
     ["INSERT INTO correlations
       (id, tenant_id, new_exception_id, target_dispute_id, score, rationale,
        status, decided_by_user_id, decided_at, created_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT (id) DO UPDATE SET
         score = EXCLUDED.score,
         rationale = EXCLUDED.rationale,
         status = EXCLUDED.status,
         decided_by_user_id = EXCLUDED.decided_by_user_id,
         decided_at = EXCLUDED.decided_at
       WHERE correlations.tenant_id = EXCLUDED.tenant_id"
      (->uuid (:correlation/id entity))
      (->uuid (:correlation/tenant-id entity))
      (->uuid (:correlation/new-exception-id entity))
      (->uuid (:correlation/target-dispute-id entity))
      (double (:correlation/score entity))
      (:correlation/rationale entity)
      (kw->str (:correlation/status entity))
      (some-> (:correlation/decided-by-user-id entity) str)
      (->ts (:correlation/decided-at entity))
      (->ts (or (:correlation/created-at entity) (Date/from (Instant/now))))])
    entity)

  ;; Ingestion Sources
  (list-ingestion-sources [_ tenant-id]
    (mapv row->ingestion-source
          (jdbc/execute!
           ds
           ["SELECT * FROM ingestion_sources WHERE tenant_id = ? ORDER BY source_system"
            (->uuid tenant-id)]
           qopts)))

  (get-ingestion-source [_ tenant-id source-id]
    (when (and tenant-id source-id)
      (row->ingestion-source
       (jdbc/execute-one!
        ds
        ["SELECT * FROM ingestion_sources WHERE tenant_id = ? AND id = ?"
         (->uuid tenant-id) (->uuid source-id)]
        qopts))))

  (get-ingestion-source-by-system [_ tenant-id source-system]
    (when (and tenant-id source-system)
      (row->ingestion-source
       (jdbc/execute-one!
        ds
        ["SELECT * FROM ingestion_sources WHERE tenant_id = ? AND source_system = ?"
         (->uuid tenant-id) (kw->str source-system)]
        qopts))))

  (put-ingestion-source! [_ entity]
    (jdbc/execute!
     ds
     ["INSERT INTO ingestion_sources
       (id, tenant_id, source_system, display_name, is_enabled, config,
        cursor, last_successful_pull_at, last_error)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT (id) DO UPDATE SET
         display_name = EXCLUDED.display_name,
         is_enabled = EXCLUDED.is_enabled,
         config = EXCLUDED.config,
         cursor = EXCLUDED.cursor,
         last_successful_pull_at = EXCLUDED.last_successful_pull_at,
         last_error = EXCLUDED.last_error
       WHERE ingestion_sources.tenant_id = EXCLUDED.tenant_id"
      (->uuid (:ingestion-source/id entity))
      (->uuid (:ingestion-source/tenant-id entity))
      (kw->str (:ingestion-source/source-system entity))
      (:ingestion-source/display-name entity)
      (boolean (:ingestion-source/is-enabled entity))
      (->jsonb (or (:ingestion-source/config entity) {}))
      (:ingestion-source/cursor entity)
      (->ts (:ingestion-source/last-successful-pull-at entity))
      (->jsonb (:ingestion-source/last-error entity))])
    entity)

  (ingestion-source-count [_]
    (long (or (:cnt (jdbc/execute-one! ds ["SELECT COUNT(*) AS cnt FROM ingestion_sources"] qopts)) 0)))

  ;; Ingestion Runs
  (list-ingestion-runs [_ tenant-id {:keys [source-system status]}]
    (let [clauses ["tenant_id = ?"]
          params [(->uuid tenant-id)]
          [clauses params] (if source-system
                             [(conj clauses "source_system = ?")
                              (conj params (kw->str source-system))]
                             [clauses params])
          [clauses params] (if status
                             [(conj clauses "status = ?")
                              (conj params (kw->str status))]
                             [clauses params])
          sql (str "SELECT * FROM ingestion_runs WHERE "
                   (str/join " AND " clauses)
                   " ORDER BY started_at DESC, id DESC")]
      (mapv row->ingestion-run (jdbc/execute! ds (into [sql] params) qopts))))

  (put-ingestion-run! [_ entity]
    (jdbc/execute!
     ds
     ["INSERT INTO ingestion_runs
       (id, tenant_id, source_system, status, exceptions_attempted,
        exceptions_stored, exceptions_skipped, exceptions_rejected,
        source_refs, started_at, finished_at, cursor, error)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT (id) DO UPDATE SET
         status = EXCLUDED.status,
         exceptions_attempted = EXCLUDED.exceptions_attempted,
         exceptions_stored = EXCLUDED.exceptions_stored,
         exceptions_skipped = EXCLUDED.exceptions_skipped,
         exceptions_rejected = EXCLUDED.exceptions_rejected,
         source_refs = EXCLUDED.source_refs,
         finished_at = EXCLUDED.finished_at,
         cursor = EXCLUDED.cursor,
         error = EXCLUDED.error
       WHERE ingestion_runs.tenant_id = EXCLUDED.tenant_id"
      (->uuid (:ingestion-run/id entity))
      (->uuid (:ingestion-run/tenant-id entity))
      (kw->str (:ingestion-run/source-system entity))
      (kw->str (:ingestion-run/status entity))
      (int (or (:ingestion-run/exceptions-attempted entity) 0))
      (int (or (:ingestion-run/exceptions-stored entity) 0))
      (int (or (:ingestion-run/exceptions-skipped entity) 0))
      (int (or (:ingestion-run/exceptions-rejected entity) 0))
      (->jsonb (vec (or (:ingestion-run/source-refs entity) [])))
      (->ts (or (:ingestion-run/started-at entity) (Date/from (Instant/now))))
      (->ts (:ingestion-run/finished-at entity))
      (:ingestion-run/cursor entity)
      (->jsonb (:ingestion-run/error entity))])
    entity)

  ;; Playbooks
  (list-playbooks [_ tenant-id filters]
    (let [clauses ["tenant_id = ?"]
          params [(->uuid tenant-id)]
          [clauses params] (if (some? (:active? filters))
                             [(conj clauses "is_active = ?")
                              (conj params (boolean (:active? filters)))]
                             [clauses params])
          sql (str "SELECT * FROM playbooks WHERE "
                   (str/join " AND " clauses)
                   " ORDER BY code, id")]
      (mapv row->playbook (jdbc/execute! ds (into [sql] params) qopts))))

  (get-playbook [_ tenant-id playbook-id]
    (when (and tenant-id playbook-id)
      (row->playbook
       (jdbc/execute-one!
        ds
        ["SELECT * FROM playbooks WHERE tenant_id = ? AND id = ?"
         (->uuid tenant-id) (->uuid playbook-id)]
        qopts))))

  (put-playbook! [_ entity]
    (jdbc/execute!
     ds
     ["INSERT INTO playbooks
       (id, tenant_id, code, display_name, description,
        workflow_engine_workflow_id, required_inputs_schema, is_active)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT (id) DO UPDATE SET
         code = EXCLUDED.code,
         display_name = EXCLUDED.display_name,
         description = EXCLUDED.description,
         workflow_engine_workflow_id = EXCLUDED.workflow_engine_workflow_id,
         required_inputs_schema = EXCLUDED.required_inputs_schema,
         is_active = EXCLUDED.is_active
       WHERE playbooks.tenant_id = EXCLUDED.tenant_id"
      (->uuid (:playbook/id entity))
      (->uuid (:playbook/tenant-id entity))
      (:playbook/code entity)
      (:playbook/display-name entity)
      (or (:playbook/description entity) "")
      (:playbook/workflow-engine-workflow-id entity)
      (or (:playbook/required-inputs-schema entity) "{}")
      (boolean (:playbook/is-active entity))])
    entity)

  ;; Reports
  (get-report [_ tenant-id report-id]
    (when (and tenant-id report-id)
      (row->report
       (jdbc/execute-one!
        ds
        ["SELECT * FROM reports WHERE tenant_id = ? AND id = ?"
         (->uuid tenant-id) (->uuid report-id)]
        qopts))))

  (put-report! [_ entity]
    (jdbc/execute!
     ds
     ["INSERT INTO reports
       (id, tenant_id, dispute_id, kind, status, tenant_snapshot,
        source_filters, storage_path, content_sha256, generated_by_user_id,
        generated_at, failed_at, error)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT (id) DO UPDATE SET
         status = EXCLUDED.status,
         storage_path = EXCLUDED.storage_path,
         content_sha256 = EXCLUDED.content_sha256,
         failed_at = EXCLUDED.failed_at,
         error = EXCLUDED.error
       WHERE reports.tenant_id = EXCLUDED.tenant_id"
      (->uuid (:report/id entity))
      (->uuid (:report/tenant-id entity))
      (->uuid (:report/dispute-id entity))
      (kw->str (:report/kind entity))
      (kw->str (:report/status entity))
      (:report/tenant-snapshot entity)
      (:report/source-filters entity)
      (:report/storage-path entity)
      (:report/content-sha256 entity)
      (some-> (:report/generated-by-user-id entity) str)
      (->ts (or (:report/generated-at entity) (Date/from (Instant/now))))
      (->ts (:report/failed-at entity))
      (:report/error entity)])
    entity)

  ;; Timeline (append-only)
  (append-timeline! [_ entry]
    (jdbc/execute!
     ds
     ["INSERT INTO timeline_entries
       (id, dispute_id, tenant_id, kind, actor_kind, actor_id, body, occurred_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
      (->uuid (:timeline/id entry))
      (->uuid (:timeline/dispute-id entry))
      (->uuid (:timeline/tenant-id entry))
      (kw->str (:timeline/kind entry))
      (kw->str (:timeline/actor-kind entry))
      (str (:timeline/actor-id entry))
      (str (:timeline/body entry))
      (->ts (or (:timeline/occurred-at entry) (Date/from (Instant/now))))])
    entry)

  (list-timeline [_]
    (mapv row->timeline
          (jdbc/execute! ds ["SELECT * FROM timeline_entries ORDER BY seq ASC"] qopts)))

  (list-timeline [_ tenant-id dispute-id]
    (mapv row->timeline
          (jdbc/execute!
           ds
           ["SELECT * FROM timeline_entries
             WHERE tenant_id = ? AND dispute_id = ?
             ORDER BY seq ASC"
            (->uuid tenant-id) (->uuid dispute-id)]
           qopts)))

  ;; Audit Log (append-only)
  (append-audit! [_ event]
    (let [tx (recorder/audit-tx event)]
      (jdbc/with-transaction [conn ds]
        (doseq [row tx]
          (jdbc/execute!
           conn
           ["INSERT INTO audit_log
             (id, tenant_id, actor_kind, actor_id, action, entity_kind,
              entity_id, before_state, after_state, occurred_at)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
            (->uuid (:audit/id row))
            (->uuid (:audit/tenant-id row))
            (kw->str (:audit/actor-kind row))
            (str (:audit/actor-id row))
            (kw->str (:audit/action row))
            (kw->str (:audit/entity-kind row))
            (->uuid (:audit/entity-id row))
            (:audit/before-state row)
            (:audit/after-state row)
            (->ts (:audit/occurred-at row))])))
      tx))

  (list-audit-log [_]
    (mapv row->audit
          (jdbc/execute! ds ["SELECT * FROM audit_log ORDER BY seq ASC"] qopts)))

  (list-audit-log [_ tenant-id entity-kind]
    (if entity-kind
      (mapv row->audit
            (jdbc/execute!
             ds
             ["SELECT * FROM audit_log
               WHERE tenant_id = ? AND entity_kind = ?
               ORDER BY seq ASC"
              (->uuid tenant-id) (kw->str entity-kind)]
             qopts))
      (mapv row->audit
            (jdbc/execute!
             ds
             ["SELECT * FROM audit_log
               WHERE tenant_id = ?
               ORDER BY seq ASC"
              (->uuid tenant-id)]
             qopts))))

  ;; Reference Sequences (atomic increment)
  (next-reference-seq! [_ tenant-id year]
    (:last_seq
     (jdbc/execute-one!
      ds
      ["INSERT INTO reference_sequences (tenant_id, year, last_seq)
        VALUES (?, ?, 1)
        ON CONFLICT (tenant_id, year) DO UPDATE
          SET last_seq = reference_sequences.last_seq + 1
        RETURNING last_seq"
       (->uuid tenant-id) (int year)]
      qopts)))

  ;; SLA Breaches (atomic idempotent claim)
  (claim-sla-breach! [_ dispute-id sla-due-at]
    (some?
     (jdbc/execute-one!
      ds
      ["INSERT INTO sla_breaches (dispute_id, sla_due_at)
        VALUES (?, ?)
        ON CONFLICT (dispute_id, sla_due_at) DO NOTHING
        RETURNING dispute_id"
       (->uuid dispute-id) (->ts sla-due-at)]
      qopts)))

  ;; Hub Deliveries
  (hub-delivery-seen? [_ tenant-id delivery-id]
    (some?
     (jdbc/execute-one!
      ds
      ["SELECT 1 AS seen FROM hub_deliveries WHERE tenant_id = ? AND delivery_id = ?"
       (->uuid tenant-id) (str delivery-id)]
      qopts)))

  (record-hub-delivery! [_ tenant-id delivery-id]
    (jdbc/execute!
     ds
     ["INSERT INTO hub_deliveries (tenant_id, delivery_id)
       VALUES (?, ?)
       ON CONFLICT (tenant_id, delivery_id) DO NOTHING"
      (->uuid tenant-id) (str delivery-id)])
    :ok)

  (claim-hub-delivery! [_ tenant-id delivery-id]
    (some?
     (jdbc/execute-one!
      ds
      ["INSERT INTO hub_deliveries (tenant_id, delivery_id)
        VALUES (?, ?)
        ON CONFLICT (tenant_id, delivery_id) DO NOTHING
        RETURNING delivery_id"
       (->uuid tenant-id) (str delivery-id)]
      qopts)))

  (release-hub-delivery! [_ tenant-id delivery-id]
    (jdbc/execute!
     ds
     ["DELETE FROM hub_deliveries WHERE tenant_id = ? AND delivery_id = ?"
      (->uuid tenant-id) (str delivery-id)])
    :ok)

  (reset-hub-deliveries! [_]
    (jdbc/execute! ds ["TRUNCATE TABLE hub_deliveries"])
    :ok))

(defn new-postgres-store [ds]
  (->PostgresStore ds))
