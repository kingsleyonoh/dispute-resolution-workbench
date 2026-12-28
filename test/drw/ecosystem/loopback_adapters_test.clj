(ns drw.ecosystem.loopback-adapters-test
  (:require [clojure.test :refer [deftest is testing]]
            [drw.domain.exceptions :as exceptions]
            [drw.domain.state :as state]
            [drw.fixtures :as fixtures]
            [drw.jobs.contract-lifecycle-backfill :as contract-poll]
            [drw.jobs.invoice-recon-poll :as invoice-poll]
            [drw.jobs.transaction-recon-poll :as tx-poll]
            [drw.jobs.webhook-engine-dlq-poll :as dlq-poll])
  (:import [com.sun.net.httpserver HttpExchange HttpHandler HttpServer]
           [java.net InetSocketAddress]
           [java.nio.charset StandardCharsets]))

(def tenant-id (:tenant/id (get (fixtures/tenants-by-slug) "acme-gmbh-de")))

(defn- start-upstream-mock [handler-fn]
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        port (.getPort (.getAddress server))]
    (.createContext
     server
     "/"
     (reify HttpHandler
       (^void handle [_ ^HttpExchange exchange]
         (let [uri (.getRequestURI exchange)
               headers (into {}
                             (map (fn [[k vs]] [k (first vs)]))
                             (.getRequestHeaders exchange))
               {:keys [status body]}
               (handler-fn {:method (.getRequestMethod exchange)
                            :path (.getRawPath uri)
                            :query (.getRawQuery uri)
                            :headers headers})
               resp-bytes (.getBytes (or body "{}") StandardCharsets/UTF_8)]
           (.add (.getResponseHeaders exchange) "Content-Type" "application/json; charset=utf-8")
           (.sendResponseHeaders exchange (int (or status 200)) (long (alength resp-bytes)))
           (with-open [os (.getResponseBody exchange)]
             (.write os resp-bytes))))))
    (.start server)
    {:server server :base-url (str "http://127.0.0.1:" port)}))

(deftest all-four-upstream-adapters-poll-over-real-http-without-injected-stubs
  (state/reset-store!)
  (let [calls (atom [])
        invoice-attempts (atom 0)
        mock (start-upstream-mock
              (fn [{:keys [path query headers] :as req}]
                (swap! calls conj req)
                (case path
                  "/api/discrepancies"
                  (if (= 1 (swap! invoice-attempts inc))
                    {:status 503 :body "{\"error\":\"temporary\"}"}
                    {:status 200
                     :body "{\"discrepancies\":[{\"invoice_id\":\"HTTP-INV-1\",\"vendor_id\":\"vnd-1\",\"discrepancy_amount_cents\":12500,\"currency\":\"EUR\",\"observed_at\":\"2026-12-28T10:00:00Z\"}],\"next_cursor\":\"inv-cur-2\"}"})

                  "/api/obligations"
                  {:status 200
                   :body "{\"obligations\":[{\"obligation_id\":\"HTTP-OBL-1\",\"counterparty_id\":\"cp-1\",\"financial_exposure_cents\":50000,\"currency\":\"EUR\",\"observed_at\":\"2026-12-28T10:05:00Z\"}],\"next_cursor\":\"obl-cur-2\"}"}

                  "/api/v1/discrepancies"
                  {:status 200
                   :body "{\"discrepancies\":[{\"discrepancy_id\":\"HTTP-TX-1\",\"counterparty_name\":\"Nordic Bank\",\"amount_cents\":8900,\"currency\":\"EUR\",\"observed_at\":\"2026-12-28T10:10:00Z\"}],\"next_cursor\":\"tx-cur-2\"}"}

                  "/api/dead-letters"
                  {:status 200
                   :body "{\"dead_letters\":[{\"dead_letter_id\":\"HTTP-DLQ-1\",\"counterparty_id\":\"cp-1\",\"amount_cents\":0,\"currency\":\"EUR\",\"observed_at\":\"2026-12-28T10:15:00Z\"}],\"next_cursor\":\"dlq-cur-2\"}"}

                  {:status 404 :body "{}"})))]
    (try
      (let [base (:base-url mock)
            cfg {:invoice-recon-enabled true
                 :invoice-recon-url base
                 :invoice-recon-api-key "inv_key"
                 :contract-lifecycle-enabled true
                 :contract-lifecycle-url base
                 :contract-lifecycle-api-key "ctr_key"
                 :transaction-recon-enabled true
                 :transaction-recon-url base
                 :transaction-recon-api-key "tx_key"
                 :webhook-engine-enabled true
                 :webhook-engine-url base
                 :webhook-engine-api-key "wh_key"}
            inv-res (invoice-poll/run-once! cfg {:tenant-id tenant-id :cursor "c0" :max-attempts 2 :backoff-ms 1})
            ctr-res (contract-poll/run-once! cfg {:tenant-id tenant-id :max-attempts 1})
            tx-res (tx-poll/run-once! cfg {:tenant-id tenant-id :max-attempts 1})
            dlq-res (dlq-poll/run-once! cfg {:tenant-id tenant-id :max-attempts 1})]
        (testing "all 4 adapters succeed with real HTTP and store exceptions"
          (is (= :succeeded (:status inv-res)))
          (is (= 1 (:exceptions-stored inv-res)))
          (is (= "inv-cur-2" (:cursor inv-res)))
          (is (= 2 @invoice-attempts))

          (is (= :succeeded (:status ctr-res)))
          (is (= 1 (:exceptions-stored ctr-res)))
          (is (= "obl-cur-2" (:cursor ctr-res)))

          (is (= :succeeded (:status tx-res)))
          (is (= 1 (:exceptions-stored tx-res)))
          (is (= "tx-cur-2" (:cursor tx-res)))

          (is (= :succeeded (:status dlq-res)))
          (is (= 1 (:exceptions-stored dlq-res)))
          (is (= "dlq-cur-2" (:cursor dlq-res))))

        (testing "all 4 upstream requests carried their API keys"
          (is (= #{"inv_key" "ctr_key" "tx_key" "wh_key"}
                 (set (map #(get-in % [:headers "X-api-key"]) @calls)))))

        (testing "all 4 exceptions were stored for tenant"
          (is (= #{"HTTP-INV-1" "HTTP-OBL-1" "HTTP-TX-1" "HTTP-DLQ-1"}
                 (set (map :exception/source-ref (exceptions/list-by-tenant tenant-id)))))))
      (finally
        (.stop ^HttpServer (:server mock) 0)))))

(deftest disabled-upstream-adapters-noop-without-network-calls
  (let [calls (atom 0)
        mock (start-upstream-mock
              (fn [_]
                (swap! calls inc)
                {:status 200 :body "{}"}))
        cfg {:invoice-recon-enabled false
             :invoice-recon-url (:base-url mock)
             :contract-lifecycle-enabled false
             :contract-lifecycle-url (:base-url mock)
             :transaction-recon-enabled false
             :transaction-recon-url (:base-url mock)
             :webhook-engine-enabled false
             :webhook-engine-url (:base-url mock)}]
    (try
      (is (= :disabled (:status (invoice-poll/run-once! cfg {:tenant-id tenant-id}))))
      (is (= :disabled (:status (contract-poll/run-once! cfg {:tenant-id tenant-id}))))
      (is (= :disabled (:status (tx-poll/run-once! cfg {:tenant-id tenant-id}))))
      (is (= :disabled (:status (dlq-poll/run-once! cfg {:tenant-id tenant-id}))))
      (is (= 0 @calls))
      (finally
        (.stop ^HttpServer (:server mock) 0)))))
