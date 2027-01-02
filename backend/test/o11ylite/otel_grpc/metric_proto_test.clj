;; ---------------------------------------------------------
;; o11ylite.otel-grpc.metric-proto-test
;;
;; Unit tests for OTLP metric transformation.
;; ---------------------------------------------------------

(ns o11ylite.otel-grpc.metric-proto-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [o11ylite.otel-grpc.metric-proto :as metric-proto]
    [o11ylite.test-helpers.otlp :as otlp])
  (:import
    [java.time Instant]))

;; ---------------------------------------------------------
;; Test Data Builders

(def ^:private test-timestamp
  "Fixed timestamp for deterministic tests: 2001-09-09T01:46:40Z"
  (Instant/ofEpochSecond 1000000000))

(defn- build-sample-gauge-request
  "Build a sample metrics request with gauge metrics."
  []
  (otlp/build-metrics-request
    {:service-name "test-service"
     :resource-attrs {"host.name" "localhost"}
     :meter-name "test-meter"
     :meter-version "1.0.0"
     :metrics [(otlp/build-gauge-metric
                 {:name "cpu.utilization"
                  :description "CPU utilization percentage"
                  :unit "%"
                  :data-points [{:value 42.5
                                 :time-ns 1000000000000000000
                                 :attributes {"cpu.core" "0"}}
                                {:value 38.2
                                 :time-ns 1000000000000000000
                                 :attributes {"cpu.core" "1"}}]})
               (otlp/build-gauge-metric
                 {:name "memory.used"
                  :description "Memory used"
                  :unit "bytes"
                  :data-points [{:value 1024000.0
                                 :time-ns 1000000000000000000}]})]}))

(defn- build-request-without-service
  "Build a request without service.name - should be rejected."
  []
  (otlp/build-metrics-request
    {:meter-name "test-meter"
     :metrics [(otlp/build-gauge-metric
                 {:name "orphan.metric"
                  :data-points [{:value 100}]})]}))

;; ---------------------------------------------------------
;; Tests

(deftest parse-metrics-request-data-points-test
  (testing "Parses gauge data points with correct structure"
    (let [{:keys [data-points]} (metric-proto/parse-metrics-request (build-sample-gauge-request))
          sorted (sort-by (juxt :name :attr.cpu.core) data-points)]

      (is (= 3 (count data-points)))

      ;; First CPU metric (core 0)
      (is (= {:name "cpu.utilization"
              :service "test-service"
              :timestamp test-timestamp
              :start_timestamp nil
              :value 42.5
              :scope.name "test-meter"
              :scope.version "1.0.0"
              :attr.service.name "test-service"
              :attr.host.name "localhost"
              :attr.cpu.core "0"}
             (dissoc (nth sorted 0) :meta.observed_time)))

      ;; Second CPU metric (core 1)
      (is (= {:name "cpu.utilization"
              :service "test-service"
              :timestamp test-timestamp
              :start_timestamp nil
              :value 38.2
              :scope.name "test-meter"
              :scope.version "1.0.0"
              :attr.service.name "test-service"
              :attr.host.name "localhost"
              :attr.cpu.core "1"}
             (dissoc (nth sorted 1) :meta.observed_time)))

      ;; Memory metric (no cpu.core attribute)
      (is (= {:name "memory.used"
              :service "test-service"
              :timestamp test-timestamp
              :start_timestamp nil
              :value 1024000.0
              :scope.name "test-meter"
              :scope.version "1.0.0"
              :attr.service.name "test-service"
              :attr.host.name "localhost"}
             (dissoc (nth sorted 2) :meta.observed_time)))

      ;; meta.observed_time should be present
      (is (every? #(instance? Instant (:meta.observed_time %)) data-points)))))

(deftest parse-metrics-request-timestamps-test
  (testing "start_timestamp follows metric type and temporality rules"
    (let [end-ns 1000000000000000000
          start-ns 999999999000000000
          end (Instant/ofEpochSecond 1000000000)
          start (Instant/ofEpochSecond 999999999)
          request (otlp/build-metrics-request
                    {:service-name "test-service"
                     :meter-name "test-meter"
                     :metrics
                     [(otlp/build-sum-metric
                        {:name "delta.sum"
                         :temporality :delta
                         :data-points [{:value 80
                                        :start-time-ns start-ns
                                        :time-ns end-ns
                                        :attributes {"case" "delta-sum-valid"}}
                                       {:value 1
                                        :time-ns end-ns
                                        :attributes {"case" "delta-sum-no-start"}}
                                       {:value 1
                                        :start-time-ns (+ end-ns 1000000000)
                                        :time-ns end-ns
                                        :attributes {"case" "delta-sum-reversed"}}
                                       {:value 1
                                        :start-time-ns start-ns
                                        :time-ns 0
                                        :attributes {"case" "delta-sum-no-end"}}]})
                      (otlp/build-histogram-metric
                        {:name "delta.histogram"
                         :temporality :delta
                         :boundaries [0.1 0.5]
                         :data-points [{:bucket-counts [1 2 3]
                                        :count 6
                                        :sum 1.5
                                        :start-time-ns start-ns
                                        :time-ns end-ns
                                        :attributes {"case" "delta-hist-valid"}}
                                       {:bucket-counts [1 2 3]
                                        :count 6
                                        :sum 1.5
                                        :time-ns end-ns
                                        :attributes {"case" "delta-hist-no-start"}}
                                       {:bucket-counts [1 2 3]
                                        :count 6
                                        :sum 1.5
                                        :start-time-ns (+ end-ns 1000000000)
                                        :time-ns end-ns
                                        :attributes {"case" "delta-hist-reversed"}}]})
                      (otlp/build-gauge-metric
                        {:name "gauge.value"
                         :data-points [{:value 42
                                        :start-time-ns start-ns
                                        :time-ns end-ns
                                        :attributes {"case" "gauge-with-start"}}
                                       {:value 43
                                        :start-time-ns start-ns
                                        :time-ns 0
                                        :attributes {"case" "gauge-no-end"}}]})
                      (otlp/build-sum-metric
                        {:name "cumulative.sum"
                         :temporality :cumulative
                         :data-points [{:value 250
                                        :start-time-ns 900000000000000000
                                        :time-ns end-ns
                                        :attributes {"case" "cumulative-sum"}}
                                       {:value 1
                                        :start-time-ns start-ns
                                        :time-ns 0
                                        :attributes {"case" "cumulative-sum-no-end"}}]})
                      (otlp/build-histogram-metric
                        {:name "cumulative.histogram"
                         :temporality :cumulative
                         :boundaries [0.1 0.5]
                         :data-points [{:bucket-counts [1 2 3]
                                        :count 6
                                        :sum 1.5
                                        :start-time-ns 900000000000000000
                                        :time-ns end-ns
                                        :attributes {"case" "cumulative-hist"}}]})]})
          data-points (:data-points (metric-proto/parse-metrics-request request))
          by-case (into {} (map (juxt #(get % :attr.case) identity)) data-points)]
      (is (= 12 (count data-points)))

      (testing "delta sum/histogram keep a valid OTLP start/end interval"
        (let [dp (get by-case "delta-sum-valid")]
          (is (= end (:timestamp dp)))
          (is (= start (:start_timestamp dp)))
          (is (not (contains? dp :o11ylite.metrics/source-end))))
        (let [dp (get by-case "delta-hist-valid")]
          (is (= end (:timestamp dp)))
          (is (= start (:start_timestamp dp)))
          (is (= [1 2 3] (:hist.counts dp)))))

      (testing "delta timestamps are nullable when missing, invalid, or out of order"
        (doseq [case-name ["delta-sum-no-start" "delta-sum-reversed"
                           "delta-hist-no-start" "delta-hist-reversed"]]
          (is (nil? (:start_timestamp (get by-case case-name))) case-name))
        (let [dp (get by-case "delta-sum-no-end")]
          (is (= (:meta.observed_time dp) (:timestamp dp)))
          (is (nil? (:start_timestamp dp)))))

      (testing "gauges keep timestamp but never infer an interval"
        (let [dp (get by-case "gauge-with-start")]
          (is (= end (:timestamp dp)))
          (is (nil? (:start_timestamp dp))))
        (let [dp (get by-case "gauge-no-end")]
          (is (= (:meta.observed_time dp) (:timestamp dp)))
          (is (nil? (:start_timestamp dp)))))

      (testing "cumulative points carry validated source end time for the normalizer"
        (let [dp (get by-case "cumulative-sum")]
          (is (= end (:timestamp dp)))
          (is (nil? (:start_timestamp dp)))
          (is (= end (:o11ylite.metrics/source-end dp)))
          (is (= (Instant/ofEpochSecond 900000000)
                 (:o11ylite.metrics/source-start dp))))
        (let [dp (get by-case "cumulative-hist")]
          (is (= end (:timestamp dp)))
          (is (nil? (:start_timestamp dp)))
          (is (= end (:o11ylite.metrics/source-end dp)))
          (is (= (Instant/ofEpochSecond 900000000)
                 (:o11ylite.metrics/source-start dp))))
        (let [dp (get by-case "cumulative-sum-no-end")]
          (is (= (:meta.observed_time dp) (:timestamp dp)))
          (is (contains? dp :o11ylite.metrics/source-end))
          (is (nil? (:o11ylite.metrics/source-end dp)))
          (is (= start (:o11ylite.metrics/source-start dp))))))))

(deftest parse-metrics-request-metadata-test
  (testing "Extracts metrics metadata keyed by name"
    (let [{:keys [metrics-metadata]} (metric-proto/parse-metrics-request (build-sample-gauge-request))]

      (is (= 2 (count metrics-metadata)))

      ;; CPU metric metadata (includes resource attrs: service.name, host.name)
      (is (= {:description "CPU utilization percentage"
              :unit "%"
              :metric_type :gauge
              :attributes #{"attr.cpu.core" "attr.service.name" "attr.host.name"}}
             (get metrics-metadata "cpu.utilization")))

      ;; Memory metric metadata (no data-point attrs, but resource attrs present)
      (is (= {:description "Memory used"
              :unit "bytes"
              :metric_type :gauge
              :attributes #{"attr.service.name" "attr.host.name"}}
             (get metrics-metadata "memory.used"))))))

(deftest parse-metrics-request-metadata-merge-test
  (testing "Merges metadata when same metric appears multiple times"
    ;; Build request with same metric name but different attributes
    (let [request (otlp/build-metrics-request
                    {:service-name "test-service"
                     :meter-name "test-meter"
                     :metrics [(otlp/build-gauge-metric
                                 {:name "http.requests"
                                  :description "HTTP request count"
                                  :unit "1"
                                  :data-points [{:value 100
                                                 :attributes {"method" "GET"}}]})
                               (otlp/build-gauge-metric
                                 {:name "http.requests"
                                  :description "HTTP request count"
                                  :unit "1"
                                  :data-points [{:value 50
                                                 :attributes {"status" "200"}}]})]})
          {:keys [metrics-metadata]} (metric-proto/parse-metrics-request request)]

      (is (= 1 (count metrics-metadata)))
      ;; Includes resource attr service.name alongside data-point attrs
      (is (= {:description "HTTP request count"
              :unit "1"
              :metric_type :gauge
              :attributes #{"attr.method" "attr.status" "attr.service.name"}}
             (get metrics-metadata "http.requests"))))))

(deftest defaults-service-name-when-missing-test
  (testing "Defaults to unknown_service when service.name is absent"
    (let [{:keys [data-points metrics-metadata]}
          (metric-proto/parse-metrics-request (build-request-without-service))]
      (is (= 1 (count data-points)))
      (is (= "unknown_service" (:service (first data-points))))
      (is (contains? metrics-metadata "orphan.metric")))))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (require '[clojure.test :refer [run-tests]])
  (run-tests 'o11ylite.otel-grpc.metric-proto-test)

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
