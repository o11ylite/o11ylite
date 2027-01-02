;; ---------------------------------------------------------
;; o11ylite.integration.otel-grpc-metric-test
;;
;; Integration tests for OpenTelemetry Metrics gRPC endpoints.
;; ---------------------------------------------------------

(ns o11ylite.integration.otel-grpc-metric-test
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [com.brunobonacci.mulog.core :as mulog.core]
    [next.jdbc :as jdbc]
    [jsonista.core :as json]
    [o11ylite.components.blocked-fields :as blocked-fields]
    [o11ylite.store.metrics.metadata :as metadata]
    [o11ylite.test-helpers :as h]))

;; Use a partial system rooted at the gRPC server so the scheduler doesn't
;; race with ingestion. :server/otel-grpc pulls in all required ingestion
;; components transitively but not :scheduler/*.
(use-fixtures :each (h/with-partial-system [:server/otel-grpc]))

;; ---------------------------------------------------------
;; Helpers

(defn- array->vec
  [value]
  (if (instance? org.duckdb.DuckDBArray value)
    (vec (.getArray ^org.duckdb.DuckDBArray value))
    (vec value)))

;; ---------------------------------------------------------
;; Tests

(deftest metric-export-without-service-defaults-service-name-test
  (testing "MetricsService/Export defaults to unknown_service when service.name is absent"
    (let [metric-name "orphan.metric.no.service"
          _response (h/export-metrics!
                      {:meter-name "test-meter"
                       :metrics [(h/build-gauge-metric
                                   {:name metric-name
                                    :data-points [{:value 100}]})]})
          duckdb (:db/duckdb-reader h/*system*)
          rows (jdbc/execute! duckdb
                              ["SELECT * FROM o11ylite.metrics WHERE name = ?"
                               metric-name])]
      (is (= 1 (count rows)) "Metrics without service.name should be persisted with default")
      (is (= "unknown_service" (:service (first rows)))))))

(deftest metric-ingestion-persists-to-duckdb-test
  (testing "Metrics are persisted to DuckDB after flush"
    (let [service-name "persist-test-service"
          metric-name "system.cpu.usage"
          _response (h/export-metrics!
                      {:service-name service-name
                       :meter-name "system-meter"
                       :metrics [(h/build-gauge-metric
                                   {:name metric-name
                                    :description "System CPU usage"
                                    :unit "%"
                                    :data-points [{:value 75.5
                                                   :attributes {"host.name" "server-1"}}]})]})
          duckdb (:db/duckdb-reader h/*system*)
          rows (jdbc/execute! duckdb
                              ["SELECT name, service, value FROM o11ylite.metrics WHERE name = ?"
                               metric-name])]
      (is (= 1 (count rows)) "Should have one metric row")
      (is (= metric-name (:name (first rows))))
      (is (= service-name (:service (first rows))))
      (is (= 75.5 (:value (first rows)))))))

(deftest metric-metadata-persists-to-sqlite-test
  (testing "Metric metadata is persisted to SQLite"
    (let [service-name "metadata-test-service"
          metric-name "process.memory.heap"
          _response (h/export-metrics!
                      {:service-name service-name
                       :meter-name "process-meter"
                       :metrics [(h/build-gauge-metric
                                   {:name metric-name
                                    :description "Heap memory usage"
                                    :unit "bytes"
                                    :data-points [{:value 1024000
                                                   :attributes {"process.pid" "12345"}}]})]})
          sqlite (:db/sqlite h/*system*)
          rows (jdbc/execute! sqlite
                              ["SELECT * FROM metrics_metadata WHERE name = ?"
                               metric-name])]
      (is (= 1 (count rows)) "Should have one metadata row")
      (let [row (first rows)]
        (is (= metric-name (:metrics_metadata/name row)))
        (is (= "Heap memory usage" (:metrics_metadata/description row)))
        (is (= "bytes" (:metrics_metadata/unit row)))
        (is (= "gauge" (:metrics_metadata/metric_type row)))
        ;; Attributes are stored as JSON array string
        (let [attrs (json/read-value (:metrics_metadata/attributes row))]
          (is (some #{"attr.process.pid"} attrs)))))))

(deftest metric-metadata-merges-attributes-test
  (testing "Metric metadata merges attributes from multiple exports"
    (let [service-name "merge-test-service"
          metric-name "http.request.duration"
          ;; First export with one attribute
          _ (h/export-metrics!
              {:service-name service-name
               :meter-name "http-meter"
               :metrics [(h/build-gauge-metric
                           {:name metric-name
                            :description "HTTP request duration"
                            :unit "ms"
                            :data-points [{:value 100
                                           :attributes {"http.method" "GET"}}]})]})
          ;; Second export with different attribute
          _ (h/export-metrics!
              {:service-name service-name
               :meter-name "http-meter"
               :metrics [(h/build-gauge-metric
                           {:name metric-name
                            :unit "ms"
                            :data-points [{:value 200
                                           :attributes {"http.status_code" "200"}}]})]})
          sqlite (:db/sqlite h/*system*)
          rows (jdbc/execute! sqlite
                              ["SELECT * FROM metrics_metadata WHERE name = ?"
                               metric-name])]
      (is (= 1 (count rows)) "Should still have one metadata row")
      (let [attrs-json (:metrics_metadata/attributes (first rows))
            attrs (set (json/read-value attrs-json))]
        ;; Both attributes should be merged
        (is (contains? attrs "attr.http.method"))
        (is (contains? attrs "attr.http.status_code"))))))

(deftest metric-schema-evolution-adds-attr-columns-test
  (testing "Schema evolution adds attr.* columns to metrics table"
    (let [service-name "schema-evo-test-service"
          metric-name "disk.io.reads"
          _response (h/export-metrics!
                      {:service-name service-name
                       :meter-name "disk-meter"
                       :metrics [(h/build-gauge-metric
                                   {:name metric-name
                                    :description "Disk read operations"
                                    :unit "ops"
                                    :data-points [{:value 1500
                                                   :attributes {"disk.device" "sda1"
                                                                "disk.type" "ssd"}}]})]})
          duckdb (:db/duckdb-reader h/*system*)
          rows (jdbc/execute! duckdb
                              ["SELECT name, service, value, \"attr.disk.device\", \"attr.disk.type\"
                                FROM o11ylite.metrics WHERE name = ?"
                               metric-name])]
      (is (= 1 (count rows)) "Should have one metric row")
      (let [row (first rows)]
        (is (= "sda1" (:attr.disk.device row)) "attr.disk.device should be populated")
        (is (= "ssd" (:attr.disk.type row)) "attr.disk.type should be populated")))))

;; ---------------------------------------------------------
;; Sum Metric Tests

(deftest sum-metric-delta-export-test
  (testing "MetricsService/Export accepts delta sum metrics"
    (let [service-name "sum-delta-test-service"
          metric-name "http.requests.count"
          response (h/export-metrics!
                     {:service-name service-name
                      :meter-name "http-meter"
                      :metrics [(h/build-sum-metric
                                  {:name metric-name
                                   :description "Total HTTP requests"
                                   :unit "requests"
                                   :temporality :delta
                                   :monotonic? true
                                   :data-points [{:value 100
                                                  :attributes {"http.method" "GET"}}]})]})
          duckdb (:db/duckdb-reader h/*system*)
          rows (jdbc/execute! duckdb
                              ["SELECT name, value FROM o11ylite.metrics WHERE name = ?"
                               metric-name])]
      (is (some? response))
      (is (= 0 (-> response .getPartialSuccess .getRejectedDataPoints)))
      (is (= 1 (count rows)))
      (is (= 100.0 (:value (first rows)))))))

(deftest sum-metric-cumulative-first-observation-dropped-test
  (testing "First cumulative observation is dropped (no previous value)"
    (let [service-name "sum-cumulative-first-service"
          metric-name "process.cpu.time.first"
          _response (h/export-metrics!
                      {:service-name service-name
                       :meter-name "process-meter"
                       :metrics [(h/build-sum-metric
                                   {:name metric-name
                                    :description "CPU time"
                                    :unit "seconds"
                                    :temporality :cumulative
                                    :monotonic? true
                                    :data-points [{:value 1000
                                                   :attributes {"cpu.core" "0"}}]})]})
          duckdb (:db/duckdb-reader h/*system*)
          rows (jdbc/execute! duckdb
                              ["SELECT * FROM o11ylite.metrics WHERE name = ?"
                               metric-name])]
      (is (= 0 (count rows)) "First cumulative observation should be dropped"))))

(deftest sum-metric-cumulative-to-delta-conversion-test
  (testing "Cumulative sum is converted to delta on subsequent observations"
    (let [service-name "sum-cumulative-delta-service"
          metric-name "process.cpu.time.delta"
          ;; First export: cumulative value 1000 (will be dropped, but state stored)
          _ (h/export-metrics!
              {:service-name service-name
               :meter-name "process-meter"
               :metrics [(h/build-sum-metric
                           {:name metric-name
                            :description "CPU time"
                            :unit "seconds"
                            :temporality :cumulative
                            :monotonic? true
                            :data-points [{:value 1000
                                           :attributes {"cpu.core" "0"}}]})]})
          ;; Second export: cumulative value 1500 → delta should be 500
          _ (h/export-metrics!
              {:service-name service-name
               :meter-name "process-meter"
               :metrics [(h/build-sum-metric
                           {:name metric-name
                            :unit "seconds"
                            :temporality :cumulative
                            :data-points [{:value 1500
                                           :attributes {"cpu.core" "0"}}]})]})
          duckdb (:db/duckdb-reader h/*system*)
          rows (jdbc/execute! duckdb
                              ["SELECT value FROM o11ylite.metrics WHERE name = ?"
                               metric-name])]
      (is (= 1 (count rows)) "Should have one row (delta from second observation)")
      (is (= 500.0 (:value (first rows))) "Delta should be 1500 - 1000 = 500"))))

(deftest sum-metric-metadata-persists-test
  (testing "Sum metric metadata includes metric_type as 'sum'"
    (let [service-name "sum-metadata-test-service"
          metric-name "network.bytes.sent"
          _response (h/export-metrics!
                      {:service-name service-name
                       :meter-name "network-meter"
                       :metrics [(h/build-sum-metric
                                   {:name metric-name
                                    :description "Bytes sent over network"
                                    :unit "bytes"
                                    :temporality :delta
                                    :monotonic? true
                                    :data-points [{:value 1024
                                                   :attributes {"interface" "eth0"}}]})]})
          sqlite (:db/sqlite h/*system*)
          rows (jdbc/execute! sqlite
                              ["SELECT * FROM metrics_metadata WHERE name = ?"
                               metric-name])]
      (is (= 1 (count rows)))
      (let [row (first rows)]
        (is (= "sum" (:metrics_metadata/metric_type row)))
        (is (= "Bytes sent over network" (:metrics_metadata/description row)))
        (is (= "bytes" (:metrics_metadata/unit row)))))))

(deftest sum-metric-monotonic-reset-detection-test
  (testing "Monotonic sum reset is detected and handled correctly"
    (let [service-name "sum-reset-test-service"
          metric-name "process.requests.total"
          ;; First export: cumulative value 1000 (dropped, state stored)
          _ (h/export-metrics!
              {:service-name service-name
               :meter-name "process-meter"
               :metrics [(h/build-sum-metric
                           {:name metric-name
                            :description "Total requests processed"
                            :unit "requests"
                            :temporality :cumulative
                            :monotonic? true
                            :data-points [{:value 1000
                                           :attributes {"instance" "pod-1"}}]})]})
          ;; Second export: cumulative value 50 (simulates service restart)
          ;; Without reset detection, delta would be 50 - 1000 = -950
          ;; With reset detection, delta should be 50 (the current value)
          _ (h/export-metrics!
              {:service-name service-name
               :meter-name "process-meter"
               :metrics [(h/build-sum-metric
                           {:name metric-name
                            :unit "requests"
                            :temporality :cumulative
                            :monotonic? true
                            :data-points [{:value 50
                                           :attributes {"instance" "pod-1"}}]})]})
          duckdb (:db/duckdb-reader h/*system*)
          rows (jdbc/execute! duckdb
                              ["SELECT value FROM o11ylite.metrics WHERE name = ?"
                               metric-name])]
      (is (= 1 (count rows)) "Should have one row from reset observation")
      (is (= 50.0 (:value (first rows)))
          "Reset detection should use current value (50) as delta, not -950"))))

(deftest sum-metric-deduplication-test
  (testing "Multiple data points for same series in one batch are deduplicated"
    (let [service-name "sum-dedup-test-service"
          metric-name "api.calls.dedup"
          now-ns (System/nanoTime)
          ;; Send two data points for same series in one request
          ;; Should keep the one with later timestamp
          _response (h/export-metrics!
                      {:service-name service-name
                       :meter-name "api-meter"
                       :metrics [(h/build-sum-metric
                                   {:name metric-name
                                    :unit "calls"
                                    :temporality :delta
                                    :data-points [{:value 10
                                                   :time-ns now-ns
                                                   :attributes {"endpoint" "/api/v1"}}
                                                  {:value 20
                                                   :time-ns (+ now-ns 1000000)  ; 1ms later
                                                   :attributes {"endpoint" "/api/v1"}}]})]})
          duckdb (:db/duckdb-reader h/*system*)
          rows (jdbc/execute! duckdb
                              ["SELECT value FROM o11ylite.metrics WHERE name = ?"
                               metric-name])]
      (is (= 1 (count rows)) "Should deduplicate to one row")
      (is (= 20.0 (:value (first rows))) "Should keep the later timestamp (value 20)"))))

;; ---------------------------------------------------------
;; Cumulative Non-Monotonic Sum (Async UpDownCounter) Tests

(deftest cumulative-non-monotonic-sum-treated-as-gauge-test
  (testing "Cumulative non-monotonic sum (Async UpDownCounter) is treated as gauge"
    (let [service-name "async-updowncounter-test-service"
          metric-name "process.open.file.descriptors"
          ;; Two exports with decreasing value - a normal pattern for UpDownCounter.
          ;; With cumulative→delta conversion, the second would produce a negative delta
          ;; and lose the actual absolute value. As gauge, raw values are stored.
          _ (h/export-metrics!
              {:service-name service-name
               :meter-name "process-meter"
               :metrics [(h/build-sum-metric
                           {:name metric-name
                            :description "Open file descriptors"
                            :unit "count"
                            :temporality :cumulative
                            :monotonic? false
                            :data-points [{:value 100
                                           :attributes {"pid" "1234"}}]})]})
          _ (h/export-metrics!
              {:service-name service-name
               :meter-name "process-meter"
               :metrics [(h/build-sum-metric
                           {:name metric-name
                            :description "Open file descriptors"
                            :unit "count"
                            :temporality :cumulative
                            :monotonic? false
                            :data-points [{:value 75
                                           :attributes {"pid" "1234"}}]})]})
          duckdb (:db/duckdb-reader h/*system*)
          rows (jdbc/execute! duckdb
                              ["SELECT value FROM o11ylite.metrics WHERE name = ? ORDER BY timestamp"
                               metric-name])
          sqlite (:db/sqlite h/*system*)
          meta-rows (jdbc/execute! sqlite
                                   ["SELECT metric_type, original_temporality FROM metrics_metadata WHERE name = ?"
                                    metric-name])]
      (is (= 2 (count rows)) "Both observations should be persisted (no first-seen drop)")
      (is (= 100.0 (:value (first rows))) "First value should be 100")
      (is (= 75.0 (:value (second rows))) "Second value should be 75 (raw, not -25 delta)")
      (is (= 1 (count meta-rows)))
      (is (= "gauge" (:metrics_metadata/metric_type (first meta-rows)))
          "Metadata should record metric_type as gauge")
      (is (nil? (:metrics_metadata/original_temporality (first meta-rows)))
          "Metadata should have no temporality (gauge)"))))

;; ---------------------------------------------------------
;; Histogram Metric Tests

(deftest histogram-metric-delta-export-test
  (testing "MetricsService/Export accepts delta histogram metrics"
    (let [service-name "histogram-delta-test-service"
          metric-name "http.request.duration"
          boundaries [0.005 0.01 0.025 0.05 0.1 0.25 0.5 1.0]
          response (h/export-metrics!
                     {:service-name service-name
                      :meter-name "http-meter"
                      :metrics [(h/build-histogram-metric
                                  {:name metric-name
                                   :description "HTTP request duration"
                                   :unit "s"
                                   :temporality :delta
                                   :boundaries boundaries
                                   :data-points [{:bucket-counts [10 20 30 25 10 3 1 0 1]
                                                  :count 100
                                                  :sum 15.5
                                                  :min 0.001
                                                  :max 1.5
                                                  :attributes {"http.method" "GET"}}]})]})
          duckdb (:db/duckdb-reader h/*system*)
          rows (jdbc/execute! duckdb
                              ["SELECT name, service, \"hist.count\", \"hist.sum\", \"hist.min\", \"hist.max\"
                                FROM o11ylite.metrics WHERE name = ?"
                               metric-name])]
      (is (some? response))
      (is (= 0 (-> response .getPartialSuccess .getRejectedDataPoints)))
      (is (= 1 (count rows)))
      (let [row (first rows)]
        (is (= metric-name (:name row)))
        (is (= service-name (:service row)))
        (is (= 100 (:hist.count row)))
        (is (= 15.5 (:hist.sum row)))
        (is (= 0.001 (:hist.min row)))
        (is (= 1.5 (:hist.max row)))))))

(deftest histogram-metric-metadata-persists-test
  (testing "Histogram metadata includes boundaries"
    (let [service-name "histogram-metadata-test-service"
          metric-name "db.query.duration"
          boundaries [0.001 0.005 0.01 0.05 0.1 0.5 1.0 5.0]
          _response (h/export-metrics!
                      {:service-name service-name
                       :meter-name "db-meter"
                       :metrics [(h/build-histogram-metric
                                   {:name metric-name
                                    :description "Database query duration"
                                    :unit "s"
                                    :temporality :delta
                                    :boundaries boundaries
                                    :data-points [{:bucket-counts [5 10 15 20 15 10 5 3 2]
                                                   :count 85
                                                   :sum 42.5
                                                   :attributes {"db.system" "postgresql"}}]})]})
          sqlite (:db/sqlite h/*system*)
          rows (jdbc/execute! sqlite
                              ["SELECT * FROM metrics_metadata WHERE name = ?"
                               metric-name])]
      (is (= 1 (count rows)))
      (let [row (first rows)]
        (is (= "histogram" (:metrics_metadata/metric_type row)))
        (is (= "Database query duration" (:metrics_metadata/description row)))
        (is (= "s" (:metrics_metadata/unit row)))
        ;; Boundaries stored as JSON array
        (let [stored-boundaries (json/read-value (:metrics_metadata/hist_boundaries row))]
          (is (= boundaries stored-boundaries)))))))

(deftest histogram-cumulative-first-observation-dropped-test
  (testing "First cumulative histogram observation is dropped"
    (let [service-name "histogram-cumulative-first-service"
          metric-name "cache.latency.first"
          boundaries [0.001 0.01 0.1 1.0]
          _response (h/export-metrics!
                      {:service-name service-name
                       :meter-name "cache-meter"
                       :metrics [(h/build-histogram-metric
                                   {:name metric-name
                                    :unit "s"
                                    :temporality :cumulative
                                    :boundaries boundaries
                                    :data-points [{:bucket-counts [100 200 50 25 25]
                                                   :count 400
                                                   :sum 45.0}]})]})
          duckdb (:db/duckdb-reader h/*system*)
          rows (jdbc/execute! duckdb
                              ["SELECT * FROM o11ylite.metrics WHERE name = ?"
                               metric-name])]
      (is (= 0 (count rows)) "First cumulative histogram observation should be dropped"))))

(deftest histogram-cumulative-to-delta-conversion-test
  (testing "Cumulative histogram is converted to delta"
    (let [service-name "histogram-cumulative-delta-service"
          metric-name "rpc.latency.delta"
          boundaries [0.01 0.05 0.1 0.5 1.0]
          ;; First export: cumulative (will be dropped, state stored)
          _ (h/export-metrics!
              {:service-name service-name
               :meter-name "rpc-meter"
               :metrics [(h/build-histogram-metric
                           {:name metric-name
                            :unit "s"
                            :temporality :cumulative
                            :boundaries boundaries
                            :data-points [{:bucket-counts [10 20 30 20 15 5]
                                           :count 100
                                           :sum 25.0
                                           :attributes {"rpc.method" "GetUser"}}]})]})
          ;; Second export: cumulative values increased
          _ (h/export-metrics!
              {:service-name service-name
               :meter-name "rpc-meter"
               :metrics [(h/build-histogram-metric
                           {:name metric-name
                            :unit "s"
                            :temporality :cumulative
                            :boundaries boundaries
                            :data-points [{:bucket-counts [15 30 45 30 20 10]
                                           :count 150
                                           :sum 40.0
                                           :attributes {"rpc.method" "GetUser"}}]})]})
          duckdb (:db/duckdb-reader h/*system*)
          rows (jdbc/execute! duckdb
                              ["SELECT \"hist.count\", \"hist.sum\" FROM o11ylite.metrics WHERE name = ?"
                               metric-name])]
      (is (= 1 (count rows)) "Should have one row (delta from second observation)")
      (let [row (first rows)]
        ;; Delta: 150 - 100 = 50
        (is (= 50 (:hist.count row)) "hist.count delta should be 150 - 100 = 50")
        ;; Delta: 40.0 - 25.0 = 15.0
        (is (= 15.0 (:hist.sum row)) "hist.sum delta should be 40.0 - 25.0 = 15.0")))))

(deftest histogram-reset-detection-test
  (testing "Histogram reset is detected when bucket counts decrease"
    (let [service-name "histogram-reset-test-service"
          metric-name "worker.task.duration"
          boundaries [0.1 0.5 1.0 5.0]
          ;; First export: cumulative (dropped, state stored)
          _ (h/export-metrics!
              {:service-name service-name
               :meter-name "worker-meter"
               :metrics [(h/build-histogram-metric
                           {:name metric-name
                            :unit "s"
                            :temporality :cumulative
                            :boundaries boundaries
                            :data-points [{:bucket-counts [100 200 150 50 25]
                                           :count 525
                                           :sum 500.0
                                           :attributes {"worker.id" "w1"}}]})]})
          ;; Second export: lower cumulative values (service restart)
          _ (h/export-metrics!
              {:service-name service-name
               :meter-name "worker-meter"
               :metrics [(h/build-histogram-metric
                           {:name metric-name
                            :unit "s"
                            :temporality :cumulative
                            :boundaries boundaries
                            :data-points [{:bucket-counts [5 10 8 3 2]
                                           :count 28
                                           :sum 25.0
                                           :attributes {"worker.id" "w1"}}]})]})
          duckdb (:db/duckdb-reader h/*system*)
          rows (jdbc/execute! duckdb
                              ["SELECT \"hist.count\", \"hist.sum\" FROM o11ylite.metrics WHERE name = ?"
                               metric-name])]
      (is (= 1 (count rows)) "Should have one row from reset observation")
      (let [row (first rows)]
        ;; Reset detection should use current values as delta
        (is (= 28 (:hist.count row)) "Reset should use current count (28) as delta")
        (is (= 25.0 (:hist.sum row)) "Reset should use current sum (25.0) as delta")))))

;; ---------------------------------------------------------
;; Mixed Metric Type Tests

(deftest mixed-gauge-and-histogram-in-same-batch-test
  (testing "Gauge and histogram metrics can be ingested in the same batch"
    (let [service-name "mixed-batch-test-service"
          gauge-name "system.cpu.usage.mixed"
          histogram-name "http.request.duration.mixed"
          boundaries [0.005 0.01 0.025 0.05 0.1]
          response (h/export-metrics!
                     {:service-name service-name
                      :meter-name "test-meter"
                      :metrics [(h/build-gauge-metric
                                  {:name gauge-name
                                   :description "CPU usage"
                                   :unit "%"
                                   :data-points [{:value 75.5}]})
                                (h/build-histogram-metric
                                  {:name histogram-name
                                   :description "Request duration"
                                   :unit "s"
                                   :temporality :delta
                                   :boundaries boundaries
                                   :data-points [{:bucket-counts [10 20 30 25 15 5]
                                                  :count 105
                                                  :sum 12.5}]})]})
          duckdb (:db/duckdb-reader h/*system*)
          gauge-rows (jdbc/execute! duckdb
                                    ["SELECT name, value FROM o11ylite.metrics WHERE name = ?"
                                     gauge-name])
          histogram-rows (jdbc/execute! duckdb
                                        ["SELECT name, \"hist.count\", \"hist.sum\" FROM o11ylite.metrics WHERE name = ?"
                                         histogram-name])]
      (is (some? response))
      (is (= 0 (-> response .getPartialSuccess .getRejectedDataPoints)))
      ;; Gauge metric should be persisted
      (is (= 1 (count gauge-rows)))
      (is (= 75.5 (:value (first gauge-rows))))
      ;; Histogram metric should be persisted
      (is (= 1 (count histogram-rows)))
      (is (= 105 (:hist.count (first histogram-rows))))
      (is (= 12.5 (:hist.sum (first histogram-rows)))))))

;; ---------------------------------------------------------
;; Immutable Field Validation Tests

(deftest immutable-field-unit-conflict-test
  (testing "Metrics with conflicting unit are rejected"
    (let [service-name "unit-conflict-test-service"
          metric-name "request.latency.unit"
          ;; First export: unit is "ms"
          _ (h/export-metrics!
              {:service-name service-name
               :meter-name "test-meter"
               :metrics [(h/build-gauge-metric
                           {:name metric-name
                            :description "Request latency"
                            :unit "ms"
                            :data-points [{:value 100}]})]})
          ;; Second export: try to change unit to "s" (should be rejected)
          events (atom [])
          response (with-redefs [mulog.core/log*
                                 (fn [_ event-name pairs]
                                   (swap! events conj [event-name (apply hash-map pairs)]))]
                     (h/export-metrics!
                       {:service-name service-name
                        :meter-name "test-meter"
                        :metrics [(h/build-gauge-metric
                                    {:name metric-name
                                     :unit "s"
                                     :data-points [{:value 0.1}]})]}))
          duckdb (:db/duckdb-reader h/*system*)
          rows (jdbc/execute! duckdb
                              ["SELECT value FROM o11ylite.metrics WHERE name = ?"
                               metric-name])]
      ;; Should have rejected the second export
      (is (= 1 (-> response .getPartialSuccess .getRejectedDataPoints)))
      ;; Only first data point should be persisted
      (is (= 1 (count rows)))
      (is (= 100.0 (:value (first rows))))
      (is (some (fn [[event-name data]]
                  (and (= :o11ylite.store.metrics.ingest/data-points-rejected
                          event-name)
                       (= 1 (:o11ylite.ingest.rejected_count data))
                       (= [metric-name] (:o11ylite.ingest.metric_names data))))
                @events)
          "ingest logs a wide event for partial-success rejections"))))

(deftest histogram-leading-zero-boundaries-compatible-test
  (let [sqlite (:db/sqlite h/*system*)
        duckdb (:db/duckdb-reader h/*system*)
        sdk-boundaries [0.005 0.01]
        obi-boundaries [0.0 0.005 0.01]]
    (testing "OBI leading-zero boundaries are accepted after an SDK registers without it"
      (let [metric-name "histogram.compat.sdk-first"
            base-time 1000000000000000000
            first-response
            (h/export-metrics!
              {:service-name "compat-service"
               :meter-name "compat-meter"
               :metrics [(h/build-histogram-metric
                           {:name metric-name
                            :unit "s"
                            :temporality :cumulative
                            :boundaries sdk-boundaries
                            :data-points [{:bucket-counts [1 2 3]
                                           :count 6
                                           :sum 0.5
                                           :time-ns base-time
                                           :attributes {"http.route" "/sdk-first"}}]})]})
            second-response
            (h/export-metrics!
              {:service-name "compat-service"
               :meter-name "compat-meter"
               :metrics [(h/build-histogram-metric
                           {:name metric-name
                            :unit "s"
                            :temporality :cumulative
                            :boundaries obi-boundaries
                            :data-points [{:bucket-counts [0 4 5 6]
                                           :count 15
                                           :sum 1.2
                                           :time-ns (+ base-time 10000000000)
                                           :attributes {"http.route" "/sdk-first"}}]})]})
            meta-row (jdbc/execute-one!
                       sqlite
                       ["SELECT hist_boundaries FROM metrics_metadata WHERE name = ?"
                        metric-name])
            row (jdbc/execute-one!
                  duckdb
                  ["SELECT len(\"hist.counts\") AS bucket_count,
                           \"hist.count\" AS count,
                           \"hist.sum\" AS sum
                    FROM o11ylite.metrics WHERE name = ?"
                   metric-name])]
        (is (= 0 (-> first-response .getPartialSuccess .getRejectedDataPoints)))
        (is (= 0 (-> second-response .getPartialSuccess .getRejectedDataPoints))
            "OBI point is not rejected as an immutable-field conflict")
        (is (= (mapv double sdk-boundaries)
               (json/read-value (:metrics_metadata/hist_boundaries meta-row))))
        (is (= 3 (:bucket_count row))
            "stored counts match metadata boundaries after merging the leading zero bucket")
        (is (= 9 (:count row)))
        (is (< (Math/abs (- (:sum row) 0.7)) 1e-9))))

    (testing "an SDK point is accepted after OBI registers first with a leading zero"
      (let [metric-name "histogram.compat.obi-first"
            base-time 1000000000000000000
            first-response
            (h/export-metrics!
              {:service-name "compat-service"
               :meter-name "compat-meter"
               :metrics [(h/build-histogram-metric
                           {:name metric-name
                            :unit "s"
                            :temporality :cumulative
                            :boundaries obi-boundaries
                            :data-points [{:bucket-counts [0 1 2 3]
                                           :count 6
                                           :sum 0.5
                                           :time-ns base-time
                                           :attributes {"http.route" "/obi-first"}}]})]})
            second-response
            (h/export-metrics!
              {:service-name "compat-service"
               :meter-name "compat-meter"
               :metrics [(h/build-histogram-metric
                           {:name metric-name
                            :unit "s"
                            :temporality :cumulative
                            :boundaries sdk-boundaries
                            :data-points [{:bucket-counts [4 5 6]
                                           :count 15
                                           :sum 1.2
                                           :time-ns (+ base-time 10000000000)
                                           :attributes {"http.route" "/obi-first"}}]})]})
            meta-row (jdbc/execute-one!
                       sqlite
                       ["SELECT hist_boundaries FROM metrics_metadata WHERE name = ?"
                        metric-name])
            row (jdbc/execute-one!
                  duckdb
                  ["SELECT len(\"hist.counts\") AS bucket_count,
                           \"hist.count\" AS count
                    FROM o11ylite.metrics WHERE name = ?"
                   metric-name])]
        (is (= 0 (-> first-response .getPartialSuccess .getRejectedDataPoints)))
        (is (= 0 (-> second-response .getPartialSuccess .getRejectedDataPoints)))
        (is (= (mapv double sdk-boundaries)
               (json/read-value (:metrics_metadata/hist_boundaries meta-row))))
        (is (= 3 (:bucket_count row)))
        (is (= 9 (:count row)))))))

(deftest histogram-cumulative-layout-switch-test
  (testing "a cumulative series switching between leading-zero and canonical boundaries computes delta in canonical layout"
    (let [sqlite (:db/sqlite h/*system*)
          duckdb (:db/duckdb-reader h/*system*)
          metric-name "histogram.compat.cumulative-switch"
          canonical-boundaries [5.0 10.0]
          base-time 1000000000000000000]
      (metadata/upsert-metrics!
        sqlite
        {metric-name {:description "Cumulative layout switch"
                      :unit "s"
                      :metric_type :histogram
                      :temporality :cumulative
                      :attributes #{"attr.http.route"}
                      :hist_boundaries canonical-boundaries}})
      (let [first-response
            (h/export-metrics!
              {:service-name "compat-service"
               :meter-name "compat-meter"
               :metrics [(h/build-histogram-metric
                           {:name metric-name
                            :unit "s"
                            :temporality :cumulative
                            :boundaries [0.0 5.0 10.0]
                            :data-points [{:bucket-counts [2 3 4 1]
                                           :count 10
                                           :sum 20.0
                                           :time-ns base-time
                                           :attributes {"http.route" "/switch"}}]})]})
            second-response
            (h/export-metrics!
              {:service-name "compat-service"
               :meter-name "compat-meter"
               :metrics [(h/build-histogram-metric
                           {:name metric-name
                            :unit "s"
                            :temporality :cumulative
                            :boundaries canonical-boundaries
                            :data-points [{:bucket-counts [6 4 1]
                                           :count 11
                                           :sum 21.0
                                           :time-ns (+ base-time 10000000000)
                                           :attributes {"http.route" "/switch"}}]})]})
            rows (jdbc/execute!
                   duckdb
                   ["SELECT \"hist.counts\" AS counts,
                            \"hist.count\" AS count,
                            \"hist.sum\" AS sum
                     FROM o11ylite.metrics WHERE name = ?"
                    metric-name])
            row (first rows)
            meta-row (jdbc/execute-one!
                       sqlite
                       ["SELECT hist_boundaries FROM metrics_metadata WHERE name = ?"
                        metric-name])]
        (is (= 0 (-> first-response .getPartialSuccess .getRejectedDataPoints)))
        (is (= 0 (-> second-response .getPartialSuccess .getRejectedDataPoints)))
        (is (= 1 (count rows)) "only the one new observation is persisted")
        (is (= [1 0 0] (array->vec (:counts row)))
            "leading-zero counts are merged before computing delta")
        (is (= 1 (:count row)))
        (is (< (Math/abs (- (:sum row) 1.0)) 1e-9))
        (is (= canonical-boundaries
               (json/read-value (:metrics_metadata/hist_boundaries meta-row))))))))

(deftest histogram-cumulative-same-layout-test
  (testing "consecutive cumulative samples in the same leading-zero layout normalize before delta"
    (let [sqlite (:db/sqlite h/*system*)
          duckdb (:db/duckdb-reader h/*system*)
          metric-name "histogram.compat.cumulative-same-layout"
          canonical-boundaries [5.0 10.0]
          leading-zero-boundaries [0.0 5.0 10.0]
          base-time 1000000000000000000]
      (metadata/upsert-metrics!
        sqlite
        {metric-name {:description "Cumulative same layout"
                      :unit "s"
                      :metric_type :histogram
                      :temporality :cumulative
                      :attributes #{"attr.http.route"}
                      :hist_boundaries canonical-boundaries}})
      (let [first-response
            (h/export-metrics!
              {:service-name "compat-service"
               :meter-name "compat-meter"
               :metrics [(h/build-histogram-metric
                           {:name metric-name
                            :unit "s"
                            :temporality :cumulative
                            :boundaries leading-zero-boundaries
                            :data-points [{:bucket-counts [2 3 4 1]
                                           :count 10
                                           :sum 20.0
                                           :time-ns base-time
                                           :attributes {"http.route" "/same"}}]})]})
            second-response
            (h/export-metrics!
              {:service-name "compat-service"
               :meter-name "compat-meter"
               :metrics [(h/build-histogram-metric
                           {:name metric-name
                            :unit "s"
                            :temporality :cumulative
                            :boundaries leading-zero-boundaries
                            :data-points [{:bucket-counts [3 3 4 1]
                                           :count 11
                                           :sum 20.5
                                           :time-ns (+ base-time 10000000000)
                                           :attributes {"http.route" "/same"}}]})]})
            rows (jdbc/execute!
                   duckdb
                   ["SELECT \"hist.counts\" AS counts,
                            \"hist.count\" AS count,
                            \"hist.sum\" AS sum
                     FROM o11ylite.metrics WHERE name = ?"
                    metric-name])
            row (first rows)]
        (is (= 0 (-> first-response .getPartialSuccess .getRejectedDataPoints)))
        (is (= 0 (-> second-response .getPartialSuccess .getRejectedDataPoints)))
        (is (= 1 (count rows)))
        (is (= [1 0 0] (array->vec (:counts row)))
            "both samples are normalized to canonical boundaries before delta")
        (is (= 1 (:count row)))
        (is (< (Math/abs (- (:sum row) 0.5)) 1e-9))))))

(deftest histogram-cumulative-leading-zero-reset-test
  (testing "a leading-zero cumulative restart is detected when canonical buckets grow"
    (let [sqlite (:db/sqlite h/*system*)
          duckdb (:db/duckdb-reader h/*system*)
          metric-name "histogram.compat.cumulative-leading-zero-reset"
          canonical-boundaries [5.0 10.0]
          leading-zero-boundaries [0.0 5.0 10.0]
          base-time 1000000000000000000]
      (metadata/upsert-metrics!
        sqlite
        {metric-name {:description "Cumulative leading-zero reset"
                      :unit "s"
                      :metric_type :histogram
                      :temporality :cumulative
                      :attributes #{"attr.http.route"}
                      :hist_boundaries canonical-boundaries}})
      (let [first-response
            (h/export-metrics!
              {:service-name "compat-service"
               :meter-name "compat-meter"
               :metrics [(h/build-histogram-metric
                           {:name metric-name
                            :unit "s"
                            :temporality :cumulative
                            :boundaries leading-zero-boundaries
                            :data-points [{:bucket-counts [2 3 0 0]
                                           :count 5
                                           :sum 5.0
                                           :time-ns base-time
                                           :attributes {"http.route" "/reset"}}]})]})
            second-response
            (h/export-metrics!
              {:service-name "compat-service"
               :meter-name "compat-meter"
               :metrics [(h/build-histogram-metric
                           {:name metric-name
                            :unit "s"
                            :temporality :cumulative
                            :boundaries leading-zero-boundaries
                            :data-points [{:bucket-counts [0 6 0 0]
                                           :count 6
                                           :sum 6.0
                                           :time-ns (+ base-time 10000000000)
                                           :attributes {"http.route" "/reset"}}]})]})
            rows (jdbc/execute!
                   duckdb
                   ["SELECT \"hist.counts\" AS counts,
                            \"hist.count\" AS count,
                            \"hist.sum\" AS sum
                     FROM o11ylite.metrics WHERE name = ?"
                    metric-name])
            row (first rows)]
        (is (= 0 (-> first-response .getPartialSuccess .getRejectedDataPoints)))
        (is (= 0 (-> second-response .getPartialSuccess .getRejectedDataPoints)))
        (is (= 1 (count rows)))
        (is (= [6 0 0] (array->vec (:counts row)))
            "reset uses current canonical counts instead of a hidden negative delta")
        (is (= 6 (:count row)))
        (is (< (Math/abs (- (:sum row) 6.0)) 1e-9))))))

(deftest histogram-per-point-boundaries-test
  (testing "one histogram metric can contain data points with different boundary layouts"
    (let [duckdb (:db/duckdb-reader h/*system*)
          metric-name "histogram.compat.per-point-boundaries"
          response
          (h/export-metrics!
            {:service-name "compat-service"
             :meter-name "compat-meter"
             :metrics [(h/build-histogram-metric
                         {:name metric-name
                          :unit "s"
                          :temporality :delta
                          :boundaries [5.0 10.0]
                          :data-points
                          [{:boundaries [0.0 5.0 10.0]
                            :bucket-counts [2 3 4 1]
                            :count 10
                            :sum 25.0
                            :attributes {"http.route" "/leading-zero"}}
                           {:boundaries [5.0 10.0]
                            :bucket-counts [2 4 1]
                            :count 7
                            :sum 15.0
                            :attributes {"http.route" "/canonical"}}]})]})
          rows (jdbc/execute!
                 duckdb
                 ["SELECT \"attr.http.route\" AS route,
                          \"hist.counts\" AS counts,
                          len(\"hist.counts\") AS bucket_count
                   FROM o11ylite.metrics WHERE name = ?"
                  metric-name])
          by-route (into {} (map (juxt :route identity)) rows)
          meta-row (jdbc/execute-one!
                     (:db/sqlite h/*system*)
                     ["SELECT hist_boundaries FROM metrics_metadata WHERE name = ?"
                      metric-name])]
      (is (= 0 (-> response .getPartialSuccess .getRejectedDataPoints)))
      (is (= 2 (count rows)))
      (is (= [5 4 1] (array->vec (:counts (get by-route "/leading-zero")))))
      (is (= [2 4 1] (array->vec (:counts (get by-route "/canonical")))))
      (is (= 3 (:bucket_count (get by-route "/leading-zero"))))
      (is (= 3 (:bucket_count (get by-route "/canonical"))))
      (is (= [5.0 10.0]
             (json/read-value (:metrics_metadata/hist_boundaries meta-row)))))))

(deftest histogram-incompatible-per-point-boundaries-test
  (testing "only histogram points whose boundaries match metadata are persisted"
    (let [sqlite (:db/sqlite h/*system*)
          duckdb (:db/duckdb-reader h/*system*)
          stored-boundaries [5.0 10.0]
          compatible-point {:boundaries [0.0 5.0 10.0]
                            :bucket-counts [2 3 4 1]
                            :count 10
                            :sum 25.0
                            :attributes {"http.route" "/compatible"}}
          incompatible-point {:boundaries [0.0 7.0 10.0]
                              :bucket-counts [1 2 3 4]
                              :count 10
                              :sum 25.0
                              :attributes {"http.route" "/incompatible"}}]
      (doseq [[suffix data-points]
              [["compatible-first" [compatible-point incompatible-point]]
               ["incompatible-first" [incompatible-point compatible-point]]]]
        (testing suffix
          (let [metric-name (str "histogram.compat.incompatible-points." suffix)]
            (metadata/upsert-metrics!
              sqlite
              {metric-name {:description "Incompatible point boundaries"
                            :unit "s"
                            :metric_type :histogram
                            :temporality :delta
                            :attributes #{"attr.http.route"}
                            :hist_boundaries stored-boundaries}})
            (let [response
                  (h/export-metrics!
                    {:service-name "compat-service"
                     :meter-name "compat-meter"
                     :metrics [(h/build-histogram-metric
                                 {:name metric-name
                                  :unit "s"
                                  :temporality :delta
                                  :boundaries stored-boundaries
                                  :data-points data-points})]})
                  rows (jdbc/execute!
                         duckdb
                         ["SELECT \"attr.http.route\" AS route,
                                  \"hist.counts\" AS counts
                           FROM o11ylite.metrics WHERE name = ?"
                          metric-name])
                  meta-row (jdbc/execute-one!
                             sqlite
                             ["SELECT hist_boundaries FROM metrics_metadata
                               WHERE name = ?"
                              metric-name])]
              (is (= 1 (-> response .getPartialSuccess .getRejectedDataPoints)))
              (is (re-find #"incompatible" (-> response .getPartialSuccess .getErrorMessage)))
              (is (= 1 (count rows)))
              (is (= "/compatible" (:route (first rows))))
              (is (= [5 4 1] (array->vec (:counts (first rows)))))
              (is (= stored-boundaries
                     (json/read-value (:metrics_metadata/hist_boundaries meta-row)))))))))))

(deftest histogram-rejection-diagnostics-bounded-test
  (testing "repeated incompatible-boundary conflicts are deduplicated and bounded"
    (let [sqlite (:db/sqlite h/*system*)
          duckdb (:db/duckdb-reader h/*system*)
          metric-name "histogram.compat.bounded-diagnostics"
          stored-boundaries [5.0 10.0]
          data-points (mapv (fn [i]
                              {:boundaries [0.0 7.0 10.0]
                               :bucket-counts [1 2 3 4]
                               :count 10
                               :sum 25.0
                               :attributes {"http.route" (str "/bad-" i)}})
                            (range 60))]
      (metadata/upsert-metrics!
        sqlite
        {metric-name {:description "Bounded diagnostics"
                      :unit "s"
                      :metric_type :histogram
                      :temporality :delta
                      :attributes #{"attr.http.route"}
                      :hist_boundaries stored-boundaries}})
      (let [response
            (h/export-metrics!
              {:service-name "compat-service"
               :meter-name "compat-meter"
               :metrics [(h/build-histogram-metric
                           {:name metric-name
                            :unit "s"
                            :temporality :delta
                            :boundaries stored-boundaries
                            :data-points data-points})]})
            message (-> response .getPartialSuccess .getErrorMessage)]
        (is (= 60 (-> response .getPartialSuccess .getRejectedDataPoints)))
        (is (<= (count message) 2048))
        (is (= 1 (count (re-seq #"data point boundaries" message)))
            "identical metric/layout conflicts are reported once")
        (is (zero? (count (jdbc/execute!
                            duckdb
                            ["SELECT name FROM o11ylite.metrics WHERE name = ?"
                             metric-name]))))))))

(deftest histogram-boundary-validation-before-dedupe-test
  (testing "boundary validation runs before deduplication for both timestamp orders"
    (let [sqlite (:db/sqlite h/*system*)
          duckdb (:db/duckdb-reader h/*system*)
          stored-boundaries [5.0 10.0]
          base-time 1000000000000000000]
      (doseq [[suffix old-point new-point]
              [["compatible-older"
                {:boundaries [5.0 10.0]
                 :bucket-counts [2 4 1]
                 :count 7
                 :sum 15.0
                 :time-ns base-time
                 :attributes {"http.route" "/same"}}
                {:boundaries [0.0 7.0 10.0]
                 :bucket-counts [1 2 3 4]
                 :count 10
                 :sum 25.0
                 :time-ns (+ base-time 10000000000)
                 :attributes {"http.route" "/same"}}]
               ["incompatible-older"
                {:boundaries [0.0 7.0 10.0]
                 :bucket-counts [1 2 3 4]
                 :count 10
                 :sum 25.0
                 :time-ns base-time
                 :attributes {"http.route" "/same"}}
                {:boundaries [5.0 10.0]
                 :bucket-counts [2 4 1]
                 :count 7
                 :sum 15.0
                 :time-ns (+ base-time 10000000000)
                 :attributes {"http.route" "/same"}}]]]
        (testing suffix
          (let [metric-name (str "histogram.compat.boundary-before-dedupe." suffix)]
            (metadata/upsert-metrics!
              sqlite
              {metric-name {:description "Stored description"
                            :unit "s"
                            :metric_type :histogram
                            :temporality :delta
                            :attributes #{"attr.http.route"}
                            :hist_boundaries stored-boundaries}})
            (let [response
                  (h/export-metrics!
                    {:service-name "compat-service"
                     :meter-name "compat-meter"
                     :metrics [(h/build-histogram-metric
                                 {:name metric-name
                                  :unit "s"
                                  :temporality :delta
                                  :boundaries stored-boundaries
                                  :data-points [old-point new-point]})]})
                  rows (jdbc/execute!
                         duckdb
                         ["SELECT \"hist.counts\" AS counts
                           FROM o11ylite.metrics WHERE name = ?"
                          metric-name])]
              (is (= 1 (-> response .getPartialSuccess .getRejectedDataPoints)))
              (is (= 1 (count rows)))
              (is (= [2 4 1] (array->vec (:counts (first rows))))))))))))

(deftest histogram-inconsistent-bucket-counts-rejected-test
  (testing "bucket counts must match the point's explicit boundaries length"
    (let [sqlite (:db/sqlite h/*system*)
          duckdb (:db/duckdb-reader h/*system*)
          stored-boundaries [5.0 10.0]
          metric-name "histogram.compat.malformed-bucket-counts"]
      (metadata/upsert-metrics!
        sqlite
        {metric-name {:description "Malformed bucket counts"
                      :unit "s"
                      :metric_type :histogram
                      :temporality :delta
                      :attributes #{"attr.http.route"}
                      :hist_boundaries stored-boundaries}})
      (let [response
            (h/export-metrics!
              {:service-name "compat-service"
               :meter-name "compat-meter"
               :metrics
               [(h/build-histogram-metric
                  {:name metric-name
                   :unit "s"
                   :temporality :delta
                   :boundaries stored-boundaries
                   :data-points
                   [{:boundaries [0.0 5.0 10.0]
                     :bucket-counts [2 3 4]
                     :count 9
                     :sum 20.0
                     :attributes {"http.route" "/malformed"}}
                    {:boundaries [0.0 5.0 10.0]
                     :bucket-counts [2 3 4 1]
                     :count 10
                     :sum 25.0
                     :attributes {"http.route" "/valid"}}]})]})
            rows (jdbc/execute!
                   duckdb
                   ["SELECT \"attr.http.route\" AS route,
                            \"hist.counts\" AS counts
                     FROM o11ylite.metrics WHERE name = ?"
                    metric-name])]
        (is (= 1 (-> response .getPartialSuccess .getRejectedDataPoints)))
        (is (re-find #"bucket counts"
                     (-> response .getPartialSuccess .getErrorMessage)))
        (is (= 1 (count rows)))
        (is (= "/valid" (:route (first rows))))
        (is (= [5 4 1] (array->vec (:counts (first rows)))))))))

(deftest histogram-duplicate-leading-zero-bounds-rejected-test
  (testing "non-strictly-increasing bounds are rejected and cannot choose the new metric layout"
    (let [sqlite (:db/sqlite h/*system*)
          duckdb (:db/duckdb-reader h/*system*)
          metric-name "histogram.compat.duplicate-leading-zero"
          response
          (h/export-metrics!
            {:service-name "compat-service"
             :meter-name "compat-meter"
             :metrics
             [(h/build-histogram-metric
                {:name metric-name
                 :description "Duplicate leading zero"
                 :unit "s"
                 :temporality :delta
                 :boundaries [0.0 0.0 5.0 10.0]
                 :data-points
                 [{:boundaries [0.0 0.0 5.0 10.0]
                   :bucket-counts [1 2 3 4 1]
                   :count 11
                   :sum 20.0
                   :attributes {"http.route" "/malformed"}}
                  {:boundaries [5.0 10.0]
                   :bucket-counts [2 4 1]
                   :count 7
                   :sum 15.0
                   :attributes {"http.route" "/valid"}}]})]})
          rows (jdbc/execute!
                 duckdb
                 ["SELECT \"attr.http.route\" AS route,
                          \"hist.counts\" AS counts
                   FROM o11ylite.metrics WHERE name = ?"
                  metric-name])
          meta-row (jdbc/execute-one!
                     sqlite
                     ["SELECT hist_boundaries FROM metrics_metadata WHERE name = ?"
                      metric-name])]
      (is (= 1 (-> response .getPartialSuccess .getRejectedDataPoints)))
      (is (re-find #"strictly increasing"
                   (-> response .getPartialSuccess .getErrorMessage)))
      (is (= 1 (count rows)))
      (is (= "/valid" (:route (first rows))))
      (is (= [2 4 1] (array->vec (:counts (first rows)))))
      (is (= [5.0 10.0]
             (json/read-value (:metrics_metadata/hist_boundaries meta-row)))))))

(deftest histogram-non-finite-boundary-rejected-test
  (let [sqlite (:db/sqlite h/*system*)
        duckdb (:db/duckdb-reader h/*system*)]
    (doseq [[suffix bad-boundary]
            [["nan" Double/NaN]
             ["positive-infinity" Double/POSITIVE_INFINITY]
             ["negative-infinity" Double/NEGATIVE_INFINITY]]]
      (testing (str suffix " bounds are rejected and cannot choose the new metric layout")
        (let [metric-name (str "histogram.compat.non-finite-boundary." suffix)
              response
              (h/export-metrics!
                {:service-name "compat-service"
                 :meter-name "compat-meter"
                 :metrics
                 [(h/build-histogram-metric
                    {:name metric-name
                     :description "Non-finite boundary"
                     :unit "s"
                     :temporality :delta
                     :boundaries [bad-boundary]
                     :data-points
                     [{:boundaries [bad-boundary]
                       :bucket-counts [1 2]
                       :count 3
                       :sum 5.0
                       :attributes {"http.route" "/bad"}}
                      {:boundaries [5.0 10.0]
                       :bucket-counts [2 4 1]
                       :count 7
                       :sum 15.0
                       :attributes {"http.route" "/valid"}}]})]})
              rows (jdbc/execute!
                     duckdb
                     ["SELECT \"attr.http.route\" AS route,
                              \"hist.counts\" AS counts
                       FROM o11ylite.metrics WHERE name = ?"
                      metric-name])
              meta-row (jdbc/execute-one!
                         sqlite
                         ["SELECT hist_boundaries FROM metrics_metadata WHERE name = ?"
                          metric-name])]
          (is (= 1 (-> response .getPartialSuccess .getRejectedDataPoints)))
          (is (re-find #"strictly increasing"
                       (-> response .getPartialSuccess .getErrorMessage)))
          (is (= 1 (count rows)))
          (is (= "/valid" (:route (first rows))))
          (is (= [2 4 1] (array->vec (:counts (first rows)))))
          (is (= [5.0 10.0]
                 (json/read-value (:metrics_metadata/hist_boundaries meta-row)))))))))

(deftest histogram-rejection-boundary-preview-bounded-test
  (testing "large target boundaries and many distinct conflicts keep diagnostics bounded"
    (let [sqlite (:db/sqlite h/*system*)
          duckdb (:db/duckdb-reader h/*system*)
          metric-name "histogram.compat.bounded-boundary-preview"
          stored-boundaries (vec (map #(* 10.0 (inc %)) (range 2000)))
          point-count 100]
      (metadata/upsert-metrics!
        sqlite
        {metric-name {:description "Bounded preview"
                      :unit "s"
                      :metric_type :histogram
                      :temporality :delta
                      :attributes #{"attr.http.route"}
                      :hist_boundaries stored-boundaries}})
      (let [events (atom [])
            response
            (with-redefs [mulog.core/log*
                          (fn [_ event-name pairs]
                            (swap! events conj [event-name (apply hash-map pairs)]))]
              (h/export-metrics!
                {:service-name "compat-service"
                 :meter-name "compat-meter"
                 :metrics
                 [(h/build-histogram-metric
                    {:name metric-name
                     :unit "s"
                     :temporality :delta
                     :boundaries stored-boundaries
                     :data-points
                     (mapv (fn [i]
                             {:boundaries [7.0 (+ 20000.0 i)]
                              :bucket-counts [1 1 1]
                              :count 2
                              :sum 3.0
                              :attributes {"http.route" (str "/bad-" i)}})
                           (range point-count))})]}))
            message (-> response .getPartialSuccess .getErrorMessage)
            event-errors (some (fn [[event-name data]]
                                 (when (= :o11ylite.store.metrics.ingest/data-points-rejected
                                          event-name)
                                   (:o11ylite.ingest.errors data)))
                               @events)]
        (is (= point-count
               (-> response .getPartialSuccess .getRejectedDataPoints)))
        (is (<= (count message) 2048))
        (is (= 21 (count event-errors)))
        (is (every? #(<= (count %) 512) event-errors))
        (is (re-find #"80 more conflict" (peek event-errors)))
        (is (some #(re-find #"2000 boundaries" %) event-errors))
        (is (zero? (count (jdbc/execute!
                            duckdb
                            ["SELECT name FROM o11ylite.metrics WHERE name = ?"
                             metric-name]))))))))

(deftest histogram-empty-boundaries-and-counts-test
  (testing "count/sum-only histograms with empty bounds and bucket counts are accepted"
    (let [sqlite (:db/sqlite h/*system*)
          duckdb (:db/duckdb-reader h/*system*)
          metric-name "histogram.compat.empty-buckets"
          response
          (h/export-metrics!
            {:service-name "compat-service"
             :meter-name "compat-meter"
             :metrics
             [(h/build-histogram-metric
                {:name metric-name
                 :description "Count sum only"
                 :unit "s"
                 :temporality :delta
                 :boundaries []
                 :data-points
                 [{:bucket-counts []
                   :count 5
                   :sum 12.5
                   :attributes {"http.route" "/empty"}}]})]})
          row (jdbc/execute-one!
                duckdb
                ["SELECT \"hist.counts\" AS counts,
                         \"hist.count\" AS count,
                         \"hist.sum\" AS sum
                  FROM o11ylite.metrics WHERE name = ?"
                 metric-name])
          meta-row (jdbc/execute-one!
                     sqlite
                     ["SELECT hist_boundaries FROM metrics_metadata WHERE name = ?"
                      metric-name])]
      (is (= 0 (-> response .getPartialSuccess .getRejectedDataPoints)))
      (is (= 5 (:count row)))
      (is (= 12.5 (:sum row)))
      (is (= [] (array->vec (:counts row))))
      (is (= []
             (json/read-value (:metrics_metadata/hist_boundaries meta-row)))))))

(deftest histogram-new-metric-layout-from-valid-point-test
  (testing "a malformed first point does not choose the layout for a new histogram"
    (let [sqlite (:db/sqlite h/*system*)
          duckdb (:db/duckdb-reader h/*system*)
          metric-name "histogram.compat.new-layout-single-entry"
          response
          (h/export-metrics!
            {:service-name "compat-service"
             :meter-name "compat-meter"
             :metrics
             [(h/build-histogram-metric
                {:name metric-name
                 :description "New metric"
                 :unit "s"
                 :temporality :delta
                 :boundaries [7.0 10.0]
                 :data-points
                 [{:boundaries [7.0 10.0]
                   :bucket-counts [2 3]
                   :count 5
                   :sum 15.0
                   :attributes {"http.route" "/malformed"}}
                  {:boundaries [5.0 10.0]
                   :bucket-counts [2 4 1]
                   :count 7
                   :sum 15.0
                   :attributes {"http.route" "/valid"}}]})]})
          rows (jdbc/execute!
                 duckdb
                 ["SELECT \"attr.http.route\" AS route,
                          \"hist.counts\" AS counts
                   FROM o11ylite.metrics WHERE name = ?"
                  metric-name])
          meta-row (jdbc/execute-one!
                     sqlite
                     ["SELECT hist_boundaries FROM metrics_metadata WHERE name = ?"
                      metric-name])]
      (is (= 1 (-> response .getPartialSuccess .getRejectedDataPoints)))
      (is (re-find #"bucket counts"
                   (-> response .getPartialSuccess .getErrorMessage)))
      (is (= 1 (count rows)))
      (is (= "/valid" (:route (first rows))))
      (is (= [2 4 1] (array->vec (:counts (first rows)))))
      (is (= [5.0 10.0]
             (json/read-value (:metrics_metadata/hist_boundaries meta-row))))))

  (testing "a malformed last same-name entry does not choose the layout for a new histogram"
    (let [sqlite (:db/sqlite h/*system*)
          duckdb (:db/duckdb-reader h/*system*)
          metric-name "histogram.compat.new-layout-same-name"
          response
          (h/export-metrics!
            {:service-name "compat-service"
             :meter-name "compat-meter"
             :metrics
             [(h/build-histogram-metric
                {:name metric-name
                 :description "New metric"
                 :unit "s"
                 :temporality :delta
                 :boundaries [5.0 10.0]
                 :data-points
                 [{:boundaries [5.0 10.0]
                   :bucket-counts [2 4 1]
                   :count 7
                   :sum 15.0
                   :attributes {"http.route" "/valid"}}]})
              (h/build-histogram-metric
                {:name metric-name
                 :description "New metric"
                 :unit "s"
                 :temporality :delta
                 :boundaries [7.0 10.0]
                 :data-points
                 [{:boundaries [7.0 10.0]
                   :bucket-counts [2 3]
                   :count 5
                   :sum 15.0
                   :attributes {"http.route" "/malformed"}}]})]})
          rows (jdbc/execute!
                 duckdb
                 ["SELECT \"attr.http.route\" AS route,
                          \"hist.counts\" AS counts
                   FROM o11ylite.metrics WHERE name = ?"
                  metric-name])
          meta-row (jdbc/execute-one!
                     sqlite
                     ["SELECT hist_boundaries FROM metrics_metadata WHERE name = ?"
                      metric-name])]
      (is (= 1 (-> response .getPartialSuccess .getRejectedDataPoints)))
      (is (re-find #"bucket counts"
                   (-> response .getPartialSuccess .getErrorMessage)))
      (is (= 1 (count rows)))
      (is (= "/valid" (:route (first rows))))
      (is (= [2 4 1] (array->vec (:counts (first rows)))))
      (is (= [5.0 10.0]
             (json/read-value (:metrics_metadata/hist_boundaries meta-row)))))))

(deftest histogram-rejection-telemetry-bounded-test
  (testing "rejection telemetry caps metric names and per-error message length"
    (let [sqlite (:db/sqlite h/*system*)
          duckdb (:db/duckdb-reader h/*system*)
          stored-boundaries [5.0 10.0]
          metric-count 25
          long-suffix (apply str (repeat 300 "x"))
          metric-names (mapv (fn [i]
                               (str "histogram.compat.telemetry-bounded." i long-suffix))
                             (range metric-count))
          long-boundaries (into [0.0 7.0] (map #(+ 10.0 %) (range 80)))
          long-counts (vec (repeat (inc (count long-boundaries)) 0))]
      (metadata/upsert-metrics!
        sqlite
        (into {}
              (map (fn [metric-name]
                     [metric-name
                      {:description "Bounded telemetry"
                       :unit "s"
                       :metric_type :histogram
                       :temporality :delta
                       :attributes #{"attr.http.route"}
                       :hist_boundaries stored-boundaries}]))
              metric-names))
      (let [events (atom [])
            response
            (with-redefs [mulog.core/log*
                          (fn [_ event-name pairs]
                            (swap! events conj [event-name (apply hash-map pairs)]))]
              (h/export-metrics!
                {:service-name "compat-service"
                 :meter-name "compat-meter"
                 :metrics
                 (mapv (fn [metric-name]
                         (h/build-histogram-metric
                           {:name metric-name
                            :unit "s"
                            :temporality :delta
                            :boundaries stored-boundaries
                            :data-points
                            [{:boundaries long-boundaries
                              :bucket-counts long-counts
                              :count 1
                              :sum 1.0
                              :attributes {"http.route" "/bad"}}]}))
                       metric-names)}))
            message (-> response .getPartialSuccess .getErrorMessage)
            event-data (some (fn [[event-name data]]
                               (when (= :o11ylite.store.metrics.ingest/data-points-rejected
                                        event-name)
                                 data))
                             @events)
            event-names (:o11ylite.ingest.metric_names event-data)
            event-errors (:o11ylite.ingest.errors event-data)]
        (is (= metric-count
               (-> response .getPartialSuccess .getRejectedDataPoints)))
        (is (<= (count message) 2048))
        (is (= metric-count (:o11ylite.ingest.rejected_count event-data)))
        (is (= 21 (count event-names))
            "20 metric names plus an omitted-count marker")
        (is (every? #(<= (count %) 256) event-names))
        (is (re-find #"5 more metric" (peek event-names)))
        (is (= 21 (count event-errors))
            "20 detail messages plus an omitted-count marker")
        (is (every? #(<= (count %) 512) event-errors))
        (is (some #(re-find #"81 boundaries" %) event-errors))
        (is (zero? (count (jdbc/execute!
                            duckdb
                            ["SELECT name FROM o11ylite.metrics
                              WHERE name LIKE 'histogram.compat.telemetry-bounded.%'"]))))))))

(deftest rejected-histogram-metadata-does-not-mutate-test
  (testing "a rejected histogram in a mixed export does not overwrite its metadata"
    (let [sqlite (:db/sqlite h/*system*)
          duckdb (:db/duckdb-reader h/*system*)
          hist-name "histogram.compat.rejected-metadata"
          gauge-name "gauge.compat.mixed-export"
          stored-boundaries [5.0 10.0]]
      (metadata/upsert-metrics!
        sqlite
        {hist-name {:description "Original description"
                    :unit "s"
                    :metric_type :histogram
                    :temporality :delta
                    :attributes #{"attr.http.route"}
                    :hist_boundaries stored-boundaries}})
      (let [response
            (h/export-metrics!
              {:service-name "compat-service"
               :meter-name "compat-meter"
               :metrics
               [(h/build-gauge-metric
                  {:name gauge-name
                   :description "Valid gauge"
                   :unit "1"
                   :data-points [{:value 42.0}]})
                (h/build-histogram-metric
                  {:name hist-name
                   :description "Attempted overwrite"
                   :unit "s"
                   :temporality :delta
                   :boundaries stored-boundaries
                   :data-points
                   [{:boundaries [0.0 7.0 10.0]
                     :bucket-counts [1 2 3 4]
                     :count 10
                     :sum 25.0
                     :attributes {"http.route" "/bad"
                                  "error.type" "timeout"}}]})]})
            hist-meta (jdbc/execute-one!
                        sqlite
                        ["SELECT description, attributes, hist_boundaries
                          FROM metrics_metadata WHERE name = ?"
                         hist-name])
            hist-rows (jdbc/execute!
                        duckdb
                        ["SELECT name FROM o11ylite.metrics WHERE name = ?"
                         hist-name])
            gauge-rows (jdbc/execute!
                         duckdb
                         ["SELECT name FROM o11ylite.metrics WHERE name = ?"
                          gauge-name])]
        (is (= 1 (-> response .getPartialSuccess .getRejectedDataPoints)))
        (is (= "Original description" (:metrics_metadata/description hist-meta)))
        (is (= #{"attr.http.route"}
               (set (json/read-value (:metrics_metadata/attributes hist-meta)))))
        (is (= stored-boundaries
               (json/read-value (:metrics_metadata/hist_boundaries hist-meta))))
        (is (zero? (count hist-rows)))
        (is (= 1 (count gauge-rows))))))

  (testing "a partially rejected histogram only adds attributes from accepted points"
    (let [sqlite (:db/sqlite h/*system*)
          duckdb (:db/duckdb-reader h/*system*)
          hist-name "histogram.compat.partial-metadata"
          stored-boundaries [5.0 10.0]]
      (metadata/upsert-metrics!
        sqlite
        {hist-name {:description "Partial original"
                    :unit "s"
                    :metric_type :histogram
                    :temporality :delta
                    :attributes #{"attr.http.route"}
                    :hist_boundaries stored-boundaries}})
      (let [response
            (h/export-metrics!
              {:service-name "compat-service"
               :meter-name "compat-meter"
               :metrics
               [(h/build-histogram-metric
                  {:name hist-name
                   :unit "s"
                   :temporality :delta
                   :boundaries stored-boundaries
                   :data-points
                   [{:boundaries [0.0 5.0 10.0]
                     :bucket-counts [2 3 4 1]
                     :count 10
                     :sum 25.0
                     :attributes {"http.route" "/good"
                                  "http.method" "GET"}}
                    {:boundaries [0.0 7.0 10.0]
                     :bucket-counts [1 2 3 4]
                     :count 10
                     :sum 25.0
                     :attributes {"http.route" "/bad"
                                  "error.type" "timeout"}}]})]})
            hist-meta (jdbc/execute-one!
                        sqlite
                        ["SELECT attributes FROM metrics_metadata WHERE name = ?"
                         hist-name])
            attrs (set (json/read-value (:metrics_metadata/attributes hist-meta)))
            rows (jdbc/execute!
                   duckdb
                   ["SELECT \"attr.http.route\" AS route
                     FROM o11ylite.metrics WHERE name = ?"
                    hist-name])]
        (is (= 1 (-> response .getPartialSuccess .getRejectedDataPoints)))
        (is (contains? attrs "attr.http.method"))
        (is (not (contains? attrs "attr.error.type")))
        (is (= ["/good"] (mapv :route rows))))))

  (testing "a rejected same-name metric entry does not supply the stored description"
    (let [sqlite (:db/sqlite h/*system*)
          duckdb (:db/duckdb-reader h/*system*)
          hist-name "histogram.compat.same-name-descriptions"
          stored-boundaries [5.0 10.0]]
      (metadata/upsert-metrics!
        sqlite
        {hist-name {:description "Stored description"
                    :unit "s"
                    :metric_type :histogram
                    :temporality :delta
                    :attributes #{"attr.http.route"}
                    :hist_boundaries stored-boundaries}})
      (let [response
            (h/export-metrics!
              {:service-name "compat-service"
               :meter-name "compat-meter"
               :metrics
               [(h/build-histogram-metric
                  {:name hist-name
                   :description "Accepted description"
                   :unit "s"
                   :temporality :delta
                   :boundaries stored-boundaries
                   :data-points
                   [{:boundaries [5.0 10.0]
                     :bucket-counts [2 4 1]
                     :count 7
                     :sum 15.0
                     :attributes {"http.route" "/good"}}]})
                (h/build-histogram-metric
                  {:name hist-name
                   :description "Rejected description"
                   :unit "s"
                   :temporality :delta
                   :boundaries stored-boundaries
                   :data-points
                   [{:boundaries [0.0 7.0 10.0]
                     :bucket-counts [1 2 3 4]
                     :count 10
                     :sum 25.0
                     :attributes {"http.route" "/bad"}}]})]})
            hist-meta (jdbc/execute-one!
                        sqlite
                        ["SELECT description FROM metrics_metadata WHERE name = ?"
                         hist-name])
            rows (jdbc/execute!
                   duckdb
                   ["SELECT \"attr.http.route\" AS route,
                            \"hist.counts\" AS counts
                     FROM o11ylite.metrics WHERE name = ?"
                    hist-name])]
        (is (= 1 (-> response .getPartialSuccess .getRejectedDataPoints)))
        (is (= "Stored description" (:metrics_metadata/description hist-meta)))
        (is (= 1 (count rows)))
        (is (= "/good" (:route (first rows))))
        (is (= [2 4 1] (array->vec (:counts (first rows))))))))

  (testing "first registration omits a description from a rejected same-name entry"
    (let [sqlite (:db/sqlite h/*system*)
          duckdb (:db/duckdb-reader h/*system*)
          hist-name "histogram.compat.first-registration-description"
          stored-boundaries [5.0 10.0]]
      (let [response
            (h/export-metrics!
              {:service-name "compat-service"
               :meter-name "compat-meter"
               :metrics
               [(h/build-histogram-metric
                  {:name hist-name
                   :description "Accepted description"
                   :unit "s"
                   :temporality :delta
                   :boundaries stored-boundaries
                   :data-points
                   [{:boundaries stored-boundaries
                     :bucket-counts [2 4 1]
                     :count 7
                     :sum 15.0
                     :attributes {"http.route" "/good"}}]})
                (h/build-histogram-metric
                  {:name hist-name
                   :description "Rejected description"
                   :unit "s"
                   :temporality :delta
                   :boundaries stored-boundaries
                   :data-points
                   [{:boundaries [0.0 5.0 10.0]
                     :bucket-counts [2 3 4]
                     :count 9
                     :sum 20.0
                     :attributes {"http.route" "/bad"
                                  "error.type" "timeout"}}]})]})
            hist-meta (jdbc/execute-one!
                        sqlite
                        ["SELECT description, attributes, hist_boundaries
                          FROM metrics_metadata WHERE name = ?"
                         hist-name])
            rows (jdbc/execute!
                   duckdb
                   ["SELECT \"attr.http.route\" AS route,
                            \"hist.counts\" AS counts
                     FROM o11ylite.metrics WHERE name = ?"
                    hist-name])]
        (is (= 1 (-> response .getPartialSuccess .getRejectedDataPoints)))
        (is (nil? (:metrics_metadata/description hist-meta)))
        (is (= #{"attr.http.route" "attr.service.name"}
               (set (json/read-value (:metrics_metadata/attributes hist-meta)))))
        (is (= stored-boundaries
               (json/read-value (:metrics_metadata/hist_boundaries hist-meta))))
        (is (= 1 (count rows)))
        (is (= "/good" (:route (first rows))))
        (is (= [2 4 1] (array->vec (:counts (first rows)))))))))

(deftest histogram-same-name-mixed-temporality-rejected-test
  (testing "conflicting same-name entries with different temporalities are rejected before normalization"
    (let [sqlite (:db/sqlite h/*system*)
          duckdb (:db/duckdb-reader h/*system*)
          metric-name "histogram.compat.mixed-temporality"
          stored-boundaries [5.0 10.0]]
      (metadata/upsert-metrics!
        sqlite
        {metric-name {:description "Stored delta"
                      :unit "s"
                      :metric_type :histogram
                      :temporality :delta
                      :attributes #{"attr.http.route"}
                      :hist_boundaries stored-boundaries}})
      (let [response
            (h/export-metrics!
              {:service-name "compat-service"
               :meter-name "compat-meter"
               :metrics
               [(h/build-histogram-metric
                  {:name metric-name
                   :description "Cumulative entry"
                   :unit "s"
                   :temporality :cumulative
                   :boundaries stored-boundaries
                   :data-points
                   [{:bucket-counts [1 2 3]
                     :count 6
                     :sum 0.5
                     :attributes {"http.route" "/a"}}]})
                (h/build-histogram-metric
                  {:name metric-name
                   :description "Delta entry"
                   :unit "s"
                   :temporality :delta
                   :boundaries [7.0 10.0]
                   :data-points
                   [{:bucket-counts [1 2 3]
                     :count 6
                     :sum 0.5
                     :attributes {"http.route" "/b"}}]})]})
            rows (jdbc/execute!
                   duckdb
                   ["SELECT name FROM o11ylite.metrics WHERE name = ?"
                    metric-name])
            meta-row (jdbc/execute-one!
                       sqlite
                       ["SELECT description, hist_boundaries
                         FROM metrics_metadata WHERE name = ?"
                        metric-name])]
        (is (= 2 (-> response .getPartialSuccess .getRejectedDataPoints)))
        (is (re-find #"conflicting same-name"
                     (-> response .getPartialSuccess .getErrorMessage)))
        (is (zero? (count rows)))
        (is (= "Stored delta" (:metrics_metadata/description meta-row)))
        (is (= stored-boundaries
               (json/read-value (:metrics_metadata/hist_boundaries meta-row))))))))

(deftest same-name-conflict-rejection-count-test
  (testing "metric-wide conflicts reject every original point before deduplication"
    (let [sqlite (:db/sqlite h/*system*)
          duckdb (:db/duckdb-reader h/*system*)
          metric-name "gauge.compat.same-name-unit-conflict-count"
          response
          (h/export-metrics!
            {:service-name "compat-service"
             :meter-name "compat-meter"
             :metrics
             [(h/build-gauge-metric
                {:name metric-name
                 :unit "ms"
                 :data-points [{:value 1.0
                                :attributes {"host" "a"}}]})
              (h/build-gauge-metric
                {:name metric-name
                 :unit "s"
                 :data-points [{:value 2.0
                                :attributes {"host" "a"}}]})]})
          rows (jdbc/execute!
                 duckdb
                 ["SELECT name FROM o11ylite.metrics WHERE name = ?"
                  metric-name])
          meta-rows (jdbc/execute!
                      sqlite
                      ["SELECT name FROM metrics_metadata WHERE name = ?"
                       metric-name])]
      (is (= 2 (-> response .getPartialSuccess .getRejectedDataPoints))
          "both same-series points are counted as rejected")
      (is (re-find #"conflicting same-name"
                   (-> response .getPartialSuccess .getErrorMessage)))
      (is (zero? (count rows)))
      (is (zero? (count meta-rows))))))

;; ---------------------------------------------------------
;; Blocked Field Tests

(deftest metric-blocked-attr-stripped-during-ingestion-test
  (testing "Blocked metric attributes are stripped during ingestion"
    (let [bf (:cache/blocked-fields h/*system*)
          sqlite (:db/sqlite h/*system*)
          service-name "blocked-attr-test-service"
          metric-name "blocked.test.metric"]
      ;; Block attr.disk.device before ingesting
      (blocked-fields/block-metric-fields! bf sqlite ["attr.disk.device"])
      (h/export-metrics!
        {:service-name service-name
         :meter-name "test-meter"
         :metrics [(h/build-gauge-metric
                     {:name metric-name
                      :unit "ops"
                      :data-points [{:value 42.0
                                     :attributes {"disk.device" "sda1"
                                                  "disk.type" "ssd"}}]})]})
      (let [duckdb (:db/duckdb-reader h/*system*)
            rows (jdbc/execute! duckdb
                                ["SELECT * FROM o11ylite.metrics WHERE name = ?"
                                 metric-name])
            row (first rows)]
        (is (= 1 (count rows)))
        (is (= 42.0 (:value row)))
        ;; attr.disk.device should not be present (blocked)
        (is (nil? (:attr.disk.device row)) "Blocked attr should not be persisted")
        ;; attr.disk.type should be present (not blocked)
        (is (= "ssd" (:attr.disk.type row)) "Non-blocked attr should be persisted")))))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  ;; Run tests manually
  (require '[clojure.test :refer [run-tests]])
  (run-tests 'o11ylite.integration.otel-grpc-metric-test)

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
