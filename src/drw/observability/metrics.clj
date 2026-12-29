(ns drw.observability.metrics
  (:require [clojure.string :as str]
            [drw.domain.disputes :as disputes]
            [drw.domain.state :as state]))

(defn- line [name value]
  (str name " " value))

(defn render []
  (str/join
   "\n"
   [(line "# HELP drw_disputes_total Total disputes" "")
    (line "# TYPE drw_disputes_total gauge" "")
    (line "drw_disputes_total" (state/dispute-count))
    (line "# HELP drw_open_disputes_total Open disputes" "")
    (line "# TYPE drw_open_disputes_total gauge" "")
    (line "drw_open_disputes_total"
          (state/open-dispute-count disputes/terminal-statuses))
    (line "# HELP drw_ingestion_sources_total Ingestion sources" "")
    (line "# TYPE drw_ingestion_sources_total gauge" "")
    (line "drw_ingestion_sources_total" (state/ingestion-source-count))
    ""]))
