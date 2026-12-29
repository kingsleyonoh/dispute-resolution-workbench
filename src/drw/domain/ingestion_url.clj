(ns drw.domain.ingestion-url
  (:require [clojure.string :as str])
  (:import [java.net Inet4Address Inet6Address InetAddress URI]))

(defn- reject! [message]
  (throw (ex-info message {:type :validation-error :field :base-url})))

(defn uri-host [value]
  (when value
    (let [uri (try
                (URI. value)
                (catch Exception _
                  (reject! "base-url must be a valid URI")))]
      (when-not (= "https" (some-> (.getScheme uri) str/lower-case))
        (reject! "base-url must use https"))
      (when (or (some? (.getRawUserInfo uri))
                (and (.getRawAuthority uri)
                     (str/includes? (.getRawAuthority uri) "@")))
        (reject! "base-url must not contain userinfo"))
      (when (str/blank? (.getHost uri))
        (reject! "base-url host is required"))
      (.toLowerCase (.getHost uri)))))

(defn- strip-host-wrappers [host]
  (let [trimmed (str/lower-case (str/trim host))
        unbracketed (if (and (str/starts-with? trimmed "[")
                             (str/ends-with? trimmed "]"))
                      (subs trimmed 1 (dec (count trimmed)))
                      trimmed)
        no-zone (first (str/split unbracketed #"%" 2))]
    (str/replace no-zone #"\.+$" "")))

(defn- private-ipv4-octets? [a b _c _d]
  (or (= a 0)                             ;; 0.0.0.0/8
      (= a 10)                            ;; 10.0.0.0/8
      (= a 127)                           ;; 127.0.0.0/8
      (and (= a 100) (<= 64 b 127))       ;; 100.64.0.0/10 (CGNAT / Tailscale)
      (and (= a 169) (= b 254))           ;; 169.254.0.0/16 (link-local / IMDS)
      (and (= a 172) (<= 16 b 31))        ;; 172.16.0.0/12
      (and (= a 192) (= b 168))))         ;; 192.168.0.0/16

(defn- parse-ipv4-octets [host]
  (when-let [[_ a b c d] (re-matches #"(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})" host)]
    (let [nums [(Long/parseLong a) (Long/parseLong b)
                (Long/parseLong c) (Long/parseLong d)]]
      (when (every? #(<= 0 % 255) nums)
        nums))))

(defn- ipv4-mapped-v6-octets [^bytes bs]
  (when (and (= 16 (alength bs))
             (every? #(zero? (aget bs %)) (range 10))
             (= 0xff (bit-and (aget bs 10) 0xff))
             (= 0xff (bit-and (aget bs 11) 0xff)))
    [(bit-and (aget bs 12) 0xff)
     (bit-and (aget bs 13) 0xff)
     (bit-and (aget bs 14) 0xff)
     (bit-and (aget bs 15) 0xff)]))

(defn- private-ipv6-literal? [host]
  (try
    (let [addr (InetAddress/getByName host)
          ^bytes bs (.getAddress addr)]
      (cond
        (instance? Inet4Address addr)
        (apply private-ipv4-octets? (map #(bit-and % 0xff) bs))

        (instance? Inet6Address addr)
        (let [b0 (bit-and (aget bs 0) 0xff)
              b1 (bit-and (aget bs 1) 0xff)
              mapped (ipv4-mapped-v6-octets bs)]
          (boolean
           (or (.isLoopbackAddress addr)                    ;; ::1
               (.isAnyLocalAddress addr)                    ;; ::
               (.isLinkLocalAddress addr)                   ;; fe80::/10
               (.isSiteLocalAddress addr)                   ;; fec0::/10
               (.isMulticastAddress addr)                   ;; ff00::/8
               (= 0xfc (bit-and b0 0xfe))                   ;; fc00::/7 (ULA)
               (and (= 0xfe b0) (= 0x80 (bit-and b1 0xc0))) ;; fe80::/10
               (when mapped (apply private-ipv4-octets? mapped)))))

        :else true))
    (catch Exception _
      ;; Fail closed on malformed IPv6-like host literals
      true)))

(defn private-host? [host]
  (boolean
   (when (and (string? host) (not (str/blank? host)))
     (let [clean (strip-host-wrappers host)]
       (cond
         (or (str/blank? clean)
             (= "localhost" clean)
             (str/ends-with? clean ".localhost")
             (str/ends-with? clean ".local"))
         true

         (str/includes? clean ":")
         (private-ipv6-literal? clean)

         :else
         (if-let [[a b c d] (parse-ipv4-octets clean)]
           (private-ipv4-octets? a b c d)
           false))))))
