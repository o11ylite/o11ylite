;; ---------------------------------------------------------
;; o11ylite.store.services.overview
;;
;; Service detail overview for the Services page.
;; Derives RED signals (request rate, error rate, latency quantiles) and the
;; per-operation breakdown from protocol server metrics, falling back to
;; server spans only when no supported server metric exists for the service in
;; the window. Coverage metadata distinguishes no data, missing request source,
;; stale data, missing operation/error attributes, and missing traces/logs so
;; the UI never renders absence of data as healthy zeroes.
;; ---------------------------------------------------------

(ns o11ylite.store.services.overview
  (:require
    [next.jdbc :as jdbc]
    [o11ylite.store.metrics.histogram-query :as histogram-query]
    [o11ylite.store.query-util :as query-util]
    [o11ylite.store.schema :as schema]
    [o11ylite.store.services :as services]
    [o11ylite.store.services.protocols :as protocols]
    [o11ylite.store.services.red :as red]
    [o11ylite.store.services.span-fallback :as span-fallback]))

;; ---------------------------------------------------------
;; Constants

(def server-request-metric
  "Deprecated constant naming the HTTP server request duration histogram.
   Kept for callers that still reference it; protocol adapters define the
   supported server metrics."
  "http.server.request.duration")

(def ^:private trace-signal-types
  #{"span" "span_event"})

(def ^:private no-quantiles
  {:latency_p50 nil
   :latency_p90 nil
   :latency_p99 nil})

;; ---------------------------------------------------------
;; SQL Helpers

(defn- -bucket-sql
  [bucket-ms]
  (str "EPOCH_MS(time_bucket(INTERVAL '" (long bucket-ms) " milliseconds',"
       " \"timestamp\", TIMESTAMP '1970-01-01 00:00:00'))"))

(defn- -where-metric-sql
  []
  (str "WHERE \"name\" = ? AND \"service\" = ?"
       " AND \"timestamp\" >= EPOCH_MS(?)"
       " AND \"timestamp\" < EPOCH_MS(?)"))

(defn- -summary-adapter-query
  [duckdb service start end fields adapter]
  (jdbc/execute-one!
    duckdb
    [(str "SELECT " (protocols/aggregate-select-sql adapter fields true)
          " FROM o11ylite.metrics "
          (-where-metric-sql))
     (:metric-name adapter) service start end]))

(defn- -services-summary-adapter-query
  [duckdb start end fields adapter]
  (jdbc/execute!
    duckdb
    [(str "SELECT \"service\" AS service, "
          (protocols/aggregate-select-sql adapter fields false)
          " FROM o11ylite.metrics"
          " WHERE \"name\" = ?"
          " AND \"timestamp\" >= EPOCH_MS(?)"
          " AND \"timestamp\" < EPOCH_MS(?)"
          " GROUP BY \"service\""
          " ORDER BY \"service\"")
     (:metric-name adapter) start end]))

(defn- -services-histogram-counts-query
  "Merge histogram bucket counts by service and bucket index in DuckDB.
   Returns at most services x (boundaries + 1) rows instead of every stored
   histogram observation in the window. Bucket vectors whose length does not
   match the metric boundaries are ignored, matching merge-bucket-counts."
  [duckdb start end metric-name expected-bucket-count]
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
       metric-name start end expected-bucket-count])))

(defn- -bucket-adapter-query
  [duckdb service start end bucket-ms fields adapter]
  (jdbc/execute!
    duckdb
    [(str "SELECT " (-bucket-sql bucket-ms) " AS bucket, "
          (protocols/aggregate-select-sql adapter fields true)
          " FROM o11ylite.metrics "
          (-where-metric-sql)
          " GROUP BY 1 ORDER BY 1 ASC")
     (:metric-name adapter) service start end]))

(defn- -operations-adapter-query
  [duckdb service start end fields adapter]
  (jdbc/execute!
    duckdb
    [(str "SELECT " (protocols/operation-select-sql adapter fields) ", "
          (protocols/aggregate-select-sql adapter fields true)
          " FROM o11ylite.metrics "
          (-where-metric-sql)
          " GROUP BY 1, 2"
          " ORDER BY request_count DESC, 1 ASC, 2 ASC")
     (:metric-name adapter) service start end]))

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

(defn- -http-only-protocols?
  [protocols]
  (= ["http"] (vec (sort protocols))))

(defn- -with-compat-error
  "Deprecated HTTP 5xx aliases retained until the Services UI migrates.
   Only populated when the source protocols are exactly HTTP so RPC/span
   errors are never mislabeled as 5xx."
  [item protocols]
  (assoc item
         :error_5xx_count (when (-http-only-protocols? protocols)
                            (:error_count item))
         :error_5xx_ratio (when (-http-only-protocols? protocols)
                            (:error_rate item))))

(defn- -compat-metric
  "Deprecated top-level metric descriptor retained until the Services UI
   migrates to provenance."
  [provenance]
  {:name (or (first (:metrics provenance))
             (when (= "spans" (:source provenance)) "server_spans"))
   :unit (:latency_unit provenance)})

(defn- -compat-coverage
  "Deprecated coverage aliases retained until the Services UI migrates."
  [coverage]
  (assoc coverage
         :server_metric (= "metrics" (:source coverage))
         :route_attrs (:operation_attrs coverage)
         :status_codes (:error_status coverage)))

(defn- -sum-long
  [rows k]
  (reduce + 0 (map #(or (-long (get % k)) 0) rows)))

(defn- -combine-rows
  "Combine aggregate rows from selected adapters. `selected` items carry
   :adapter and :row. Client-error fields stay nil when any selected adapter
   (e.g. RPC) does not classify client errors."
  [selected]
  (let [rows (mapv :row selected)
        classifies-client? (every? (fn [{:keys [adapter]}]
                                     (some? (:status-client-error adapter)))
                                   selected)]
    {:row_count (-sum-long rows :row_count)
     :request_count (-sum-long rows :request_count)
     :error_count (-sum-long rows :error_count)
     :client_error_count (when classifies-client?
                           (-sum-long rows :client_error_count))
     :status_known_count (-sum-long rows :status_known_count)
     :status_known_rows (-sum-long rows :status_known_rows)
     :missing_operation_requests (-sum-long rows :missing_operation_requests)
     :missing_operation_rows (-sum-long rows :missing_operation_rows)}))

(defn- -operation-coverage
  [combined-row]
  (let [row-count (or (-long (:row_count combined-row)) 0)
        requests (or (-long (:request_count combined-row)) 0)
        missing-requests (or (-long (:missing_operation_requests combined-row)) 0)
        missing-rows (or (-long (:missing_operation_rows combined-row)) 0)]
    (red/attribute-coverage true
                            row-count
                            requests
                            (- requests missing-requests)
                            (- row-count missing-rows))))

(defn- -error-coverage
  [combined-row]
  (let [row-count (or (-long (:row_count combined-row)) 0)
        requests (or (-long (:request_count combined-row)) 0)]
    (red/attribute-coverage true
                            row-count
                            requests
                            (-long (:status_known_count combined-row))
                            (-long (:status_known_rows combined-row)))))

(defn- -error-fields
  [combined-row error-coverage]
  (let [requests (or (-long (:request_count combined-row)) 0)]
    (red/error-metrics requests
                       (-long (:error_count combined-row))
                       (-long (:client_error_count combined-row))
                       error-coverage)))

(defn- -adapter-merged-counts
  [adapter rows]
  (when (:raw-boundaries adapter)
    (histogram-query/rows->merged-counts rows (:raw-boundaries adapter))))

(defn- -combined-quantiles
  [selected]
  (if (and (seq selected)
           (every? (fn [{:keys [adapter]}] (some? (:boundaries adapter))) selected))
    (red/merged-quantiles
      (keep (fn [{:keys [adapter counts]}]
              (when counts
                {:boundaries (:boundaries adapter)
                 :counts counts}))
            selected))
    no-quantiles))

(defn- -metrics-shape
  [selected duration-ms]
  (let [combined (-combine-rows selected)
        operation-attrs (-operation-coverage combined)
        error-status (-error-coverage combined)
        error-fields (-error-fields combined error-status)
        quantiles (-combined-quantiles selected)
        requests (or (-long (:request_count combined)) 0)
        summary (red/summary-metrics requests duration-ms quantiles error-fields)
        adapters (mapv :adapter selected)
        provenance (red/metric-provenance adapters)
        protocols (vec (sort (distinct (map :protocol adapters))))]
    {:summary (-with-compat-error summary protocols)
     :provenance provenance
     :operation_attrs operation-attrs
     :error_status error-status
     :protocols protocols}))

(defn- -bucket-point
  [entries {:keys [start end bucket_ms]}]
  (let [bucket-ts (-long (:bucket (:row (first entries))))
        bucket-duration-ms (max 0 (- (min end (+ bucket-ts bucket_ms))
                                     (max start bucket-ts)))
        selected (mapv (fn [{:keys [adapter row]}]
                         {:adapter adapter
                          :row row
                          :counts (-adapter-merged-counts adapter [row])})
                       entries)
        combined (-combine-rows selected)
        error-status (-error-coverage combined)
        error-fields (-error-fields combined error-status)
        quantiles (-combined-quantiles selected)
        requests (or (-long (:request_count combined)) 0)
        protocols (mapv #(:protocol (:adapter %)) entries)]
    (-with-compat-error
      (merge
        {:timestamp bucket-ts
         :requests requests
         :request_rate (when (pos? bucket-duration-ms)
                         (/ (double requests) (/ (double bucket-duration-ms) 1000.0)))}
        error-fields
        quantiles)
      protocols)))

(defn- -bucket-series
  [duckdb service start end bucket-ms fields selected]
  (let [rows-by-bucket
        (reduce
          (fn [acc {:keys [adapter]}]
            (reduce
              (fn [acc row]
                (update acc (-long (:bucket row)) (fnil conj [])
                        {:adapter adapter :row row}))
              acc
              (-bucket-adapter-query duckdb service start end bucket-ms fields adapter)))
          (sorted-map)
          selected)]
    (mapv (fn [[_bucket entries]]
            (-bucket-point entries {:start start :end end :bucket_ms bucket-ms}))
          rows-by-bucket)))

(defn- -http-operation
  [method route]
  (cond
    (and method route) (str method " " route)
    method method
    route route
    :else nil))

(defn- -rpc-operation
  [rpc-service method]
  (cond
    (and rpc-service method) (str rpc-service "/" method)
    rpc-service rpc-service
    method method
    :else nil))

(defn- -operation-row
  [adapter row duration-ms]
  (let [selected {:adapter adapter
                  :row row
                  :counts (-adapter-merged-counts adapter [row])}
        combined (-combine-rows [selected])
        error-status (-error-coverage combined)
        error-fields (-error-fields combined error-status)
        quantiles (-combined-quantiles [selected])
        kind (get-in adapter [:operation :kind])
        requests (or (-long (:request_count row)) 0)
        http-method (when (= kind :http) (:http_method row))
        http-route (when (= kind :http) (:http_route row))
        rpc-service (when (= kind :rpc) (:rpc_service row))
        rpc-method (when (= kind :rpc) (:rpc_method row))
        operation (case kind
                    :http (-http-operation http-method http-route)
                    :rpc (-rpc-operation rpc-service rpc-method)
                    nil)]
    (merge
      {:protocol (:protocol adapter)
       :operation operation
       :http_method http-method
       :http_route http-route
       :rpc_service rpc-service
       :rpc_method rpc-method
       :span_name nil
       :requests requests
       :request_rate (when (pos? duration-ms)
                       (/ (double requests) (/ (double duration-ms) 1000.0)))}
      error-fields
      quantiles)))

(defn- -metric-operations
  [duckdb service start end fields selected duration-ms]
  (->> selected
       (mapcat (fn [{:keys [adapter]}]
                 (map (fn [row]
                        (-operation-row adapter row duration-ms))
                      (-operations-adapter-query duckdb service start end fields adapter))))
       (sort-by (fn [op]
                  [(- (:requests op))
                   (:protocol op)
                   (or (:operation op) "")]))
       vec))

(defn- -compat-endpoints
  "Deprecated HTTP-shaped endpoint rows retained until the Services UI
   migrates to generalized operations."
  [operations protocols]
  (let [http-only? (-http-only-protocols? protocols)]
    (mapv (fn [op]
            {:method (or (:http_method op) (:rpc_method op))
             :route (or (:http_route op) (:rpc_service op))
             :requests (:requests op)
             :request_rate (:request_rate op)
             :error_5xx_count (when http-only? (:error_count op))
             :error_5xx_ratio (when http-only? (:error_rate op))
             :latency_p50 (:latency_p50 op)
             :latency_p90 (:latency_p90 op)
             :latency_p99 (:latency_p99 op)})
          operations)))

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
  [status source operation-coverage error-coverage traces logs]
  (cond-> []
    (= status "no_data") (conj "no_data")
    (= status "missing_server_metric") (conj "missing_server_metric")
    (= status "stale") (conj "stale")
    (and source (not= operation-coverage "complete")) (conj "missing_operation_attrs")
    (and source (not= error-coverage "complete")) (conj "missing_error_status")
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

(defn- -select-adapters
  "Select at most one adapter per protocol with histogram rows in the window.
   Adapter order is the source priority order, so metric aliases cannot double
   count."
  [available-adapters summary-row-fn]
  (->> available-adapters
       (reduce
         (fn [{:keys [seen selected]} adapter]
           (let [row (summary-row-fn adapter)]
             (if (and row
                      (pos? (or (-long (:hist_count_rows row)) 0))
                      (not (contains? seen (:protocol adapter))))
               {:seen (conj seen (:protocol adapter))
                :selected (conj selected
                                {:adapter adapter
                                 :row row
                                 :counts (-adapter-merged-counts adapter [row])})}
               {:seen seen :selected selected})))
         {:seen #{} :selected []})
       :selected))

(defn- -span-summary-entry
  [span-info]
  (assoc span-info
         :summary (-with-compat-error (:summary span-info) [])))

(defn- -summary-entry
  [service-name {:keys [metrics-row events-row last-telemetry catalog?
                        duration-ms selected span-info]}]
  (let [other-metrics? (pos? (or (-long (:row_count metrics-row)) 0))
        traces? (boolean (:traces events-row))
        logs? (boolean (:logs events-row))
        window-empty? (and (not other-metrics?) (not traces?) (not logs?))
        last-ts (or (-long last-telemetry)
                    (:last_ts metrics-row)
                    (:last_ts events-row))
        metric-shape (when (seq selected)
                       (-metrics-shape selected duration-ms))
        effective-span (when (and (empty? selected) span-info) span-info)
        source (cond
                 metric-shape "metrics"
                 effective-span "spans"
                 :else nil)
        status (cond
                 source "ok"
                 (not window-empty?) "missing_server_metric"
                 last-telemetry "stale"
                 catalog? "no_data"
                 :else nil)
        summary (cond
                  metric-shape (:summary metric-shape)
                  effective-span (-with-compat-error (:summary effective-span) [])
                  :else (-with-compat-error (red/empty-summary) []))
        provenance (cond
                     metric-shape (:provenance metric-shape)
                     effective-span (:provenance effective-span)
                     :else red/no-source-provenance)
        operation-attrs (cond
                          metric-shape (:operation_attrs metric-shape)
                          effective-span (:operation_attrs effective-span)
                          :else nil)
        error-status (cond
                       metric-shape (:error_status metric-shape)
                       effective-span (:error_status effective-span)
                       :else nil)]
    (when status
      {:name service-name
       :summary summary
       :provenance provenance
       :coverage (-compat-coverage
                   {:status status
                    :source source
                    :traces traces?
                    :logs logs?
                    :has_metrics other-metrics?
                    :operation_attrs operation-attrs
                    :error_status error-status
                    :last_activity_at last-ts
                    :issues (-issues status
                                     source
                                     operation-attrs
                                     error-status
                                     traces?
                                     logs?)})
       :last_telemetry_at last-ts})))

;; ---------------------------------------------------------
;; Public API

(defn overview
  "Build the Service overview for `service` over [start, end) epoch ms.

   `bucket-ms` defaults to the standard metrics query bucket selection.
   Returns a map with :service, :window, :definitions, :provenance, :coverage,
   :summary, :series, :operations, deprecated compatibility fields (:metric,
   :endpoints, and HTTP 5xx error aliases), and :latest_trace (when traces
   exist). Protocol server metrics are used when available; server spans are
   used only when no supported server metric exists in the window. Returns nil
   when the service is unknown (no telemetry in the window, no historical
   data, and not in the service catalog)."
  [duckdb sqlite service start end bucket-ms]
  (let [bucket-ms (or bucket-ms (query-util/select-bucket-ms (- end start)))
        fields (schema/fetch-metrics-field-names duckdb)
        available-adapters (protocols/available-adapters sqlite)
        selected (-select-adapters
                   available-adapters
                   (fn [adapter]
                     (-summary-adapter-query duckdb service start end fields adapter)))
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
        last-activity (max (or metrics-last-ts 0)
                           (or event-last-ts 0))
        base {:service service
              :window (-display-window start end bucket-ms)
              :definitions red/definitions
              :latest_trace latest-trace}
        span-info (when (and (empty? selected) traces?)
                    (span-fallback/overview-signals
                      duckdb
                      service
                      start
                      end
                      bucket-ms
                      (schema/fetch-event-fields duckdb)))]
    (cond
      (seq selected)
      (let [window-duration-ms (- end start)
            shape (-metrics-shape selected window-duration-ms)
            series (-bucket-series duckdb service start end bucket-ms fields selected)
            operations (-metric-operations duckdb service start end fields selected window-duration-ms)
            provenance (:provenance shape)]
        (assoc base
               :provenance provenance
               :metric (-compat-metric provenance)
               :coverage (-compat-coverage
                           {:status "ok"
                            :source "metrics"
                            :traces traces?
                            :logs logs?
                            :has_metrics other-metrics?
                            :operation_attrs (:operation_attrs shape)
                            :error_status (:error_status shape)
                            :last_activity_at (when (pos? last-activity) last-activity)
                            :issues (-issues "ok"
                                             "metrics"
                                             (:operation_attrs shape)
                                             (:error_status shape)
                                             traces?
                                             logs?)})
               :summary (:summary shape)
               :series series
               :operations operations
               :endpoints (-compat-endpoints operations (:protocols shape))))

      span-info
      (let [span-info (-span-summary-entry span-info)
            provenance (:provenance span-info)
            operations (:operations span-info)
            series (mapv #(-with-compat-error % []) (:series span-info))]
        (assoc base
               :provenance provenance
               :metric (-compat-metric provenance)
               :coverage (-compat-coverage
                           {:status "ok"
                            :source "spans"
                            :traces traces?
                            :logs logs?
                            :has_metrics other-metrics?
                            :operation_attrs (:operation_attrs span-info)
                            :error_status (:error_status span-info)
                            :last_activity_at (when (pos? last-activity) last-activity)
                            :issues (-issues "ok"
                                             "spans"
                                             (:operation_attrs span-info)
                                             (:error_status span-info)
                                             traces?
                                             logs?)})
               :summary (:summary span-info)
               :series series
               :operations operations
               :endpoints (-compat-endpoints operations [])))

      :else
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
                   :provenance red/no-source-provenance
                   :metric (-compat-metric red/no-source-provenance)
                   :coverage (-compat-coverage
                               {:status status
                                :source nil
                                :traces traces?
                                :logs logs?
                                :has_metrics other-metrics?
                                :operation_attrs nil
                                :error_status nil
                                :last_activity_at last-activity
                                :issues (-issues status nil nil nil traces? logs?)})
                   :summary (-with-compat-error (red/empty-summary) [])
                   :series []
                   :operations []
                   :endpoints [])))))))

(defn services-summary
  "Build batch service summaries for all discoverable services over
   [start, end) epoch ms.

   Runs a fixed number of grouped queries rather than one detail query per
   service. Returns {:window {:start_ms start :end_ms end}
   :definitions {...} :services [...]} sorted by service name.
   Each entry carries :name, :summary, :provenance, :coverage and
   :last_telemetry_at. Protocol server metrics are preferred; server spans are
   used only when no supported server metric exists. Services without either
   source get nil summary values rather than fabricated zeroes."
  [duckdb sqlite start end]
  (let [fields (schema/fetch-metrics-field-names duckdb)
        event-fields (schema/fetch-event-fields duckdb)
        available-adapters (protocols/available-adapters sqlite)
        adapter-data (mapv
                       (fn [adapter]
                         (let [expected-bucket-count
                               (when (seq (:raw-boundaries adapter))
                                 (inc (count (:raw-boundaries adapter))))
                               summary-rows (-services-summary-adapter-query
                                              duckdb start end fields adapter)
                               histogram-counts-rows (-services-histogram-counts-query
                                                       duckdb
                                                       start
                                                       end
                                                       (:metric-name adapter)
                                                       expected-bucket-count)]
                           {:adapter adapter
                            :rows-by-service (into {} (map (juxt :service identity)) summary-rows)
                            :counts-by-service (-histogram-counts-by-service histogram-counts-rows)}))
                       available-adapters)
        spans-by-service (span-fallback/batch-summary duckdb start end event-fields)
        metrics-rows (-services-metrics-window-activity duckdb start end)
        event-rows (-services-events-window-activity duckdb start end)
        last-telemetry-rows (-services-last-telemetry duckdb)
        catalog-names (into #{} (map :name) (services/get-discoverable-services sqlite))
        metrics-by-service (-metrics-activity-by-service metrics-rows)
        events-by-service (-events-activity-by-service event-rows)
        last-telemetry-by-service (-last-telemetry-by-service last-telemetry-rows)
        metric-service-names (mapcat #(keys (:rows-by-service %)) adapter-data)
        service-names (->> (concat catalog-names
                                   metric-service-names
                                   (keys metrics-by-service)
                                   (keys events-by-service)
                                   (keys last-telemetry-by-service))
                           (filter services/discoverable-service-name?)
                           distinct
                           sort)
        duration-ms (- end start)
        entries (keep (fn [service-name]
                        (let [selected
                              (:selected
                                (reduce
                                  (fn [{:keys [seen selected]} {:keys [adapter rows-by-service counts-by-service]}]
                                    (let [row (get rows-by-service service-name)]
                                      (if (and row
                                               (pos? (or (-long (:hist_count_rows row)) 0))
                                               (not (contains? seen (:protocol adapter))))
                                        {:seen (conj seen (:protocol adapter))
                                         :selected (conj selected
                                                         {:adapter adapter
                                                          :row row
                                                          :counts (get counts-by-service service-name)})}
                                        {:seen seen :selected selected})))
                                  {:seen #{} :selected []}
                                  adapter-data))]
                          (-summary-entry
                            service-name
                            {:metrics-row (get metrics-by-service service-name)
                             :events-row (get events-by-service service-name)
                             :last-telemetry (get last-telemetry-by-service service-name)
                             :catalog? (contains? catalog-names service-name)
                             :duration-ms duration-ms
                             :selected selected
                             :span-info (get spans-by-service service-name)})))
                      service-names)]
    {:window {:start_ms start :end_ms end}
     :definitions red/definitions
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
