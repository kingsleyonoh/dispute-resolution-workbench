(ns drw.ecosystem.http-transport
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [drw.security.hmac :as hmac])
  (:import [java.net URI]
           [java.net.http HttpClient HttpClient$Redirect HttpRequest
            HttpRequest$Builder HttpRequest$BodyPublishers
            HttpResponse$BodyHandlers HttpTimeoutException]
           [java.time Duration Instant]
           [java.util Date UUID]))

(def default-timeout-ms 5000)

(defonce ^:private shared-client*
  (delay
    (-> (HttpClient/newBuilder)
        (.connectTimeout (Duration/ofMillis default-timeout-ms))
        (.followRedirects HttpClient$Redirect/NORMAL)
        .build)))

(defn- json-write-val [v]
  (cond
    (uuid? v) (str v)
    (instance? Date v) (.toString (.toInstant ^Date v))
    (instance? Instant v) (.toString ^Instant v)
    (keyword? v) (name v)
    :else v))

(defn encode-json [value]
  (json/write-str value :value-fn (fn [_k val] (json-write-val val))))

(defn decode-json [text]
  (when-not (str/blank? text)
    (try
      (json/read-str text :key-fn keyword)
      (catch Exception _
        text))))

(defn- method-string [method]
  (str/upper-case (name (or method :get))))

(defn- hmac-headers [signing-secret body-str]
  (when-not (str/blank? signing-secret)
    (let [ts (str (quot (System/currentTimeMillis) 1000))
          delivery-id (str (UUID/randomUUID))
          msg (hmac/signed-message ts delivery-id (or body-str ""))]
      {"X-DRW-Timestamp" ts
       "X-DRW-Delivery-Id" delivery-id
       "X-DRW-Signature-256" (hmac/signature signing-secret msg)})))

(defn send-request!
  "Execute a real HTTP request using java.net.http.HttpClient.
   Options:
   - :method (:get, :post, :put, :patch, :delete)
   - :url (full URL string)
   - :headers (map of header name -> value)
   - :body (map/vector serialized as JSON, or raw string, or nil)
   - :timeout-ms (request timeout in milliseconds, default 5000)
   - :signing-secret (optional HMAC-SHA256 signing secret)"
  [{:keys [method url headers body timeout-ms signing-secret]}]
  (let [timeout (long (or timeout-ms default-timeout-ms))
        body-str (cond
                   (nil? body) nil
                   (string? body) body
                   :else (encode-json body))
        all-headers (merge {"Accept" "application/json"}
                           (when (some? body-str)
                             {"Content-Type" "application/json; charset=utf-8"})
                           (hmac-headers signing-secret body-str)
                           headers)
        builder (-> (HttpRequest/newBuilder)
                    (.uri (URI/create url))
                    (.timeout (Duration/ofMillis timeout)))
        builder (reduce (fn [^HttpRequest$Builder b [k v]]
                          (if (some? v)
                            (.header b (str k) (str v))
                            b))
                        builder
                        all-headers)
        publisher (if (some? body-str)
                    (HttpRequest$BodyPublishers/ofString body-str)
                    (HttpRequest$BodyPublishers/noBody))
        req (-> builder
                (.method (method-string method) publisher)
                .build)]
    (try
      (let [resp (.send ^HttpClient @shared-client*
                        req
                        (HttpResponse$BodyHandlers/ofString))
            raw-body (.body resp)
            status (.statusCode resp)]
        {:status status
         :body (decode-json raw-body)
         :raw-body raw-body
         :headers (into {} (map (fn [[k vs]] [k (first vs)]))
                        (.map (.headers resp)))})
      (catch HttpTimeoutException ex
        (throw (ex-info (str "HTTP request timed out after " timeout "ms: " url)
                        {:type :adapter/timeout
                         :url url
                         :timeout-ms timeout}
                        ex))))))
