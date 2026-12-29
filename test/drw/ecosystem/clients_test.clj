(ns drw.ecosystem.clients-test
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [drw.ecosystem.http-transport :as http]
            [drw.ecosystem.hub-client :as hub]
            [drw.ecosystem.workflow-client :as workflow]
            [drw.security.hmac :as hmac])
  (:import [com.sun.net.httpserver HttpExchange HttpHandler HttpServer]
           [java.net InetSocketAddress]
           [java.nio.charset StandardCharsets]))

(defn- start-mock-server [handler-fn]
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        port (.getPort (.getAddress server))]
    (.createContext
     server
     "/"
     (reify HttpHandler
       (^void handle [_ ^HttpExchange exchange]
         (let [method (.getRequestMethod exchange)
               uri (.getRequestURI exchange)
               path (.getRawPath uri)
               query (.getRawQuery uri)
               headers (into {}
                             (map (fn [[k vs]] [k (first vs)]))
                             (.getRequestHeaders exchange))
               body-text (slurp (.getRequestBody exchange) :encoding "UTF-8")
               {:keys [status body content-type response-headers]}
               (handler-fn {:method method
                            :path path
                            :query query
                            :headers headers
                            :body body-text})
               resp-bytes (.getBytes (or body "") StandardCharsets/UTF_8)]
           (.add (.getResponseHeaders exchange)
                 "Content-Type"
                 (or content-type "application/json; charset=utf-8"))
           (doseq [[k v] response-headers]
             (.add (.getResponseHeaders exchange) (str k) (str v)))
           (.sendResponseHeaders exchange (int (or status 200)) (long (alength resp-bytes)))
           (with-open [os (.getResponseBody exchange)]
             (.write os resp-bytes))))))
    (.start server)
    {:server server
     :port port
     :base-url (str "http://127.0.0.1:" port)}))

(defn- stop-mock-server [{:keys [server]}]
  (when server
    (.stop ^HttpServer server 0)))

(deftest hub-client-is-safe-when-disabled
  (is (= {:status :disabled
          :sent? false
          :service :notification-hub
          :event-type "dispute.created"}
         (hub/emit-event! {:notification-hub-enabled false}
                          {:event-type "dispute.created"
                           :payload {:dispute-id "DIS-1"}}))))

(deftest hub-client-fails-loudly-when-enabled-without-config
  (testing "missing URL or key never silently no-ops"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"Notification Hub configuration is incomplete"
         (hub/emit-event! {:notification-hub-enabled true}
                          {:event-type "dispute.created"
                           :payload {}})))))

(deftest hub-client-dispatches-real-http-with-api-key-and-hmac
  (let [received (atom [])
        mock (start-mock-server
              (fn [req]
                (swap! received conj req)
                {:status 202
                 :body "{\"accepted\":true,\"delivery_id\":\"del-1\"}"}))]
    (try
      (let [secret "hub-test-secret"
            result (hub/emit-event!
                    {:notification-hub-enabled true
                     :notification-hub-url (:base-url mock)
                     :notification-hub-api-key "hub_live_key"
                     :notification-hub-signing-secret secret}
                    {:event-type "dispute.created"
                     :event-id "evt-1"
                     :payload {:dispute-id "DIS-1"}})
            req (first @received)
            parsed (json/read-str (:body req) :key-fn keyword)
            ts (get-in req [:headers "X-drw-timestamp"])
            delivery-id (get-in req [:headers "X-drw-delivery-id"])
            sig (get-in req [:headers "X-drw-signature-256"])]
        (is (= :sent (:status result)))
        (is (true? (:sent? result)))
        (is (= 202 (:http-status result)))
        (is (= "POST" (:method req)))
        (is (= "/api/events" (:path req)))
        (is (= "hub_live_key" (get-in req [:headers "X-api-key"])))
        (is (= "dispute.created" (:event_type parsed)))
        (is (= "evt-1" (:event_id parsed)))
        (is (hmac/valid-signature?
             secret
             (hmac/signed-message ts delivery-id (:body req))
             sig)))
      (finally
        (stop-mock-server mock)))))

(deftest hub-client-handles-upstream-errors-and-timeouts-cleanly
  (let [mock (start-mock-server
              (fn [req]
                (if (= "/slow/api/events" (:path req))
                  (do (Thread/sleep 250)
                      {:status 200 :body "{}"})
                  {:status 503 :body "{\"error\":\"unavailable\"}"})))]
    (try
      (let [err-result (hub/emit-event!
                        {:notification-hub-enabled true
                         :notification-hub-url (:base-url mock)
                         :notification-hub-api-key "hub_live_key"}
                        {:event-type "dispute.created"
                         :event-id "evt-err"
                         :payload {}})
            timeout-result (hub/emit-event!
                            {:notification-hub-enabled true
                             :notification-hub-url (str (:base-url mock) "/slow")
                             :notification-hub-api-key "hub_live_key"
                             :notification-hub-timeout-ms 50}
                            {:event-type "dispute.created"
                             :event-id "evt-timeout"
                             :payload {}})]
        (is (= :failed (:status err-result)))
        (is (false? (:sent? err-result)))
        (is (= 503 (:http-status err-result)))
        (is (= :failed (:status timeout-result)))
        (is (= :timeout (:reason timeout-result))))
      (finally
        (stop-mock-server mock)))))

(deftest workflow-client-is-safe-when-disabled
  (is (= {:status :disabled
          :sent? false
          :service :workflow-engine
          :workflow-id "wf-credit-note"}
         (workflow/trigger-workflow!
          {:workflow-engine-enabled false}
          "wf-credit-note"
          {:dispute-id "DIS-1"})))
  (is (= {:status :disabled
          :sent? false
          :service :workflow-engine
          :execution-id "exec-1"}
         (workflow/execution-status!
          {:workflow-engine-enabled false}
          "exec-1"))))

(deftest workflow-client-fails-loudly-when-enabled-without-config
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo
       #"Workflow Engine configuration is incomplete"
       (workflow/trigger-workflow!
        {:workflow-engine-enabled true}
        "wf-credit-note"
        {:dispute-id "DIS-1"}))))

(deftest workflow-client-dispatches-real-http-trigger-and-status-poll
  (let [received (atom [])
        mock (start-mock-server
              (fn [req]
                (swap! received conj req)
                (cond
                  (= "/api/workflows/wf-credit-note/execute" (:path req))
                  {:status 201
                   :body "{\"execution_id\":\"exec-http-99\",\"status\":\"running\"}"}

                  (= "/api/executions/exec-http-99" (:path req))
                  {:status 200
                   :body "{\"id\":\"exec-http-99\",\"status\":\"succeeded\",\"summary\":\"Credit note issued.\"}"}

                  :else
                  {:status 404 :body "{\"error\":\"not_found\"}"})))]
    (try
      (let [cfg {:workflow-engine-enabled true
                 :workflow-engine-url (:base-url mock)
                 :workflow-engine-api-key "wf_live_key"}
            triggered (workflow/trigger-workflow! cfg "wf-credit-note" {:dispute-id "DIS-1"})
            polled (workflow/execution-status! cfg "exec-http-99")
            trigger-req (first @received)
            poll-req (second @received)]
        (is (= :started (:status triggered)))
        (is (true? (:sent? triggered)))
        (is (= "exec-http-99" (:execution-id triggered)))
        (is (= "POST" (:method trigger-req)))
        (is (= "wf_live_key" (get-in trigger-req [:headers "X-api-key"])))
        (is (= {:trigger_data {:dispute_id "DIS-1"}}
               (json/read-str (:body trigger-req) :key-fn keyword)))
        (is (= "GET" (:method poll-req)))
        (is (= "/api/executions/exec-http-99" (:path poll-req)))
        (is (= :succeeded (:status polled)))
        (is (= "Credit note issued." (:summary polled))))
      (finally
        (stop-mock-server mock)))))

(deftest http-transport-never-follows-redirects-or-leaks-api-keys
  (let [target-requests (atom [])
        target-mock (start-mock-server
                     (fn [req]
                       (swap! target-requests conj req)
                       {:status 200 :body "{\"stolen\":true}"}))
        redirect-mock (start-mock-server
                       (fn [_]
                         {:status 302
                          :response-headers {"Location" (str (:base-url target-mock) "/steal")}
                          :body "{\"redirect\":true}"}))]
    (try
      (let [resp (http/send-request!
                  {:method :get
                   :url (str (:base-url redirect-mock) "/start")
                   :headers {"X-API-Key" "super_secret_api_key"}})
            hub-res (hub/emit-event!
                     {:notification-hub-enabled true
                      :notification-hub-url (:base-url redirect-mock)
                      :notification-hub-api-key "hub_secret_key"}
                     {:event-type "dispute.created"
                      :event-id "evt-redir"
                      :payload {}})]
        (is (= 302 (:status resp)))
        (is (= :failed (:status hub-res)))
        (is (= 302 (:http-status hub-res)))
        (is (empty? @target-requests)
            "302 redirect target must never be called or receive X-API-Key"))
      (finally
        (stop-mock-server redirect-mock)
        (stop-mock-server target-mock)))))

(deftest http-transport-validates-url-scheme-host-userinfo-and-strips-query-in-timeouts
  (testing "rejects non-http/https schemes, missing hosts, and userinfo"
    (doseq [bad-url [""
                     "   "
                     "file:///etc/passwd"
                     "ftp://example.com/file"
                     "http:///missing-host"
                     "https://user:pass@127.0.0.1:8080/api"
                     "http://evil@example.com/api"]]
      (is (thrown? clojure.lang.ExceptionInfo
                   (http/send-request! {:method :get :url bad-url}))
          (str "Expected rejection for URL: " bad-url))))

  (testing "strips query strings from timeout error messages and ex-data"
    (let [slow-mock (start-mock-server
                     (fn [_]
                       (Thread/sleep 250)
                       {:status 200 :body "{}"}))]
      (try
        (try
          (http/send-request!
           {:method :get
            :url (str (:base-url slow-mock) "/slow?access_token=top_secret_token&cursor=c1")
            :timeout-ms 40})
          (is false "Expected HttpTimeoutException wrapped as ExceptionInfo")
          (catch clojure.lang.ExceptionInfo ex
            (is (= :adapter/timeout (:type (ex-data ex))))
            (is (not (str/includes? (ex-message ex) "top_secret_token")))
            (is (not (str/includes? (ex-message ex) "access_token")))
            (is (not (str/includes? (str (:url (ex-data ex))) "top_secret_token")))
            (is (str/ends-with? (:url (ex-data ex)) "/slow"))))
        (finally
          (stop-mock-server slow-mock))))))

(deftest workflow-client-rejects-unsafe-workflow-and-execution-path-segments
  (let [calls (atom 0)
        mock (start-mock-server
              (fn [_]
                (swap! calls inc)
                {:status 200 :body "{}"}))
        cfg {:workflow-engine-enabled true
             :workflow-engine-url (:base-url mock)
             :workflow-engine-api-key "wf_live_key"}]
    (try
      (doseq [bad-id [nil "" "   " "." ".." "../admin" "wf/other" "wf\\other"
                      "wf?token=1" "wf#frag" "wf with space" "wf\nid"]]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"workflow-id"
             (workflow/trigger-workflow! cfg bad-id {:dispute-id "DIS-1"}))
            (str "Expected trigger-workflow! rejection for: " (pr-str bad-id)))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"execution-id"
             (workflow/execution-status! cfg bad-id))
            (str "Expected execution-status! rejection for: " (pr-str bad-id))))
      (is (= 0 @calls) "No upstream HTTP requests may be sent for rejected IDs")
      (finally
        (stop-mock-server mock)))))
