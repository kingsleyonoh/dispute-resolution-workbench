(ns drw.ecosystem.nats-connection
  (:require [clojure.string :as str]
            [drw.ecosystem.http-transport :as http])
  (:import [io.nats.client Connection Message MessageHandler Nats Options$Builder]
           [java.nio.charset StandardCharsets]
           [java.time Duration]))

(defn- blank? [value]
  (or (nil? value) (and (string? value) (str/blank? value))))

(defn- missing-config [cfg]
  (cond-> []
    (blank? (:nats-url cfg)) (conj :nats-url)))

(defn- require-config! [cfg]
  (let [missing (missing-config cfg)]
    (when (seq missing)
      (throw (ex-info "NATS configuration is incomplete"
                      {:type :nats/missing-config
                       :missing missing}))))
  cfg)

(defn- connect-options [cfg]
  {:url (:nats-url cfg)
   :creds-path (:nats-creds-path cfg)
   :stream-name (get cfg :nats-stream-name "ECOSYSTEM_EVENTS")
   :timeout-ms (long (or (:nats-timeout-ms cfg) 5000))})

(defn- jnats-connect! [{:keys [url creds-path timeout-ms]}]
  (let [^Options$Builder builder (-> (Options$Builder.)
                                     (.server url)
                                     (.connectionTimeout (Duration/ofMillis timeout-ms))
                                     (.maxReconnects 3))
        builder (if-not (blank? creds-path)
                  (.authHandler builder (Nats/credentials creds-path))
                  builder)
        ^Connection conn (Nats/connect (.build builder))
        dispatchers (atom [])
        closed? (atom false)]
    {:raw-connection conn
     :publish-fn (fn [subject payload _opts]
                   (let [bytes (.getBytes (if (string? payload)
                                            payload
                                            (http/encode-json payload))
                                          StandardCharsets/UTF_8)]
                     (.publish conn ^String subject bytes)
                     (.flush conn (Duration/ofMillis timeout-ms))
                     {:status :published :subject subject}))
     :subscribe-fn (fn [subject handler opts]
                     (let [on-error (:on-error opts)
                           mh (reify MessageHandler
                                (^void onMessage [_ ^Message msg]
                                  (try
                                    (let [raw (String. (.getData msg) StandardCharsets/UTF_8)
                                          parsed (http/decode-json raw)]
                                      (handler {:subject (.getSubject msg)
                                                :payload parsed}))
                                    (catch Throwable ex
                                      (if on-error
                                        (try (on-error ex msg) (catch Throwable _ nil))
                                        (binding [*out* *err*]
                                          (println "NATS message handler error on subject"
                                                   (.getSubject msg) ":" (.getMessage ex))))))))
                           dispatcher (.createDispatcher conn mh)]
                       (.subscribe dispatcher ^String subject)
                       (swap! dispatchers conj dispatcher)
                       {:status :subscribed :subject subject}))
     :close-fn (fn []
                 (when (compare-and-set! closed? false true)
                   (try
                     (doseq [d @dispatchers]
                       (try (.closeDispatcher conn d) (catch Exception _ nil)))
                     (finally
                       (try (.close conn) (catch Exception _ nil)))))
                 {:status :closed})}))

(defn connect! [cfg]
  (if-not (:nats-enabled cfg)
    {:status :disabled
     :enabled? false
     :connection nil}
    (let [cfg (require-config! cfg)
          opts (connect-options cfg)
          connect-fn (or (:nats-connect-fn cfg) jnats-connect!)
          client (connect-fn opts)]
      {:status :connected
       :enabled? true
       :connection client
       :stream-name (:stream-name opts)})))

(defn- require-client-fn! [conn key]
  (or (get-in conn [:connection key])
      (throw (ex-info "NATS client function is missing"
                      {:type :nats/missing-client-fn
                       :function key}))))

(defn publish!
  ([conn subject payload] (publish! conn subject payload {}))
  ([conn subject payload opts]
   (if (= :disabled (:status conn))
     {:status :disabled}
     ((require-client-fn! conn :publish-fn) subject payload opts))))

(defn subscribe!
  ([conn subject handler] (subscribe! conn subject handler {}))
  ([conn subject handler opts]
   (if (= :disabled (:status conn))
     {:status :disabled :subject subject}
     ((require-client-fn! conn :subscribe-fn) subject handler opts))))

(defn close! [conn]
  (if (or (nil? conn) (= :disabled (:status conn)))
    {:status :disabled}
    ((require-client-fn! conn :close-fn))))
