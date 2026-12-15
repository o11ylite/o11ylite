;; ---------------------------------------------------------
;; o11ylite.otel-grpc.log
;;
;; OTLP Log service gRPC implementation
;; ---------------------------------------------------------

(ns o11ylite.otel-grpc.log
  (:require
    [o11ylite.store.events.ingest :as events.ingest]
    [o11ylite.otel-grpc.log-events :as log-events]
    [o11ylite.util.telemetry :as telemetry]
    [steffan-westcott.clj-otel.api.trace.span :as span])
  (:import
    [io.grpc Status]
    [io.grpc.stub StreamObserver]
    [io.opentelemetry.proto.collector.logs.v1
     LogsServiceGrpc$LogsServiceImplBase
     ExportLogsServiceRequest]))

;; ---------------------------------------------------------
;; Handler

(defn- -log-handler
  "Handle incoming log export request.
   Converts log records to unified events and persists them."
  [duckdb blocked-fields batcher id-generator ^ExportLogsServiceRequest request]
  (let [events (log-events/log-request->events request)
        log-count (count events)]
    (span/add-span-data! {:attributes {:o11ylite.otlp_receiver.log_count log-count}})
    (when (and (seq events)
               (not (:success (events.ingest/ingest-events! duckdb blocked-fields batcher id-generator events))))
      (throw (.asRuntimeException (.withDescription Status/UNAVAILABLE "Failed to persist log events"))))
    {:rejected-log-count 0}))

;; ---------------------------------------------------------
;; Service factory

(defn create-service
  "Create a LogsService gRPC implementation.

   Arguments:
     duckdb         - DuckDB datasource (for events-table schema reads)
     blocked-fields - Blocked-fields cache component
     batcher        - Ingest batcher component
     id-generator   - ID generator component"
  [duckdb blocked-fields batcher id-generator]
  (proxy [LogsServiceGrpc$LogsServiceImplBase] []
    (export
      [^ExportLogsServiceRequest request ^StreamObserver response-observer]
      (try
        (let [response-map (-log-handler duckdb blocked-fields batcher id-generator request)
              response (log-events/log-response->proto (or response-map {}))]
          (.onNext response-observer response)
          (.onCompleted response-observer))
        (catch io.grpc.StatusRuntimeException e
          (.onError response-observer e))
        (catch Exception e
          (telemetry/report-error! ::log-export-error e)
          (.onError response-observer e))))))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  ;; Test with otel-cli or SDK
  ;; The LogsService accepts ExportLogsServiceRequest and returns ExportLogsServiceResponse

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
