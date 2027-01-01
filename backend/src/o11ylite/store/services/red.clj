;; ---------------------------------------------------------
;; o11ylite.store.services.red
;;
;; RED (Rate, Errors, Duration) semantics for the Services views.
;; Holds the API definitions, unit normalization, coverage/error rules, and
;; provenance shaping shared by service overview and batch summary responses.
;; ---------------------------------------------------------

(ns o11ylite.store.services.red
  (:require
    [clojure.string :as str]
    [o11ylite.store.metrics.histogram :as histogram]))

;; ---------------------------------------------------------
;; Definitions

(def latency-unit
  "Canonical latency unit exposed by the service overview API (seconds)."
  "s")

(def definitions
  "RED signal definitions returned in service responses so the UI and agents
   can explain how each signal is calculated and what is excluded."
  {:request
   {:name "Request rate"
    :definition "One count per inbound server request or operation. Protocol server metrics are preferred; server spans are used only when no supported server metrics exist for the service in the window. Client spans are excluded. Span counts are sampled and are not extrapolated."
    :source_priority ["protocol_server_metrics" "server_spans"]}
   :error
   {:name "Error rate"
    :definition "Failed server requests. HTTP 5xx responses and non-OK RPC/gRPC statuses count as errors; HTTP 4xx responses are client errors and are excluded from Error rate. Server spans use HTTP response status, then RPC status, when present regardless of operation attributes; otherwise span.status_code = ERROR counts as a failed request. Application errors from logs or exceptions are a separate signal and are not included."
    :rules [{:protocol "http"
             :attribute "http.response.status_code"
             :match "5xx"
             :class "server_error"}
            {:protocol "http"
             :attribute "http.response.status_code"
             :match "4xx"
             :class "client_error"}
            {:protocol "rpc"
             :attributes ["rpc.response.status_code" "rpc.grpc.status_code"]
             :match "not_ok"
             :class "server_error"}
            {:protocol "span"
             :attribute "span.status_code"
             :match "error"
             :class "server_error"
             :fallback true}]
    :span_fallback_rule "Server spans use HTTP response status, then RPC status, when present regardless of operation attributes; otherwise span.status_code = ERROR counts as a failed request."
    :client_errors_excluded true
    :application_errors_included false}
   :latency
   {:name "Request latency"
    :definition "Server-side request latency from the same source as request rate. Client latency is excluded. Metric histograms use explicit bucket boundaries; the server-span fallback uses sampled span durations."
    :unit latency-unit
    :quantiles ["p50" "p90" "p99"]
    :source_priority ["protocol_server_metrics" "server_spans"]}})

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
   exist. Request-weighted counts are used when requests are present; row
   counts cover idle histogram rows with zero observations."
  [fields-present? row-count request-count known-count known-rows]
  (cond
    (not fields-present?) "missing"
    (pos? request-count)
    (cond
      (or (nil? known-count) (zero? known-count)) "missing"
      (>= known-count request-count) "complete"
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
   at least one request is present; otherwise all error fields are nil so
   partial coverage never fabricates zeroes. Client-error fields are nil when
   the source does not classify client errors."
  [request-count error-count client-error-count error-coverage]
  (if (and (= "complete" error-coverage)
           (some? request-count)
           (pos? request-count))
    (let [errors (or error-count 0)]
      {:error_count (long errors)
       :error_rate (/ (double errors) (double request-count))
       :client_error_count (when (some? client-error-count)
                             (long client-error-count))
       :client_error_rate (when (some? client-error-count)
                            (/ (double client-error-count)
                               (double request-count)))})
    {:error_count nil
     :error_rate nil
     :client_error_count nil
     :client_error_rate nil}))

(defn summary-metrics
  "Build the RED summary map for a window or group."
  [request-count duration-ms quantiles error-fields]
  (merge
    {:requests request-count
     :request_rate (when (and (some? request-count) (pos? duration-ms))
                     (/ (double request-count) (/ (double duration-ms) 1000.0)))}
    error-fields
    quantiles
    {:latency_unit latency-unit}))

(defn empty-summary
  "Summary shape for services with no usable request source. All values are
   nil (never fabricated zeroes)."
  []
  {:requests nil
   :request_rate nil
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
  "Build the RED provenance map for a service overview or summary entry."
  [{:keys [source protocols metrics sampling approximate source-latency-units
           request-source error-source latency-source]}]
  {:source source
   :protocols (vec (sort (or protocols [])))
   :metrics (vec (or metrics []))
   :sampling (or sampling "unknown")
   :approximate (boolean approximate)
   :latency_unit latency-unit
   :source_latency_units (vec (distinct (remove nil? source-latency-units)))
   :request_source request-source
   :error_source error-source
   :latency_source latency-source})

(defn metric-provenance
  "Build provenance for one or more metric adapters."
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
       :request-source (str/join ", " metric-names)
       :error-source (str/join ", " (distinct (map :error-source adapters)))
       :latency-source (str/join ", " metric-names)})))

(defn span-provenance
  "Build provenance for server-span fallback signals. Span counts are
   sampled and not extrapolated."
  [protocols]
  (provenance
    {:source "spans"
     :protocols protocols
     :metrics []
     :sampling "sampled"
     :approximate true
     :source-latency-units ["ms"]
     :request-source "server_spans"
     :error-source "server_span_status"
     :latency-source "server_spans"}))

(def no-source-provenance
  "Provenance for services with no supported request source in the window."
  (provenance {}))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (duration-unit-factor "ms")
  ;; => 0.001

  (quantiles-from-counts [10 20 30] [4 8 4 4] "ms")
  ;; => {:latency_p50 0.0175 :latency_p90 0.03 :latency_p99 0.03}

  (error-metrics 10 2 1 "partial")
  ;; => {:error_count nil :error_rate nil :client_error_count nil :client_error_rate nil}

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
