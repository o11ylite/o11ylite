;; ---------------------------------------------------------
;; o11ylite.store.services.overview
;;
;; Service detail overview for the Services page.
;; Groups telemetry into activity kinds (HTTP server, RPC/gRPC server,
;; messaging consumer, generic server spans). Each activity has its own source,
;; unit, RED definitions, provenance, coverage, summary, series, and operations.
;; Heterogeneous activity kinds are never summed into one rate or error ratio.
;; Coverage metadata distinguishes no data, missing activity source, stale data,
;; missing operation/error attributes, and missing traces/logs so the UI never
;; renders absence of data as healthy zeroes.
;; ---------------------------------------------------------

(ns o11ylite.store.services.overview
  (:require
    [clojure.string :as str]
    [next.jdbc :as jdbc]
    [o11ylite.store.metrics.histogram-query :as histogram-query]
    [o11ylite.store.query-util :as query-util]
    [o11ylite.store.schema :as schema]
    [o11ylite.store.services :as services]
    [o11ylite.store.services.activities :as activities]
    [o11ylite.store.services.observed-dependencies :as observed-dependencies]
    [o11ylite.store.services.red :as red]
    [o11ylite.store.services.service-type :as service-type]
    [o11ylite.store.services.span-fallback :as span-fallback]))

;; ---------------------------------------------------------
;; Constants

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

(defn- -metric-where-sql
  [fields adapter]
  (let [row-filter (activities/row-filter-sql adapter fields)]
    (str "WHERE \"name\" = ? AND \"service\" = ?"
         " AND \"timestamp\" >= EPOCH_MS(?)"
         " AND \"timestamp\" < EPOCH_MS(?)"
         (when row-filter
           (str " AND " row-filter)))))

(defn- -metric-range-where-sql
  [fields adapter]
  (let [row-filter (activities/row-filter-sql adapter fields)]
    (str "WHERE \"name\" = ?"
         " AND \"timestamp\" >= EPOCH_MS(?)"
         " AND \"timestamp\" < EPOCH_MS(?)"
         (when row-filter
           (str " AND " row-filter)))))

(defn- -summary-adapter-query
  [duckdb service start end fields adapter]
  (jdbc/execute-one!
    duckdb
    [(str "SELECT " (activities/aggregate-select-sql adapter fields true)
          " FROM o11ylite.metrics "
          (-metric-where-sql fields adapter))
     (:metric-name adapter) service start end]))

(defn- -services-summary-adapter-query
  [duckdb start end fields adapter]
  (jdbc/execute!
    duckdb
    [(str "SELECT \"service\" AS service, "
          (activities/aggregate-select-sql adapter fields false)
          " FROM o11ylite.metrics "
          (-metric-range-where-sql fields adapter)
          " GROUP BY \"service\""
          " ORDER BY \"service\"")
     (:metric-name adapter) start end]))

(defn- -services-histogram-counts-query
  "Merge histogram bucket counts by service and bucket index in DuckDB.
   Returns at most services x (boundaries + 1) rows instead of every stored
   histogram observation in the window. Bucket vectors whose length does not
   match the metric boundaries are ignored, matching merge-bucket-counts."
  [duckdb start end fields adapter expected-bucket-count]
  (if-not expected-bucket-count
    []
    (let [row-filter (activities/row-filter-sql adapter fields)]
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
              (when row-filter
                (str " AND " row-filter))
              " GROUP BY t.\"service\", u.ordinality"
              " ORDER BY t.\"service\", u.ordinality")
         (:metric-name adapter) start end expected-bucket-count]))))

(defn- -bucket-adapter-query
  [duckdb service start end bucket-ms fields adapter]
  (jdbc/execute!
    duckdb
    [(str "SELECT " (-bucket-sql bucket-ms) " AS bucket, "
          (activities/aggregate-select-sql adapter fields true)
          " FROM o11ylite.metrics "
          (-metric-where-sql fields adapter)
          " GROUP BY 1 ORDER BY 1 ASC")
     (:metric-name adapter) service start end]))

(defn- -operation-group-by-sql
  [adapter]
  (let [column-count (count (activities/operation-column-aliases adapter))]
    (str "GROUP BY " (str/join ", " (range 1 (inc column-count))))))

(defn- -operations-adapter-query
  [duckdb service start end fields adapter]
  (jdbc/execute!
    duckdb
    [(str "SELECT " (activities/operation-select-sql adapter fields) ", "
          (activities/aggregate-select-sql adapter fields true)
          " FROM o11ylite.metrics "
          (-metric-where-sql fields adapter)
          " " (-operation-group-by-sql adapter))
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

(defn- -nonblank
  [v]
  (some-> v str str/trim not-empty))

(defn- -row-count
  [row]
  (or (-long (:row_count row)) 0))

(defn- -count
  [row]
  (or (-long (:count row)) 0))

(defn- -operation-coverage
  [row]
  (let [row-count (-row-count row)
        count (-count row)
        missing-count (or (-long (:missing_operation_count row)) 0)
        missing-rows (or (-long (:missing_operation_rows row)) 0)]
    (red/attribute-coverage true
                            row-count
                            count
                            (- count missing-count)
                            (- row-count missing-rows))))

(defn- -error-coverage
  [adapter row]
  (red/attribute-coverage (boolean (:error-coverage-available? adapter))
                          (-row-count row)
                          (-count row)
                          (or (-long (:status_known_count row)) 0)
                          (or (-long (:status_known_rows row)) 0)))

(defn- -error-fields
  [row error-coverage]
  (red/error-metrics (-count row)
                     (-long (:error_count row))
                     (-long (:client_error_count row))
                     error-coverage))

(defn- -merged-counts
  [adapter row counts]
  (when (:raw-boundaries adapter)
    (or counts
        (histogram-query/rows->merged-counts [row] (:raw-boundaries adapter)))))

(defn- -adapter-quantiles
  [adapter counts]
  (if (and (:boundaries adapter) counts)
    (red/merged-quantiles [{:boundaries (:boundaries adapter)
                            :counts counts}])
    no-quantiles))

(defn- -metrics-shape
  [adapter row counts duration-ms]
  (let [count (-count row)
        operation-attrs (-operation-coverage row)
        error-status (-error-coverage adapter row)
        error-fields (-error-fields row error-status)
        quantiles (-adapter-quantiles adapter counts)
        summary (red/summary-metrics count duration-ms quantiles error-fields)]
    {:summary summary
     :provenance (red/metric-provenance [adapter])
     :operation_attrs operation-attrs
     :error_status error-status}))

(defn- -bucket-point
  [adapter row {:keys [start end bucket_ms]}]
  (let [bucket-ts (-long (:bucket row))
        bucket-duration-ms (max 0 (- (min end (+ bucket-ts bucket_ms))
                                     (max start bucket-ts)))
        count (-count row)
        error-status (-error-coverage adapter row)
        error-fields (-error-fields row error-status)
        quantiles (-adapter-quantiles adapter (-merged-counts adapter row nil))]
    (merge
      {:timestamp bucket-ts
       :count count
       :rate (when (pos? bucket-duration-ms)
               (/ (double count) (/ (double bucket-duration-ms) 1000.0)))}
      error-fields
      quantiles)))

(defn- -bucket-series
  [duckdb service start end bucket-ms fields adapter]
  (let [window-opts {:start start :end end :bucket_ms bucket-ms}]
    (mapv #(-bucket-point adapter % window-opts)
          (-bucket-adapter-query duckdb service start end bucket-ms fields adapter))))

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

(defn- -messaging-operation
  [system destination subscription consumer-group]
  (let [parts (remove nil? [system destination subscription consumer-group])]
    (when (seq parts)
      (str/join "/" parts))))

(defn- -operation-row
  [adapter row duration-ms]
  (let [kind (get-in adapter [:operation :kind])
        http? (= kind :http)
        rpc? (= kind :rpc)
        messaging? (= kind :messaging)
        http-method (when http? (-nonblank (:http_method row)))
        http-route (when http? (-nonblank (:http_route row)))
        rpc-service (when rpc? (-nonblank (:rpc_service row)))
        rpc-method (when rpc? (-nonblank (:rpc_method row)))
        messaging-system (when messaging? (-nonblank (:messaging_system row)))
        messaging-destination (when messaging? (-nonblank (:messaging_destination row)))
        messaging-subscription (when messaging? (-nonblank (:messaging_subscription row)))
        messaging-consumer-group (when messaging? (-nonblank (:messaging_consumer_group row)))
        operation (case kind
                    :http (-http-operation http-method http-route)
                    :rpc (-rpc-operation rpc-service rpc-method)
                    :messaging (-messaging-operation messaging-system
                                                     messaging-destination
                                                     messaging-subscription
                                                     messaging-consumer-group)
                    nil)
        count (-count row)
        error-status (-error-coverage adapter row)
        error-fields (-error-fields row error-status)
        quantiles (-adapter-quantiles adapter (-merged-counts adapter row nil))]
    (merge
      {:operation operation
       :http_method http-method
       :http_route http-route
       :rpc_service rpc-service
       :rpc_method rpc-method
       :messaging_system messaging-system
       :messaging_destination messaging-destination
       :messaging_subscription messaging-subscription
       :messaging_consumer_group messaging-consumer-group
       :messaging_operation_type (when messaging?
                                   (:messaging-operation-type adapter))
       :span_name nil
       :count count
       :rate (when (pos? duration-ms)
               (/ (double count) (/ (double duration-ms) 1000.0)))}
      error-fields
      quantiles)))

(defn- -metric-operations
  [duckdb service start end fields adapter duration-ms]
  (->> (-operations-adapter-query duckdb service start end fields adapter)
       (filter #(pos? (-count %)))
       (map #(-operation-row adapter % duration-ms))
       (sort-by (fn [op]
                  [(- (:count op))
                   (or (:operation op) "")]))
       vec))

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

(defn- -activity-issues
  [operation-attrs error-status]
  (cond-> []
    (not= operation-attrs "complete") (conj "missing_operation_attrs")
    (not= error-status "complete") (conj "missing_error_status")))

(defn- -activity-coverage
  [source operation-attrs error-status]
  {:status "ok"
   :source source
   :operation_attrs operation-attrs
   :error_status error-status
   :issues (-activity-issues operation-attrs error-status)})

(defn- -activity
  [kind source shape detail]
  (merge (red/activity-config kind)
         {:provenance (:provenance shape)
          :coverage (-activity-coverage source
                                        (:operation_attrs shape)
                                        (:error_status shape))
          :summary (:summary shape)}
         detail))

(defn- -service-issues
  [status traces? logs?]
  (cond-> []
    (not= status "ok") (conj status)
    (not traces?) (conj "missing_traces")
    (not logs?) (conj "missing_logs")))

(defn- -service-coverage
  [status traces? logs? has-metrics? last-activity-at]
  {:status status
   :traces traces?
   :logs logs?
   :has_metrics has-metrics?
   :last_activity_at last-activity-at
   :issues (-service-issues status traces? logs?)})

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

;; ---------------------------------------------------------
;; Detail Source Selection

(defn- -metric-detail-selections
  "Select at most one metric adapter per activity kind. Adapter order is the
   source priority order, so aliases/variants cannot double count. Rows with
   zero observations (for example zero-delta exports for an idle or terminated
   series) do not count as metric data, so span fallback can still be used."
  [duckdb sqlite service start end fields]
  (let [adapters-by-kind (group-by :kind (activities/available-adapters sqlite fields))]
    (into {}
          (keep (fn [kind]
                  (when-let [selected
                             (some (fn [adapter]
                                     (let [row (-summary-adapter-query
                                                 duckdb service start end fields adapter)]
                                       (when (pos? (-count row))
                                         {:adapter adapter
                                          :row row
                                          :counts (-merged-counts adapter row nil)})))
                                   (get adapters-by-kind kind))]
                    [kind selected])))
          red/activity-kind-order)))

;; ---------------------------------------------------------
;; Batch Source Selection

(defn- -select-service-metric
  [adapter-data service-name kind]
  (some (fn [{:keys [adapter rows-by-service counts-by-service]}]
          (when (= kind (:kind adapter))
            (let [row (get rows-by-service service-name)]
              (when (and row
                         (pos? (-count row)))
                {:adapter adapter
                 :row row
                 :counts (get counts-by-service service-name)}))))
        adapter-data))

(defn- -service-metric-selections
  [adapter-data service-name]
  (into {}
        (keep (fn [kind]
                (when-let [selected (-select-service-metric adapter-data
                                                            service-name
                                                            kind)]
                  [kind selected])))
        red/activity-kind-order))

(defn- -span-shape
  [info]
  {:provenance (:provenance info)
   :operation_attrs (:operation_attrs info)
   :error_status (:error_status info)
   :summary (:summary info)})

(defn- -batch-activities
  [adapter-data span-kinds duration-ms service-name]
  (let [selections (-service-metric-selections adapter-data service-name)]
    (into []
          (keep (fn [kind]
                  (cond
                    (contains? selections kind)
                    (let [{:keys [adapter row counts]} (get selections kind)
                          shape (-metrics-shape adapter row counts duration-ms)]
                      (-activity kind "metrics" shape nil))

                    (contains? span-kinds kind)
                    (let [shape (-span-shape (get span-kinds kind))]
                      (-activity kind "spans" shape nil)))))
          red/activity-kind-order)))

(defn- -summary-entry
  [service-name {:keys [metrics-row events-row last-telemetry catalog?
                        duration-ms adapter-data spans-by-service]}]
  (let [window-metrics? (pos? (or (-long (:row_count metrics-row)) 0))
        traces? (boolean (:traces events-row))
        logs? (boolean (:logs events-row))
        window-empty? (and (not window-metrics?) (not traces?) (not logs?))
        window-last-ts (let [v (max (or (-long (:last_ts metrics-row)) 0)
                                    (or (-long (:last_ts events-row)) 0))]
                         (when (pos? v) v))
        last-ts (or (-long last-telemetry)
                    (-long (:last_ts metrics-row))
                    (-long (:last_ts events-row)))
        activities (-batch-activities adapter-data
                                      (get spans-by-service service-name {})
                                      duration-ms
                                      service-name)
        active? (seq activities)
        status (cond
                 active? "ok"
                 (not window-empty?) "missing_activity_source"
                 last-telemetry "stale"
                 catalog? "no_data"
                 :else nil)]
    (when status
      (let [last-activity-at (cond
                               (= status "stale") last-ts
                               (= status "no_data") nil
                               :else window-last-ts)]
        {:name service-name
         :activities activities
         :coverage (-service-coverage status
                                      traces?
                                      logs?
                                      window-metrics?
                                      last-activity-at)
         :last_telemetry_at last-ts}))))

;; ---------------------------------------------------------
;; Public API

(defn- -overview
  "Build the Service overview for `service` over [start, end) epoch ms.

   `bucket-ms` defaults to the standard metrics query bucket selection.
   Returns a map with :service, :window, :coverage, :activities, and
   :latest_trace (when traces exist). Each activity is selected independently:
   the first metric adapter for that activity kind with observations in the
   window, or else the first span fallback variant (consumer process before
   receive). Activity kinds are never summed together. Returns nil when the
   service is unknown (no telemetry in the window, no historical data, and not
   in the service catalog)."
  [duckdb sqlite service start end bucket-ms]
  (let [bucket-ms (or bucket-ms (query-util/select-bucket-ms (- end start)))
        duration-ms (- end start)
        fields (schema/fetch-metrics-field-names duckdb)
        metric-selections (-metric-detail-selections
                            duckdb sqlite service start end fields)
        metrics-activity (-metrics-window-activity duckdb service start end)
        other-metrics? (pos? (or (-long (:row_count metrics-activity)) 0))
        metrics-last-ts (-long (:last_ts metrics-activity))
        event-rows (-events-window-activity duckdb service start end)
        signal-types (into #{} (map :signal_type) event-rows)
        traces? (boolean (some trace-signal-types signal-types))
        spans? (contains? signal-types "span")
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
        event-fields (when traces?
                       (schema/fetch-event-fields duckdb))
        observed-deps
        (observed-dependencies/observed-dependencies
          duckdb
          service
          {:start start
           :end end
           :event-fields event-fields
           :traces? spans?})
        window-last-ts (let [v (max (or metrics-last-ts 0)
                                    (or event-last-ts 0))]
                         (when (pos? v) v))
        window-empty? (and (not other-metrics?) (not traces?) (not logs?))
        metric-kinds (set (keys metric-selections))
        missing-kinds (remove metric-kinds red/activity-kind-order)
        span-infos (if (and traces? (seq missing-kinds))
                     (span-fallback/overview-signals
                       duckdb
                       service
                       start
                       end
                       bucket-ms
                       event-fields
                       missing-kinds)
                     {})
        activities
        (into []
              (keep (fn [kind]
                      (cond
                        (contains? metric-selections kind)
                        (let [{:keys [adapter row counts]} (get metric-selections kind)
                              shape (-metrics-shape adapter row counts duration-ms)
                              series (-bucket-series duckdb
                                                     service
                                                     start
                                                     end
                                                     bucket-ms
                                                     fields
                                                     adapter)
                              operations (-metric-operations duckdb
                                                             service
                                                             start
                                                             end
                                                             fields
                                                             adapter
                                                             duration-ms)]
                          (-activity kind "metrics" shape {:series series
                                                           :operations operations}))

                        (contains? span-infos kind)
                        (let [info (get span-infos kind)]
                          (-activity kind "spans" (-span-shape info)
                                     {:series (:series info)
                                      :operations (:operations info)})))))
              red/activity-kind-order)]
    (if (seq activities)
      {:service service
       :window (-display-window start end bucket-ms)
       :coverage (-service-coverage "ok"
                                    traces?
                                    logs?
                                    other-metrics?
                                    window-last-ts)
       :activities activities
       :observed_dependencies observed-deps
       :latest_trace latest-trace}
      (let [historical-last (when window-empty?
                              (-historical-last-activity duckdb service))
            catalog-service (when (and window-empty? (nil? historical-last))
                              (services/get-service sqlite service))
            status (cond
                     (not window-empty?) "missing_activity_source"
                     historical-last "stale"
                     catalog-service "no_data"
                     :else nil)]
        (when status
          (let [last-activity-at (cond
                                   (= status "stale") historical-last
                                   (= status "missing_activity_source") window-last-ts
                                   :else nil)]
            {:service service
             :window (-display-window start end bucket-ms)
             :coverage (-service-coverage status
                                          traces?
                                          logs?
                                          other-metrics?
                                          last-activity-at)
             :activities []
             :observed_dependencies observed-deps
             :latest_trace latest-trace}))))))

(defn overview
  "Build the Service overview for `service` over [start, end) epoch ms.

   `bucket-ms` defaults to the standard metrics query bucket selection.
   Returns the activity-based overview plus cached service type fields
   (:type, :type_label, :type_source, :type_confidence) from
   service_metadata. Returns nil when the service is unknown (no telemetry
   in the window, no historical data, and not in the service catalog)."
  [duckdb sqlite service start end bucket-ms]
  (when-let [result (-overview duckdb sqlite service start end bucket-ms)]
    (merge result
           (service-type/type-info-from-row
             (services/get-service sqlite service)))))

(defn services-summary
  "Build batch service summaries for all discoverable services over
   [start, end) epoch ms.

   Runs a fixed number of grouped queries rather than one detail query per
   service. Returns {:window {:start_ms start :end_ms end}
   :services [...]} sorted by service name. Each entry carries :name,
   :activities (metadata, provenance, coverage, summary only), :coverage, and
   :last_telemetry_at, plus cached :type, :type_label, :type_source and
   :type_confidence fields from service_metadata. Activity kinds are selected
   independently (metric adapters first, then span fallback) and never summed
   together. Services without an activity source get an empty :activities
   vector and nil summary values rather than fabricated zeroes."
  [duckdb sqlite start end]
  (let [fields (schema/fetch-metrics-field-names duckdb)
        event-fields (schema/fetch-event-fields duckdb)
        duration-ms (- end start)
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
                                                       fields
                                                       adapter
                                                       expected-bucket-count)]
                           {:adapter adapter
                            :rows-by-service (into {} (map (juxt :service identity)) summary-rows)
                            :counts-by-service (-histogram-counts-by-service
                                                 histogram-counts-rows)}))
                       (activities/available-adapters sqlite fields))
        spans-by-service (span-fallback/batch-summary duckdb start end event-fields)
        metrics-rows (-services-metrics-window-activity duckdb start end)
        event-rows (-services-events-window-activity duckdb start end)
        last-telemetry-rows (-services-last-telemetry duckdb)
        catalog-services (services/get-discoverable-services sqlite)
        catalog-names (into #{} (map :name) catalog-services)
        type-by-service (into {}
                              (map (fn [row]
                                     [(:name row)
                                      (service-type/type-info-from-row row)]))
                              catalog-services)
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
        entries (keep (fn [service-name]
                        (when-let [entry
                                   (-summary-entry
                                     service-name
                                     {:metrics-row (get metrics-by-service service-name)
                                      :events-row (get events-by-service service-name)
                                      :last-telemetry (get last-telemetry-by-service service-name)
                                      :catalog? (contains? catalog-names service-name)
                                      :duration-ms duration-ms
                                      :adapter-data adapter-data
                                      :spans-by-service spans-by-service})]
                          (merge entry
                                 (get type-by-service
                                      service-name
                                      service-type/generic-type-info))))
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
