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
        (.followRedirects HttpClient$Redirect/NEVER)
        .build)))

(def ^:private allowed-schemes #{"http" "https"})

(defn sanitize-url
  "Strip query string, fragment, and userinfo from a URL/URI for safe logging."
  [url-or-uri]
  (let [uri (cond
              (instance? URI url-or-uri) url-or-uri
              (string? url-or-uri) (try (URI/create url-or-uri)
                                        (catch Exception _ nil))
              :else nil)]
    (if (and uri (.getScheme uri) (.getHost uri))
      (str (str/lower-case (.getScheme uri))
           "://"
           (.getHost uri)
           (when (pos? (.getPort uri)) (str ":" (.getPort uri)))
           (or (.getRawPath uri) ""))
      (if (string? url-or-uri)
        (-> url-or-uri
            (str/replace #"[?#].*$" "")
            (str/replace #"://[^/@]*@" "://"))
        "[invalid-url]"))))

(defn validate-url!
  "Validate that URL uses http or https, has a host, and contains no userinfo."
  [url]
  (when-not (and (string? url) (not (str/blank? url)))
    (throw (ex-info "HTTP request URL is required"
                    {:type :adapter/invalid-url})))
  (let [uri (try
              (URI/create url)
              (catch IllegalArgumentException ex
                (throw (ex-info (str "Invalid HTTP request URL: " (sanitize-url url))
                                {:type :adapter/invalid-url
                                 :url (sanitize-url url)}
                                ex))))
        scheme (some-> (.getScheme uri) str/lower-case)
        host (.getHost uri)
        authority (.getRawAuthority uri)]
    (when-not (contains? allowed-schemes scheme)
      (throw (ex-info (str "HTTP request URL scheme is not allowed: " (or scheme "missing"))
                      {:type :adapter/invalid-url
                       :scheme scheme
                       :url (sanitize-url uri)})))
    (when (str/blank? host)
      (throw (ex-info "HTTP request URL must include a host"
                      {:type :adapter/invalid-url
                       :url (sanitize-url uri)})))
    (when (or (some? (.getRawUserInfo uri))
              (and authority (str/includes? authority "@")))
      (throw (ex-info "HTTP request URL must not contain userinfo"
                      {:type :adapter/invalid-url
                       :url (sanitize-url uri)})))
    uri))

(defn- scrub-error-message [^URI uri msg]
  (let [raw-query (.getRawQuery uri)]
    (cond
      (str/blank? msg) "HTTP request failed"
      (not (str/blank? raw-query))
      (-> msg
          (str/replace (str "?" raw-query) "")
          (str/replace raw-query "[redacted]"))
      :else msg)))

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
   - :url (full URL string; must use http or https with no userinfo)
   - :headers (map of header name -> value)
   - :body (map/vector serialized as JSON, or raw string, or nil)
   - :timeout-ms (request timeout in milliseconds, default 5000)
   - :signing-secret (optional HMAC-SHA256 signing secret)"
  [{:keys [method url headers body timeout-ms signing-secret]}]
  (let [^URI uri (validate-url! url)
        safe-url (sanitize-url uri)
        timeout (long (or timeout-ms default-timeout-ms))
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
                    (.uri uri)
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
        (throw (ex-info (str "HTTP request timed out after " timeout "ms: " safe-url)
                        {:type :adapter/timeout
                         :url safe-url
                         :timeout-ms timeout}
                        ex)))
      (catch java.io.IOException ex
        (throw (ex-info (str "HTTP request failed for " safe-url ": "
                             (scrub-error-message uri (.getMessage ex)))
                        {:type :adapter/io-error
                         :url safe-url}
                        ex))))))
