;; ---------------------------------------------------------
;; o11ylite.store.metrics.query
;;
;; Metrics querying: retrieval and aggregation for time-series data.
;;
;; Key differences from events query:
;;   - Metric name is required (queries specific metrics, not all data)
;;   - Aggregation depends on metric type (gauge/sum/histogram)
;;   - Results are always time-series format (bucketed)
;;   - Supports multiple metrics in one query (for future formula support)
;;
;; V1 Scope:
;;   - Single or multiple metrics with aggregations
;;   - Global filters + per-metric filters
;;   - Shared group-by across metrics
;;   - Auto or manual time bucketing
;;   - Optional formulas computed over the resulting series (A / B * 100)
;;   - Histogram quantiles (p50/p90/p99) and histogram rate
;; ---------------------------------------------------------

(ns o11ylite.store.metrics.query
  (:require
    [honey.sql :as sql]
    [next.jdbc :as jdbc]
    [o11ylite.store.metrics.formula :as formula]
    [o11ylite.store.metrics.histogram :as histogram]
    [o11ylite.store.metrics.metadata :as metadata]
    [o11ylite.store.metrics.query-schema :as query-schema]
    [o11ylite.store.metrics.query-validation :as query-validation]
    [o11ylite.store.query-util :as query-util])
  (:import
    [org.duckdb DuckDBArray]))

;; ---------------------------------------------------------
;; Validation

(defn validate
  "Validate a metrics query request.
   Performs schema validation, then metadata- and schema-aware validation.
   Returns nil if valid, or {:error ...} if invalid."
  [sqlite duckdb query]
  (or (query-schema/validate query-schema/metrics-query query)
      (query-validation/validate-with-metadata sqlite duckdb query)))


;; ---------------------------------------------------------
;; Query Building

(def ^:private percentile-quantiles
  "Histogram quantile aggregations and their quantile values.
   Names align with the events query aggregation functions."
  {"p50" 0.50
   "p90" 0.90
   "p99" 0.99})

(defn- -quantile-agg?
  [agg]
  (contains? percentile-quantiles agg))

(defn- -bucket-seconds
  "Bucket duration in seconds, clamped to a minimum of 1 second.
   Fractional-second buckets use their actual width (e.g. 1500 ms -> 1.5s);
   sub-second buckets use the 1-second floor."
  [bucket-ms]
  (max 1.0 (/ bucket-ms 1000.0)))

(def ^:private histogram-rate-unit
  "Histogram rate series are observations per second, independent of the
   histogram's measurement unit (e.g. latency in ms or body size in By)."
  "1/s")

(defn- -build-histogram-agg-expr
  "Build SQL aggregation expression for non-quantile histogram aggregations.
   Histograms store distribution data in hist.* columns:
     - hist.count: total observation count
     - hist.sum: sum of all observed values
     - hist.min: minimum observed value
     - hist.max: maximum observed value

   rate is observation count per second. Quantiles are computed from
   hist.counts in Clojure instead of SQL aggregation."
  [agg bucket-ms]
  (case agg
    "count" [:sum [:raw "\"hist.count\""]]
    "sum"   [:sum [:raw "\"hist.sum\""]]
    "avg"   [:/ [:sum [:raw "\"hist.sum\""]] [:sum [:raw "\"hist.count\""]]]
    "min"   [:min [:raw "\"hist.min\""]]
    "max"   [:max [:raw "\"hist.max\""]]
    "rate"  [:/ [:sum [:raw "\"hist.count\""]] (-bucket-seconds bucket-ms)]))

(defn- -build-gauge-sum-agg-expr
  "Build aggregation expression for gauge/sum metrics.
   Aggregates on the `value` column.
   Rate is sum divided by bucket seconds."
  [agg bucket-ms]
  (let [bucket-seconds (-bucket-seconds bucket-ms)]
    (case agg
      "sum" [:sum :value]
      "avg" [:avg :value]
      "min" [:min :value]
      "max" [:max :value]
      "last" [:last :value]
      "rate" [:/ [:sum :value] bucket-seconds]
      "count" [:count :*])))

(defn- -build-agg-expr
  "Build aggregation expression for a metric based on its type.
   Dispatches to histogram-specific or gauge/sum logic."
  [metric-type agg bucket-ms]
  (if (= metric-type :histogram)
    (-build-histogram-agg-expr agg bucket-ms)
    (-build-gauge-sum-agg-expr agg bucket-ms)))

(defn- -merge-filters
  "Merge global filter with per-metric filter using AND.
   Returns nil if both are nil."
  [global-filter metric-filter]
  (cond
    (and global-filter metric-filter)
    {:and [global-filter metric-filter]}

    global-filter global-filter
    metric-filter metric-filter
    :else nil))

(defn- -apply-quantile-having
  "Apply a metric-scoped HAVING clause to quantile rows in Clojure.
   SQL HAVING cannot reference the interpolated value computed after the
   query, so quantile filtering happens once per bucket here."
  [rows metric-id having]
  (if (and having (= metric-id (:ref having)))
    (let [{:keys [op value]} having]
      (filterv (fn [row]
                 (let [actual (:value row)]
                   (case op
                     ">" (> actual value)
                     "<" (< actual value)
                     ">=" (>= actual value)
                     "<=" (<= actual value)
                     "=" (== actual value)
                     "!=" (not (== actual value))
                     false)))
               rows))
    rows))

(defn- -build-metric-query
  "Build HoneySQL query for a single metric.
   Returns a query that produces time-bucketed, aggregated results.
   When `single-bucket?` is true, the bucket column is a constant (the
   aligned window start) instead of time_bucket(timestamp), collapsing
   the result to one row per group_by combination. Alert evaluation uses
   this so its HAVING applies to the full eval window, not sub-buckets.

   Supports HAVING for post-aggregation filtering (applied only when the
   having clause references this metric's ID)."
  [{:keys [time_range filter group_by having]} metric metric-type bucket-ms single-bucket?]
  (let [{metric-name :name metric-id :id agg :agg metric-filter :filter} metric
        merged-filter (-merge-filters filter metric-filter)
        quantile? (-quantile-agg? agg)
        ;; Apply HAVING only if it references this metric's ID
        metric-having (when (and having (= metric-id (:ref having)) (not quantile?))
                        having)
        time-bucket-expr (query-util/time-bucket-expr bucket-ms :timestamp)
        bucket-epoch-expr [:epoch_ms time-bucket-expr]
        ;; In single-bucket mode, replace time_bucket(...) with the aligned
        ;; window start so callers see a uniform shape: one column named
        ;; :bucket, group-by includes :bucket, and downstream rows->series
        ;; works without a special case. Empty windows yield zero rows.
        bucket-value-expr (if single-bucket?
                            (query-util/align-to-bucket (:start time_range) bucket-ms)
                            bucket-epoch-expr)
        bucket-expr [bucket-value-expr :bucket]
        agg-expr (if quantile?
                   [[:raw "list(\"hist.counts\")"] :hist_counts]
                   [(-build-agg-expr metric-type agg bucket-ms) :value])
        group-by-fields (or group_by [])
        group-cols (map query-util/field->col group-by-fields)
        group-select (map (fn [field col] [col (keyword field)]) group-by-fields group-cols)
        select-clause (into [bucket-expr] (concat group-select [agg-expr]))
        group-by-clause (into [:bucket] group-cols)
        base-query {:select (vec select-clause)
                    :from [:o11ylite.metrics]
                    :where [:and
                            [:= :name metric-name]
                            [:>= :timestamp (query-util/epoch-ms->timestamp (:start time_range))]
                            [:< :timestamp (query-util/epoch-ms->timestamp (:end time_range))]]
                    :group-by group-by-clause
                    :order-by [[:bucket :asc]]}]
    (cond-> base-query
      merged-filter (update :where conj (query-util/build-filter-clause merged-filter))
      metric-having (assoc :having [(keyword (:op metric-having))
                                    :value
                                    (:value metric-having)]))))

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

(defn- -quantile-rows
  "Compute histogram quantile values for rows grouped by bucket and labels.
   Each row carries list(hist.counts) in :hist_counts; merge bucket counts
   across all rows in the bucket/group before interpolating. Rows with no
   valid observations or missing boundaries are omitted (gap semantics)."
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

(defn- -format-series-name
  "Format series name as agg(metric), e.g., avg(cpu.utilization).
   Matches the events query format for UI consistency."
  [agg metric-name]
  (str agg "(" metric-name ")"))

(defn- -rows->series
  "Transform query result rows into series format for a single metric.
   Creates one series per unique label combination.

   Rows use the original field names as column aliases (e.g., :attr.k8s.pod.name),
   matching the events query approach.

   Each series carries its own :unit (nil if the metric has no declared unit)
   so consumers can render unit-aware values without a side-channel lookup."
  [rows metric-id metric-name metric-agg metric-unit group-by-fields]
  (let [label-keys (map keyword group-by-fields)
        grouped (group-by #(select-keys % label-keys) rows)
        series-name (-format-series-name metric-agg metric-name)]
    (for [[labels rows-for-series] grouped]
      {:id metric-id
       :metric metric-name
       :name series-name
       :unit metric-unit
       :labels labels
       :data (vec (for [row rows-for-series]
                    {:timestamp (:bucket row)
                     :value (:value row)}))})))

(defn- -column-not-found?
  "Check if exception is a DuckDB column-not-found error."
  [e]
  (and (instance? java.sql.SQLException e)
       (some-> (.getMessage e) (.contains "not found in FROM clause"))))


(defn- -execute-metric
  "Execute query for a single metric, returning a seq of series.
   Looks up metric type from metadata to select appropriate aggregation columns.
   Each emitted series carries the metric's :unit so downstream consumers
   are self-contained.
   Returns empty seq if referenced columns don't exist (graceful degradation
   for the narrow race between validate and execute — the common case is
   caught earlier in `validate`)."
  [duckdb sqlite query metric bucket-ms single-bucket?]
  (let [{:keys [id name agg]} metric
        ;; Lookup metric metadata; default to :gauge for unknown metrics (graceful degradation)
        metric-meta (metadata/get-metric sqlite name)
        metric-type (or (:metric_type metric-meta) :gauge)
        metric-unit (if (and (= metric-type :histogram) (= agg "rate"))
                      histogram-rate-unit
                      (:unit metric-meta))
        quantile? (-quantile-agg? agg)
        having (:having query)
        hsql-query (-build-metric-query query metric metric-type bucket-ms single-bucket?)
        [sql-str & params] (sql/format hsql-query {:dialect :ansi})
        group-by-fields (or (:group_by query) [])]
    (try
      (let [rows (jdbc/execute! duckdb (into [sql-str] params))
            rows (if quantile?
                   (-> (-quantile-rows rows metric-meta agg)
                       (-apply-quantile-having id having))
                   rows)]
        (-rows->series rows id name agg metric-unit group-by-fields))
      (catch java.sql.SQLException e
        (if (-column-not-found? e)
          []
          (throw e))))))

;; ---------------------------------------------------------
;; Query Execution

(defn execute
  "Execute a metrics query.
   Assumes query has already been validated against metrics-query schema.

   Arguments:
     duckdb - DuckDB datasource
     sqlite - SQLite datasource (for metric metadata lookups to determine type)
     query  - Validated query map
     opts   - (optional) {:single-bucket? bool}
              When :single-bucket? is true, every metric query collapses
              to one row per group_by combination over the full time range
              instead of producing a time series of sub-buckets. Used by
              alert evaluation so HAVING applies to the full eval window.

    Returns:
     {:data {:bucket_ms N
             :start_ms N
             :end_ms N
             :series [{:id \"A\"
                       :metric \"cpu.utilization\"
                       :name \"avg(cpu.utilization)\"
                       :unit \"%\"
                       :labels {:attr.host.name \"server-1\"}
                       :data [{:timestamp N :value N} ...]}
                      ;; If :formulas were supplied, synthetic series are
                      ;; appended after metric series. They carry :id (e.g.
                      ;; \"F1\"), :metric nil, :formula <expr>, :name (\"F1\"
                      ;; or \"F1: <user-name>\"), and a :unit (explicit or
                      ;; inferred from operands when all share the same unit).
                      ...]}
      :metadata {:query_time_ms N}}"
  ([duckdb sqlite query]
   (execute duckdb sqlite query nil))
  ([duckdb sqlite query opts]
   (let [start-time (System/currentTimeMillis)
         {:keys [time_range bucket_ms metrics having]} query
         single-bucket? (boolean (:single-bucket? opts))
         range-ms (- (:end time_range) (:start time_range))
         resolved-bucket-ms (cond
                              single-bucket? range-ms
                              bucket_ms bucket_ms
                              :else (query-util/select-bucket-ms range-ms))
         start-ms (query-util/align-to-bucket (:start time_range) resolved-bucket-ms)
         end-ms (query-util/align-to-bucket (:end time_range) resolved-bucket-ms)
         ;; Per-metric SQL HAVING activates only when having.ref matches that
         ;; metric's id (handled inside -build-metric-query). Formula-targeted
         ;; HAVING is applied below, after formulas are evaluated.
         raw-series (vec (mapcat #(-execute-metric duckdb sqlite query % resolved-bucket-ms single-bucket?)
                                 metrics))
         formulas (or (:formulas query) [])
         ;; apply-formulas appends synthetic series and infers each formula's
         ;; :unit from its operands when not explicitly set.
         with-formulas (formula/apply-formulas raw-series formulas)
         ;; Post-formula HAVING when ref points at a formula id
         formula-ids (set (map :id formulas))
         all-series (if (and having (formula-ids (:ref having)))
                      (formula/apply-having-to-formula with-formulas having)
                      with-formulas)
         query-time-ms (- (System/currentTimeMillis) start-time)]
     {:data {:bucket_ms resolved-bucket-ms
             :start_ms start-ms
             :end_ms end-ms
             :series all-series}
      :metadata {:query_time_ms query-time-ms}})))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (require '[integrant.repl.state :refer [system]])

  (def ds (:db/duckdb-reader system))

  ;; Example: Single metric query
  (def sample-query
    {:time_range {:start 1702000000000 :end 1702003600000}
     :metrics [{:id "A"
                :name "cpu.utilization"
                :agg "avg"}]
     :group_by ["attr.host.name"]})

  ;; Validate (pass nil for sqlite to skip metadata validation)
  (validate nil sample-query)
  ;; => nil

  ;; Execute query (returns empty series when no data)
  (execute ds nil sample-query)
  ;; => {:data {:bucket_ms 60000
  ;;            :start_ms 1702000000000
  ;;            :end_ms 1702003600000
  ;;            :series []}
  ;;     :metadata {:query_time_ms N}}

  ;; Example: Multi-metric query for error rate
  (def error-rate-query
    {:time_range {:start 1702000000000 :end 1702003600000}
     :bucket_ms 60000
     :filter {:field "attr.env" :op "=" :value "prod"}
     :metrics [{:id "A"
                :name "http.server.errors"
                :agg "sum"
                :filter {:field "attr.status_code" :op ">=" :value "500"}}
               {:id "B"
                :name "http.server.requests"
                :agg "sum"}]
     :group_by ["attr.service"]})

  (validate nil error-rate-query)
  ;; => nil

  ;; Build query for inspection (gauge metric)
  (-build-metric-query sample-query (first (:metrics sample-query)) :gauge 60000 false)
  ;; => {:select [[[:epoch_ms [:time_bucket ...]] :bucket]
  ;;              [[:raw "\"attr.host.name\""] :g0]
  ;;              [[:avg :value] :value]]
  ;;     :from [:o11ylite.metrics]
  ;;     :where [:and
  ;;             [:= :name "cpu.utilization"]
  ;;             [:>= :timestamp [:epoch_ms 1702000000000]]
  ;;             [:< :timestamp [:epoch_ms 1702003600000]]]
  ;;     :group-by [:bucket :g0]
  ;;     :order-by [[:bucket :asc]]}

  ;; Build query for histogram metric
  (-build-metric-query {:time_range {:start 1702000000000 :end 1702003600000}
                        :metrics [{:id "A" :name "http.duration" :agg "avg"}]}
                       {:id "A" :name "http.duration" :agg "avg"}
                       :histogram
                       60000
                       false)
  ;; => Uses hist.sum / hist.count for avg aggregation

  ;; Bucket size selection (using shared query-util functions)
  (query-util/select-bucket-ms 3600000)   ;; 1 hour => 60000 (1 min buckets, ~60 buckets)
  (query-util/select-bucket-ms 86400000)  ;; 1 day => 1200000 (20 min buckets, ~72 buckets)
  (query-util/select-bucket-ms 604800000) ;; 1 week => 7200000 (2 hour buckets, ~84 buckets)

  (ig/halt-key! :db/duckdb-reader ds)

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
