;; ---------------------------------------------------------
;; o11ylite.store.services.protocols
;;
;; Protocol adapters for service RED signals. Each adapter describes one
;; server-side histogram metric and how to classify errors and group operations
;; from its semantic-convention attributes. RPC metric aliases share a protocol
;; so source selection only picks the highest-priority metric with data.
;; ---------------------------------------------------------

(ns o11ylite.store.services.protocols
  (:require
    [clojure.string :as str]
    [o11ylite.store.metrics.metadata :as metadata]
    [o11ylite.store.services.red :as red]))

;; ---------------------------------------------------------
;; Attribute SQL Helpers

(defn field-present?
  "Whether `fields` (a set of metric column keywords or an event-fields map)
   contains `field` (a string)."
  [fields field]
  (contains? fields (keyword field)))

(defn normalized-attr-sql
  "Trimmed attribute SQL expression with blank values as NULL. Returns a typed
   NULL expression when the attribute column does not exist."
  [fields field]
  (if (field-present? fields field)
    (str "NULLIF(REGEXP_REPLACE(\"" field
         "\", '^\\s+|\\s+$', '', 'g'), '')")
    "CAST(NULL AS VARCHAR)"))

(defn status-sql
  "SQL expression resolving the first present non-null status attribute from
   `status-fields`, in priority order."
  [fields status-fields]
  (let [present (filter #(field-present? fields %) status-fields)]
    (case (count present)
      0 "CAST(NULL AS VARCHAR)"
      1 (normalized-attr-sql fields (first present))
      (str "COALESCE(" (str/join ", " (map #(normalized-attr-sql fields %) present)) ")"))))

;; ---------------------------------------------------------
;; Metric Adapters

(def ^:private http-adapter
  {:key :http
   :protocol "http"
   :metric-name "http.server.request.duration"
   :default-unit "s"
   :status-fields ["attr.http.response.status_code"]
   :error-source "http.response.status_code"
   :status-error (fn [status-sql]
                   (str "CAST(" status-sql " AS VARCHAR) LIKE '5%'"))
   :status-client-error (fn [status-sql]
                          (str "CAST(" status-sql " AS VARCHAR) LIKE '4%'"))
   :operation {:kind :http
               :fields {:method "attr.http.request.method"
                        :route "attr.http.route"}
               :required [:method :route]}})

(def ^:private rpc-status-fields
  ["attr.rpc.response.status_code" "attr.rpc.grpc.status_code"])

(def ^:private rpc-status-error
  (fn [status-sql]
    (str "(" status-sql " IS NOT NULL AND UPPER(CAST(" status-sql
         " AS VARCHAR)) NOT IN ('0', 'OK'))")))

(def ^:private rpc-operation
  {:kind :rpc
   :fields {:rpc_service "attr.rpc.service"
            :rpc_method "attr.rpc.method"}
   :required [:rpc_service :rpc_method]})

(def ^:private rpc-call-adapter
  {:key :rpc-call
   :protocol "rpc"
   :metric-name "rpc.server.call.duration"
   :default-unit "s"
   :status-fields rpc-status-fields
   :error-source "rpc.response.status_code/rpc.grpc.status_code"
   :status-error rpc-status-error
   :status-client-error nil
   :operation rpc-operation})

(def ^:private rpc-duration-adapter
  {:key :rpc-duration
   :protocol "rpc"
   :metric-name "rpc.server.duration"
   :default-unit "ms"
   :status-fields rpc-status-fields
   :error-source "rpc.response.status_code/rpc.grpc.status_code"
   :status-error rpc-status-error
   :status-client-error nil
   :operation rpc-operation})

(def adapters
  "Supported server metric adapters in source-selection priority order.
   RPC aliases are ordered newest-first so one protocol only contributes one
   metric and aliases cannot double count."
  [http-adapter rpc-call-adapter rpc-duration-adapter])

;; ---------------------------------------------------------
;; Adapter Enrichment

(defn- -nonblank
  [s]
  (when (and (string? s) (not (str/blank? (str/trim s))))
    (str/trim s)))

(defn- -enrich-adapter
  [sqlite adapter]
  (when-let [metric-meta (metadata/get-metric sqlite (:metric-name adapter))]
    (when (= :histogram (:metric_type metric-meta))
      (let [raw-boundaries (vec (or (:hist_boundaries metric-meta) []))
            unit (or (-nonblank (:unit metric-meta))
                     (:default-unit adapter))
            factor (red/duration-unit-factor unit)
            boundaries (when (and factor (seq raw-boundaries))
                         (mapv #(* (double %) factor) raw-boundaries))]
        (assoc adapter
               :metric-meta metric-meta
               :raw-boundaries raw-boundaries
               :boundaries boundaries
               :unit-factor factor
               :source-unit (red/source-duration-unit unit))))))

(defn available-adapters
  "Return supported metric adapters whose metric metadata exists and is a
   histogram, enriched with normalized boundaries (seconds), unit factor, and
   source unit label."
  [sqlite]
  (into []
        (keep #(-enrich-adapter sqlite %))
        adapters))

;; ---------------------------------------------------------
;; Aggregate SQL Builders

(defn- -status-known-sql
  [adapter fields]
  (str "COALESCE(SUM(CASE WHEN " (status-sql fields (:status-fields adapter))
       " IS NOT NULL THEN COALESCE(\"hist.count\", 0) ELSE 0 END), 0)"))

(defn- -status-known-rows-sql
  [adapter fields]
  (str "COALESCE(SUM(CASE WHEN " (status-sql fields (:status-fields adapter))
       " IS NOT NULL THEN 1 ELSE 0 END), 0)"))

(defn error-count-sql
  "SQL aggregate expression for server errors for `adapter`."
  [adapter fields]
  (let [status (status-sql fields (:status-fields adapter))]
    (str "COALESCE(SUM(CASE WHEN " ((:status-error adapter) status)
         " THEN COALESCE(\"hist.count\", 0) ELSE 0 END), 0)")))

(defn client-error-count-sql
  "SQL aggregate expression for client errors for `adapter`, or a NULL bigint
   when the adapter does not classify client errors."
  [adapter fields]
  (if-let [client-error-predicate (:status-client-error adapter)]
    (let [status (status-sql fields (:status-fields adapter))]
      (str "COALESCE(SUM(CASE WHEN " (client-error-predicate status)
           " THEN COALESCE(\"hist.count\", 0) ELSE 0 END), 0)"))
    "CAST(NULL AS BIGINT)"))

(defn- -missing-operation-predicate
  [adapter fields]
  (let [{op-fields :fields required :required} (:operation adapter)]
    (str "("
         (str/join " OR "
                   (map (fn [key]
                          (str "(" (normalized-attr-sql fields (get op-fields key))
                               " IS NULL)"))
                        required))
         ")")))

(defn- -missing-operation-sum-sql
  [adapter fields]
  (str "COALESCE(SUM(CASE WHEN " (-missing-operation-predicate adapter fields)
       " THEN COALESCE(\"hist.count\", 0) ELSE 0 END), 0)"))

(defn- -missing-operation-rows-sql
  [adapter fields]
  (str "COALESCE(SUM(CASE WHEN " (-missing-operation-predicate adapter fields)
       " THEN 1 ELSE 0 END), 0)"))

(defn aggregate-select-sql
  "Build the shared aggregate select list for `adapter`.
   When `include-hist-counts?` is true, raw bucket count lists are included for
   quantile aggregation in Clojure."
  [adapter fields include-hist-counts?]
  (str "COUNT(*) AS row_count,"
       " COALESCE(SUM(\"hist.count\"), 0) AS request_count,"
       " " (error-count-sql adapter fields) " AS error_count,"
       " " (client-error-count-sql adapter fields) " AS client_error_count,"
       " " (-status-known-sql adapter fields) " AS status_known_count,"
       " " (-status-known-rows-sql adapter fields) " AS status_known_rows,"
       " " (-missing-operation-sum-sql adapter fields) " AS missing_operation_requests,"
       " " (-missing-operation-rows-sql adapter fields) " AS missing_operation_rows,"
       " COUNT(\"hist.count\") AS hist_count_rows"
       (when include-hist-counts?
         ", list(\"hist.counts\") AS hist_counts")))

(defn operation-select-sql
  "Build SELECT expressions for an adapter's operation identity columns."
  [adapter fields]
  (let [operation (:operation adapter)
        op-fields (:fields operation)
        pairs (if (= :http (:kind operation))
                [[:http_method (get op-fields :method)]
                 [:http_route (get op-fields :route)]]
                [[:rpc_service (get op-fields :rpc_service)]
                 [:rpc_method (get op-fields :rpc_method)]])]
    (str/join ", "
              (map (fn [[alias field]]
                     (str (normalized-attr-sql fields field)
                          " AS " (name alias)))
                   pairs))))

(defn operation-column-aliases
  "Operation column aliases selected by `operation-select-sql`."
  [adapter]
  (if (= :http (:kind (:operation adapter)))
    [:http_method :http_route]
    [:rpc_service :rpc_method]))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (field-present? #{:attr.http.route} "attr.http.route")
  ;; => true

  (status-sql #{:attr.http.response.status_code}
              ["attr.http.response.status_code"])
  ;; => "COALESCE(NULLIF(...))"

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
