;; ---------------------------------------------------------
;; o11ylite.store.services.red
;;
;; RED (Rate, Errors, Duration) semantics for service activities.
;; Holds activity definitions, unit normalization, coverage/error rules, and
;; provenance shaping shared by service overview and batch summary responses.
;; Activity kinds use explicit work units (requests, messages, operations) and
;; are never summed into a single cross-activity RED signal.
;; ---------------------------------------------------------

(ns o11ylite.store.services.red
  (:require
    [clojure.string :as str]
    [o11ylite.store.metrics.histogram :as histogram]))

;; ---------------------------------------------------------
;; Activity Kinds and Definitions

(def latency-unit
  "Canonical latency unit exposed by the service overview API (seconds)."
  "s")

(def activity-kind-order
  "Stable presentation order for service activity groups."
  [:http_server :rpc_server :messaging_consumer :generic])

(def ^:private kind-config
  {:http_server
   {:label "HTTP server"
    :unit "requests"
    :rate_label "Request rate"
    :latency_label "Request latency"
    :protocol "http"}
   :rpc_server
   {:label "RPC/gRPC server"
    :unit "requests"
    :rate_label "Request rate"
    :latency_label "Request latency"
    :protocol "rpc"}
   :messaging_consumer
   {:label "Messaging consumer"
    :unit "messages"
    :rate_label "Message rate"
    :latency_label "Processing latency"
    :protocol "messaging"}
   :generic
   {:label "Other server spans"
    :unit "operations"
    :rate_label "Operation rate"
    :latency_label "Operation latency"
    :protocol "span"}})

(defn kind-protocol
  "Protocol label for an activity kind's provenance."
  [kind]
  (get-in kind-config [kind :protocol]))

(defn kind-unit
  "Explicit work unit for an activity kind."
  [kind]
  (get-in kind-config [kind :unit]))

(defn- -definitions-for
  [kind]
  (let [{:keys [unit rate_label latency_label]} (get kind-config kind)
        rate-definition
        (case kind
          :http_server
          "One count per inbound HTTP server request. Client requests and other activity kinds are excluded; activity kinds are never summed."

          :rpc_server
          "One count per inbound RPC/gRPC server call. Client calls and other activity kinds are excluded; activity kinds are never summed."

          :messaging_consumer
          "One count per consumed/processed message operation. Producer/sent messages are excluded; only consumer metrics (messaging.process.duration, or messaging.client.operation.duration process/receive operations) or consumer spans are used, and activity kinds are never summed."

          :generic
          "One count per server span operation without HTTP, RPC, or messaging activity classification. Activity kinds are never summed.")
        error-definition
        (case kind
          :http_server
          {:definition "Failed server requests. HTTP 5xx responses count as errors; HTTP 4xx responses are client errors and are excluded from Error rate. Server spans use HTTP response status when present, otherwise span.status_code = ERROR. Application errors from logs or exceptions are not included."
           :rules [{:activity_kind "http_server"
                    :attribute "http.response.status_code"
                    :match "5xx"
                    :class "server_error"}
                   {:activity_kind "http_server"
                    :attribute "http.response.status_code"
                    :match "4xx"
                    :class "client_error"}
                   {:activity_kind "http_server"
                    :attribute "span.status_code"
                    :match "error"
                    :class "server_error"
                    :fallback true}]
           :client_errors_classified true
           :application_errors_included false}

          :rpc_server
          {:definition "Failed server requests. Any non-OK RPC/gRPC status (rpc.response.status_code or rpc.grpc.status_code; 0/OK is success) counts as an error. Server spans use RPC status when present, otherwise span.status_code = ERROR. HTTP client-error (4xx) classification does not apply. Application errors from logs or exceptions are not included."
           :rules [{:activity_kind "rpc_server"
                    :attributes ["rpc.response.status_code" "rpc.grpc.status_code"]
                    :match "not_ok"
                    :class "server_error"}
                   {:activity_kind "rpc_server"
                    :attribute "span.status_code"
                    :match "error"
                    :class "server_error"
                    :fallback true}]
           :client_errors_classified false
           :application_errors_included false}

          :messaging_consumer
          {:definition "Failed consumer processing operations: error.type is set on the messaging metric, or a consumer span has error.type or span.status_code = ERROR. Producer/sent messages are excluded. HTTP client-error (4xx) classification does not apply. Application errors from logs or exceptions are not included."
           :rules [{:activity_kind "messaging_consumer"
                    :attribute "error.type"
                    :match "present"
                    :class "server_error"}
                   {:activity_kind "messaging_consumer"
                    :attribute "span.status_code"
                    :match "error"
                    :class "server_error"
                    :fallback true}]
           :client_errors_classified false
           :application_errors_included false}

          :generic
          {:definition "Failed server spans: span.status_code = ERROR. Application errors from logs or exceptions are not included."
           :rules [{:activity_kind "generic"
                    :attribute "span.status_code"
                    :match "error"
                    :class "server_error"}]
           :client_errors_classified false
           :application_errors_included false})
        latency-definition
        (case kind
          :http_server
          "Server-side HTTP request latency from the same source as Request rate. Client latency is excluded. Metric histograms use explicit bucket boundaries; server-span fallback uses sampled span durations."

          :rpc_server
          "Server-side RPC/gRPC request latency from the same source as Request rate. Client latency is excluded. Metric histograms use explicit bucket boundaries; server-span fallback uses sampled span durations."

          :messaging_consumer
          "Consumer-side message processing latency from the same source as Message rate. Producer/send latency is excluded. Metric histograms use explicit bucket boundaries; consumer-span fallback uses sampled span durations."

          :generic
          "Server span duration from the same source as Operation rate. Sampled server spans are used.")]
    {:rate {:name rate_label
            :unit unit
            :definition rate-definition
            :source_priority
            (case kind
              :http_server ["http.server.request.duration" "server_spans"]
              :rpc_server ["rpc.server.call.duration" "rpc.server.duration" "server_spans"]
              :messaging_consumer ["messaging.process.duration"
                                   "messaging.client.operation.duration (process)"
                                   "messaging.client.operation.duration (receive)"
                                   "consumer_spans"]
              :generic ["server_spans"])}
     :error (merge {:name "Error rate"} error-definition)
     :latency {:name latency_label
               :definition latency-definition
               :unit latency-unit
               :quantiles ["p50" "p90" "p99"]
               :source_priority
               (case kind
                 :http_server ["http.server.request.duration" "server_spans"]
                 :rpc_server ["rpc.server.call.duration" "rpc.server.duration" "server_spans"]
                 :messaging_consumer ["messaging.process.duration"
                                      "messaging.client.operation.duration (process)"
                                      "messaging.client.operation.duration (receive)"
                                      "consumer_spans"]
                 :generic ["server_spans"])}}))

(defn activity-config
  "Return API activity metadata (kind, label, unit, labels, definitions) for
   `kind`."
  [kind]
  (let [{:keys [label unit rate_label latency_label]} (get kind-config kind)]
    {:kind (name kind)
     :label label
     :unit unit
     :rate_label rate_label
     :latency_label latency_label
     :definitions (-definitions-for kind)}))

;; ---------------------------------------------------------
;; Units

(def ^:private duration-unit-aliases
  {"s" "s"
   "sec" "s"
   "secs" "s"
   "second" "s"
   "seconds" "s"
   "ms" "ms"
   "msec" "ms"
   "millisecond" "ms"
   "milliseconds" "ms"
   "us" "us"
   "µs" "us"
   "μs" "us"
   "usec" "us"
   "microsecond" "us"
   "microseconds" "us"
   "ns" "ns"
   "nsec" "ns"
   "nanosecond" "ns"
   "nanoseconds" "ns"})

(def ^:private duration-unit-factors
  {"s" 1.0
   "ms" 1e-3
   "us" 1e-6
   "ns" 1e-9})

(defn normalize-duration-unit
  "Normalize a duration unit string (including common aliases such as µs) to
   one of s/ms/us/ns. Returns nil when the unit is blank or unsupported."
  [unit]
  (let [normalized (some-> unit str str/trim str/lower-case)]
    (get duration-unit-aliases normalized)))

(defn duration-unit-factor
  "Return the factor converting a duration in `unit` to seconds.
   Returns nil when the unit is blank or unsupported so callers do not
   mislabel unconverted values as seconds."
  [unit]
  (some-> (normalize-duration-unit unit) duration-unit-factors))

(defn source-duration-unit
  "Return the source unit label for provenance: the canonical unit when
   recognized, otherwise the original trimmed unit string. Returns nil when
   the source unit is blank."
  [unit]
  (let [trimmed (some-> unit str str/trim not-empty)]
    (or (normalize-duration-unit trimmed) trimmed)))

(defn scale-quantiles
  "Scale p50/p90/p99 quantile values by a duration factor. When the factor is
   nil (unsupported unit), all quantile values become nil."
  [quantiles factor]
  (cond
    (nil? factor) (update-vals quantiles (constantly nil))
    (= 1.0 factor) quantiles
    :else (update-vals quantiles #(when (number? %) (* (double %) factor)))))

(defn quantiles-from-counts
  "Compute p50/p90/p99 in seconds from explicit histogram boundaries and
   merged bucket counts expressed in `unit`. Returns nil quantiles when the
   unit is unsupported."
  [boundaries counts unit]
  (let [factor (duration-unit-factor unit)]
    (if (and factor (seq boundaries) (seq counts))
      (let [boundaries (mapv double boundaries)
            counts (mapv double counts)]
        (reduce
          (fn [acc [agg q]]
            (assoc acc
                   (keyword (str "latency_" agg))
                   (when-let [value (histogram/quantile boundaries counts q)]
                     (* (double value) factor))))
          {}
          [["p50" 0.5] ["p90" 0.9] ["p99" 0.99]]))
      {:latency_p50 nil
       :latency_p90 nil
       :latency_p99 nil})))

(defn merged-quantiles
  "Compute p50/p90/p99 in seconds from one or more histograms whose boundaries
   are already normalized to seconds. Each source is
   {:boundaries [...] :counts [...]}. Multiple histograms are merged onto the
   sorted union of boundaries; finite buckets are rebucketed uniformly.
   Invalid sources are ignored; returns nil quantiles when none remain."
  [sources]
  (let [valid (->> sources
                   (filter (fn [{:keys [boundaries counts]}]
                             (and (seq boundaries)
                                  (seq counts)
                                  (= (inc (count boundaries)) (count counts)))))
                   vec)]
    (cond
      (empty? valid)
      {:latency_p50 nil
       :latency_p90 nil
       :latency_p99 nil}

      (= 1 (count valid))
      (quantiles-from-counts (:boundaries (first valid))
                             (:counts (first valid))
                             latency-unit)

      :else
      (let [common (vec (sort (distinct (mapcat :boundaries valid))))
            merged (reduce
                     (fn [acc {:keys [boundaries counts]}]
                       (let [rebucketed (histogram/rebucket-counts
                                          boundaries counts common)]
                         (if rebucketed
                           (mapv + acc rebucketed)
                           acc)))
                     (vec (repeat (inc (count common)) 0.0))
                     valid)]
        (quantiles-from-counts common merged latency-unit)))))

;; ---------------------------------------------------------
;; Coverage and Error Shaping

(defn attribute-coverage
  "Compute attribute coverage as complete, partial, or missing.

   `fields-present?` is false when the required attribute columns do not
   exist. Count-weighted coverage is used when observations are present; row
   counts cover idle histogram rows with zero observations."
  [fields-present? row-count count known-count known-rows]
  (cond
    (not fields-present?) "missing"
    (pos? count)
    (cond
      (or (nil? known-count) (zero? known-count)) "missing"
      (>= known-count count) "complete"
      :else "partial")
    (pos? row-count)
    (cond
      (or (nil? known-rows) (zero? known-rows)) "missing"
      (>= known-rows row-count) "complete"
      :else "partial")
    :else "missing"))

(defn error-metrics
  "Build error fields for a summary, point, or operation group.

   Error count/rate are only reported when status coverage is complete and
   at least one observation is present; otherwise all error fields are nil so
   partial coverage never fabricates zeroes. Client-error fields are nil when
   the activity does not classify client errors."
  [count error-count client-error-count error-coverage]
  (if (and (= "complete" error-coverage)
           (some? count)
           (pos? count))
    (let [errors (or error-count 0)]
      {:error_count (long errors)
       :error_rate (/ (double errors) (double count))
       :client_error_count (when (some? client-error-count)
                             (long client-error-count))
       :client_error_rate (when (some? client-error-count)
                            (/ (double client-error-count)
                               (double count)))})
    {:error_count nil
     :error_rate nil
     :client_error_count nil
     :client_error_rate nil}))

(defn summary-metrics
  "Build the RED summary map for a window or group using neutral count/rate
   field names. The activity's unit/label is attached at the activity level."
  [count duration-ms quantiles error-fields]
  (merge
    {:count count
     :rate (when (and (some? count) (pos? duration-ms))
             (/ (double count) (/ (double duration-ms) 1000.0)))}
    error-fields
    quantiles
    {:latency_unit latency-unit}))

(defn empty-summary
  "Summary shape for an activity or service with no usable source. All values
   are nil (never fabricated zeroes)."
  []
  {:count nil
   :rate nil
   :error_count nil
   :error_rate nil
   :client_error_count nil
   :client_error_rate nil
   :latency_p50 nil
   :latency_p90 nil
   :latency_p99 nil
   :latency_unit latency-unit})

;; ---------------------------------------------------------
;; Provenance

(defn provenance
  "Build the RED provenance map for an activity."
  [{:keys [source protocols metrics sampling approximate source-latency-units
           rate-source error-source latency-source]}]
  {:source source
   :protocols (vec (sort (or protocols [])))
   :metrics (vec (or metrics []))
   :sampling (or sampling "unknown")
   :approximate (boolean approximate)
   :latency_unit latency-unit
   :source_latency_units (vec (distinct (remove nil? source-latency-units)))
   :rate_source rate-source
   :error_source error-source
   :latency_source latency-source})

(defn metric-provenance
  "Build provenance for metric-backed activities."
  [adapters]
  (let [adapters (vec adapters)
        metric-names (mapv :metric-name adapters)]
    (provenance
      {:source "metrics"
       :protocols (mapv :protocol adapters)
       :metrics metric-names
       :sampling "complete"
       :approximate false
       :source-latency-units (mapv :source-unit adapters)
       :rate-source (str/join ", " metric-names)
       :error-source (str/join ", " (distinct (map :error-source adapters)))
       :latency-source (str/join ", " metric-names)})))

(defn span-provenance
  "Build provenance for span-backed activities. Span counts are sampled and
   not extrapolated."
  [kind]
  (let [protocol (kind-protocol kind)
        base-source (if (= :messaging_consumer kind)
                      "consumer_spans"
                      "server_spans")
        error-source (case kind
                       :http_server "http.response.status_code/span.status_code"
                       :rpc_server "rpc.status/span.status_code"
                       :messaging_consumer "error.type/span.status_code"
                       :generic "span.status_code")]
    (provenance
      {:source "spans"
       :protocols [protocol]
       :metrics []
       :sampling "sampled"
       :approximate true
       :source-latency-units ["ms"]
       :rate-source base-source
       :error-source error-source
       :latency-source base-source})))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (activity-config :messaging_consumer)
  ;; => {:kind "messaging_consumer" :label "Messaging consumer" :unit "messages" ...}

  (duration-unit-factor "ms")
  ;; => 0.001

  (error-metrics 10 2 1 "partial")
  ;; => {:error_count nil :error_rate nil :client_error_count nil :client_error_rate nil}

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
