;; ---------------------------------------------------------
;; o11ylite.store.metrics.histogram-query
;;
;; Quantile aggregation over stored histogram rows.
;; Bridges DuckDB's list(hist.counts) query rows and metric metadata
;; boundaries to the pure merging/interpolation in histogram.clj.
;; ---------------------------------------------------------

(ns o11ylite.store.metrics.histogram-query
  (:require
    [o11ylite.store.metrics.histogram :as histogram])
  (:import
    [org.duckdb DuckDBArray]))

;; ---------------------------------------------------------
;; Aggregation Names

(def ^:private percentile-quantiles
  "Histogram quantile aggregations and their quantile values.
   Names align with the events query aggregation functions."
  {"p50" 0.50
   "p90" 0.90
   "p99" 0.99})

(defn percentile-agg?
  "Whether agg is a supported histogram quantile aggregation."
  [agg]
  (contains? percentile-quantiles agg))

;; ---------------------------------------------------------
;; Query Rows -> Quantile Rows

(defn- -duckdb-array->clj
  "Recursively convert DuckDB array values to Clojure vectors."
  [value]
  (cond
    (instance? DuckDBArray value)
    (mapv -duckdb-array->clj (.getArray ^DuckDBArray value))

    (sequential? value)
    (mapv -duckdb-array->clj value)

    :else
    value))

(defn rows->quantiles
  "Compute histogram quantile values for query rows grouped by bucket and labels.

   Each SQL row carries the bucket's list(hist.counts) in :hist_counts;
   merge those bucket count vectors before interpolating. Rows with no valid
   observations or missing boundaries are omitted (gap semantics). Returned
   rows drop :hist_counts and carry the computed value in :value."
  [rows metric-meta agg]
  (let [boundaries (:hist_boundaries metric-meta)
        q (get percentile-quantiles agg)]
    (if (and q (seq boundaries))
      (keep (fn [row]
              (let [counts-seq (some-> (:hist_counts row) -duckdb-array->clj)
                    merged (histogram/merge-bucket-counts boundaries counts-seq)
                    value (when merged
                            (histogram/quantile boundaries merged q))]
                (when (some? value)
                  (-> row
                      (dissoc :hist_counts)
                      (assoc :value value)))))
            rows)
      [])))

(defn rows->merged-counts
  "Convert and merge stored hist.counts lists from query rows using the
   metric's explicit boundaries. Each row's `:hist_counts` value is a list of
   count vectors (from `list(hist.counts)`); nil or mismatched count vectors
   are ignored. Returns nil when no valid counts remain."
  [rows boundaries]
  (histogram/merge-bucket-counts
    boundaries
    (mapcat (fn [row]
              (or (some-> (:hist_counts row) -duckdb-array->clj)
                  []))
            rows)))

(defn quantiles-from-merged-counts
  "Compute all supported percentile values from one already-merged bucket count
   vector using stored metadata boundaries.

   Returns a map of :latency_p50 / :latency_p90 / :latency_p99. Values are nil
   when boundaries or merged counts are missing or quantiles are undefined."
  [metric-meta merged-counts]
  (let [boundaries (:hist_boundaries metric-meta)]
    (reduce-kv
      (fn [acc agg q]
        (assoc acc
               (keyword (str "latency_" agg))
               (when (and (seq boundaries) merged-counts)
                 (some-> (histogram/quantile boundaries merged-counts q) double))))
      {}
      percentile-quantiles)))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (percentile-agg? "p50")
  ;; => true

  (vec (rows->quantiles [{:bucket 1000 :hist_counts [[4 0 0 0]
                                                      [0 8 4 4]]}]
                        {:hist_boundaries [10 20 30]}
                        "p50"))
  ;; => [{:bucket 1000, :value 17.5}]

  (quantiles-from-merged-counts {:hist_boundaries [10 20 30]} [4 8 4 4])
  ;; => {:latency_p50 17.5, :latency_p90 30.0, :latency_p99 30.0}

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
