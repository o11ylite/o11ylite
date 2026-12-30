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
    [o11ylite.store.metrics.formula :as formula]
    [o11ylite.store.metrics.histogram-query :as histogram-query]
    [o11ylite.store.metrics.metadata :as metadata]
    [o11ylite.store.metrics.query-schema :as query-schema]
    [o11ylite.store.metrics.query-validation :as query-validation]
    [o11ylite.store.query-util :as query-util]))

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

(defn- -apply-computed-having
  "Apply a metric-scoped HAVING clause to rows computed in Clojure.
   SQL HAVING cannot reference interpolated quantile values, so filtering
   happens once per bucket after quantile computation."
  [rows having]
  (if having
    (let [pred (formula/having-predicate having)]
      (filterv #(pred (:value %)) rows))
    rows))

(defn- -agg-plan
  "Build the aggregation-specific execution plan for one metric.

   :select is the aggregation value select pair, :having is a metric-scoped
   SQL HAVING clause (nil when values are computed in Clojure), and :finish
   post-processes SQL rows before series conversion. Only histogram
   quantiles need different SQL, HAVING, and row finishing."
  [metric metric-meta bucket-ms having]
  (let [metric-having (when (and having (= (:id metric) (:ref having)))
                        having)
        metric-type (or (:metric_type metric-meta) :gauge)
        agg (:agg metric)]
    (if (histogram-query/percentile-agg? agg)
      {:select [[:raw "list(\"hist.counts\")"] :hist_counts]
       :having nil
       :finish (fn [rows]
                 (-> (histogram-query/rows->quantiles rows metric-meta agg)
                     (-apply-computed-having metric-having)))}
      {:select [(-build-agg-expr metric-type agg bucket-ms) :value]
       :having metric-having
       :finish identity})))

(defn- -base-query
  "Start a metric query pinned to the metric name and time range."
  [metric {:keys [start end]}]
  {:select []
   :from [:o11ylite.metrics]
   :where [:and
           [:= :name (:name metric)]
           [:>= :timestamp (query-util/epoch-ms->timestamp start)]
           [:< :timestamp (query-util/epoch-ms->timestamp end)]]
   :order-by [[:bucket :asc]]})

(defn- -add-having
  "Add SQL HAVING on the aggregated :value column when present."
  [hsql-query having]
  (if having
    (assoc hsql-query :having [(keyword (:op having)) :value (:value having)])
    hsql-query))

(defn- -build-metric-query
  "Compose the HoneySQL query for one metric from its aggregation plan.
   When `single-bucket?` is true, the bucket column is a constant aligned
   window start instead of time_bucket(timestamp), collapsing results to one
   row per group_by combination. Alert evaluation uses this so its HAVING
   applies to the full eval window, not sub-buckets."
  [query metric plan {:keys [bucket-ms single-bucket?]}]
  (let [{:keys [time_range filter group_by]} query
        bucket-select (if single-bucket?
                        [(query-util/align-to-bucket (:start time_range) bucket-ms) :bucket]
                        (query-util/time-bucket-select bucket-ms :timestamp))
        merged-filter (-merge-filters filter (:filter metric))]
    (-> (-base-query metric time_range)
        (query-util/add-filter merged-filter)
        (query-util/add-bucket bucket-select)
        (query-util/add-labels group_by)
        (query-util/add-value (:select plan))
        (-add-having (:having plan)))))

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
  [rows {:keys [id name agg unit] group-by-fields :group-by}]
  (let [grouped (query-util/group-rows-by-labels rows group-by-fields)
        series-name (-format-series-name agg name)]
    (for [[labels rows-for-series] grouped]
      {:id id
       :metric name
       :name series-name
       :unit unit
       :labels labels
       :data (vec (for [row rows-for-series]
                    {:timestamp (:bucket row)
                     :value (:value row)}))})))

(defn- -column-not-found?
  "Check if exception is a DuckDB column-not-found error."
  [e]
  (and (instance? java.sql.SQLException e)
       (some-> (.getMessage e) (.contains "not found in FROM clause"))))

(defn- -run-query-gracefully
  "Run a metric query, returning [] when a referenced column is missing.
   This is a graceful fallback for the narrow race between validation and
   execution; the common case is caught earlier in `validate`."
  [duckdb hsql-query]
  (try
    (query-util/run-query duckdb hsql-query)
    (catch java.sql.SQLException e
      (if (-column-not-found? e)
        []
        (throw e)))))

(defn- -series-unit
  "Resolve the output unit for a metric aggregation.
   Histogram rates are observations per second regardless of the histogram's
   measurement unit."
  [metric-meta agg]
  (if (and (= (:metric_type metric-meta) :histogram) (= agg "rate"))
    histogram-rate-unit
    (:unit metric-meta)))

(defn- -execute-metric
  "Execute query for a single metric, returning a seq of series.
   Plans the aggregation, composes and runs its SQL, post-processes rows,
   then shapes output series. Each emitted series carries the metric's unit
   so downstream consumers are self-contained.
   Returns empty seq if referenced columns don't exist (graceful degradation
   for the narrow race between validate and execute — the common case is
   caught earlier in `validate`)."
  [duckdb sqlite query metric bucket-ms single-bucket?]
  (let [{:keys [id name agg]} metric
        metric-meta (metadata/get-metric sqlite name)
        plan (-agg-plan metric metric-meta bucket-ms (:having query))
        hsql-query (-build-metric-query query metric plan
                                        {:bucket-ms bucket-ms
                                         :single-bucket? single-bucket?})
        sql-rows (-run-query-gracefully duckdb hsql-query)
        rows ((:finish plan) sql-rows)]
    (-rows->series rows {:id id
                         :name name
                         :agg agg
                         :unit (-series-unit metric-meta agg)
                         :group-by (or (:group_by query) [])})))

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
         ;; Per-metric HAVING (SQL or computed) activates only when having.ref
         ;; matches that metric's id (handled inside -agg-plan). Formula-targeted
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
  (let [metric (first (:metrics sample-query))
        plan (-agg-plan metric {:metric_type :gauge :unit "%"} 60000 nil)]
    (-build-metric-query sample-query metric plan
                         {:bucket-ms 60000 :single-bucket? false}))
  ;; => {:select [[[:epoch_ms [:time_bucket ...]] :bucket]
  ;;              [[:raw "\"attr.host.name\""] :attr.host.name]
  ;;              [[:avg :value] :value]]
  ;;     :from [:o11ylite.metrics]
  ;;     :where [:and
  ;;             [:= :name "cpu.utilization"]
  ;;             [:>= :timestamp [:epoch_ms 1702000000000]]
  ;;             [:< :timestamp [:epoch_ms 1702003600000]]]
  ;;     :group-by [:bucket [:raw "\"attr.host.name\""]]
  ;;     :order-by [[:bucket :asc]]}

  ;; Build query for histogram metric
  (let [metric {:id "A" :name "http.duration" :agg "avg"}
        plan (-agg-plan metric {:metric_type :histogram :unit "s"} 60000 nil)]
    (-build-metric-query {:time_range {:start 1702000000000 :end 1702003600000}
                          :metrics [metric]}
                         metric
                         plan
                         {:bucket-ms 60000 :single-bucket? false}))
  ;; => Uses hist.sum / hist.count for avg aggregation

  ;; Bucket size selection (using shared query-util functions)
  (query-util/select-bucket-ms 3600000)   ;; 1 hour => 60000 (1 min buckets, ~60 buckets)
  (query-util/select-bucket-ms 86400000)  ;; 1 day => 1200000 (20 min buckets, ~72 buckets)
  (query-util/select-bucket-ms 604800000) ;; 1 week => 7200000 (2 hour buckets, ~84 buckets)

  (ig/halt-key! :db/duckdb-reader ds)

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
