;; ---------------------------------------------------------
;; o11ylite.store.services.activities
;;
;; Metric adapters for service RED activities. Each adapter maps one server /
;; consumer histogram metric to an activity kind and describes how to classify
;; errors and group operation dimensions. RPC and messaging metric aliases /
;; operation variants share an activity kind so source selection only picks one
;; adapter per activity kind and cannot double count.
;; ---------------------------------------------------------

(ns o11ylite.store.services.activities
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

(defn- coalesce-fields-sql
  "Return the first present non-null expression among `attr-fields`, or a
   typed NULL when none of the columns exist."
  [fields attr-fields]
  (let [present (filter #(field-present? fields %) attr-fields)]
    (case (count present)
      0 "CAST(NULL AS VARCHAR)"
      1 (normalized-attr-sql fields (first present))
      (str "COALESCE("
           (str/join ", " (map #(normalized-attr-sql fields %) present))
           ")"))))

(defn- operation-type-sql
  "Messaging operation type expression across new and legacy attrs."
  [fields]
  (str "LOWER("
       (coalesce-fields-sql fields ["attr.messaging.operation.type"
                                    "attr.messaging.operation"])
       ")"))

;; ---------------------------------------------------------
;; Operation Descriptors

(def ^:private http-operation
  {:kind :http
   :column-order [:http_method :http_route]
   :columns {:http_method ["attr.http.request.method"]
             :http_route ["attr.http.route"]}
   :required [:http_method :http_route]})

(def ^:private rpc-operation
  {:kind :rpc
   :column-order [:rpc_service :rpc_method]
   :columns {:rpc_service ["attr.rpc.service"]
             :rpc_method ["attr.rpc.method"]}
   :required [:rpc_service :rpc_method]})

(def ^:private messaging-operation
  {:kind :messaging
   :column-order [:messaging_system
                  :messaging_destination
                  :messaging_subscription
                  :messaging_consumer_group]
   :columns
   {:messaging_system ["attr.messaging.system.name" "attr.messaging.system"]
    :messaging_destination ["attr.messaging.destination.name"
                            "attr.messaging.destination.template"
                            "attr.messaging.destination"]
    :messaging_subscription ["attr.messaging.destination.subscription.name"]
    :messaging_consumer_group ["attr.messaging.consumer.group.name"
                               "attr.messaging.kafka.consumer.group"]}
   :required [:messaging_destination]})

;; ---------------------------------------------------------
;; Metric Adapters

(def adapters
  "Supported metric adapters in source-selection priority order. Adapters
   within the same activity kind are aliases/variants: only the first adapter
   with histogram rows in the service/window contributes to that activity."
  [{:key :http
    :kind :http_server
    :protocol "http"
    :metric-name "http.server.request.duration"
    :default-unit "s"
    :error-mode :http-status
    :status-fields ["attr.http.response.status_code"]
    :error-source "http.response.status_code"
    :operation http-operation}

   {:key :rpc-call
    :kind :rpc_server
    :protocol "rpc"
    :metric-name "rpc.server.call.duration"
    :default-unit "s"
    :error-mode :rpc-status
    :status-fields ["attr.rpc.response.status_code" "attr.rpc.grpc.status_code"]
    :error-source "rpc.response.status_code/rpc.grpc.status_code"
    :operation rpc-operation}

   {:key :rpc-duration
    :kind :rpc_server
    :protocol "rpc"
    :metric-name "rpc.server.duration"
    :default-unit "ms"
    :error-mode :rpc-status
    :status-fields ["attr.rpc.response.status_code" "attr.rpc.grpc.status_code"]
    :error-source "rpc.response.status_code/rpc.grpc.status_code"
    :operation rpc-operation}

   {:key :messaging-process
    :kind :messaging_consumer
    :protocol "messaging"
    :metric-name "messaging.process.duration"
    :default-unit "s"
    :error-mode :messaging-error-type
    :status-fields ["attr.error.type"]
    :error-source "error.type"
    :operation messaging-operation
    :messaging-operation-type "process"}

   {:key :messaging-client-process
    :kind :messaging_consumer
    :protocol "messaging"
    :metric-name "messaging.client.operation.duration"
    :default-unit "s"
    :error-mode :messaging-error-type
    :status-fields ["attr.error.type"]
    :error-source "error.type"
    :operation messaging-operation
    :messaging-operation-type "process"
    :row-filter-fn (fn [fields]
                     (str "((" (operation-type-sql fields) ") = 'process')"))}

   {:key :messaging-client-receive
    :kind :messaging_consumer
    :protocol "messaging"
    :metric-name "messaging.client.operation.duration"
    :default-unit "s"
    :error-mode :messaging-error-type
    :status-fields ["attr.error.type"]
    :error-source "error.type"
    :operation messaging-operation
    :messaging-operation-type "receive"
    :row-filter-fn (fn [fields]
                     (str "((" (operation-type-sql fields) ") = 'receive')"))}])

;; ---------------------------------------------------------
;; Adapter Enrichment

(defn- -nonblank
  [s]
  (when (and (string? s) (not (str/blank? (str/trim s))))
    (str/trim s)))

(defn- -error-coverage-available?
  [adapter fields metric-meta]
  (case (:error-mode adapter)
    :messaging-error-type
    (contains? (:attributes metric-meta) "attr.error.type")

    (some #(field-present? fields %) (:status-fields adapter))))

(defn- -enrich-adapter
  [sqlite fields adapter]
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
               :source-unit (red/source-duration-unit unit)
               :error-coverage-available?
               (-error-coverage-available? adapter fields metric-meta))))))

(defn available-adapters
  "Return supported metric adapters whose metric metadata exists and is a
   histogram, enriched with normalized boundaries (seconds), unit factor,
   source unit label, and error-status coverage availability."
  [sqlite fields]
  (into []
        (keep #(-enrich-adapter sqlite fields %))
        adapters))

;; ---------------------------------------------------------
;; Aggregate SQL Builders

(defn- -status-sql
  [adapter fields]
  (coalesce-fields-sql fields (:status-fields adapter)))

(defn- -error-type-sql
  [fields]
  (normalized-attr-sql fields "attr.error.type"))

(defn error-count-sql
  "SQL aggregate expression for activity errors for `adapter`."
  [adapter fields]
  (case (:error-mode adapter)
    :http-status
    (let [status (-status-sql adapter fields)]
      (str "COALESCE(SUM(CASE WHEN CAST(" status
           " AS VARCHAR) LIKE '5%' THEN COALESCE(\"hist.count\", 0) ELSE 0 END), 0)"))

    :rpc-status
    (let [status (-status-sql adapter fields)]
      (str "COALESCE(SUM(CASE WHEN " status " IS NOT NULL"
           " AND UPPER(CAST(" status " AS VARCHAR)) NOT IN ('0', 'OK')"
           " THEN COALESCE(\"hist.count\", 0) ELSE 0 END), 0)"))

    :messaging-error-type
    (str "COALESCE(SUM(CASE WHEN " (-error-type-sql fields) " IS NOT NULL"
         " THEN COALESCE(\"hist.count\", 0) ELSE 0 END), 0)")))

(defn client-error-count-sql
  "SQL aggregate expression for client errors (HTTP 4xx), or a NULL bigint
   when the activity does not classify client errors."
  [adapter fields]
  (if (= :http-status (:error-mode adapter))
    (let [status (-status-sql adapter fields)]
      (str "COALESCE(SUM(CASE WHEN CAST(" status
           " AS VARCHAR) LIKE '4%' THEN COALESCE(\"hist.count\", 0) ELSE 0 END), 0)"))
    "CAST(NULL AS BIGINT)"))

(defn- -status-known-sql
  [adapter fields]
  (case (:error-mode adapter)
    :messaging-error-type
    "COALESCE(SUM(\"hist.count\"), 0)"

    (let [status (-status-sql adapter fields)]
      (str "COALESCE(SUM(CASE WHEN " status " IS NOT NULL"
           " THEN COALESCE(\"hist.count\", 0) ELSE 0 END), 0)"))))

(defn- -status-known-rows-sql
  [adapter fields]
  (case (:error-mode adapter)
    :messaging-error-type
    "COUNT(*)"

    (let [status (-status-sql adapter fields)]
      (str "COALESCE(SUM(CASE WHEN " status " IS NOT NULL"
           " THEN 1 ELSE 0 END), 0)"))))

(defn- -operation-column-exprs
  [adapter fields]
  (let [columns (get-in adapter [:operation :columns])]
    (into {}
          (map (fn [[alias attr-fields]]
                 [alias (coalesce-fields-sql fields attr-fields)]))
          columns)))

(defn- -missing-operation-predicate
  [adapter fields]
  (let [exprs (-operation-column-exprs adapter fields)
        required (get-in adapter [:operation :required])]
    (str "("
         (str/join " OR "
                   (map (fn [alias]
                          (str "(" (get exprs alias) " IS NULL)"))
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
  "Build the shared aggregate select list for `adapter`. When
   `include-hist-counts?` is true, raw bucket count lists are included for
   quantile aggregation in Clojure."
  [adapter fields include-hist-counts?]
  (str "COUNT(*) AS row_count,"
       " COALESCE(SUM(\"hist.count\"), 0) AS count,"
       " " (error-count-sql adapter fields) " AS error_count,"
       " " (client-error-count-sql adapter fields) " AS client_error_count,"
       " " (-status-known-sql adapter fields) " AS status_known_count,"
       " " (-status-known-rows-sql adapter fields) " AS status_known_rows,"
       " " (-missing-operation-sum-sql adapter fields) " AS missing_operation_count,"
       " " (-missing-operation-rows-sql adapter fields) " AS missing_operation_rows,"
       " COUNT(\"hist.count\") AS hist_count_rows"
       (when include-hist-counts?
         ", list(\"hist.counts\") AS hist_counts")))

(defn operation-column-aliases
  "Operation column aliases selected by `operation-select-sql`."
  [adapter]
  (get-in adapter [:operation :column-order]))

(defn operation-select-sql
  "Build SELECT expressions for an adapter's operation identity columns."
  [adapter fields]
  (let [exprs (-operation-column-exprs adapter fields)]
    (str/join ", "
              (map (fn [alias]
                     (str (get exprs alias) " AS " (name alias)))
                   (operation-column-aliases adapter)))))

(defn row-filter-sql
  "Additional WHERE predicate for an adapter variant, or nil when the adapter
   applies to every row of its metric."
  [adapter fields]
  (when-let [filter-fn (:row-filter-fn adapter)]
    (filter-fn fields)))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (field-present? #{:attr.http.route} "attr.http.route")
  ;; => true

  (normalized-attr-sql #{:attr.http.response.status_code}
                       "attr.http.response.status_code")
  ;; => "NULLIF(REGEXP_REPLACE(...))"

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
