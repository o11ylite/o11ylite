;; ---------------------------------------------------------
;; o11ylite.store.services.span-fallback
;;
;; Span fallback for service RED activities. Each activity kind maps to a
;; disjoint span predicate so HTTP/RPC server spans, messaging consumer spans,
;; and unclassified server spans are never summed together. Consumer spans are
;; split into process and receive variants; process is preferred. Counts are
;; observed and never extrapolated.
;; ---------------------------------------------------------

(ns o11ylite.store.services.span-fallback
  (:require
    [clojure.string :as str]
    [next.jdbc :as jdbc]
    [o11ylite.store.services.red :as red]))

;; ---------------------------------------------------------
;; SQL Context

(defn- -field-present?
  [event-fields field]
  (contains? event-fields (keyword field)))

(defn- -attr-expr
  "Normalized event attribute expression. Event attribute columns can be
   numeric or boolean, so cast to VARCHAR before trimming."
  [event-fields field]
  (if (-field-present? event-fields field)
    (str "NULLIF(REGEXP_REPLACE(CAST(\"" field
         "\" AS VARCHAR), '^\\s+|\\s+$', '', 'g'), '')")
    "CAST(NULL AS VARCHAR)"))

(defn- -variants
  "Build the span fallback variant definitions for the event schema. Disjoint
   predicates assign each span to at most one activity kind/variant."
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
        msg-system (str "COALESCE("
                        (attr "attr.messaging.system.name") ", "
                        (attr "attr.messaging.system") ")")
        msg-destination (str "COALESCE("
                             (attr "attr.messaging.destination.name") ", "
                             (attr "attr.messaging.destination.template") ", "
                             (attr "attr.messaging.destination") ")")
        msg-subscription (attr "attr.messaging.destination.subscription.name")
        msg-consumer-group (str "COALESCE("
                                (attr "attr.messaging.consumer.group.name") ", "
                                (attr "attr.messaging.kafka.consumer.group") ")")
        msg-op-type (str "LOWER(COALESCE("
                         (attr "attr.messaging.operation.type") ", "
                         (attr "attr.messaging.operation") "))")
        error-type (attr "attr.error.type")
        span-kind "LOWER(TRIM(CAST(\"span.kind\" AS VARCHAR)))"
        span-name "NULLIF(TRIM(CAST(\"name\" AS VARCHAR)), '')"
        span-status "LOWER(NULLIF(TRIM(CAST(\"span.status_code\" AS VARCHAR)), ''))"
        duration-s "CAST(\"span.duration_ms\" AS DOUBLE) / 1000.0"
        null "CAST(NULL AS VARCHAR)"
        kind-server (str "COALESCE(" span-kind " = 'server', FALSE)")
        kind-consumer (str "COALESCE(" span-kind " = 'consumer', FALSE)")
        kind-producer (str "COALESCE(" span-kind " = 'producer', FALSE)")
        op-process (str "COALESCE(" msg-op-type " = 'process', FALSE)")
        op-receive (str "COALESCE(" msg-op-type " = 'receive', FALSE)")
        non-consumer-op (str "(" msg-op-type " IS NOT NULL AND " msg-op-type
                             " IN ('create', 'send', 'send_batch', 'publish',"
                             " 'settle', 'create_batch'))")
        has-http (str "(" http-method " IS NOT NULL OR " http-route
                      " IS NOT NULL OR " http-status " IS NOT NULL)")
        has-rpc (str "(" rpc-service " IS NOT NULL OR " rpc-method
                     " IS NOT NULL OR " rpc-status " IS NOT NULL)")
        has-msg-identity (str "(" msg-system " IS NOT NULL OR " msg-destination
                              " IS NOT NULL OR " msg-subscription
                              " IS NOT NULL OR " msg-consumer-group " IS NOT NULL)")
        is-consumer (str "((NOT " kind-producer ") AND (NOT " non-consumer-op
                         ") AND (" kind-consumer " OR " op-process " OR "
                         op-receive "))")
        http-pred (str "(" kind-server " AND (NOT " is-consumer ") AND "
                       has-http ")")
        rpc-pred (str "(" kind-server " AND (NOT " is-consumer ") AND (NOT "
                      has-http ") AND " has-rpc ")")
        generic-pred (str "(" kind-server " AND (NOT " is-consumer ") AND (NOT "
                          has-http ") AND (NOT " has-rpc ") AND (NOT "
                          has-msg-identity "))")
        msg-process-pred (str "(" is-consumer " AND (" msg-op-type
                              " IS NULL OR " msg-op-type
                              " <> 'receive'))")
        msg-receive-pred (str "(" is-consumer " AND " op-receive ")")
        http-span-name (str "CASE WHEN " http-method " IS NULL AND " http-route
                            " IS NULL THEN " span-name " ELSE " null " END")
        rpc-span-name (str "CASE WHEN " rpc-service " IS NULL AND " rpc-method
                           " IS NULL THEN " span-name " ELSE " null " END")
        msg-span-name (str "CASE WHEN " has-msg-identity " THEN " null
                           " ELSE " span-name " END")
        http-missing-op (str "(CASE WHEN " http-method " IS NULL AND " http-route
                             " IS NULL THEN (" span-name
                             " IS NULL) ELSE (" http-method " IS NULL OR "
                             http-route " IS NULL) END)")
        rpc-missing-op (str "(CASE WHEN " rpc-service " IS NULL AND " rpc-method
                            " IS NULL THEN (" span-name
                            " IS NULL) ELSE (" rpc-service " IS NULL OR "
                            rpc-method " IS NULL) END)")
        msg-missing-op (str "(CASE WHEN " has-msg-identity " THEN ("
                            msg-destination " IS NULL) ELSE (" span-name
                            " IS NULL) END)")
        http-error (str "(CASE WHEN " http-status " IS NOT NULL"
                        " THEN CAST(" http-status " AS VARCHAR) LIKE '5%'"
                        " ELSE COALESCE(" span-status " = 'error', FALSE) END)")
        http-client-error (str "(CASE WHEN " http-status " IS NOT NULL"
                               " THEN CAST(" http-status " AS VARCHAR) LIKE '4%'"
                               " ELSE FALSE END)")
        http-status-known (str "(" http-status " IS NOT NULL OR "
                               span-status " IS NOT NULL)")
        rpc-error (str "(CASE WHEN " rpc-status " IS NOT NULL"
                       " THEN UPPER(CAST(" rpc-status
                       " AS VARCHAR)) NOT IN ('0', 'OK')"
                       " ELSE COALESCE(" span-status " = 'error', FALSE) END)")
        rpc-status-known (str "(" rpc-status " IS NOT NULL OR "
                              span-status " IS NOT NULL)")
        msg-error (str "(" error-type " IS NOT NULL OR COALESCE("
                       span-status " = 'error', FALSE))")
        msg-status-known (str "(" error-type " IS NOT NULL OR "
                              span-status " IS NOT NULL)")
        generic-error (str "COALESCE(" span-status " = 'error', FALSE)")
        generic-status-known (str "(" span-status " IS NOT NULL)")
        op-nulls [[:http_method null]
                  [:http_route null]
                  [:rpc_service null]
                  [:rpc_method null]
                  [:messaging_system null]
                  [:messaging_destination null]
                  [:messaging_subscription null]
                  [:messaging_consumer_group null]
                  [:messaging_operation_type null]
                  [:span_name null]]
        with-op-select
        (fn [select-map]
          (mapv (fn [[alias _]] [alias (get select-map alias null)]) op-nulls))]
    [{:key :http
      :kind :http_server
      :predicate http-pred
      :error http-error
      :status_known http-status-known
      :client_error http-client-error
      :missing_operation http-missing-op
      :duration duration-s
      :operation_select
      (with-op-select {:http_method http-method
                       :http_route http-route
                       :span_name http-span-name})}

     {:key :rpc
      :kind :rpc_server
      :predicate rpc-pred
      :error rpc-error
      :status_known rpc-status-known
      :client_error nil
      :missing_operation rpc-missing-op
      :duration duration-s
      :operation_select
      (with-op-select {:rpc_service rpc-service
                       :rpc_method rpc-method
                       :span_name rpc-span-name})}

     {:key :messaging-process
      :kind :messaging_consumer
      :messaging_operation_type "process"
      :predicate msg-process-pred
      :error msg-error
      :status_known msg-status-known
      :client_error nil
      :missing_operation msg-missing-op
      :duration duration-s
      :operation_select
      (with-op-select {:messaging_system msg-system
                       :messaging_destination msg-destination
                       :messaging_subscription msg-subscription
                       :messaging_consumer_group msg-consumer-group
                       :messaging_operation_type "'process'"
                       :span_name msg-span-name})}

     {:key :messaging-receive
      :kind :messaging_consumer
      :messaging_operation_type "receive"
      :predicate msg-receive-pred
      :error msg-error
      :status_known msg-status-known
      :client_error nil
      :missing_operation msg-missing-op
      :duration duration-s
      :operation_select
      (with-op-select {:messaging_system msg-system
                       :messaging_destination msg-destination
                       :messaging_subscription msg-subscription
                       :messaging_consumer_group msg-consumer-group
                       :messaging_operation_type "'receive'"
                       :span_name msg-span-name})}

     {:key :generic
      :kind :generic
      :predicate generic-pred
      :error generic-error
      :status_known generic-status-known
      :client_error nil
      :missing_operation (str "(" span-name " IS NULL)")
      :duration duration-s
      :operation_select
      (with-op-select {:span_name span-name})}]))

(defn- -operation-select-sql
  [variant]
  (str/join ", "
            (map (fn [[alias expr]]
                   (str expr " AS " (name alias)))
                 (:operation_select variant))))

(defn- -operation-column-count
  [variant]
  (count (:operation_select variant)))

(defn- -where-service-sql
  [variant]
  (str "WHERE \"service\" = ?"
       " AND \"meta.signal_type\" = 'span'"
       " AND " (:predicate variant)
       " AND \"timestamp\" >= EPOCH_MS(?)"
       " AND \"timestamp\" < EPOCH_MS(?)"))

(defn- -where-range-sql
  [variant]
  (str "WHERE \"meta.signal_type\" = 'span'"
       " AND " (:predicate variant)
       " AND \"timestamp\" >= EPOCH_MS(?)"
       " AND \"timestamp\" < EPOCH_MS(?)"))

(defn- -quantiles-select-sql
  [variant]
  (str "quantile_cont(" (:duration variant) ", 0.5) AS latency_p50,"
       " quantile_cont(" (:duration variant) ", 0.9) AS latency_p90,"
       " quantile_cont(" (:duration variant) ", 0.99) AS latency_p99"))

(defn- -client-error-count-sql
  [variant]
  (if-let [expr (:client_error variant)]
    (str "COALESCE(SUM(CASE WHEN " expr " THEN 1 ELSE 0 END), 0) AS client_error_count")
    "CAST(NULL AS BIGINT) AS client_error_count"))

(defn- -aggregate-select-sql
  [variant]
  (str "COUNT(*) AS row_count,"
       " COUNT(*) AS count,"
       " COALESCE(SUM(CASE WHEN " (:error variant) " THEN 1 ELSE 0 END), 0) AS error_count,"
       " " (-client-error-count-sql variant) ","
       " COALESCE(SUM(CASE WHEN " (:status_known variant) " THEN 1 ELSE 0 END), 0) AS status_known_count,"
       " COALESCE(SUM(CASE WHEN " (:status_known variant) " THEN 1 ELSE 0 END), 0) AS status_known_rows,"
       " COALESCE(SUM(CASE WHEN " (:missing_operation variant) " THEN 1 ELSE 0 END), 0) AS missing_operation_count,"
       " COALESCE(SUM(CASE WHEN " (:missing_operation variant) " THEN 1 ELSE 0 END), 0) AS missing_operation_rows,"
       " " (-quantiles-select-sql variant)))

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

(defn- -nonblank
  [v]
  (some-> v str str/trim not-empty))

(defn- -quantile-map
  [row]
  {:latency_p50 (-finite-double (:latency_p50 row))
   :latency_p90 (-finite-double (:latency_p90 row))
   :latency_p99 (-finite-double (:latency_p99 row))})

(defn- -error-coverage
  [row]
  (let [row-count (or (-long (:row_count row)) 0)
        count (or (-long (:count row)) 0)
        status-known (or (-long (:status_known_count row)) 0)
        status-known-rows (or (-long (:status_known_rows row)) 0)]
    (red/attribute-coverage true
                            row-count
                            count
                            status-known
                            status-known-rows)))

(defn- -operation-coverage
  [row]
  (let [row-count (or (-long (:row_count row)) 0)
        count (or (-long (:count row)) 0)
        missing-count (or (-long (:missing_operation_count row)) 0)
        missing-rows (or (-long (:missing_operation_rows row)) 0)]
    (red/attribute-coverage true
                            row-count
                            count
                            (- count missing-count)
                            (- row-count missing-rows))))

(defn- -client-error-count
  [variant row]
  (when (= :http_server (:kind variant))
    (or (-long (:client_error_count row)) 0)))

(defn- -error-fields
  [variant row error-coverage]
  (red/error-metrics (or (-long (:count row)) 0)
                     (-long (:error_count row))
                     (-client-error-count variant row)
                     error-coverage))

(defn- -shape-summary
  [variant row duration-ms]
  (let [count (or (-long (:count row)) 0)
        error-status (-error-coverage row)
        error-fields (-error-fields variant row error-status)
        summary (red/summary-metrics count
                                     duration-ms
                                     (-quantile-map row)
                                     error-fields)]
    {:summary summary
     :operation_attrs (-operation-coverage row)
     :error_status error-status}))

(defn- -series-point
  [variant row {:keys [start end bucket_ms]}]
  (let [bucket-ts (-long (:bucket row))
        bucket-duration-ms (max 0 (- (min end (+ bucket-ts bucket_ms))
                                     (max start bucket-ts)))
        count (or (-long (:count row)) 0)
        error-status (-error-coverage row)
        error-fields (-error-fields variant row error-status)]
    (merge
      {:timestamp bucket-ts
       :count count
       :rate (when (pos? bucket-duration-ms)
               (/ (double count) (/ (double bucket-duration-ms) 1000.0)))}
      error-fields
      (-quantile-map row))))

(defn- -http-operation
  [method route span-name]
  (cond
    (and method route) (str method " " route)
    method method
    route route
    :else span-name))

(defn- -rpc-operation
  [rpc-service method span-name]
  (cond
    (and rpc-service method) (str rpc-service "/" method)
    rpc-service rpc-service
    method method
    :else span-name))

(defn- -messaging-operation
  [system destination subscription consumer-group span-name]
  (let [parts (remove nil? [system destination subscription consumer-group])]
    (if (seq parts)
      (str/join "/" parts)
      span-name)))

(defn- -operation-key
  [kind http-method http-route rpc-service rpc-method
   msg-system msg-destination msg-subscription msg-consumer-group span-name]
  (case kind
    :http_server (-http-operation http-method http-route span-name)
    :rpc_server (-rpc-operation rpc-service rpc-method span-name)
    :messaging_consumer (-messaging-operation msg-system
                                              msg-destination
                                              msg-subscription
                                              msg-consumer-group
                                              span-name)
    :generic span-name))

(defn- -operation-row
  [variant row duration-ms]
  (let [kind (:kind variant)
        http-method (when (= :http_server kind)
                      (-nonblank (:http_method row)))
        http-route (when (= :http_server kind)
                     (-nonblank (:http_route row)))
        rpc-service (when (= :rpc_server kind)
                      (-nonblank (:rpc_service row)))
        rpc-method (when (= :rpc_server kind)
                     (-nonblank (:rpc_method row)))
        msg-system (when (= :messaging_consumer kind)
                     (-nonblank (:messaging_system row)))
        msg-destination (when (= :messaging_consumer kind)
                          (-nonblank (:messaging_destination row)))
        msg-subscription (when (= :messaging_consumer kind)
                           (-nonblank (:messaging_subscription row)))
        msg-consumer-group (when (= :messaging_consumer kind)
                             (-nonblank (:messaging_consumer_group row)))
        msg-op-type (when (= :messaging_consumer kind)
                      (or (-nonblank (:messaging_operation_type row))
                          (:messaging_operation_type variant)))
        span-name (-nonblank (:span_name row))
        operation (-operation-key kind
                                  http-method
                                  http-route
                                  rpc-service
                                  rpc-method
                                  msg-system
                                  msg-destination
                                  msg-subscription
                                  msg-consumer-group
                                  span-name)
        count (or (-long (:count row)) 0)
        error-status (-error-coverage row)
        error-fields (-error-fields variant row error-status)]
    (merge
      {:operation operation
       :http_method http-method
       :http_route http-route
       :rpc_service rpc-service
       :rpc_method rpc-method
       :messaging_system msg-system
       :messaging_destination msg-destination
       :messaging_subscription msg-subscription
       :messaging_consumer_group msg-consumer-group
       :messaging_operation_type msg-op-type
       :span_name span-name
       :count count
       :rate (when (pos? duration-ms)
               (/ (double count) (/ (double duration-ms) 1000.0)))}
      error-fields
      (-quantile-map row))))

;; ---------------------------------------------------------
;; Queries

(defn- -summary-row
  [duckdb service start end variant]
  (jdbc/execute-one!
    duckdb
    [(str "SELECT " (-aggregate-select-sql variant)
          " FROM o11ylite.events "
          (-where-service-sql variant))
     service start end]))

(defn- -detail-source
  [duckdb service start end bucket-ms duration-ms variant]
  (let [summary-row (-summary-row duckdb service start end variant)
        count (or (-long (:count summary-row)) 0)]
    (when (pos? count)
      (let [shape (-shape-summary variant summary-row duration-ms)
            window-opts {:start start :end end :bucket_ms bucket-ms}
            series-rows
            (jdbc/execute!
              duckdb
              [(str "SELECT " (-bucket-sql bucket-ms) " AS bucket,"
                    " " (-aggregate-select-sql variant)
                    " FROM o11ylite.events "
                    (-where-service-sql variant)
                    " GROUP BY 1 ORDER BY 1 ASC")
               service start end])
            operation-rows
            (jdbc/execute!
              duckdb
              [(str "SELECT " (-operation-select-sql variant) ","
                    " " (-aggregate-select-sql variant)
                    " FROM o11ylite.events "
                    (-where-service-sql variant)
                    " GROUP BY " (str/join ", "
                                           (range 1 (inc (-operation-column-count variant)))))
               service start end])
            operations (->> operation-rows
                            (map #(-operation-row variant % duration-ms))
                            (sort-by (fn [op]
                                       [(- (:count op))
                                        (or (:operation op) "")]))
                            vec)]
        {:kind (:kind variant)
         :provenance (red/span-provenance (:kind variant))
         :summary (:summary shape)
         :operation_attrs (:operation_attrs shape)
         :error_status (:error_status shape)
         :series (mapv #(-series-point variant % window-opts) series-rows)
         :operations operations}))))

;; ---------------------------------------------------------
;; Public API

(defn overview-signals
  "Build span fallback activity signals for `service` over [start, end).
   Returns a map of activity kind -> signal map for kinds with span rows.
   Consumer process spans are preferred over receive spans; different activity
   kinds are returned separately and never summed."
  ([duckdb service start end bucket-ms event-fields]
   (overview-signals duckdb service start end bucket-ms event-fields
                     red/activity-kind-order))
  ([duckdb service start end bucket-ms event-fields kinds]
   (let [kind-set (set kinds)
         duration-ms (- end start)
         variants (-variants event-fields)
         by-kind (group-by :kind
                           (filter #(contains? kind-set (:kind %)) variants))]
     (into {}
           (keep (fn [kind]
                   (when-let [source (some #(-detail-source duckdb
                                                            service
                                                            start
                                                            end
                                                            bucket-ms
                                                            duration-ms
                                                            %)
                                           (get by-kind kind))]
                     [kind source])))
           kinds))))

(defn batch-summary
  "Build span fallback activity summaries keyed by service, then activity
   kind, for services with span rows in [start, end). Only the first variant
   per activity kind (process before receive) is used per service."
  [duckdb start end event-fields]
  (let [duration-ms (- end start)
        variants (-variants event-fields)
        rows-by-variant
        (map (fn [variant]
               [variant
                (jdbc/execute!
                  duckdb
                  [(str "SELECT \"service\" AS service, "
                        (-aggregate-select-sql variant)
                        " FROM o11ylite.events "
                        (-where-range-sql variant)
                        " GROUP BY \"service\"")
                   start end])])
             variants)
        by-service
        (reduce
          (fn [acc [variant rows]]
            (reduce
              (fn [acc row]
                (let [service (:service row)
                      kind (:kind variant)
                      count (or (-long (:count row)) 0)]
                  (if (or (not (pos? count))
                          (contains? (get acc service) kind))
                    acc
                    (let [shape (-shape-summary variant row duration-ms)]
                      (assoc-in acc [service kind]
                                {:kind kind
                                 :provenance (red/span-provenance kind)
                                 :summary (:summary shape)
                                 :operation_attrs (:operation_attrs shape)
                                 :error_status (:error_status shape)})))))
              acc
              rows))
          {}
          rows-by-variant)]
    (into {}
          (filter (fn [[_ kinds-map]] (seq kinds-map)))
          by-service)))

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
