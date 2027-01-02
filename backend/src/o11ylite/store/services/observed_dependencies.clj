;; ---------------------------------------------------------
;; o11ylite.store.services.observed_dependencies
;;
;; Observed cross-service dependencies for the Service detail view.
;; Edges come from parent-child span pairs in traces where the caller span
;; (parent) and callee span (child) belong to different services. Same-service
;; edges, internal spans (including OBI "in queue"/"processing"), and spans
;; without trace context are excluded. Client metric attributes such as
;; server.address are never used as a dependency source because reverse
;; proxies can rewrite or forward the Host header.
;;
;; Trace evidence is observed: counts, rates, latency, and errors describe
;; observed spans only and are never extrapolated. Incomplete trace pairs
;; are not guessed; missing trace context yields an explicit empty reason.
;; ---------------------------------------------------------

(ns o11ylite.store.services.observed-dependencies
  (:require
    [next.jdbc :as jdbc]
    [o11ylite.store.services.red :as red]))

;; ---------------------------------------------------------
;; SQL Helpers

(defn- -field-present?
  [event-fields field]
  (contains? event-fields (keyword field)))

(defn- -attr-expr
  "Normalized event attribute expression. Attribute columns can be numeric or
   boolean, so cast to VARCHAR before trimming."
  [event-fields field]
  (if (-field-present? event-fields field)
    (str "NULLIF(REGEXP_REPLACE(CAST(\"" field
         "\" AS VARCHAR), '^\\s+|\\s+$', '', 'g'), '')")
    "CAST(NULL AS VARCHAR)"))

(defn- -span-outcome-exprs
  "Per-span status expressions used to derive dependency error coverage and
   failures. Failure signals are evaluated independently: HTTP 5xx, any
   non-OK RPC status even when an HTTP status is also present, error.type, or
   span status ERROR. HTTP 4xx is excluded from the span-status fallback so
   client errors are not counted as dependency errors."
  [event-fields]
  (let [http-status (-attr-expr event-fields "attr.http.response.status_code")
        rpc-status (str "COALESCE("
                        (-attr-expr event-fields "attr.rpc.response.status_code")
                        ", "
                        (-attr-expr event-fields "attr.rpc.grpc.status_code")
                        ")")
        error-type (-attr-expr event-fields "attr.error.type")
        span-status "LOWER(NULLIF(TRIM(CAST(\"span.status_code\" AS VARCHAR)), ''))"
        http-5xx (str "(" http-status " IS NOT NULL AND CAST(" http-status
                      " AS VARCHAR) LIKE '5%')")
        http-4xx (str "(" http-status " IS NOT NULL AND CAST(" http-status
                      " AS VARCHAR) LIKE '4%')")
        rpc-failure (str "(" rpc-status " IS NOT NULL AND UPPER(CAST(" rpc-status
                         " AS VARCHAR)) NOT IN ('0', 'OK'))")
        error-type-failure (str "(" error-type " IS NOT NULL"
                                " AND NOT (" http-4xx
                                " AND CAST(" error-type " AS VARCHAR) = CAST("
                                http-status " AS VARCHAR)))")
        span-error (str "(COALESCE(" span-status " = 'error', FALSE)"
                        " AND NOT " http-4xx ")")
        status-known (str "(" http-status " IS NOT NULL"
                          " OR " rpc-status " IS NOT NULL"
                          " OR " error-type " IS NOT NULL"
                          " OR COALESCE(" span-status " IN ('ok', 'error'), FALSE))")
        is-error (str "CASE WHEN " status-known " THEN ("
                      http-5xx " OR " rpc-failure " OR " error-type-failure
                      " OR " span-error ") ELSE FALSE END")]
    {:status-known status-known
     :is-error is-error}))

(defn- -spans-cte-sql
  "Build the non-internal span CTE for the requested time range."
  [event-fields]
  (let [{:keys [status-known is-error]} (-span-outcome-exprs event-fields)]
    (str "spans AS ("
         " SELECT \"service\" AS service,"
         " NULLIF(TRIM(CAST(\"trace_id\" AS VARCHAR)), '') AS trace_id,"
         " NULLIF(TRIM(CAST(\"span_id\" AS VARCHAR)), '') AS span_id,"
         " NULLIF(TRIM(CAST(\"parent_span_id\" AS VARCHAR)), '') AS parent_span_id,"
         " EPOCH_MS(CAST(\"timestamp\" AS TIMESTAMP)) AS observed_at,"
         " CASE"
         " WHEN \"span.duration_ms\" IS NOT NULL"
         " AND CAST(\"span.duration_ms\" AS DOUBLE) >= 0"
         " THEN CAST(\"span.duration_ms\" AS DOUBLE)"
         " ELSE NULL"
         " END AS duration_ms,"
         " " status-known " AS status_known,"
         " " is-error " AS is_error"
         " FROM o11ylite.events"
         " WHERE \"meta.signal_type\" = 'span'"
         " AND \"timestamp\" >= EPOCH_MS(?)"
         " AND \"timestamp\" < EPOCH_MS(?)"
         " AND \"service\" IS NOT NULL"
         " AND TRIM(CAST(\"service\" AS VARCHAR)) <> ''"
         " AND COALESCE(LOWER(TRIM(CAST(\"span.kind\" AS VARCHAR))), '') <> 'internal'"
         " AND NULLIF(TRIM(CAST(\"trace_id\" AS VARCHAR)), '') IS NOT NULL"
         " AND NULLIF(TRIM(CAST(\"span_id\" AS VARCHAR)), '') IS NOT NULL)")))

(defn- -dependencies-query
  [event-fields]
  (str "WITH " (-spans-cte-sql event-fields)
       " SELECT child.service AS target_service,"
       " COUNT(*) AS edge_count,"
       " COUNT(DISTINCT child.trace_id) AS trace_count,"
       " MAX(parent.observed_at) AS last_observed_at,"
       " COALESCE(SUM(CASE WHEN parent.status_known OR child.status_known"
       " THEN 1 ELSE 0 END), 0) AS status_known_count,"
       " COALESCE(SUM(CASE WHEN (parent.status_known OR child.status_known)"
       " AND (parent.is_error OR child.is_error) THEN 1 ELSE 0 END), 0) AS error_count,"
       " COUNT(parent.duration_ms) AS latency_count,"
       " quantile_cont(parent.duration_ms, 0.5) AS latency_p50_ms,"
       " quantile_cont(parent.duration_ms, 0.9) AS latency_p90_ms,"
       " quantile_cont(parent.duration_ms, 0.99) AS latency_p99_ms"
       " FROM spans parent"
       " JOIN spans child"
       " ON child.trace_id = parent.trace_id"
       " AND child.parent_span_id = parent.span_id"
       " WHERE parent.service = ?"
       " AND child.service <> parent.service"
       " GROUP BY child.service"
       " ORDER BY edge_count DESC, target_service ASC"))

(defn- -span-stats-query
  []
  (str "SELECT COUNT(*) AS span_count,"
       " COUNT(DISTINCT NULLIF(TRIM(CAST(\"trace_id\" AS VARCHAR)), '')) AS trace_count"
       " FROM o11ylite.events"
       " WHERE \"meta.signal_type\" = 'span'"
       " AND \"service\" = ?"
       " AND \"timestamp\" >= EPOCH_MS(?)"
       " AND \"timestamp\" < EPOCH_MS(?)"
       " AND COALESCE(LOWER(TRIM(CAST(\"span.kind\" AS VARCHAR))), '') <> 'internal'"))

;; ---------------------------------------------------------
;; Shaping

(defn- -long
  [v]
  (when (number? v) (.longValue ^Number v)))

(defn- -finite-double
  [v]
  (when (number? v)
    (let [d (.doubleValue ^Number v)]
      (when (and (not (Double/isNaN d)) (not (Double/isInfinite d)))
        d))))

(defn- -latency-seconds
  [v]
  (when-let [ms (-finite-double v)]
    (/ ms 1000.0)))

(defn- -latency-status
  [observed-count call-count]
  (cond
    (zero? observed-count) "missing"
    (>= observed-count call-count) "complete"
    :else "partial"))

(defn- -dependency-row
  [service row duration-ms]
  (let [call-count (or (-long (:edge_count row)) 0)
        status-known (or (-long (:status_known_count row)) 0)
        error-status (red/attribute-coverage true
                                             call-count
                                             call-count
                                             status-known
                                             status-known)
        error-fields (red/error-metrics call-count
                                        (-long (:error_count row))
                                        nil
                                        error-status)
        latency-count (or (-long (:latency_count row)) 0)]
    {:direction "outbound"
     :source_service service
     :target_service (:target_service row)
     :call_count call-count
     :call_rate (when (pos? duration-ms)
                  (/ (double call-count) (/ (double duration-ms) 1000.0)))
     :last_observed_at (-long (:last_observed_at row))
     :error_status error-status
     :error_count (:error_count error-fields)
     :error_rate (:error_rate error-fields)
     :latency_status (-latency-status latency-count call-count)
     :latency_observed_count latency-count
     :latency_p50 (-latency-seconds (:latency_p50_ms row))
     :latency_p90 (-latency-seconds (:latency_p90_ms row))
     :latency_p99 (-latency-seconds (:latency_p99_ms row))
     :latency_unit red/latency-unit
     :source "traces"
     :evidence "span_parent_child"}))

(defn- -provenance
  []
  {:source "traces"
   :method "span_parent_child"
   :sampling "sampled"
   :approximate true
   :uses_client_metrics false
   :destination_source "callee_span_service"
   :latency_source "caller_span_duration"
   :error_source "caller_callee_span_status"
   :latency_unit red/latency-unit})

(defn- -empty-reason
  [traces? dependencies]
  (when (empty? dependencies)
    (if traces? "no_cross_service_edges" "missing_traces")))

(defn- -coverage
  [{:keys [traces? span-count trace-count dependencies]}]
  (let [edge-count (reduce + (map :call_count dependencies))]
    {:status (if (seq dependencies) "ok" "empty")
     :traces (boolean traces?)
     :spans_in_range span-count
     :traces_in_range trace-count
     :cross_service_edges edge-count
     :issues (cond
               (not traces?) ["missing_traces"]
               (empty? dependencies) ["no_cross_service_edges"]
               :else [])}))

(defn- -response
  [{:keys [traces? span-count trace-count dependencies]}]
  {:provenance (-provenance)
   :coverage (-coverage {:traces? traces?
                         :span-count span-count
                         :trace-count trace-count
                         :dependencies dependencies})
   :empty_reason (-empty-reason traces? dependencies)
   :dependencies dependencies})

;; ---------------------------------------------------------
;; Public API

(defn observed-dependencies
  "Compute observed outbound cross-service dependencies for `service` over
   [start, end) epoch ms.

   Returns a map with :provenance, :coverage, :empty_reason, and
   :dependencies. Each dependency is a caller span -> callee span pair between
   different services (direction outbound/source->target), with sampled call
   observed count/rate, last observation, error fields when status coverage is complete,
   and latency quantiles from caller span durations. Internal spans and
   same-service pairs are excluded. When no edges are observed, :dependencies
   is empty and :empty_reason is \"missing_traces\" or
   \"no_cross_service_edges\"."
  [duckdb service {:keys [start end event-fields duration-ms traces?]}]
  (let [duration-ms (or duration-ms (- end start))]
    (if-not traces?
      (-response {:traces? false
                  :span-count 0
                  :trace-count 0
                  :dependencies []})
      (let [stats (jdbc/execute-one!
                    duckdb
                    [(-span-stats-query) service start end])
            rows (jdbc/execute!
                   duckdb
                   [(-dependencies-query event-fields) start end service])
            dependencies (mapv #(-dependency-row service % duration-ms) rows)]
        (-response {:traces? true
                    :span-count (or (-long (:span_count stats)) 0)
                    :trace-count (or (-long (:trace_count stats)) 0)
                    :dependencies dependencies})))))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (require '[integrant.repl.state :refer [system]])
  (require '[o11ylite.store.schema :as schema])
  (def duckdb (:db/duckdb-reader system))

  (observed-dependencies duckdb
                         "edge"
                         {:start 1798532640000
                          :end 1798532700000
                          :event-fields (schema/fetch-event-fields duckdb)
                          :traces? true})

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
