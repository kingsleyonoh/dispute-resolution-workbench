(ns drw.db.migrations
  (:require [clojure.java.io :as io]
            [next.jdbc :as jdbc])
  (:import [java.security MessageDigest]))

(def migration-files
  [{:version "001_initial_schema"
    :resource "db/migrations/001_initial_schema.sql"}])

(defn- sha256-hex [^String text]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256")
                        (.getBytes text "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) digest))))

(defn- read-sql [resource-path]
  (if-let [res (io/resource resource-path)]
    (slurp res)
    (throw (ex-info "Migration resource not found"
                    {:type :db/migration-not-found
                     :resource resource-path}))))

(def ^:private migration-advisory-lock-key 7284910234812031)

(defn- acquire-migration-lock! [tx]
  (jdbc/execute-one!
   tx
   ["SELECT pg_advisory_xact_lock(?)" migration-advisory-lock-key]))

(defn- ensure-migrations-table! [connectable]
  (jdbc/execute!
   connectable
   ["CREATE TABLE IF NOT EXISTS schema_migrations (
       version TEXT PRIMARY KEY,
       checksum TEXT NOT NULL,
       applied_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
     )"]))

(defn- read-applied-versions [connectable]
  (->> (jdbc/execute! connectable ["SELECT version, checksum FROM schema_migrations ORDER BY version"])
       (map (fn [row]
              [(:schema_migrations/version row)
               (:schema_migrations/checksum row)]))
       (into {})))

(defn applied-versions [ds]
  (ensure-migrations-table! ds)
  (read-applied-versions ds))

(defn- execute-script! [conn ^String sql]
  (with-open [stmt (.createStatement conn)]
    (.execute stmt sql)))

(defn migrate! [ds]
  (jdbc/with-transaction [tx ds]
    (acquire-migration-lock! tx)
    (ensure-migrations-table! tx)
    (let [existing (read-applied-versions tx)
          applied (atom [])]
      (doseq [{:keys [version resource]} migration-files]
        (let [sql (read-sql resource)
              checksum (sha256-hex sql)]
          (if-let [prev-checksum (get existing version)]
            (when (not= prev-checksum checksum)
              (throw (ex-info "Migration checksum mismatch"
                              {:type :db/migration-checksum-mismatch
                               :version version
                               :expected prev-checksum
                               :actual checksum})))
            (do
              (execute-script! tx sql)
              (jdbc/execute!
               tx
               ["INSERT INTO schema_migrations (version, checksum) VALUES (?, ?)"
                version checksum])
              (swap! applied conj version)))))
      {:status :ok
       :applied @applied
       :total-applied (+ (count existing) (count @applied))})))
