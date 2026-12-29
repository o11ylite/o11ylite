;; ---------------------------------------------------------
;; o11ylite.otel-http
;;
;; OTLP HTTP endpoints for traces, logs, and metrics.
;; Supports both protobuf binary and JSON content types.
;; Reuses conversion logic from otel_grpc/*_events namespaces.
;;
;; Why a single file instead of a folder like otel_grpc/?
;; ------------------------------------------------------
;; The otel_grpc/ folder contains:
;;   - proto.clj        - Shared protobuf conversion helpers
;;   - trace_events.clj - Trace protobuf → event conversion
;;   - log_events.clj   - Log protobuf → event conversion
;;   - trace.clj        - gRPC service (StreamObserver, proxy)
;;   - log.clj          - gRPC service (StreamObserver, proxy)
;;
;; This HTTP module reuses all the conversion logic (*_events.clj)
;; and only adds thin HTTP handlers. The transport-specific code
;; (parsing request body, building response) is minimal and doesn't
;; warrant separate files. If HTTP-specific logic grows (e.g.,
;; streaming, compression), we can split into otel_http/ folder.
;; ---------------------------------------------------------

(ns o11ylite.otel-http
  (:require
    [jsonista.core :as jsonista]
    [o11ylite.store.events.ingest :as events.ingest]
    [o11ylite.store.metrics.ingest :as metrics.ingest]
    [o11ylite.otel-grpc.trace-events :as trace-events]
    [o11ylite.otel-grpc.log-events :as log-events]
    [o11ylite.otel-grpc.metric-proto :as metric-proto]
    [o11ylite.util.json :as json]
    [o11ylite.util.telemetry :as telemetry]
    [steffan-westcott.clj-otel.api.trace.span :as span])
  (:import
    [com.google.protobuf Message$Builder]
    [com.google.protobuf.util JsonFormat]
    [io.opentelemetry.proto.collector.trace.v1 ExportTraceServiceRequest]
    [io.opentelemetry.proto.collector.logs.v1 ExportLogsServiceRequest]
    [io.opentelemetry.proto.collector.metrics.v1 ExportMetricsServiceRequest]
    [java.io InputStream]
    [java.util Base64]
    [java.util.zip GZIPInputStream]))

;; ---------------------------------------------------------
;; Content-Type Detection

(def ^:private content-type-protobuf "application/x-protobuf")
(def ^:private content-type-json "application/json")

(defn- -get-content-type
  "Extract content type from request headers, defaulting to JSON."
  [request]
  (let [ct (get-in request [:headers "content-type"] "")]
    (cond
      (.contains ct "protobuf") :protobuf
      (.contains ct "json") :json
      ;; OTLP spec says default to protobuf, but mulog uses JSON
      :else :json)))

(defn- -gzip-encoded?
  "Check if request body is gzip-compressed via Content-Encoding header."
  [request]
  (when-let [ce (get-in request [:headers "content-encoding"])]
    (.contains (.toLowerCase ^String ce) "gzip")))

(defn- -request-body
  "Return the request body InputStream, wrapping in GZIPInputStream if
   Content-Encoding indicates gzip compression."
  ^InputStream [request]
  (let [body (:body request)]
    (if (-gzip-encoded? request)
      (GZIPInputStream. ^InputStream body)
      body)))

(defn- -accepts-protobuf?
  "Check if client accepts protobuf response."
  [request]
  (let [accept (get-in request [:headers "accept"] "")]
    (.contains accept "protobuf")))

;; ---------------------------------------------------------
;; Protobuf Parsing

(def ^:private otlp-id-field-lengths
  "OTLP/JSON encodes trace and span IDs as hex strings, while protobuf JSON
   expects bytes fields as base64. Map field names to their expected hex
   length so only real OTLP ID fields are converted before JsonFormat parses
   them. Both camelCase and proto snake_case names are accepted by JsonFormat."
  {"traceId" 32
   "trace_id" 32
   "spanId" 16
   "span_id" 16
   "parentSpanId" 16
   "parent_span_id" 16})

(defn- -otlp-hex-id?
  "Check whether value is a hex-encoded OTLP ID of the expected length."
  [value expected-length]
  (and (string? value)
       (= expected-length (count value))
       (boolean (re-matches #"(?i)[0-9a-f]+" value))))

(defn- -hex->base64
  "Convert a validated hex string to base64 for protobuf JsonFormat."
  [^String hex]
  (let [bytes (byte-array (quot (count hex) 2))]
    (dotimes [i (alength bytes)]
      (aset bytes i (unchecked-byte
                      (Integer/parseInt (subs hex (* i 2) (+ (* i 2) 2)) 16))))
    (.encodeToString (Base64/getEncoder) bytes)))

(defn- -convert-otlp-hex-ids
  "Recursively convert OTLP/JSON hex-encoded ID fields to base64.
   Non-ID fields and invalid/non-hex ID values are left untouched so
   JsonFormat retains its normal parsing behavior for everything else."
  [value]
  (cond
    (map? value)
    (reduce-kv (fn [acc k v]
                 (if-let [expected-length (get otlp-id-field-lengths k)]
                   (assoc acc k (if (-otlp-hex-id? v expected-length)
                                  (-hex->base64 v)
                                  v))
                   (assoc acc k (-convert-otlp-hex-ids v))))
               {}
               value)

    (vector? value)
    (mapv -convert-otlp-hex-ids value)

    :else
    value))

(defn- -parse-json-request
  "Parse OTLP/HTTP JSON into a protobuf request.
   OTLP/JSON uses hex for traceId/spanId/parentSpanId, unlike standard
   protobuf JSON which expects base64 bytes, so convert those fields first."
  [body ^Message$Builder builder]
  (let [json-str (if (string? body) body (slurp body))
        normalized (jsonista/write-value-as-string
                     (-convert-otlp-hex-ids (jsonista/read-value json-str)))]
    (.merge (JsonFormat/parser) normalized builder)
    (.build builder)))

(defn- -parse-trace-request
  "Parse request body into ExportTraceServiceRequest.
   Supports both protobuf binary and JSON, with gzip decompression."
  [request]
  (let [content-type (-get-content-type request)
        body (-request-body request)]
    (case content-type
      :protobuf
      (ExportTraceServiceRequest/parseFrom ^InputStream body)

      :json
      (-parse-json-request body (ExportTraceServiceRequest/newBuilder)))))

(defn- -parse-log-request
  "Parse request body into ExportLogsServiceRequest.
   Supports both protobuf binary and JSON, with gzip decompression."
  [request]
  (let [content-type (-get-content-type request)
        body (-request-body request)]
    (case content-type
      :protobuf
      (ExportLogsServiceRequest/parseFrom ^InputStream body)

      :json
      (-parse-json-request body (ExportLogsServiceRequest/newBuilder)))))

(defn- -parse-metric-request
  "Parse request body into ExportMetricsServiceRequest.
   Supports both protobuf binary and JSON, with gzip decompression."
  [request]
  (let [content-type (-get-content-type request)
        body (-request-body request)]
    (case content-type
      :protobuf
      (ExportMetricsServiceRequest/parseFrom ^InputStream body)

      :json
      (-parse-json-request body (ExportMetricsServiceRequest/newBuilder)))))

;; ---------------------------------------------------------
;; Response Building

(defn- -trace-response
  "Build HTTP response for trace export.
   Returns protobuf or JSON based on Accept header."
  [request {:keys [rejected-span-count error-message]
            :or {rejected-span-count 0 error-message ""}}]
  (let [proto-response (trace-events/trace-response->proto
                         {:rejected-span-count rejected-span-count
                          :error-message error-message})]
    (if (-accepts-protobuf? request)
      {:status 200
       :headers {"Content-Type" content-type-protobuf}
       :body (.toByteArray proto-response)}
      {:status 200
       :headers {"Content-Type" content-type-json}
       :body (.print (JsonFormat/printer) proto-response)})))

(defn- -log-response
  "Build HTTP response for log export.
   Returns protobuf or JSON based on Accept header."
  [request {:keys [rejected-log-count error-message]
            :or {rejected-log-count 0 error-message ""}}]
  (let [proto-response (log-events/log-response->proto
                         {:rejected-log-count rejected-log-count
                          :error-message error-message})]
    (if (-accepts-protobuf? request)
      {:status 200
       :headers {"Content-Type" content-type-protobuf}
       :body (.toByteArray proto-response)}
      {:status 200
       :headers {"Content-Type" content-type-json}
       :body (.print (JsonFormat/printer) proto-response)})))

(defn- -metric-response
  "Build HTTP response for metric export.
   Returns protobuf or JSON based on Accept header."
  [request {:keys [rejected-data-point-count error-message]
            :or {rejected-data-point-count 0 error-message ""}}]
  (let [proto-response (metric-proto/metric-response->proto
                         {:rejected-data-point-count rejected-data-point-count
                          :error-message error-message})]
    (if (-accepts-protobuf? request)
      {:status 200
       :headers {"Content-Type" content-type-protobuf}
       :body (.toByteArray proto-response)}
      {:status 200
       :headers {"Content-Type" content-type-json}
       :body (.print (JsonFormat/printer) proto-response)})))

(defn- -error-response
  "Build error response."
  [status message]
  {:status status
   :headers {"Content-Type" content-type-json}
   :body (json/write-str {:error message})})

;; ---------------------------------------------------------
;; Handlers

(defn trace-handler
  "Handle POST /v1/traces requests.
   Parses OTLP trace data and ingests into storage."
  [{:keys [duckdb blocked-fields event-batcher id-generator]} request]
  (let [parsed (try
                 {:ok (-parse-trace-request request)}
                 (catch Exception e
                   (telemetry/report-error! ::http-trace-error e)
                   {:error e}))]
    (if-let [e (:error parsed)]
      (-error-response 400 (or (.getMessage e) "Invalid trace request"))
      (try
        (let [events (trace-events/trace-request->events (:ok parsed))
              span-count (count (filter #(= :span (:meta.signal_type %)) events))
              span-event-count (count (filter #(= :span_event (:meta.signal_type %)) events))
              persisted? (if (seq events)
                           (:success (events.ingest/ingest-events!
                                       duckdb blocked-fields event-batcher id-generator events))
                           true)]
          (span/add-span-data!
            {:attributes {:o11ylite.otlp_receiver.span_count span-count
                          :o11ylite.otlp_receiver.span_event_count span-event-count}})
          (if persisted?
            (-trace-response request {:rejected-span-count 0})
            (-error-response 503 "Failed to persist trace events")))
        (catch Exception e
          (telemetry/report-error! ::http-trace-error e)
          (-error-response 500 (or (.getMessage e) "Failed to process trace request")))))))

(defn log-handler
  "Handle POST /v1/logs requests.
   Parses OTLP log data and ingests into storage."
  [{:keys [duckdb blocked-fields event-batcher id-generator]} request]
  (let [parsed (try
                 {:ok (-parse-log-request request)}
                 (catch Exception e
                   (telemetry/report-error! ::http-log-error e)
                   {:error e}))]
    (if-let [e (:error parsed)]
      (-error-response 400 (or (.getMessage e) "Invalid log request"))
      (try
        (let [events (log-events/log-request->events (:ok parsed))
              log-count (count events)
              persisted? (if (seq events)
                           (:success (events.ingest/ingest-events!
                                       duckdb blocked-fields event-batcher id-generator events))
                           true)]
          (span/add-span-data! {:attributes {:o11ylite.otlp_receiver.log_count log-count}})
          (if persisted?
            (-log-response request {:rejected-log-count 0})
            (-error-response 503 "Failed to persist log events")))
        (catch Exception e
          (telemetry/report-error! ::http-log-error e)
          (-error-response 500 (or (.getMessage e) "Failed to process log request")))))))

(defn metric-handler
  "Handle POST /v1/metrics requests.
   Parses OTLP metric data and ingests into storage."
  [{:keys [metric-batcher blocked-fields metric-normalizer sqlite]} request]
  (let [parsed (try
                 {:ok (-parse-metric-request request)}
                 (catch Exception e
                   (telemetry/report-error! ::http-metric-error e)
                   {:error e}))]
    (if-let [e (:error parsed)]
      (-error-response 400 (or (.getMessage e) "Invalid metric request"))
      (try
        (let [{:keys [data-points metrics-metadata]}
              (metric-proto/parse-metrics-request (:ok parsed))]
          (span/add-span-data! {:attributes {:o11ylite.otlp_receiver.data_point_count (count data-points)}})
          (if (or (seq data-points) (seq metrics-metadata))
            (let [{:keys [success rejected-count error-message]}
                  (metrics.ingest/ingest-metrics! metric-batcher blocked-fields sqlite metric-normalizer data-points metrics-metadata)]
              (if success
                (-metric-response request {:rejected-data-point-count (or rejected-count 0)
                                           :error-message (or error-message "")})
                (-error-response 503 "Failed to persist metric data points")))
            (-metric-response request {})))
        (catch Exception e
          (telemetry/report-error! ::http-metric-error e)
          (-error-response 500 (or (.getMessage e) "Failed to process metric request")))))))

;; ---------------------------------------------------------
;; Routes

(defn routes
  "OTLP HTTP routes.

   Arguments:
     opts - Map with :duckdb, :event-batcher, :metric-batcher, :metric-normalizer, and :sqlite components"
  [opts]
  ["/v1"
   ["/traces" {:post {:handler (partial trace-handler opts)}}]
   ["/logs" {:post {:handler (partial log-handler opts)}}]
   ["/metrics" {:post {:handler (partial metric-handler opts)}}]])

;; ---------------------------------------------------------
;; Rich Comment
(comment

  ;; Test with curl (JSON):
  ;; curl -X POST http://localhost:3000/v1/traces \
  ;;   -H "Content-Type: application/json" \
  ;;   -d '{"resourceSpans":[]}'

  ;; Test with curl (protobuf):
  ;; echo '' | protoc --encode=... | curl -X POST http://localhost:3000/v1/traces \
  ;;   -H "Content-Type: application/x-protobuf" \
  ;;   --data-binary @-

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
