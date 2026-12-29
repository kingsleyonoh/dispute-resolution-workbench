(ns ^:e2e drw.e2e-api.postgres-persistence-test
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [drw.db.migrations :as migrations]
            [drw.db.postgres :as postgres]
            [drw.domain.counterparties :as counterparties]
            [drw.domain.disputes :as disputes]
            [drw.domain.exceptions :as exceptions]
            [drw.domain.ingestion-sources :as ingestion]
            [drw.domain.playbooks :as playbooks]
            [drw.domain.reports :as reports]
            [drw.domain.resolution :as resolution]
            [drw.domain.sla :as sla]
            [drw.domain.state :as state]
            [drw.http.interceptors.ratelimit :as ratelimit]
            [drw.http.server :as server]
            [drw.jobs.ingestion-registry :as registry]
            [drw.security.hmac :as hmac]
            [drw.tenants.store :as tenants]
            [next.jdbc :as jdbc])
  (:import [com.sun.net.httpserver HttpExchange HttpHandler HttpServer]
           [com.zaxxer.hikari HikariDataSource]
           [java.net InetSocketAddress URI]
           [java.net.http HttpClient HttpRequest HttpRequest$BodyPublishers
            HttpResponse$BodyHandlers]
           [java.nio.charset StandardCharsets]
           [java.sql Timestamp]
           [java.time Instant]
           [java.util Date UUID]))

(defn- http-req
  ([method url] (http-req method url nil nil))
  ([method url body headers]
   (let [builder (-> (HttpRequest/newBuilder)
                     (.uri (URI/create url)))
         builder (reduce (fn [b [k v]] (.header b k v))
                         builder
                         (or headers {}))
         publisher (if body
                     (HttpRequest$BodyPublishers/ofString body)
                     (HttpRequest$BodyPublishers/noBody))]
     (-> (HttpClient/newHttpClient)
         (.send (-> builder (.method method publisher) .build)
                (HttpResponse$BodyHandlers/ofString))))))

(defn- start-mock-http [handler-fn]
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        port (.getPort (.getAddress server))]
    (.createContext
     server
     "/"
     (reify HttpHandler
       (^void handle [_ ^HttpExchange exchange]
         (let [uri (.getRequestURI exchange)
               body-text (slurp (.getRequestBody exchange) :encoding "UTF-8")
               {:keys [status body]}
               (handler-fn {:method (.getRequestMethod exchange)
                            :path (.getRawPath uri)
                            :body body-text})
               resp-bytes (.getBytes (or body "{}") StandardCharsets/UTF_8)]
           (.add (.getResponseHeaders exchange) "Content-Type" "application/json; charset=utf-8")
           (.sendResponseHeaders exchange (int (or status 200)) (long (alength resp-bytes)))
           (with-open [os (.getResponseBody exchange)]
             (.write os resp-bytes))))))
    (.start server)
    {:server server :base-url (str "http://127.0.0.1:" port)}))

(deftest postgres-persistence-survives-full-app-restart-with-immutable-audit
  (if-let [db-url (not-empty (System/getenv "DATABASE_URL"))]
    (let [mock-events (atom [])
          mock (start-mock-http
                (fn [{:keys [path body]}]
                  (swap! mock-events conj {:path path :body body})
                  (cond
                    (= "/api/events" path)
                    {:status 202 :body "{\"accepted\":true}"}

                    (str/starts-with? path "/api/workflows/")
                    {:status 201 :body "{\"execution_id\":\"pg-exec-1\",\"status\":\"running\"}"}

                    (= "/api/executions/pg-exec-1" path)
                    {:status 200 :body "{\"id\":\"pg-exec-1\",\"status\":\"succeeded\",\"summary\":\"Resolved via PG test\"}"}

                    (= "/api/discrepancies" path)
                    {:status 200 :body "{\"discrepancies\":[{\"invoice_id\":\"PG-INV-1\",\"vendor_id\":\"pg-vnd-1\",\"discrepancy_amount_cents\":7500,\"currency\":\"EUR\",\"observed_at\":\"2026-12-28T10:00:00Z\"}],\"next_cursor\":\"pg-cur-2\"}"}

                    :else
                    {:status 404 :body "{}"})))
          hub-secret "pg-hub-secret"
          base-cfg {:database-url db-url
                    :database-pool 5
                    :self-registration-enabled true
                    :api-key-prefix "drw_live_"
                    :hub-ingress-secret hub-secret
                    :notification-hub-enabled true
                    :notification-hub-url (:base-url mock)
                    :notification-hub-api-key "pg_hub_key"
                    :workflow-engine-enabled true
                    :workflow-engine-url (:base-url mock)
                    :workflow-engine-api-key "pg_wf_key"
                    :invoice-recon-enabled true
                    :invoice-recon-url (:base-url mock)
                    :invoice-recon-api-key "pg_inv_key"}
          actor {:actor-kind :user :actor-id "pg-restart-test"}
          port1 31570
          port2 31571]
      (try
        (testing "SQL migrations are idempotent and safe under concurrent replica boots"
          (let [ds (postgres/start-datasource! base-cfg)]
            (try
              (let [first-run (migrations/migrate! ds)
                    second-run (migrations/migrate! ds)
                    concurrent-futs (doall (repeatedly 6 #(future (migrations/migrate! ds))))
                    concurrent-results (mapv deref concurrent-futs)]
                (is (= :ok (:status first-run)))
                (is (= :ok (:status second-run)))
                (is (empty? (:applied second-run)))
                (is (every? #(= :ok (:status %)) concurrent-results))
                (is (every? #(empty? (:applied %)) concurrent-results)))
              (finally
                (postgres/stop-datasource! ds)))))

        (testing "use-postgres! closes prior owned HikariCP datasource before swapping"
          (let [{prev-ds :datasource} (state/configure-postgres! base-cfg)
                external-ds (postgres/start-datasource! base-cfg)]
            (try
              (is (false? (.isClosed ^HikariDataSource prev-ds)))
              (state/use-postgres! external-ds)
              (is (true? (.isClosed ^HikariDataSource prev-ds))
                  "Previous owned HikariCP pool must be closed by use-postgres!")
              (finally
                (state/close-store!)
                (postgres/stop-datasource! external-ds)))))

        ;; Start Instance #1 backed by real PostgreSQL
        (ratelimit/reset-limits!)
        (let [srv1 (server/start! (assoc base-cfg :port port1))]
          (state/reset-store!)
          (tenants/reset-store!)
          (is (= :postgres (state/store-kind)))

          (let [reg-resp (http-req "POST" (str "http://127.0.0.1:" port1 "/api/tenants/register")
                                   "{\"name\":\"Restart Proof Co\",\"legal_name\":\"Restart Proof GmbH\"}"
                                   {"Content-Type" "application/json"})
                reg-body (json/read-str (.body reg-resp) :key-fn keyword)
                api-key (:apiKey reg-body)
                tenant-id (UUID/fromString (:id reg-body))
                tenant-slug (:slug reg-body)

                ;; 1. Counterparty
                cp (counterparties/create!
                    {:tenant-id tenant-id
                     :canonical-name "Durable Vendor AG"
                     :kind :vendor
                     :external-refs {:invoice-recon "pg-vnd-1"}}
                    actor)

                ;; 2. Dispute + as-of timestamps + transitions + comment
                d1 (disputes/create-dispute!
                    {:tenant-id tenant-id
                     :title "Durable PG Dispute"
                     :description "Must survive restart"
                     :category :billing
                     :severity :high
                     :currency "EUR"
                     :counterparty-id (:counterparty/id cp)
                     :created-by :user}
                    actor)
                _ (Thread/sleep 25)
                as-of-open (Date.)
                _ (Thread/sleep 25)
                _ (disputes/assign!
                   tenant-id
                   (:dispute/id d1)
                   {:user-id #uuid "33333333-3333-3333-3333-333333333333"
                    :assigned-at #inst "2026-01-01T00:00:00.000-00:00"}
                   actor)
                _ (disputes/transition! tenant-id (:dispute/id d1) {:to :investigating} actor)
                _ (disputes/comment! tenant-id (:dispute/id d1) {:body "Persisted note"} actor)

                ;; 3. Exception + attach + correlation
                ex1 (exceptions/create-manual!
                     {:tenant-id tenant-id
                      :source-ref "PG-MAN-1"
                      :kind :manual
                      :currency "EUR"
                      :monetary-impact-cents 5000
                      :observed-at (Date.)}
                     actor)
                _ (exceptions/attach-to-dispute!
                   tenant-id
                   {:exception-id (:exception/id ex1)
                    :dispute-id (:dispute/id d1)}
                   actor)
                corr-res (exceptions/ingest!
                          {:tenant-id tenant-id
                           :source-system :invoice-recon
                           :source-ref "PG-CORR-1"
                           :kind :invoice-discrepancy
                           :currency "EUR"
                           :counterparty-id (:counterparty/id cp)
                           :monetary-impact-cents 5000
                           :observed-at (Date.)}
                          actor)

                ;; 4. Ingestion Source & Ingestion Run over real loopback HTTP
                ing-cfg (registry/with-source-registry base-cfg)
                inv-source (first (filter #(= :invoice-recon (:ingestion-source/source-system %))
                                          (ingestion/list-sources tenant-id ing-cfg)))
                ing-run (ingestion/pull-now! tenant-id (:ingestion-source/id inv-source) ing-cfg)

                ;; 5. Playbook + Resolution over real loopback HTTP
                pb (playbooks/save!
                    tenant-id
                    {:code "pg-credit-note"
                     :display-name "PG Credit Note"
                     :workflow-engine-workflow-id "wf-pg-credit"}
                    actor)
                res-start (resolution/start-resolution!
                           tenant-id (:dispute/id d1) pb {} base-cfg actor)
                _ (resolution/poll-active! base-cfg actor)

                ;; 6. SLA breach idempotency (second dispute overdue)
                d-sla (disputes/create-dispute!
                       {:tenant-id tenant-id
                        :title "Overdue SLA Dispute"
                        :description "SLA persistence test"
                        :category :billing
                        :severity :critical
                        :currency "EUR"
                        :created-by :user}
                       actor)
                _ (disputes/assign!
                   tenant-id
                   (:dispute/id d-sla)
                   {:user-id #uuid "33333333-3333-3333-3333-333333333333"
                    :assigned-at #inst "2026-01-01T00:00:00.000-00:00"}
                   actor)
                sla-first (sla/mark-overdue! base-cfg {:now (Date.)})

                ;; 7. Report
                report-tenant (merge (tenants/tenant-by-id tenant-id)
                                     {:tenant/full-legal-name "Restart Proof GmbH"
                                      :tenant/address "Berlin, Germany"
                                      :tenant/registration "HRB 99999"
                                      :tenant/contact "ops@restart-proof.example"
                                      :tenant/wordmark-url "https://restart-proof.example/logo.svg"
                                      :tenant/brand-primary-hex "#0f172a"
                                      :tenant/locale "en-US"
                                      :tenant/timezone "UTC"})
                rep (reports/generate-dispute-audit-pdf!
                     {:report-storage-dir "target/pg-test-reports"
                      :pdf-render-fn (fn [req] (.getBytes (str "PDF:" (:html req)) "UTF-8"))}
                     [report-tenant]
                     tenant-id
                     (:dispute/id d1)
                     actor)

                ;; 8. Hub delivery replay protection
                hub-body "{\"source_system\":\"invoice-recon\",\"source_ref\":\"PG-HUB-1\",\"kind\":\"invoice-discrepancy\",\"currency\":\"EUR\",\"observed_at\":\"2026-12-28T10:00:00Z\"}"
                ts (str (quot (System/currentTimeMillis) 1000))
                delivery-id "pg-deliv-1"
                sig (hmac/signature hub-secret (hmac/signed-message ts delivery-id hub-body))
                hub-resp-1 (http-req "POST" (str "http://127.0.0.1:" port1 "/api/exceptions/from-hub")
                                     hub-body
                                     {"Content-Type" "application/json"
                                      "X-Hub-Tenant-Slug" tenant-slug
                                      "X-Hub-Timestamp" ts
                                      "X-Hub-Delivery-Id" delivery-id
                                      "X-Hub-Signature-256" sig})]
            (is (= 201 (.statusCode reg-resp)))
            (is (= :correlation-pending (:status corr-res)))
            (is (= :succeeded (:ingestion-run/status ing-run)))
            (is (= "pg-exec-1" (:execution-id res-start)))
            (is (= 1 (count sla-first)))
            (is (= :ready (:report/status rep)))
            (is (= 201 (.statusCode hub-resp-1)))

            ;; SHUT DOWN INSTANCE #1 COMPLETELY (closes HikariCP pool & clears store ref!)
            (server/stop! srv1)

            (testing "late active-store call after close-store! throws instead of opening an unowned pool"
              (is (thrown-with-msg?
                   clojure.lang.ExceptionInfo
                   #"closed"
                   (state/active-store))))

            ;; START INSTANCE #2 COMPLETELY FRESH AGAINST SAME POSTGRES DB!
            (ratelimit/reset-limits!)
            (let [srv2 (server/start! (assoc base-cfg :port port2))]
              (try
                (testing "all 12 domain collections + tenants + hub replay survived full restart"
                  (is (= :postgres (state/store-kind)))

                  ;; Tenant API key auth works after restart
                  (let [me (http-req "GET" (str "http://127.0.0.1:" port2 "/api/tenants/me")
                                     nil {"X-API-Key" api-key})]
                    (is (= 200 (.statusCode me)))
                    (is (str/includes? (.body me) "Restart Proof Co")))

                  ;; Readiness reports postgres backend
                  (let [ready (http-req "GET" (str "http://127.0.0.1:" port2 "/api/health/ready"))]
                    (is (str/includes? (.body ready) "\"backend\":\"postgres\"")))

                  ;; Counterparty persisted
                  (is (= "Durable Vendor AG"
                         (:counterparty/canonical-name
                          (counterparties/get-by-id tenant-id (:counterparty/id cp)))))

                  ;; Dispute + resolution persisted
                  (let [reloaded (disputes/get-by-id tenant-id (:dispute/id d1))]
                    (is (= :resolved (:dispute/status reloaded)))
                    (is (= "Resolved via PG test" (:dispute/resolution-summary reloaded)))
                    (is (= 5000 (:dispute/monetary-impact-cents reloaded))))

                  ;; Immutable as-of history persisted across restart (Date and Instant)
                  (let [hist (disputes/history tenant-id (:dispute/id d1))
                        open-snap (disputes/as-of tenant-id (:dispute/id d1) as-of-open)
                        open-snap-instant (disputes/as-of tenant-id (:dispute/id d1) (.toInstant as-of-open))]
                    (is (>= (count hist) 4))
                    (is (= :open (:dispute/status open-snap)))
                    (is (= (:dispute/reference d1) (:dispute/reference open-snap)))
                    (is (= :open (:dispute/status open-snap-instant))))

                  ;; Cross-tenant ON CONFLICT defense-in-depth never overwrites another tenant's row
                  (let [other-tenant-id (UUID/randomUUID)
                        tampered (assoc (disputes/get-by-id tenant-id (:dispute/id d1))
                                        :dispute/tenant-id other-tenant-id
                                        :dispute/title "Cross-tenant hijack attempt")]
                    (state/put-dispute! tampered)
                    (is (= "Durable PG Dispute"
                           (:dispute/title (disputes/get-by-id tenant-id (:dispute/id d1))))))

                  ;; Concurrent hub_deliveries replay over HTTP against Postgres never 409s
                  (let [conc-body "{\"source_system\":\"invoice-recon\",\"source_ref\":\"PG-HUB-CONC-1\",\"kind\":\"invoice-discrepancy\",\"currency\":\"EUR\",\"observed_at\":\"2026-12-28T10:00:00Z\"}"
                        conc-ts (str (quot (System/currentTimeMillis) 1000))
                        conc-deliv "pg-deliv-conc-1"
                        conc-sig (hmac/signature hub-secret (hmac/signed-message conc-ts conc-deliv conc-body))
                        conc-futs (doall
                                   (repeatedly
                                    6
                                    #(future
                                       (http-req "POST" (str "http://127.0.0.1:" port2 "/api/exceptions/from-hub")
                                                 conc-body
                                                 {"Content-Type" "application/json"
                                                  "X-Hub-Tenant-Slug" tenant-slug
                                                  "X-Hub-Timestamp" conc-ts
                                                  "X-Hub-Delivery-Id" conc-deliv
                                                  "X-Hub-Signature-256" conc-sig}))))
                        conc-statuses (mapv #(.statusCode @%) conc-futs)]
                    (is (= 1 (count (filter #{201} conc-statuses))))
                    (is (= 5 (count (filter #{200} conc-statuses))))
                    (is (not-any? #{409} conc-statuses)))

                  ;; Timeline persisted
                  (is (some #(= "Persisted note" (:timeline/body %))
                            (disputes/list-timeline tenant-id (:dispute/id d1))))

                  ;; Audit log persisted
                  (is (>= (count (disputes/list-audit-log tenant-id)) 4))

                  ;; Exceptions persisted
                  (is (some? (exceptions/get-by-id tenant-id (:exception/id ex1))))

                  ;; Correlations persisted
                  (is (seq (exceptions/list-correlations tenant-id {:status :pending})))

                  ;; Ingestion sources & runs persisted
                  (let [reloaded-src (ingestion/get-source tenant-id (:ingestion-source/id inv-source) ing-cfg)]
                    (is (= "pg-cur-2" (:ingestion-source/cursor reloaded-src))))
                  (is (= 1 (count (ingestion/list-runs tenant-id {:source-system :invoice-recon}))))

                  ;; Playbook persisted
                  (is (= "pg-credit-note"
                         (:playbook/code (playbooks/get-by-id tenant-id (:playbook/id pb)))))

                  ;; Report persisted
                  (is (= :ready (:report/status (reports/get-report tenant-id (:report/id rep)))))

                  ;; Reference sequence continues monotonically without collision
                  (let [d-after (disputes/create-dispute!
                                 {:tenant-id tenant-id
                                  :title "Post-restart Dispute"
                                  :description "Verifies sequence"
                                  :category :billing
                                  :severity :low
                                  :currency "EUR"
                                  :created-by :user}
                                 actor)]
                    (is (not= (:dispute/reference d1) (:dispute/reference d-after)))
                    (is (not= (:dispute/reference d-sla) (:dispute/reference d-after))))

                  ;; SLA breach idempotency persists across restart (does not re-breach!)
                  (is (empty? (sla/mark-overdue! base-cfg {:now (Date.)})))

                  ;; Hub delivery replay protection persists across restart
                  (let [hub-resp-2 (http-req "POST" (str "http://127.0.0.1:" port2 "/api/exceptions/from-hub")
                                             hub-body
                                             {"Content-Type" "application/json"
                                              "X-Hub-Tenant-Slug" tenant-slug
                                              "X-Hub-Timestamp" ts
                                              "X-Hub-Delivery-Id" delivery-id
                                              "X-Hub-Signature-256" sig})]
                    (is (= 200 (.statusCode hub-resp-2)))
                    (is (str/includes? (.body hub-resp-2) "\"duplicate\"")))

                  ;; Ecosystem events were really dispatched over HTTP
                  (is (some #(= "/api/events" (:path %)) @mock-events))
                  (is (some #(= "/api/workflows/wf-pg-credit/execute" (:path %)) @mock-events)))

                (testing "PostgreSQL triggers strictly forbid UPDATE and DELETE on append-only tables"
                  (let [ds (postgres/start-datasource! base-cfg)]
                    (try
                      (is (thrown-with-msg?
                           org.postgresql.util.PSQLException
                           #"append-only"
                           (jdbc/execute! ds ["UPDATE audit_log SET action = 'tampered'"])))
                      (is (thrown-with-msg?
                           org.postgresql.util.PSQLException
                           #"append-only"
                           (jdbc/execute! ds ["DELETE FROM audit_log"])))
                      (is (thrown-with-msg?
                           org.postgresql.util.PSQLException
                           #"append-only"
                           (jdbc/execute! ds ["UPDATE timeline_entries SET body = 'tampered'"])))
                      (is (thrown-with-msg?
                           org.postgresql.util.PSQLException
                           #"append-only"
                           (jdbc/execute! ds ["DELETE FROM dispute_history"])))
                      (finally
                        (postgres/stop-datasource! ds)))))
                (finally
                  (server/stop! srv2)
                  (state/init-from-env!))))))
        (finally
          (.stop ^HttpServer (:server mock) 0))))
    (testing "without DATABASE_URL configured, explicit memory fallback remains healthy for standalone unit runs"
      (is (= :memory (state/store-kind)))
      (is (= :up (:status (state/health-check!)))))))

(deftest dispute-snapshot-map-handles-timestamp-instant-and-date
  (let [inst (Instant/parse "2026-12-28T10:15:30Z")
        ts (Timestamp/from inst)
        dt (Date/from inst)
        entity {:dispute/id (UUID/randomUUID)
                :dispute/tenant-id (UUID/randomUUID)
                :dispute/reference "DRW-2026-00001"
                :dispute/title "Instant and Timestamp test"
                :dispute/description "Verifies coercion"
                :dispute/status :open
                :dispute/category :billing
                :dispute/severity :medium
                :dispute/monetary-impact-cents 100
                :dispute/currency "EUR"
                :dispute/sla-due-at inst
                :dispute/assigned-at ts
                :dispute/created-at dt
                :dispute/created-by :user
                :dispute/resolved-at inst}
        snap (postgres/dispute->snapshot-map entity)]
    (is (= "2026-12-28T10:15:30Z" (:sla_due_at snap)))
    (is (= "2026-12-28T10:15:30Z" (:assigned_at snap)))
    (is (= "2026-12-28T10:15:30Z" (:created_at snap)))
    (is (= "2026-12-28T10:15:30Z" (:resolved_at snap)))))
