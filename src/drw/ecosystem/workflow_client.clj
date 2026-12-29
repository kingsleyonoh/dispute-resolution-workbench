(ns drw.ecosystem.workflow-client
  (:require [clojure.string :as str]
            [drw.ecosystem.http-transport :as http])
  (:import [java.net URLEncoder]))

(defn- missing-config [cfg]
  (cond-> []
    (str/blank? (:workflow-engine-url cfg)) (conj :workflow-engine-url)
    (str/blank? (:workflow-engine-api-key cfg)) (conj :workflow-engine-api-key)))

(defn- require-config! [cfg]
  (let [missing (missing-config cfg)]
    (when (seq missing)
      (throw (ex-info "Workflow Engine configuration is incomplete"
                      {:type :ecosystem/missing-config
                       :service :workflow-engine
                       :missing missing}))))
  cfg)

(defn- encode-path-segment! [field value]
  (when-not (and (string? value) (not (str/blank? value)))
    (throw (ex-info (str (name field) " must be a non-empty string")
                    {:type :validation-error
                     :field field})))
  (when (or (= "." value)
            (= ".." value)
            (re-find #"[/\\?#\s\x00-\x1f\x7f]" value))
    (throw (ex-info (str (name field) " contains invalid path characters")
                    {:type :validation-error
                     :field field})))
  (str/replace (URLEncoder/encode value "UTF-8") "+" "%20"))

(defn- endpoint [cfg workflow-id]
  (str (str/replace (:workflow-engine-url cfg) #"/$" "")
       "/api/workflows/" (encode-path-segment! :workflow-id workflow-id) "/execute"))

(defn- execution-endpoint [cfg execution-id]
  (str (str/replace (:workflow-engine-url cfg) #"/$" "")
       "/api/executions/" (encode-path-segment! :execution-id execution-id)))

(defn- snake-key [k]
  (keyword (str/replace (name k) "-" "_")))

(defn- snake-map [m]
  (into {} (map (fn [[k v]] [(snake-key k) v])) m))

(defn- success-status? [status]
  (and (integer? status) (<= 200 status 299)))

(defn- normalize-status [value]
  (cond
    (keyword? value) value
    (string? value) (keyword (str/lower-case value))
    :else :unknown))

(defn- dispatch-trigger-http! [cfg workflow-id data]
  (let [url (endpoint cfg workflow-id)]
    (try
      (let [resp (http/send-request!
                  {:method :post
                   :url url
                   :headers {"X-API-Key" (:workflow-engine-api-key cfg)}
                   :body {:trigger_data data}
                   :timeout-ms (or (:workflow-engine-timeout-ms cfg)
                                   (:http-timeout-ms cfg)
                                   http/default-timeout-ms)
                   :signing-secret (:workflow-engine-signing-secret cfg)})
            body (:body resp)]
        (if (success-status? (:status resp))
          {:status :started
           :sent? true
           :service :workflow-engine
           :endpoint url
           :workflow-id workflow-id
           :http-status (:status resp)
           :execution-id (when (map? body)
                           (or (:execution_id body)
                               (:executionId body)
                               (:id body)))
           :body body
           :trigger_data data}
          {:status :failed
           :sent? false
           :service :workflow-engine
           :endpoint url
           :workflow-id workflow-id
           :reason :http-error
           :http-status (:status resp)
           :body body
           :trigger_data data}))
      (catch clojure.lang.ExceptionInfo ex
        {:status :failed
         :sent? false
         :service :workflow-engine
         :endpoint url
         :workflow-id workflow-id
         :reason (if (= :adapter/timeout (:type (ex-data ex))) :timeout :http-error)
         :error (ex-message ex)
         :trigger_data data})
      (catch Exception ex
        {:status :failed
         :sent? false
         :service :workflow-engine
         :endpoint url
         :workflow-id workflow-id
         :reason :http-error
         :error (.getMessage ex)
         :trigger_data data}))))

(defn- dispatch-status-http! [cfg execution-id]
  (let [url (execution-endpoint cfg execution-id)]
    (try
      (let [resp (http/send-request!
                  {:method :get
                   :url url
                   :headers {"X-API-Key" (:workflow-engine-api-key cfg)}
                   :timeout-ms (or (:workflow-engine-timeout-ms cfg)
                                   (:http-timeout-ms cfg)
                                   http/default-timeout-ms)})
            body (:body resp)]
        (if (success-status? (:status resp))
          (let [exec-status (if (map? body)
                              (normalize-status (:status body))
                              :unknown)
                summary (when (map? body)
                          (or (:summary body)
                              (:resolution_summary body)
                              (:resolution-summary body)))]
            (cond-> {:status exec-status
                     :sent? true
                     :service :workflow-engine
                     :endpoint url
                     :execution-id execution-id
                     :http-status (:status resp)
                     :body body}
              (some? summary) (assoc :summary summary)))
          {:status :error
           :sent? false
           :service :workflow-engine
           :endpoint url
           :execution-id execution-id
           :reason :http-error
           :http-status (:status resp)
           :body body}))
      (catch clojure.lang.ExceptionInfo ex
        {:status :error
         :sent? false
         :service :workflow-engine
         :endpoint url
         :execution-id execution-id
         :reason (if (= :adapter/timeout (:type (ex-data ex))) :timeout :http-error)
         :error (ex-message ex)})
      (catch Exception ex
        {:status :error
         :sent? false
         :service :workflow-engine
         :endpoint url
         :execution-id execution-id
         :reason :http-error
         :error (.getMessage ex)}))))

(defn trigger-workflow! [cfg workflow-id trigger-data]
  (if-not (:workflow-engine-enabled cfg)
    {:status :disabled
     :sent? false
     :service :workflow-engine
     :workflow-id workflow-id}
    (let [cfg (require-config! cfg)
          data (snake-map trigger-data)]
      (if-let [send-fn (:workflow-engine-send-fn cfg)]
        (send-fn {:endpoint (endpoint cfg workflow-id)
                  :workflow-id workflow-id
                  :api-key (:workflow-engine-api-key cfg)
                  :trigger-data data})
        (dispatch-trigger-http! cfg workflow-id data)))))

(defn execution-status! [cfg execution-id]
  (if-not (:workflow-engine-enabled cfg)
    {:status :disabled
     :sent? false
     :service :workflow-engine
     :execution-id execution-id}
    (let [cfg (require-config! cfg)
          _ (execution-endpoint cfg execution-id)]
      (if-let [execution-fn (:workflow-engine-execution-fn cfg)]
        (execution-fn {:execution-id execution-id
                       :api-key (:workflow-engine-api-key cfg)
                       :base-url (:workflow-engine-url cfg)})
        (dispatch-status-http! cfg execution-id)))))
