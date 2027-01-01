;; ---------------------------------------------------------
;; o11ylite.store.services.span-fallback
;;
;; Server-span fallback for service RED signals. Used only when a service has
;; no supported protocol server metric histograms in the window. Only spans
;; with span.kind = server are counted; client/internal spans are excluded and
;; sampled counts are reported as-is (never extrapolated).
;; ---------------------------------------------------------

(ns o11ylite.store.services.span-fallback
  (:require
    [clojure.string :as str]
    [next.jdbc :as jdbc]
    [o11ylite.store.services.protocols :as protocols]
    [o11ylite.store.services.red :as red]))

;; ---------------------------------------------------------
;; SQL Context

(defn- -attr-expr
  "Normalized event attribute expression. Event attribute columns can be
   numeric or boolean, so cast to VARCHAR before trimming."
  [event-fields field]
  (if (protocols/field-present? event-fields field)
    (str "NULLIF(REGEXP_REPLACE(CAST(\"" field
         "\" AS VARCHAR), '^\\s+|\\s+$', '', 'g'), '')")
    "CAST(NULL AS VARCHAR)"))

(defn- -ctx
  [event-fields]
  (let [attr (partial -attr-expr event-fields)
        http-method (attr "attr.http.request.method")
        http-route (attr "attr.http.route")
        http-status (attr "attr.http.response.status_code")
        rpc-service (attr "attr.rpc.service")
        rpc-method (attr "attr.rpc.method")
        rpc-status (str "COALESCE("
                        (attr "attr.rpc.response.status_code") ", "
                        (attr "attr.rpc.grpc.status_code") ")")
        span-name "NULLIF(TRIM(CAST(\"name\" AS VARCHAR)), '')"
        span-status "LOWER(NULLIF(TRIM(CAST(\"span.status_code\" AS VARCHAR)), ''))"
        duration-s "CAST(\"span.duration_ms\" AS DOUBLE) / 1000.0"
        is-http (str "(" http-method " IS NOT NULL OR " http-route " IS NOT NULL)")
        is-rpc (str "(" rpc-service " IS NOT NULL OR " rpc-method " IS NOT NULL)")
        http-span (str "(" http-method " IS NOT NULL OR " http-route " IS NOT NULL OR "
                       http-status " IS NOT NULL)")
        rpc-span (str "(" rpc-service " IS NOT NULL OR " rpc-method " IS NOT NULL OR "
                      rpc-status " IS NOT NULL)")
        protocol (str "CASE WHEN " http-span " THEN 'http'"
                      " WHEN " rpc-span " THEN 'rpc'"
                      " ELSE 'span' END")
        status-known (str "(" span-status " IS NOT NULL OR "
                          http-status " IS NOT NULL OR " rpc-status " IS NOT NULL)")
        error (str "("
                   "CASE"
                   " WHEN " http-status " IS NOT NULL THEN CAST(" http-status " AS VARCHAR) LIKE '5%'"
                   " WHEN " rpc-status " IS NOT NULL THEN UPPER(CAST(" rpc-status " AS VARCHAR)) NOT IN ('0', 'OK')"
                   " ELSE " span-status " = 'error' END"
                   ")")
        client-error (str "("
                          "CASE WHEN " http-status " IS NOT NULL"
                          " THEN CAST(" http-status " AS VARCHAR) LIKE '4%'"
                          " ELSE FALSE END"
                          ")")
        missing-operation
        (str "("
             "CASE"
             " WHEN " is-http " THEN (" http-method " IS NULL OR " http-route " IS NULL)"
             " WHEN " is-rpc " THEN (" rpc-service " IS NULL OR " rpc-method " IS NULL)"
             " ELSE " span-name " IS NULL END"
             ")")]
    {:http_method http-method
     :http_route http-route
     :http_status http-status
     :rpc_service rpc-service
     :rpc_method rpc-method
     :rpc_status rpc-status
     :span_name span-name
     :span_status span-status
     :duration duration-s
     :protocol protocol
     :http_span http-span
     :is_http is-http
     :is_rpc is-rpc
     :status_known status-known
     :error error
     :client_error client-error
     :missing_operation missing-operation}))

(defn- -where-service-sql
  []
  (str "WHERE \"service\" = ?"
       " AND \"meta.signal_type\" = 'span'"
       " AND LOWER(TRIM(CAST(\"span.kind\" AS VARCHAR))) = 'server'"
       " AND \"timestamp\" >= EPOCH_MS(?)"
       " AND \"timestamp\" < EPOCH_MS(?)"))

(defn- -where-range-sql
  []
  (str "WHERE \"meta.signal_type\" = 'span'"
       " AND LOWER(TRIM(CAST(\"span.kind\" AS VARCHAR))) = 'server'"
       " AND \"timestamp\" >= EPOCH_MS(?)"
       " AND \"timestamp\" < EPOCH_MS(?)"))

(defn- -quantiles-select-sql
  [ctx]
  (str "quantile_cont(" (:duration ctx) ", 0.5) AS latency_p50,"
       " quantile_cont(" (:duration ctx) ", 0.9) AS latency_p90,"
       " quantile_cont(" (:duration ctx) ", 0.99) AS latency_p99"))

(defn- -summary-select-sql
  [ctx]
  (str "COUNT(*) AS row_count,"
       " COUNT(*) AS request_count,"
       " COALESCE(SUM(CASE WHEN " (:error ctx) " THEN 1 ELSE 0 END), 0) AS error_count,"
       " COALESCE(SUM(CASE WHEN " (:client_error ctx) " THEN 1 ELSE 0 END), 0) AS client_error_count,"
       " COALESCE(SUM(CASE WHEN " (:status_known ctx) " THEN 1 ELSE 0 END), 0) AS status_known_count,"
       " COALESCE(SUM(CASE WHEN " (:status_known ctx) " THEN 1 ELSE 0 END), 0) AS status_known_rows,"
       " COALESCE(SUM(CASE WHEN " (:missing_operation ctx) " THEN 1 ELSE 0 END), 0) AS missing_operation_requests,"
       " COALESCE(SUM(CASE WHEN " (:missing_operation ctx) " THEN 1 ELSE 0 END), 0) AS missing_operation_rows,"
       " COALESCE(SUM(CASE WHEN " (:http_span ctx) " THEN 1 ELSE 0 END), 0) AS http_span_count,"
       " " (-quantiles-select-sql ctx)))

(defn- -point-select-sql
  [ctx]
  (str "COUNT(*) AS row_count,"
       " COUNT(*) AS request_count,"
       " COALESCE(SUM(CASE WHEN " (:error ctx) " THEN 1 ELSE 0 END), 0) AS error_count,"
       " COALESCE(SUM(CASE WHEN " (:client_error ctx) " THEN 1 ELSE 0 END), 0) AS client_error_count,"
       " COALESCE(SUM(CASE WHEN " (:status_known ctx) " THEN 1 ELSE 0 END), 0) AS status_known_count,"
       " COALESCE(SUM(CASE WHEN " (:status_known ctx) " THEN 1 ELSE 0 END), 0) AS status_known_rows,"
       " COALESCE(SUM(CASE WHEN " (:http_span ctx) " THEN 1 ELSE 0 END), 0) AS http_span_count,"
       " " (-quantiles-select-sql ctx)))

(defn- -operation-select-sql
  [ctx]
  (let [is-http (:is_http ctx)
        is-rpc (:is_rpc ctx)
        null "CAST(NULL AS VARCHAR)"]
    (str "CASE WHEN " is-http " THEN " (:http_method ctx)
         " ELSE " null " END AS http_method,"
         " CASE WHEN " is-http " THEN " (:http_route ctx)
         " ELSE " null " END AS http_route,"
         " CASE WHEN NOT (" is-http ") AND " is-rpc " THEN " (:rpc_service ctx)
         " ELSE " null " END AS rpc_service,"
         " CASE WHEN NOT (" is-http ") AND " is-rpc " THEN " (:rpc_method ctx)
         " ELSE " null " END AS rpc_method,"
         " CASE WHEN NOT (" is-http ") AND NOT (" is-rpc ") THEN " (:span_name ctx)
         " ELSE " null " END AS span_name")))

(defn- -bucket-sql
  [bucket-ms]
  (str "EPOCH_MS(time_bucket(INTERVAL '" (long bucket-ms) " milliseconds',"
       " CAST(\"timestamp\" AS TIMESTAMP), TIMESTAMP '1970-01-01 00:00:00'))"))

;; ---------------------------------------------------------
;; Row Shaping

(defn- -long
  [v]
  (when (number? v) (.longValue ^Number v)))

(defn- -finite-double
  [v]
  (when (number? v)
    (let [d (.doubleValue ^Number v)]
      (when (and (not (Double/isNaN d)) (not (Double/isInfinite d)))
        d))))

(defn- -quantile-map
  [row]
  {:latency_p50 (-finite-double (:latency_p50 row))
   :latency_p90 (-finite-double (:latency_p90 row))
   :latency_p99 (-finite-double (:latency_p99 row))})

(defn- -status-coverage
  [row-count requests status-known status-known-rows]
  (red/attribute-coverage true
                          row-count
                          requests
                          status-known
                          status-known-rows))

(defn- -shape-summary
  [row duration-ms http-client-errors?]
  (let [row-count (or (-long (:row_count row)) 0)
        requests (or (-long (:request_count row)) 0)
        status-known (or (-long (:status_known_count row)) 0)
        status-known-rows (or (-long (:status_known_rows row)) 0)
        error-coverage (-status-coverage row-count
                                         requests
                                         status-known
                                         status-known-rows)
        missing-op-requests (or (-long (:missing_operation_requests row)) 0)
        missing-op-rows (or (-long (:missing_operation_rows row)) 0)
        operation-coverage (red/attribute-coverage
                             true
                             row-count
                             requests
                             (- requests missing-op-requests)
                             (- row-count missing-op-rows))
        error-fields (red/error-metrics
                       requests
                       (-long (:error_count row))
                       (when http-client-errors?
                         (-long (:client_error_count row)))
                       error-coverage)
        summary (red/summary-metrics requests
                                     duration-ms
                                     (-quantile-map row)
                                     error-fields)]
    {:summary summary
     :operation_attrs operation-coverage
     :error_status error-coverage}))

(defn- -series-point
  [row {:keys [start end bucket_ms]}]
  (let [bucket-ts (-long (:bucket row))
        bucket-duration-ms (max 0 (- (min end (+ bucket-ts bucket_ms))
                                     (max start bucket-ts)))
        row-count (or (-long (:row_count row)) 0)
        requests (or (-long (:request_count row)) 0)
        status-known (or (-long (:status_known_count row)) 0)
        status-known-rows (or (-long (:status_known_rows row)) 0)
        error-coverage (-status-coverage row-count
                                         requests
                                         status-known
                                         status-known-rows)
        http-client-errors? (pos? (or (-long (:http_span_count row)) 0))
        error-fields (red/error-metrics
                       requests
                       (-long (:error_count row))
                       (when http-client-errors?
                         (-long (:client_error_count row)))
                       error-coverage)]
    (merge
      {:timestamp bucket-ts
       :requests requests
       :request_rate (when (pos? bucket-duration-ms)
                       (/ (double requests) (/ (double bucket-duration-ms) 1000.0)))}
      error-fields
      (-quantile-map row))))

(defn- -nonblank
  [v]
  (some-> v str str/trim not-empty))

(defn- -operation-key
  [protocol http-method http-route rpc-service rpc-method span-name]
  (case protocol
    "http" (cond
             (and http-method http-route) (str http-method " " http-route)
             http-method http-method
             http-route http-route
             :else nil)
    "rpc" (cond
            (and rpc-service rpc-method) (str rpc-service "/" rpc-method)
            rpc-service rpc-service
            rpc-method rpc-method
            :else nil)
    span-name))

(defn- -operation-row
  [row duration-ms]
  (let [http-method (-nonblank (:http_method row))
        http-route (-nonblank (:http_route row))
        rpc-service (-nonblank (:rpc_service row))
        rpc-method (-nonblank (:rpc_method row))
        span-name (-nonblank (:span_name row))
        protocol (cond
                   (or http-method http-route) "http"
                   (or rpc-service rpc-method) "rpc"
                   :else "span")
        operation (-operation-key protocol
                                  http-method
                                  http-route
                                  rpc-service
                                  rpc-method
                                  span-name)
        row-count (or (-long (:row_count row)) 0)
        requests (or (-long (:request_count row)) 0)
        status-known (or (-long (:status_known_count row)) 0)
        status-known-rows (or (-long (:status_known_rows row)) 0)
        error-coverage (-status-coverage row-count
                                         requests
                                         status-known
                                         status-known-rows)
        client-error-count (when (pos? (or (-long (:http_span_count row)) 0))
                             (-long (:client_error_count row)))
        error-fields (red/error-metrics requests
                                        (-long (:error_count row))
                                        client-error-count
                                        error-coverage)]
    (merge
      {:protocol protocol
       :operation operation
       :http_method (when (= protocol "http") http-method)
       :http_route (when (= protocol "http") http-route)
       :rpc_service (when (= protocol "rpc") rpc-service)
       :rpc_method (when (= protocol "rpc") rpc-method)
       :span_name (when (= protocol "span") span-name)
       :requests requests
       :request_rate (when (pos? duration-ms)
                       (/ (double requests) (/ (double duration-ms) 1000.0)))}
      error-fields
      (-quantile-map row))))

(defn- -protocols
  [duckdb service start end ctx]
  (->> (jdbc/execute!
         duckdb
         [(str "SELECT " (:protocol ctx) " AS protocol"
               " FROM o11ylite.events "
               (-where-service-sql)
               " GROUP BY 1 ORDER BY 1")
          service start end])
       (mapv :protocol)))

(defn- -batch-protocols
  [duckdb start end ctx]
  (reduce
    (fn [acc row]
      (update acc (:service row) (fnil conj []) (:protocol row)))
    {}
    (jdbc/execute!
      duckdb
      [(str "SELECT \"service\" AS service, " (:protocol ctx) " AS protocol"
            " FROM o11ylite.events "
            (-where-range-sql)
            " GROUP BY 1, 2 ORDER BY 1, 2")
       start end])))

;; ---------------------------------------------------------
;; Public API

(defn overview-signals
  "Build server-span fallback RED signals for `service` over [start, end).
   Returns nil when the service has no server spans in the window."
  [duckdb service start end bucket-ms event-fields]
  (let [ctx (-ctx event-fields)
        summary-row (jdbc/execute-one!
                      duckdb
                      [(str "SELECT " (-summary-select-sql ctx)
                            " FROM o11ylite.events "
                            (-where-service-sql))
                       service start end])
        requests (or (-long (:request_count summary-row)) 0)]
    (when (pos? requests)
      (let [protocols (-protocols duckdb service start end ctx)
            http-client-errors? (boolean (some #{"http"} protocols))
            summary-data (-shape-summary summary-row
                                         (- end start)
                                         http-client-errors?)
            window-opts {:start start :end end :bucket_ms bucket-ms}
            series-rows (jdbc/execute!
                          duckdb
                          [(str "SELECT " (-bucket-sql bucket-ms) " AS bucket,"
                                " " (-point-select-sql ctx)
                                " FROM o11ylite.events "
                                (-where-service-sql)
                                " GROUP BY 1 ORDER BY 1 ASC")
                           service start end])
            operation-rows (jdbc/execute!
                             duckdb
                             [(str "SELECT " (-operation-select-sql ctx) ","
                                   " " (-point-select-sql ctx)
                                   " FROM o11ylite.events "
                                   (-where-service-sql)
                                   " GROUP BY 1, 2, 3, 4, 5"
                                   " ORDER BY request_count DESC")
                              service start end])
            operations (->> operation-rows
                            (map #(-operation-row % (- end start)))
                            (sort-by (fn [op]
                                       [(- (:requests op))
                                        (:protocol op)
                                        (or (:operation op) "")]))
                            vec)]
        {:provenance (red/span-provenance protocols)
         :summary (:summary summary-data)
         :operation_attrs (:operation_attrs summary-data)
         :error_status (:error_status summary-data)
         :series (mapv #(-series-point % window-opts)
                       series-rows)
         :operations operations}))))

(defn batch-summary
  "Build server-span fallback summaries keyed by service for services with
   server spans in [start, end). Returns {} when none exist."
  [duckdb start end event-fields]
  (let [ctx (-ctx event-fields)
        duration-ms (- end start)
        protocols-by-service (-batch-protocols duckdb start end ctx)
        rows (jdbc/execute!
               duckdb
               [(str "SELECT \"service\" AS service, " (-summary-select-sql ctx)
                     " FROM o11ylite.events "
                     (-where-range-sql)
                     " GROUP BY \"service\"")
                start end])]
    (into {}
          (keep (fn [row]
                  (let [requests (or (-long (:request_count row)) 0)]
                    (when (pos? requests)
                      (let [service (:service row)
                            protocols (get protocols-by-service service [])
                            http-client-errors? (boolean (some #{"http"} protocols))
                            shape (-shape-summary row
                                                  duration-ms
                                                  http-client-errors?)]
                        [service (assoc shape
                                        :provenance (red/span-provenance protocols))])))))
          rows)))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (require '[integrant.repl.state :refer [system]])
  (def duckdb (:db/duckdb-reader system))

  (overview-signals duckdb "traces-only-service"
                    1798532640000 1798532700000 60000
                    {})

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
