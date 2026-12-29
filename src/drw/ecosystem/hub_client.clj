(ns drw.ecosystem.hub-client
  (:require [clojure.string :as str]
            [drw.ecosystem.http-transport :as http]))

(defn- missing-config [cfg]
  (cond-> []
    (str/blank? (:notification-hub-url cfg)) (conj :notification-hub-url)
    (str/blank? (:notification-hub-api-key cfg)) (conj :notification-hub-api-key)))

(defn- require-config! [cfg]
  (let [missing (missing-config cfg)]
    (when (seq missing)
      (throw (ex-info "Notification Hub configuration is incomplete"
                      {:type :ecosystem/missing-config
                       :service :notification-hub
                       :missing missing}))))
  cfg)

(defn- endpoint [cfg]
  (str (str/replace (:notification-hub-url cfg) #"/$" "") "/api/events"))

(defn- normalize-event [event]
  {:event_type (:event-type event)
   :event_id (:event-id event)
   :payload (:payload event)})

(defn- success-status? [status]
  (and (integer? status) (<= 200 status 299)))

(defn- dispatch-http! [cfg url normalized]
  (try
    (let [resp (http/send-request!
                {:method :post
                 :url url
                 :headers {"X-API-Key" (:notification-hub-api-key cfg)}
                 :body normalized
                 :timeout-ms (or (:notification-hub-timeout-ms cfg)
                                 (:http-timeout-ms cfg)
                                 http/default-timeout-ms)
                 :signing-secret (:notification-hub-signing-secret cfg)})]
      (if (success-status? (:status resp))
        {:status :sent
         :sent? true
         :service :notification-hub
         :endpoint url
         :http-status (:status resp)
         :body (:body resp)
         :event normalized}
        {:status :failed
         :sent? false
         :service :notification-hub
         :endpoint url
         :reason :http-error
         :http-status (:status resp)
         :body (:body resp)
         :event normalized}))
    (catch clojure.lang.ExceptionInfo ex
      {:status :failed
       :sent? false
       :service :notification-hub
       :endpoint url
       :reason (if (= :adapter/timeout (:type (ex-data ex))) :timeout :http-error)
       :error (ex-message ex)
       :event normalized})
    (catch Exception ex
      {:status :failed
       :sent? false
       :service :notification-hub
       :endpoint url
       :reason :http-error
       :error (.getMessage ex)
       :event normalized})))

(defn emit-event! [cfg event]
  (if-not (:notification-hub-enabled cfg)
    {:status :disabled
     :sent? false
     :service :notification-hub
     :event-type (:event-type event)}
    (let [cfg (require-config! cfg)
          url (endpoint cfg)
          normalized (normalize-event event)]
      (if-let [send-fn (:notification-hub-send-fn cfg)]
        (send-fn {:endpoint url
                  :api-key (:notification-hub-api-key cfg)
                  :event normalized})
        (dispatch-http! cfg url normalized)))))
