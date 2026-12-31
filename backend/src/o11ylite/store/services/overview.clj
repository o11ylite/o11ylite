;; ---------------------------------------------------------
;; o11ylite.store.services.overview
;;
;; Service detail overview for the Services page.
;; Derives request rate, 5xx error ratio, latency quantiles and per-endpoint
;; breakdown from the service-side `http.server.request.duration` histogram.
;; Coverage metadata distinguishes no data, missing server metric, stale data,
;; missing route/status attributes, and missing traces/logs so the UI never
;; renders absence of data as healthy zeroes.
;; ---------------------------------------------------------

(ns o11ylite.store.services.overview
  (:require
    [next.jdbc :as jdbc]
    [o11ylite.store.metrics.histogram-query :as histogram-query]
    [o11ylite.store.metrics.metadata :as metadata]
    [o11ylite.store.query-util :as query-util]
    [o11ylite.store.schema :as schema]
    [o11ylite.store.services :as services]))

;; ---------------------------------------------------------
;; Constants

(def server-request-metric
  "Server-side request duration histogram used for the overview."
  "http.server.request.duration")

(def ^:private method-field
  "attr.http.request.method")

(def ^:private route-field
  "attr.http.route")

(def ^:private status-field
  "attr.http.response.status_code")

(def ^:private trace-signal-types
  #{"span" "span_event"})

;; ---------------------------------------------------------
;; SQL Helpers

(defn- -col
  "Quote a trusted attribute column name."
  [field]
  (str "\"" field "\""))

(defn- -has-field?
  [fields field]
  (contains? fields (keyword field)))

(defn- -trim-attr-sql
  "Trim leading/trailing whitespace from a trusted attribute column."
  [field]
  (str "REGEXP_REPLACE(" (-col field) ", '^\\s+|\\s+$', '', 'g')"))

(defn- -normalized-attr-sql
  "Trimmed attribute expression with empty/whitespace-only values as NULL."
  [field]
  (str "NULLIF(" (-trim-attr-sql field) ", '')"))

(defn- -status-known-sql
  [has-status?]
  (if has-status?
    (str "COALESCE(SUM(CASE WHEN " (-normalized-attr-sql status-field) " IS NOT NULL"
         " THEN COALESCE(\"hist.count\", 0) ELSE 0 END), 0)")
    "CAST(NULL AS BIGINT)"))

(defn- -status-known-rows-sql
  [has-status?]
  (if has-status?
    (str "COALESCE(SUM(CASE WHEN " (-normalized-attr-sql status-field) " IS NOT NULL"
         " THEN 1 ELSE 0 END), 0)")
    "CAST(NULL AS BIGINT)"))

(defn- -error-5xx-sql
  [has-status?]
  (if has-status?
    (str "COALESCE(SUM(CASE WHEN CAST(" (-normalized-attr-sql status-field)
         " AS VARCHAR) LIKE '5%'"
         " THEN COALESCE(\"hist.count\", 0) ELSE 0 END), 0)")
    "CAST(NULL AS BIGINT)"))

(defn- -missing-attr-sql
  [has-field? field]
  (if has-field?
    (str "(" (-normalized-attr-sql field) " IS NULL)")
    "TRUE"))

(defn- -missing-route-sql
  [fields]
  (str "(" (-missing-attr-sql (-has-field? fields route-field) route-field)
       " OR "
       (-missing-attr-sql (-has-field? fields method-field) method-field)
       ")"))

(defn- -missing-route-sum-sql
  [fields]
  (str "COALESCE(SUM(CASE WHEN " (-missing-route-sql fields)
       " THEN COALESCE(\"hist.count\", 0) ELSE 0 END), 0)"))

(defn- -missing-route-rows-sql
  [fields]
  (str "COALESCE(SUM(CASE WHEN " (-missing-route-sql fields)
       " THEN 1 ELSE 0 END), 0)"))

(defn- -endpoint-select-sql
  [has-field? field]
  (if has-field?
    (-normalized-attr-sql field)
    "CAST(NULL AS VARCHAR)"))

(defn- -bucket-sql
  [bucket-ms]
  (str "EPOCH_MS(time_bucket(INTERVAL '" (long bucket-ms) " milliseconds',"
       " \"timestamp\", TIMESTAMP '1970-01-01 00:00:00'))"))

(defn- -where-sql
  []
  (str "WHERE \"name\" = ? AND \"service\" = ?"
       " AND \"timestamp\" >= EPOCH_MS(?)"
       " AND \"timestamp\" < EPOCH_MS(?)"))

(defn- -summary-aggregate-select-sql
  "Aggregate select list for server histogram rows. Shared by the per-service
   overview and the batch service summary. The batch query excludes the raw
   hist.counts list and merges buckets in SQL instead."
  ([fields]
   (-summary-aggregate-select-sql fields true))
  ([fields include-hist-counts?]
   (let [has-status? (-has-field? fields status-field)]
     (str "COUNT(*) AS row_count,"
          " COALESCE(SUM(\"hist.count\"), 0) AS request_count,"
          " " (-error-5xx-sql has-status?) " AS error_5xx_count,"
          " " (-status-known-sql has-status?) " AS status_known_count,"
          " " (-status-known-rows-sql has-status?) " AS status_known_rows,"
          " " (-missing-route-sum-sql fields) " AS missing_route_requests,"
          " " (-missing-route-rows-sql fields) " AS missing_route_rows,"
          " COUNT(\"hist.count\") AS hist_count_rows"
          (when include-hist-counts?
            ", list(\"hist.counts\") AS hist_counts")))))

;; ---------------------------------------------------------
;; Queries

(defn- -summary-query
  [duckdb service start end fields]
  (jdbc/execute-one!
    duckdb
    [(str "SELECT " (-summary-aggregate-select-sql fields)
          " FROM o11ylite.metrics "
          (-where-sql))
     server-request-metric service start end]))

(defn- -services-summary-query
  [duckdb start end fields]
  (jdbc/execute!
    duckdb
    [(str "SELECT \"service\" AS service, "
          (-summary-aggregate-select-sql fields false)
          " FROM o11ylite.metrics"
          " WHERE \"name\" = ?"
          " AND \"timestamp\" >= EPOCH_MS(?)"
          " AND \"timestamp\" < EPOCH_MS(?)"
          " GROUP BY \"service\""
          " ORDER BY \"service\"")
     server-request-metric start end]))

(defn- -services-histogram-counts-query
  "Merge histogram bucket counts by service and bucket index in DuckDB.
   Returns at most services x (boundaries + 1) rows instead of every stored
   histogram observation in the window. Bucket vectors whose length does not
   match the metric boundaries are ignored, matching merge-bucket-counts."
  [duckdb start end expected-bucket-count]
  (if-not expected-bucket-count
    []
    (jdbc/execute!
      duckdb
      [(str "SELECT t.\"service\" AS service,"
            " u.ordinality AS bucket_idx,"
            " SUM(u.bucket_count) AS bucket_count"
            " FROM o11ylite.metrics t,"
            " UNNEST(t.\"hist.counts\") WITH ORDINALITY AS u(bucket_count, ordinality)"
            " WHERE t.\"name\" = ?"
            " AND t.\"timestamp\" >= EPOCH_MS(?)"
            " AND t.\"timestamp\" < EPOCH_MS(?)"
            " AND t.\"hist.counts\" IS NOT NULL"
            " AND len(t.\"hist.counts\") = ?"
            " GROUP BY t.\"service\", u.ordinality"
            " ORDER BY t.\"service\", u.ordinality")
       server-request-metric start end expected-bucket-count])))

(defn- -services-metrics-window-activity
  [duckdb start end]
  (jdbc/execute!
    duckdb
    [(str "SELECT \"service\" AS service,"
          " COUNT(*) AS row_count,"
          " EPOCH_MS(MAX(\"timestamp\")) AS last_ts"
          " FROM o11ylite.metrics"
          " WHERE \"timestamp\" >= EPOCH_MS(?)"
          " AND \"timestamp\" < EPOCH_MS(?)"
          " AND \"service\" IS NOT NULL"
          " GROUP BY \"service\"")
     start end]))

(defn- -services-events-window-activity
  [duckdb start end]
  (jdbc/execute!
    duckdb
    [(str "SELECT \"service\" AS service,"
          " \"meta.signal_type\" AS signal_type,"
          " COUNT(*) AS event_count,"
          " EPOCH_MS(MAX(CAST(\"timestamp\" AS TIMESTAMP))) AS last_ts"
          " FROM o11ylite.events"
          " WHERE \"timestamp\" >= EPOCH_MS(?)"
          " AND \"timestamp\" < EPOCH_MS(?)"
          " AND \"service\" IS NOT NULL"
          " GROUP BY 1, 2")
     start end]))

(defn- -services-last-telemetry
  [duckdb]
  (jdbc/execute!
    duckdb
    [(str "SELECT t.service AS service, MAX(t.last_ts) AS last_ts"
          " FROM ("
          "   SELECT \"service\" AS service, EPOCH_MS(MAX(\"timestamp\")) AS last_ts"
          "   FROM o11ylite.metrics"
          "   WHERE \"service\" IS NOT NULL"
          "   GROUP BY \"service\""
          "   UNION ALL"
          "   SELECT \"service\" AS service,"
          "          EPOCH_MS(MAX(CAST(\"timestamp\" AS TIMESTAMP))) AS last_ts"
          "   FROM o11ylite.events"
          "   WHERE \"service\" IS NOT NULL"
          "   GROUP BY \"service\""
          " ) AS t"
          " GROUP BY t.service")]))

(defn- -bucket-query
  [duckdb service start end bucket-ms fields]
  (let [has-status? (-has-field? fields status-field)]
    (jdbc/execute!
      duckdb
      [(str "SELECT " (-bucket-sql bucket-ms) " AS bucket,"
            " COALESCE(SUM(\"hist.count\"), 0) AS request_count,"
            " " (-error-5xx-sql has-status?) " AS error_5xx_count,"
            " " (-status-known-sql has-status?) " AS status_known_count,"
            " list(\"hist.counts\") AS hist_counts"
            " FROM o11ylite.metrics "
            (-where-sql)
            " GROUP BY 1 ORDER BY 1 ASC")
       server-request-metric service start end])))

(defn- -endpoints-query
  [duckdb service start end fields]
  (let [has-status? (-has-field? fields status-field)
        method-sql (-endpoint-select-sql (-has-field? fields method-field) method-field)
        route-sql (-endpoint-select-sql (-has-field? fields route-field) route-field)]
    (jdbc/execute!
      duckdb
      [(str "SELECT " method-sql " AS method,"
            " " route-sql " AS route,"
            " COALESCE(SUM(\"hist.count\"), 0) AS request_count,"
            " " (-error-5xx-sql has-status?) " AS error_5xx_count,"
            " " (-status-known-sql has-status?) " AS status_known_count,"
            " list(\"hist.counts\") AS hist_counts"
            " FROM o11ylite.metrics "
            (-where-sql)
            " GROUP BY 1, 2"
            " ORDER BY request_count DESC, method ASC, route ASC")
       server-request-metric service start end])))

(defn- -metrics-window-activity
  [duckdb service start end]
  (jdbc/execute-one!
    duckdb
    [(str "SELECT COUNT(*) AS row_count,"
          " EPOCH_MS(MAX(\"timestamp\")) AS last_ts"
          " FROM o11ylite.metrics"
          " WHERE \"service\" = ?"
          " AND \"timestamp\" >= EPOCH_MS(?)"
          " AND \"timestamp\" < EPOCH_MS(?)")
     service start end]))

(defn- -events-window-activity
  [duckdb service start end]
  (jdbc/execute!
    duckdb
    [(str "SELECT \"meta.signal_type\" AS signal_type,"
          " COUNT(*) AS event_count,"
          " EPOCH_MS(MAX(CAST(\"timestamp\" AS TIMESTAMP))) AS last_ts"
          " FROM o11ylite.events"
          " WHERE \"service\" = ?"
          " AND \"timestamp\" >= EPOCH_MS(?)"
          " AND \"timestamp\" < EPOCH_MS(?)"
          " GROUP BY 1")
     service start end]))

(defn- -latest-trace-query
  [duckdb service start end]
  (first
    (jdbc/execute!
      duckdb
      [(str "SELECT \"trace_id\" AS trace_id,"
            " EPOCH_MS(CAST(\"timestamp\" AS TIMESTAMP)) AS timestamp"
            " FROM o11ylite.events"
            " WHERE \"service\" = ?"
            " AND \"timestamp\" >= EPOCH_MS(?)"
            " AND \"timestamp\" < EPOCH_MS(?)"
            " AND \"meta.signal_type\" = 'span'"
            " AND \"trace_id\" IS NOT NULL AND \"trace_id\" <> ''"
            " ORDER BY \"timestamp\" DESC, \"id\" DESC"
            " LIMIT 1")
       service start end])))

(defn- -historical-last-activity
  [duckdb service]
  (let [metric-row (jdbc/execute-one!
                     duckdb
                     ["SELECT EPOCH_MS(MAX(\"timestamp\")) AS last_ts
                       FROM o11ylite.metrics
                       WHERE \"service\" = ?"
                      service])
        event-row (jdbc/execute-one!
                    duckdb
                    ["SELECT EPOCH_MS(MAX(CAST(\"timestamp\" AS TIMESTAMP))) AS last_ts
                      FROM o11ylite.events
                      WHERE \"service\" = ?"
                     service])
        timestamps (remove nil? [(:last_ts metric-row) (:last_ts event-row)])]
    (when (seq timestamps)
      (apply max timestamps))))

;; ---------------------------------------------------------
;; Row Shaping

(defn- -long
  [v]
  (when (number? v) (.longValue ^Number v)))

(defn- -double
  [v]
  (when (number? v) (.doubleValue ^Number v)))

(defn- -quantiles
  "Compute p50/p90/p99 from stored bucket counts + metric metadata boundaries."
  [metric-meta hist-counts]
  (let [row {:hist_counts hist-counts}]
    (reduce
      (fn [acc agg]
        (let [result (first (histogram-query/rows->quantiles [row] metric-meta agg))]
          (assoc acc (keyword (str "latency_" agg)) (-double (:value result)))))
      {}
      ["p50" "p90" "p99"])))

(defn- -status-coverage
  [has-status? row-count request-count status-known-count status-known-rows]
  (cond
    (not has-status?) "missing"
    (pos? request-count)
    (cond
      (or (nil? status-known-count) (zero? status-known-count)) "missing"
      (>= status-known-count request-count) "complete"
      :else "partial")
    (pos? row-count)
    (cond
      (or (nil? status-known-rows) (zero? status-known-rows)) "missing"
      (>= status-known-rows row-count) "complete"
      :else "partial")
    :else "missing"))

(defn- -route-coverage
  [fields row-count request-count missing-route-requests missing-route-rows]
  (let [has-route? (-has-field? fields route-field)
        has-method? (-has-field? fields method-field)]
    (cond
      (and (not has-route?) (not has-method?)) "missing"
      (pos? request-count)
      (cond
        (zero? missing-route-requests) "complete"
        (>= missing-route-requests request-count) "missing"
        :else "partial")
      (pos? row-count)
      (cond
        (zero? missing-route-rows) "complete"
        (>= missing-route-rows row-count) "missing"
        :else "partial")
      :else (if (and has-route? has-method?) "complete" "missing"))))

(defn- -error-summary
  [requests status-known-count error-5xx-count]
  (when (and (some? status-known-count) (pos? status-known-count))
    (let [error-count (-long error-5xx-count)]
      {:error_5xx_count error-count
       :error_5xx_ratio (when (and (some? error-count) (pos? requests))
                          (/ (double error-count) requests))})))

(defn- -summary-metrics-with-quantiles
  [row duration-ms quantiles]
  (let [requests (or (-long (:request_count row)) 0)
        status-known (-long (:status_known_count row))
        error-summary (-error-summary requests status-known (:error_5xx_count row))]
    (merge
      {:requests requests
       :request_rate (when (pos? duration-ms)
                       (/ (double requests) (/ (double duration-ms) 1000.0)))
       :error_5xx_count nil
       :error_5xx_ratio nil}
      error-summary
      quantiles)))

(defn- -summary-metrics
  [metric-meta row duration-ms]
  (-summary-metrics-with-quantiles row
                                   duration-ms
                                   (-quantiles metric-meta (:hist_counts row))))

(defn- -bucket-point
  [metric-meta row {:keys [start end bucket_ms]}]
  (let [bucket-ts (-long (:bucket row))
        bucket-duration-ms (max 0 (- (min end (+ bucket-ts bucket_ms))
                                     (max start bucket-ts)))
        requests (or (-long (:request_count row)) 0)
        status-known (-long (:status_known_count row))
        error-summary (-error-summary requests status-known (:error_5xx_count row))]
    (merge
      {:timestamp bucket-ts
       :requests requests
       :request_rate (when (pos? bucket-duration-ms)
                       (/ (double requests) (/ (double bucket-duration-ms) 1000.0)))
       :error_5xx_count nil
       :error_5xx_ratio nil}
      error-summary
      (-quantiles metric-meta (:hist_counts row)))))

(defn- -endpoint
  [metric-meta row duration-ms]
  (let [requests (or (-long (:request_count row)) 0)
        status-known (-long (:status_known_count row))
        error-summary (-error-summary requests status-known (:error_5xx_count row))]
    (merge
      {:method (let [m (:method row)] (when-not (empty? m) m))
       :route (let [r (:route row)] (when-not (empty? r) r))
       :requests requests
       :request_rate (when (pos? duration-ms)
                       (/ (double requests) (/ (double duration-ms) 1000.0)))
       :error_5xx_count nil
       :error_5xx_ratio nil}
      error-summary
      (-quantiles metric-meta (:hist_counts row)))))

(defn- -empty-summary
  [metric-meta]
  {:requests nil
   :request_rate nil
   :error_5xx_count nil
   :error_5xx_ratio nil
   :latency_p50 nil
   :latency_p90 nil
   :latency_p99 nil
   :latency_unit (:unit metric-meta)})

(defn- -display-window
  "Bucket-aligned window covering [start, end), always at least one bucket."
  [start end bucket-ms]
  (let [aligned-start (query-util/align-to-bucket start bucket-ms)
        aligned-end (let [aligned-end (query-util/align-to-bucket end bucket-ms)]
                      (+ aligned-end (if (zero? (mod end bucket-ms)) 0 bucket-ms)))
        aligned-end (if (<= aligned-end aligned-start)
                      (+ aligned-start bucket-ms)
                      aligned-end)]
    {:start_ms aligned-start
     :end_ms aligned-end
     :bucket_ms bucket-ms}))

(defn- -issues
  [status server-metric? route-attrs status-codes traces logs]
  (cond-> []
    (= status "no_data") (conj "no_data")
    (= status "missing_server_metric") (conj "missing_server_metric")
    (= status "stale") (conj "stale")
    (and server-metric? (not= route-attrs "complete")) (conj "missing_route_attrs")
    (and server-metric? (not= status-codes "complete")) (conj "missing_status_codes")
    (not traces) (conj "missing_traces")
    (not logs) (conj "missing_logs")))

(defn- -max-ts
  [a b]
  (let [a (-long a)
        b (-long b)]
    (cond
      (and a b) (max a b)
      a a
      b b
      :else nil)))

(defn- -metrics-activity-by-service
  [rows]
  (into {}
        (map (fn [row]
               [(:service row)
                {:row_count (or (-long (:row_count row)) 0)
                 :last_ts (-long (:last_ts row))}]))
        rows))

(defn- -histogram-counts-by-service
  [rows]
  (->> rows
       (group-by :service)
       (into {}
             (map (fn [[service bucket-rows]]
                    [service
                     (mapv (fn [row]
                             (or (-long (:bucket_count row)) 0))
                           (sort-by #(-long (:bucket_idx %)) bucket-rows))])))))

(defn- -events-activity-by-service
  [rows]
  (reduce
    (fn [acc {:keys [service signal_type last_ts]}]
      (let [cur (get acc service)]
        (assoc acc service
               {:traces (or (:traces cur)
                            (contains? trace-signal-types signal_type))
                :logs (or (:logs cur) (= "log" signal_type))
                :last_ts (-max-ts (:last_ts cur) last_ts)})))
    {}
    rows))

(defn- -last-telemetry-by-service
  [rows]
  (into {}
        (keep (fn [row]
                (when-let [last-ts (-long (:last_ts row))]
                  [(:service row) last-ts])))
        rows))

(defn- -summary-entry
  [service-name {:keys [server-row metrics-row events-row last-telemetry
                        catalog? metric-meta fields duration-ms merged-hist-counts]}]
  (let [row-count (or (-long (:row_count server-row)) 0)
        request-count (or (-long (:request_count server-row)) 0)
        hist-count-rows (or (-long (:hist_count_rows server-row)) 0)
        server-metric? (and (= :histogram (:metric_type metric-meta))
                            (pos? hist-count-rows))
        other-metrics? (pos? (or (-long (:row_count metrics-row)) 0))
        traces? (boolean (:traces events-row))
        logs? (boolean (:logs events-row))
        window-empty? (and (not other-metrics?) (not traces?) (not logs?))
        status (cond
                 server-metric? "ok"
                 (not window-empty?) "missing_server_metric"
                 last-telemetry "stale"
                 catalog? "no_data"
                 :else nil)
        last-ts (or (-long last-telemetry)
                    (:last_ts metrics-row)
                    (:last_ts events-row))
        route-attrs (when server-metric?
                      (-route-coverage fields
                                       row-count
                                       request-count
                                       (or (-long (:missing_route_requests server-row)) 0)
                                       (or (-long (:missing_route_rows server-row)) 0)))
        status-codes (when server-metric?
                       (-status-coverage (-has-field? fields status-field)
                                         row-count
                                         request-count
                                         (-long (:status_known_count server-row))
                                         (-long (:status_known_rows server-row))))
        quantiles (when server-metric?
                    (histogram-query/quantiles-from-merged-counts
                      metric-meta
                      merged-hist-counts))
        summary (if server-metric?
                  (assoc (-summary-metrics-with-quantiles server-row duration-ms quantiles)
                         :latency_unit (:unit metric-meta))
                  (-empty-summary metric-meta))]
    (when status
      {:name service-name
       :summary summary
       :coverage {:status status
                  :server_metric server-metric?
                  :traces traces?
                  :logs logs?
                  :has_metrics other-metrics?
                  :route_attrs route-attrs
                  :status_codes status-codes
                  :last_activity_at last-ts
                  :issues (-issues status
                                   server-metric?
                                   route-attrs
                                   status-codes
                                   traces?
                                   logs?)}
       :last_telemetry_at last-ts})))

;; ---------------------------------------------------------
;; Public API

(defn overview
  "Build the Service overview for `service` over [start, end) epoch ms.

   `bucket-ms` defaults to the standard metrics query bucket selection.
   Returns a map with :service, :window, :metric, :coverage, :summary,
   :series, :endpoints, and :latest_trace (when traces exist). Returns nil
   when the service is unknown (no telemetry in the window, no historical
   data, and not in the service catalog)."
  [duckdb sqlite service start end bucket-ms]
  (let [bucket-ms (or bucket-ms (query-util/select-bucket-ms (- end start)))
        fields (schema/fetch-metrics-field-names duckdb)
        metric-meta (metadata/get-metric sqlite server-request-metric)
        has-status? (-has-field? fields status-field)
        summary-row (-summary-query duckdb service start end fields)
        server-metric? (and (= :histogram (:metric_type metric-meta))
                            (pos? (or (-long (:hist_count_rows summary-row)) 0)))
        metrics-activity (-metrics-window-activity duckdb service start end)
        other-metrics? (pos? (or (-long (:row_count metrics-activity)) 0))
        metrics-last-ts (-long (:last_ts metrics-activity))
        event-rows (-events-window-activity duckdb service start end)
        signal-types (into #{} (map :signal_type) event-rows)
        traces? (boolean (some trace-signal-types signal-types))
        logs? (contains? signal-types "log")
        event-last-ts (some->> event-rows
                               (keep :last_ts)
                               (map -long)
                               seq
                               (apply max))
        latest-trace (when traces?
                       (when-let [trace-row (-latest-trace-query duckdb service start end)]
                         {:trace_id (:trace_id trace-row)
                          :timestamp (-long (:timestamp trace-row))}))
        metric-info {:name server-request-metric
                     :unit (:unit metric-meta)}
        base {:service service
              :window (-display-window start end bucket-ms)
              :metric metric-info
              :latest_trace latest-trace}]
    (if server-metric?
      (let [window-duration-ms (- end start)
            row-count (or (-long (:row_count summary-row)) 0)
            request-count (or (-long (:request_count summary-row)) 0)
            route-attrs (-route-coverage fields
                                         row-count
                                         request-count
                                         (or (-long (:missing_route_requests summary-row)) 0)
                                         (or (-long (:missing_route_rows summary-row)) 0))
            status-codes (-status-coverage has-status?
                                           row-count
                                           request-count
                                           (-long (:status_known_count summary-row))
                                           (-long (:status_known_rows summary-row)))
            last-activity (max (or metrics-last-ts 0)
                               (or event-last-ts 0))]
        (assoc base
               :coverage {:status "ok"
                          :server_metric true
                          :traces traces?
                          :logs logs?
                          :has_metrics other-metrics?
                          :route_attrs route-attrs
                          :status_codes status-codes
                          :last_activity_at (when (pos? last-activity) last-activity)
                          :issues (-issues "ok" true route-attrs status-codes traces? logs?)}
               :summary (assoc (-summary-metrics metric-meta summary-row window-duration-ms)
                               :latency_unit (:unit metric-meta))
               :series (mapv #(-bucket-point metric-meta %
                                             {:start start
                                              :end end
                                              :bucket_ms bucket-ms})
                             (-bucket-query duckdb service start end bucket-ms fields))
               :endpoints (mapv #(-endpoint metric-meta % window-duration-ms)
                                (-endpoints-query duckdb service start end fields))))
      (let [window-empty? (and (not other-metrics?) (not traces?) (not logs?))
            historical-last (when window-empty?
                              (-historical-last-activity duckdb service))
            catalog-service (when (and window-empty? (nil? historical-last))
                              (services/get-service sqlite service))
            status (cond
                     (not window-empty?) "missing_server_metric"
                     historical-last "stale"
                     catalog-service "no_data"
                     :else nil)]
        (when status
          (let [last-activity (cond
                                (= status "stale") historical-last
                                (= status "missing_server_metric")
                                (let [v (max (or metrics-last-ts 0)
                                             (or event-last-ts 0))]
                                  (when (pos? v) v))
                                :else nil)]
            (assoc base
                   :coverage {:status status
                              :server_metric false
                              :traces traces?
                              :logs logs?
                              :has_metrics other-metrics?
                              :route_attrs nil
                              :status_codes nil
                              :last_activity_at last-activity
                              :issues (-issues status false nil nil traces? logs?)}
                   :summary (-empty-summary metric-meta)
                   :series []
                   :endpoints [])))))))

(defn services-summary
  "Build batch service summaries for all discoverable services over
   [start, end) epoch ms.

   Runs a fixed number of grouped queries rather than one detail query per
   service. Returns {:window {:start_ms start :end_ms end} :services [...]}
   sorted by service name. Each entry carries :name, :summary, :coverage and
   :last_telemetry_at. Services without server histogram data get nil summary
   values rather than fabricated zeroes."
  [duckdb sqlite start end]
  (let [fields (schema/fetch-metrics-field-names duckdb)
        metric-meta (metadata/get-metric sqlite server-request-metric)
        expected-bucket-count (when (seq (:hist_boundaries metric-meta))
                                (inc (count (:hist_boundaries metric-meta))))
        summary-rows (-services-summary-query duckdb start end fields)
        histogram-counts-rows (-services-histogram-counts-query
                                duckdb start end expected-bucket-count)
        metrics-rows (-services-metrics-window-activity duckdb start end)
        event-rows (-services-events-window-activity duckdb start end)
        last-telemetry-rows (-services-last-telemetry duckdb)
        catalog-names (into #{} (map :name) (services/get-discoverable-services sqlite))
        summary-by-service (into {} (map (juxt :service identity) summary-rows))
        histogram-counts-by-service (-histogram-counts-by-service histogram-counts-rows)
        metrics-by-service (-metrics-activity-by-service metrics-rows)
        events-by-service (-events-activity-by-service event-rows)
        last-telemetry-by-service (-last-telemetry-by-service last-telemetry-rows)
        service-names (->> (concat catalog-names
                                   (keys summary-by-service)
                                   (keys metrics-by-service)
                                   (keys events-by-service)
                                   (keys last-telemetry-by-service))
                           (filter services/discoverable-service-name?)
                           distinct
                           sort)
        duration-ms (- end start)
        entries (keep (fn [service-name]
                        (-summary-entry
                          service-name
                          {:server-row (get summary-by-service service-name)
                           :metrics-row (get metrics-by-service service-name)
                           :events-row (get events-by-service service-name)
                           :last-telemetry (get last-telemetry-by-service service-name)
                           :merged-hist-counts (get histogram-counts-by-service service-name)
                           :catalog? (contains? catalog-names service-name)
                           :metric-meta metric-meta
                           :fields fields
                           :duration-ms duration-ms}))
                      service-names)]
    {:window {:start_ms start :end_ms end}
     :services (vec entries)}))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (require '[integrant.repl.state :refer [system]])
  (def duckdb (:db/duckdb-reader system))
  (def sqlite (:db/sqlite system))

  (overview duckdb sqlite "edge" 1798532640000 1798532700000 nil)

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
