;; ---------------------------------------------------------
;; o11ylite.integration.api.metric-query-test
;;
;; Integration tests for metrics query API endpoint.
;; Tests HTTP behavior, not schema details (see store/metrics/query_schema_test).
;; ---------------------------------------------------------

(ns o11ylite.integration.api.metric-query-test
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [o11ylite.store.metrics.metadata :as metadata]
    [o11ylite.test-helpers :as h]
    [tick.core :as t]))

(use-fixtures :each h/with-system)

;; ---------------------------------------------------------
;; Helpers

(defn- sqlite
  []
  (:db/sqlite h/*system*))

(defn- instant->time-ns
  "Convert a tick Instant to nanoseconds since epoch."
  [instant]
  (* (.toEpochMilli instant) 1000000))

;; ---------------------------------------------------------
;; Validation

(deftest metrics-query-returns-400-on-invalid-request-test
  (testing "POST /api/query/metrics returns 400 with error details for invalid request"
    (let [response (h/post-json "/api/query/metrics" {:invalid "query"})]
      (is (= 400 (h/status response)))
      (is (h/json-response? response))
      (is (map? (get-in response [:body :error])))))

  (testing "POST /api/query/metrics returns 400 when metrics is empty"
    (let [response (h/post-json "/api/query/metrics"
                                {:time_range {:start 1702000000000
                                              :end 1702003600000}
                                 :metrics []})]
      (is (= 400 (h/status response)))
      (is (h/json-response? response))))

  (testing "POST /api/query/metrics returns 400 for duplicate metric IDs"
    (let [response (h/post-json "/api/query/metrics"
                                {:time_range {:start 1702000000000
                                              :end 1702003600000}
                                 :metrics [{:id "A" :name "cpu.utilization" :agg "avg"}
                                           {:id "A" :name "memory.usage" :agg "avg"}]})]
      (is (= 400 (h/status response)))
      (is (h/json-response? response)))))

(deftest metrics-query-invalid-aggregation-test
  (testing "POST /api/query/metrics returns 400 for invalid aggregation on known metric"
    ;; Setup: create a sum (counter) metric
    (metadata/upsert-metrics! (sqlite)
                              {"http.requests.total"
                               {:metric_type :sum
                                :unit "1"
                                :attributes #{}}})

    ;; avg is not valid for sum metrics
    (let [response (h/post-json "/api/query/metrics"
                                {:time_range {:start 1702000000000
                                              :end 1702003600000}
                                 :metrics [{:id "A"
                                            :name "http.requests.total"
                                            :agg "avg"}]})]
      (is (= 400 (h/status response)))
      (is (h/json-response? response))
      (is (string? (get-in response [:body :error])))
      (is (re-find #"not valid for sum" (get-in response [:body :error]))))))

(deftest metrics-query-rejects-unknown-fields-test
  ;; A metrics query that references an attribute column not present on
  ;; the metrics table — e.g. a saved alert rule grouping by attr.host
  ;; after the field was deleted — used to silently return empty results
  ;; (the column-not-found exception was swallowed). It now fails fast
  ;; with a 400 naming the unknown field, matching events behavior.
  ;;
  ;; Unknown *metric names* remain lenient (see -test below) so rules
  ;; can still be authored before the first data point lands.
  (h/ingest-sample-metrics! 1 {:name "cpu.utilization"
                               :attr.host.name "server-1"})

  (let [time-range {:start 1702000000000 :end 1702003600000}]
    (testing "unknown attribute in group_by → 400"
      (let [response (h/post-json
                       "/api/query/metrics"
                       {:time_range time-range
                        :metrics [{:id "A" :name "cpu.utilization" :agg "avg"}]
                        :group_by ["attr.no_such_attribute"]})]
        (is (= 400 (h/status response)))
        (is (= "Field 'attr.no_such_attribute' does not exist"
               (get-in response [:body :error])))))

    (testing "unknown attribute in global filter → 400"
      (let [response (h/post-json
                       "/api/query/metrics"
                       {:time_range time-range
                        :filter {:field "attr.absent" :op "=" :value "x"}
                        :metrics [{:id "A" :name "cpu.utilization" :agg "avg"}]})]
        (is (= 400 (h/status response)))
        (is (= "Field 'attr.absent' does not exist"
               (get-in response [:body :error])))))

    (testing "unknown attribute in per-metric filter → 400"
      (let [response (h/post-json
                       "/api/query/metrics"
                       {:time_range time-range
                        :metrics [{:id "A" :name "cpu.utilization" :agg "avg"
                                   :filter {:field "attr.ghost"
                                            :op "=" :value "x"}}]})]
        (is (= 400 (h/status response)))
        (is (= "Field 'attr.ghost' does not exist"
               (get-in response [:body :error])))))

    (testing "unknown metric name is still allowed (intentional leniency)"
      ;; Pre-existing design: queries against not-yet-emitted metrics
      ;; succeed with empty results, so dashboards/alerts can be set up
      ;; before data flows.
      (let [response (h/post-json
                       "/api/query/metrics"
                       {:time_range time-range
                        :metrics [{:id "A" :name "never.emitted" :agg "avg"}]})]
        (is (= 200 (h/status response)))))))

;; ---------------------------------------------------------
;; Auto Bucket Selection

(deftest metrics-query-auto-bucket-ms-test
  (testing "POST /api/query/metrics auto-calculates bucket_ms using nice intervals"
    ;; Ingest a metric so queries have valid data context
    (h/export-metrics!
      {:service-name "bucket-test-service"
       :meter-name "test-meter"
       :metrics [(h/build-gauge-metric
                   {:name "test.metric"
                    :unit "1"
                    :data-points [{:value 1.0}]})]})

    (let [query-bucket (fn [start end]
                         (get-in (h/post-json "/api/query/metrics"
                                              {:time_range {:start start :end end}
                                               :metrics [{:id "A" :name "test.metric" :agg "avg"}]})
                                 [:body :data :bucket_ms]))]
      ;; 1 hour (3600000ms) -> ideal 36000ms -> rounds to 1 minute (60,000 ms)
      (is (= 60000 (query-bucket 1702000000000 1702003600000)))
      ;; 5 minutes (300000ms) -> ideal 3000ms -> rounds to 5s (5,000 ms)
      (is (= 5000 (query-bucket 1702000000000 1702000300000)))
      ;; 24 hours (86400000ms) -> ideal 864000ms (~14m) -> rounds to 20 minutes (1,200,000 ms)
      (is (= 1200000 (query-bucket 1702000000000 1702086400000))))))

;; ---------------------------------------------------------
;; Gauge Metrics

(deftest metrics-query-gauge-single-metric-test
  (testing "Query single gauge metric returns bucketed time series"
    (let [bucket-time (-> (t/instant) (t/truncate :minutes))
          bucket-ms (.toEpochMilli bucket-time)
          time-ns (instant->time-ns bucket-time)
          end-ms (+ bucket-ms 60000)]

      ;; Ingest gauge data points in the same bucket
      (h/export-metrics!
        {:service-name "gauge-single-service"
         :meter-name "test-meter"
         :metrics [(h/build-gauge-metric
                     {:name "cpu.utilization"
                      :description "CPU usage"
                      :unit "%"
                      :data-points [{:value 10.0 :time-ns time-ns}
                                    {:value 20.0 :time-ns time-ns}
                                    {:value 30.0 :time-ns time-ns}]})]})

      ;; Query with avg aggregation
      (let [response (h/post-json "/api/query/metrics"
                                  {:time_range {:start bucket-ms :end end-ms}
                                   :bucket_ms 60000
                                   :metrics [{:id "A"
                                              :name "cpu.utilization"
                                              :agg "avg"}]})
            data (get-in response [:body :data])]
        (is (= 200 (h/status response)))
        (is (= {:bucket_ms 60000
                :start_ms bucket-ms
                :end_ms end-ms
                :series [{:id "A"
                          :metric "cpu.utilization"
                          :name "avg(cpu.utilization)"
                          :unit "%"
                          :labels {}
                          :data [{:timestamp bucket-ms :value 20.0}]}]}
               data))))))

(deftest metrics-query-gauge-with-group-by-test
  (testing "Query gauge metric with group_by by service returns separate series per service"
    (let [bucket-time (-> (t/instant) (t/truncate :minutes))
          bucket-ms (.toEpochMilli bucket-time)
          time-ns (instant->time-ns bucket-time)
          end-ms (+ bucket-ms 60000)]

      ;; Ingest gauge data points from different services
      (h/export-metrics!
        {:service-name "grouped-service-1"
         :meter-name "test-meter"
         :metrics [(h/build-gauge-metric
                     {:name "memory.usage.grouped"
                      :description "Memory usage"
                      :unit "bytes"
                      :data-points [{:value 100.0 :time-ns time-ns}]})]})
      (h/export-metrics!
        {:service-name "grouped-service-2"
         :meter-name "test-meter"
         :metrics [(h/build-gauge-metric
                     {:name "memory.usage.grouped"
                      :unit "bytes"
                      :data-points [{:value 200.0 :time-ns time-ns}]})]})

      (let [response (h/post-json "/api/query/metrics"
                                  {:time_range {:start bucket-ms :end end-ms}
                                   :bucket_ms 60000
                                   :metrics [{:id "A"
                                              :name "memory.usage.grouped"
                                              :agg "sum"}]
                                   :group_by ["service"]})
            data (get-in response [:body :data])]
        (is (= 200 (h/status response)))
        (is (= {:bucket_ms 60000
                :start_ms bucket-ms
                :end_ms end-ms
                :series [{:id "A"
                          :metric "memory.usage.grouped"
                          :name "sum(memory.usage.grouped)"
                          :unit "bytes"
                          :labels {:service "grouped-service-1"}
                          :data [{:timestamp bucket-ms :value 100.0}]}
                         {:id "A"
                          :metric "memory.usage.grouped"
                          :name "sum(memory.usage.grouped)"
                          :unit "bytes"
                          :labels {:service "grouped-service-2"}
                          :data [{:timestamp bucket-ms :value 200.0}]}]}
               (update data :series
                       (fn [s] (vec (sort-by #(get-in % [:labels :service]) s))))))))))

(deftest metrics-query-gauge-multiple-buckets-test
  (testing "Query gauge metric across multiple time buckets"
    (let [bucket-1 (-> (t/instant) (t/truncate :minutes))
          bucket-2 (t/>> bucket-1 (t/of-minutes 1))
          bucket-1-ms (.toEpochMilli bucket-1)
          bucket-2-ms (.toEpochMilli bucket-2)
          time-ns-1 (instant->time-ns bucket-1)
          time-ns-2 (instant->time-ns bucket-2)
          end-ms (+ bucket-2-ms 60000)]

      ;; Ingest gauge data points in two different buckets
      (h/export-metrics!
        {:service-name "gauge-buckets-service"
         :meter-name "test-meter"
         :metrics [(h/build-gauge-metric
                     {:name "disk.usage"
                      :unit "bytes"
                      :data-points [{:value 50.0 :time-ns time-ns-1}
                                    {:value 60.0 :time-ns time-ns-1}
                                    {:value 80.0 :time-ns time-ns-2}
                                    {:value 100.0 :time-ns time-ns-2}]})]})

      (let [response (h/post-json "/api/query/metrics"
                                  {:time_range {:start bucket-1-ms :end end-ms}
                                   :bucket_ms 60000
                                   :metrics [{:id "A"
                                              :name "disk.usage"
                                              :agg "avg"}]})
            data (get-in response [:body :data])]
        (is (= 200 (h/status response)))
        (is (= {:bucket_ms 60000
                :start_ms bucket-1-ms
                :end_ms end-ms
                :series [{:id "A"
                          :metric "disk.usage"
                          :name "avg(disk.usage)"
                          :unit "bytes"
                          :labels {}
                          :data [{:timestamp bucket-1-ms :value 55.0}
                                 {:timestamp bucket-2-ms :value 90.0}]}]}
               data))))))

;; ---------------------------------------------------------
;; Sum/Counter Metrics

(deftest metrics-query-sum-with-rate-test
  (testing "Query sum/counter metric with rate aggregation"
    (let [bucket-time (-> (t/instant) (t/truncate :minutes))
          bucket-ms (.toEpochMilli bucket-time)
          time-ns (instant->time-ns bucket-time)
          end-ms (+ bucket-ms 60000)]

      ;; Ingest sum (counter) data point with delta temporality
      ;; Rate = sum(value) / bucket_seconds = 600 / 60 = 10
      (h/export-metrics!
        {:service-name "sum-rate-service"
         :meter-name "test-meter"
         :metrics [(h/build-sum-metric
                     {:name "http.requests.count"
                      :description "HTTP request count"
                      :unit "1"
                      :temporality :delta
                      :monotonic? true
                      :data-points [{:value 600.0 :time-ns time-ns}]})]})

      (let [response (h/post-json "/api/query/metrics"
                                  {:time_range {:start bucket-ms :end end-ms}
                                   :bucket_ms 60000
                                   :metrics [{:id "A"
                                              :name "http.requests.count"
                                              :agg "rate"}]})
            data (get-in response [:body :data])]
        (is (= 200 (h/status response)))
        (is (= {:bucket_ms 60000
                :start_ms bucket-ms
                :end_ms end-ms
                :series [{:id "A"
                          :metric "http.requests.count"
                          :name "rate(http.requests.count)"
                          :unit "1"
                          :labels {}
                          :data [{:timestamp bucket-ms :value 10.0}]}]}
               data))))))

(deftest metrics-query-sum-aggregation-test
  (testing "Query sum/counter metric with sum aggregation"
    (let [bucket-time (-> (t/instant) (t/truncate :minutes))
          bucket-ms (.toEpochMilli bucket-time)
          time-ns (instant->time-ns bucket-time)
          end-ms (+ bucket-ms 60000)]

      ;; Ingest sum data point with delta temporality (single data point)
      (h/export-metrics!
        {:service-name "sum-agg-service"
         :meter-name "test-meter"
         :metrics [(h/build-sum-metric
                     {:name "http.errors.count"
                      :unit "1"
                      :temporality :delta
                      :monotonic? true
                      :data-points [{:value 18.0 :time-ns time-ns}]})]})

      (let [response (h/post-json "/api/query/metrics"
                                  {:time_range {:start bucket-ms :end end-ms}
                                   :bucket_ms 60000
                                   :metrics [{:id "A"
                                              :name "http.errors.count"
                                              :agg "sum"}]})
            data (get-in response [:body :data])]
        (is (= 200 (h/status response)))
        (is (= {:bucket_ms 60000
                :start_ms bucket-ms
                :end_ms end-ms
                :series [{:id "A"
                          :metric "http.errors.count"
                          :name "sum(http.errors.count)"
                          :unit "1"
                          :labels {}
                          :data [{:timestamp bucket-ms :value 18.0}]}]}
               data))))))

;; ---------------------------------------------------------
;; Filters

(deftest metrics-query-with-global-filter-test
  (testing "Query with global filter by service returns only matching data"
    (let [bucket-time (-> (t/instant) (t/truncate :minutes))
          bucket-ms (.toEpochMilli bucket-time)
          time-ns (instant->time-ns bucket-time)
          end-ms (+ bucket-ms 60000)]

      ;; Ingest data from different services
      (h/export-metrics!
        {:service-name "filter-service-prod"
         :meter-name "test-meter"
         :metrics [(h/build-gauge-metric
                     {:name "error.rate.filter"
                      :unit "%"
                      :data-points [{:value 5.0 :time-ns time-ns}]})]})
      (h/export-metrics!
        {:service-name "filter-service-staging"
         :meter-name "test-meter"
         :metrics [(h/build-gauge-metric
                     {:name "error.rate.filter"
                      :unit "%"
                      :data-points [{:value 10.0 :time-ns time-ns}]})]})

      ;; Query with filter for prod service only
      (let [response (h/post-json "/api/query/metrics"
                                  {:time_range {:start bucket-ms :end end-ms}
                                   :bucket_ms 60000
                                   :filter {:field "service" :op "=" :value "filter-service-prod"}
                                   :metrics [{:id "A"
                                              :name "error.rate.filter"
                                              :agg "avg"}]})
            data (get-in response [:body :data])]
        (is (= 200 (h/status response)))
        (is (= {:bucket_ms 60000
                :start_ms bucket-ms
                :end_ms end-ms
                :series [{:id "A"
                          :metric "error.rate.filter"
                          :name "avg(error.rate.filter)"
                          :unit "%"
                          :labels {}
                          :data [{:timestamp bucket-ms :value 5.0}]}]}
               data))))))

(deftest metrics-query-with-per-metric-filter-test
  (testing "Query with per-metric filter by service applies to specific metric"
    (let [bucket-time (-> (t/instant) (t/truncate :minutes))
          bucket-ms (.toEpochMilli bucket-time)
          time-ns (instant->time-ns bucket-time)
          end-ms (+ bucket-ms 60000)]

      ;; Ingest data from different services (delta temporality)
      (h/export-metrics!
        {:service-name "responses-ok-service"
         :meter-name "test-meter"
         :metrics [(h/build-sum-metric
                     {:name "http.responses.permetric"
                      :unit "1"
                      :temporality :delta
                      :monotonic? true
                      :data-points [{:value 100.0 :time-ns time-ns}]})]})
      (h/export-metrics!
        {:service-name "responses-error-service"
         :meter-name "test-meter"
         :metrics [(h/build-sum-metric
                     {:name "http.responses.permetric"
                      :unit "1"
                      :temporality :delta
                      :monotonic? true
                      :data-points [{:value 50.0 :time-ns time-ns}]})]})

      ;; Query with per-metric filter for error service only
      (let [response (h/post-json "/api/query/metrics"
                                  {:time_range {:start bucket-ms :end end-ms}
                                   :bucket_ms 60000
                                   :metrics [{:id "A"
                                              :name "http.responses.permetric"
                                              :agg "sum"
                                              :filter {:field "service" :op "=" :value "responses-error-service"}}]})
            data (get-in response [:body :data])]
        (is (= 200 (h/status response)))
        (is (= {:bucket_ms 60000
                :start_ms bucket-ms
                :end_ms end-ms
                :series [{:id "A"
                          :metric "http.responses.permetric"
                          :name "sum(http.responses.permetric)"
                          :unit "1"
                          :labels {}
                          :data [{:timestamp bucket-ms :value 50.0}]}]}
               data))))))

;; ---------------------------------------------------------
;; Multi-Metric Query

(deftest metrics-query-multi-metric-test
  (testing "Query multiple metrics in one request"
    (let [bucket-time (-> (t/instant) (t/truncate :minutes))
          bucket-ms (.toEpochMilli bucket-time)
          time-ns (instant->time-ns bucket-time)
          end-ms (+ bucket-ms 60000)]

      ;; Ingest two different metrics (delta temporality)
      (h/export-metrics!
        {:service-name "multi-metric-service"
         :meter-name "test-meter"
         :metrics [(h/build-sum-metric
                     {:name "http.server.errors"
                      :unit "1"
                      :temporality :delta
                      :monotonic? true
                      :data-points [{:value 50.0 :time-ns time-ns}]})
                   (h/build-sum-metric
                     {:name "http.server.requests"
                      :unit "1"
                      :temporality :delta
                      :monotonic? true
                      :data-points [{:value 1000.0 :time-ns time-ns}]})]})

      (let [response (h/post-json "/api/query/metrics"
                                  {:time_range {:start bucket-ms :end end-ms}
                                   :bucket_ms 60000
                                   :metrics [{:id "A"
                                              :name "http.server.errors"
                                              :agg "sum"}
                                             {:id "B"
                                              :name "http.server.requests"
                                              :agg "sum"}]})
            data (get-in response [:body :data])]
        (is (= 200 (h/status response)))
        (is (= {:bucket_ms 60000
                :start_ms bucket-ms
                :end_ms end-ms
                :series [{:id "A"
                          :metric "http.server.errors"
                          :name "sum(http.server.errors)"
                          :unit "1"
                          :labels {}
                          :data [{:timestamp bucket-ms :value 50.0}]}
                         {:id "B"
                          :metric "http.server.requests"
                          :name "sum(http.server.requests)"
                          :unit "1"
                          :labels {}
                          :data [{:timestamp bucket-ms :value 1000.0}]}]}
               (update data :series (fn [s] (vec (sort-by :id s))))))))))

;; ---------------------------------------------------------
;; Complex Scenarios

(deftest metrics-query-multi-metric-with-group-by-test
  (testing "Query multiple metrics with group_by by service returns series for each metric/service"
    (let [bucket-time (-> (t/instant) (t/truncate :minutes))
          bucket-ms (.toEpochMilli bucket-time)
          time-ns (instant->time-ns bucket-time)
          end-ms (+ bucket-ms 60000)]

      ;; Ingest metrics from different services (delta temporality for sum)
      (h/export-metrics!
        {:service-name "complex-api"
         :meter-name "test-meter"
         :metrics [(h/build-sum-metric
                     {:name "requests.complex"
                      :unit "1"
                      :temporality :delta
                      :monotonic? true
                      :data-points [{:value 100.0 :time-ns time-ns}]})
                   (h/build-gauge-metric
                     {:name "latency.complex"
                      :unit "ms"
                      :data-points [{:value 50.0 :time-ns time-ns}]})]})
      (h/export-metrics!
        {:service-name "complex-web"
         :meter-name "test-meter"
         :metrics [(h/build-sum-metric
                     {:name "requests.complex"
                      :unit "1"
                      :temporality :delta
                      :monotonic? true
                      :data-points [{:value 200.0 :time-ns time-ns}]})
                   (h/build-gauge-metric
                     {:name "latency.complex"
                      :unit "ms"
                      :data-points [{:value 30.0 :time-ns time-ns}]})]})

      (let [response (h/post-json "/api/query/metrics"
                                  {:time_range {:start bucket-ms :end end-ms}
                                   :bucket_ms 60000
                                   :metrics [{:id "A"
                                              :name "requests.complex"
                                              :agg "sum"}
                                             {:id "B"
                                              :name "latency.complex"
                                              :agg "avg"}]
                                   :group_by ["service"]})
            data (get-in response [:body :data])]
        (is (= 200 (h/status response)))
        (is (= {:bucket_ms 60000
                :start_ms bucket-ms
                :end_ms end-ms
                :series [{:id "A"
                          :metric "requests.complex"
                          :name "sum(requests.complex)"
                          :unit "1"
                          :labels {:service "complex-api"}
                          :data [{:timestamp bucket-ms :value 100.0}]}
                         {:id "A"
                          :metric "requests.complex"
                          :name "sum(requests.complex)"
                          :unit "1"
                          :labels {:service "complex-web"}
                          :data [{:timestamp bucket-ms :value 200.0}]}
                         {:id "B"
                          :metric "latency.complex"
                          :name "avg(latency.complex)"
                          :unit "ms"
                          :labels {:service "complex-api"}
                          :data [{:timestamp bucket-ms :value 50.0}]}
                         {:id "B"
                          :metric "latency.complex"
                          :name "avg(latency.complex)"
                          :unit "ms"
                          :labels {:service "complex-web"}
                          :data [{:timestamp bucket-ms :value 30.0}]}]}
               (update data :series
                       (fn [s] (vec (sort-by (juxt :id #(get-in % [:labels :service])) s))))))))))

;; ---------------------------------------------------------
;; Histogram Metrics

(deftest metrics-query-histogram-aggregations-test
  (let [bucket-time (-> (t/instant) (t/truncate :minutes))
        bucket-ms (.toEpochMilli bucket-time)
        time-ns (instant->time-ns bucket-time)
        end-ms (+ bucket-ms 60000)
        ;; Helper to query with a specific aggregation
        query-agg (fn [agg]
                    (h/post-json "/api/query/metrics"
                                 {:time_range {:start bucket-ms :end end-ms}
                                  :bucket_ms 60000
                                  :metrics [{:id "A"
                                             :name "http.request.duration"
                                             :agg agg}]}))]

    ;; Single data ingestion with all histogram fields populated
    ;; count=100, sum=15.5, min=0.001, max=1.5
    (h/export-metrics!
      {:service-name "histogram-agg-service"
       :meter-name "test-meter"
       :metrics [(h/build-histogram-metric
                   {:name "http.request.duration"
                    :description "HTTP request duration"
                    :unit "s"
                    :temporality :delta
                    :boundaries [0.005 0.01 0.025 0.05 0.1 0.25 0.5 1.0]
                    :data-points [{:bucket-counts [10 20 30 25 10 3 1 0 1]
                                   :count 100
                                   :sum 15.5
                                   :min 0.001
                                   :max 1.5
                                   :time-ns time-ns}]})]})

    (testing "count aggregation returns hist.count"
      (let [data (get-in (query-agg "count") [:body :data])]
        (is (= 100 (get-in data [:series 0 :data 0 :value])))))

    (testing "sum aggregation returns hist.sum"
      (let [data (get-in (query-agg "sum") [:body :data])]
        (is (= 15.5 (get-in data [:series 0 :data 0 :value])))))

    (testing "avg aggregation returns hist.sum / hist.count"
      (let [data (get-in (query-agg "avg") [:body :data])]
        ;; avg = 15.5 / 100 = 0.155
        (is (= 0.155 (get-in data [:series 0 :data 0 :value])))))

    (testing "min aggregation returns hist.min"
      (let [data (get-in (query-agg "min") [:body :data])]
        (is (= 0.001 (get-in data [:series 0 :data 0 :value])))))

    (testing "max aggregation returns hist.max"
      (let [data (get-in (query-agg "max") [:body :data])]
        (is (= 1.5 (get-in data [:series 0 :data 0 :value])))))))

(deftest metrics-query-histogram-with-group-by-test
  (testing "Query histogram metric with group_by aggregates per service"
    (let [bucket-time (-> (t/instant) (t/truncate :minutes))
          bucket-ms (.toEpochMilli bucket-time)
          time-ns (instant->time-ns bucket-time)
          end-ms (+ bucket-ms 60000)]

      ;; Need separate exports for different services (service is a resource attribute)
      (h/export-metrics!
        {:service-name "histogram-grouped-api"
         :meter-name "test-meter"
         :metrics [(h/build-histogram-metric
                     {:name "db.query.duration.grouped"
                      :unit "s"
                      :temporality :delta
                      :boundaries [0.001 0.01 0.1]
                      :data-points [{:bucket-counts [100 200 50 25]
                                     :count 375
                                     :sum 18.5
                                     :time-ns time-ns}]})]})
      (h/export-metrics!
        {:service-name "histogram-grouped-web"
         :meter-name "test-meter"
         :metrics [(h/build-histogram-metric
                     {:name "db.query.duration.grouped"
                      :unit "s"
                      :temporality :delta
                      :boundaries [0.001 0.01 0.1]
                      :data-points [{:bucket-counts [50 100 25 10]
                                     :count 185
                                     :sum 9.2
                                     :time-ns time-ns}]})]})

      (let [response (h/post-json "/api/query/metrics"
                                  {:time_range {:start bucket-ms :end end-ms}
                                   :bucket_ms 60000
                                   :metrics [{:id "A"
                                              :name "db.query.duration.grouped"
                                              :agg "count"}]
                                   :group_by ["service"]})
            data (get-in response [:body :data])]
        (is (= 200 (h/status response)))
        (is (= {:bucket_ms 60000
                :start_ms bucket-ms
                :end_ms end-ms
                :series [{:id "A"
                          :metric "db.query.duration.grouped"
                          :name "count(db.query.duration.grouped)"
                          :unit "s"
                          :labels {:service "histogram-grouped-api"}
                          :data [{:timestamp bucket-ms :value 375}]}
                         {:id "A"
                          :metric "db.query.duration.grouped"
                          :name "count(db.query.duration.grouped)"
                          :unit "s"
                          :labels {:service "histogram-grouped-web"}
                          :data [{:timestamp bucket-ms :value 185}]}]}
               (update data :series
                       (fn [s] (vec (sort-by #(get-in % [:labels :service]) s))))))))))

(deftest metrics-query-mixed-histogram-gauge-test
  (testing "Query mixing histogram and gauge metrics in one request"
    (let [bucket-time (-> (t/instant) (t/truncate :minutes))
          bucket-ms (.toEpochMilli bucket-time)
          time-ns (instant->time-ns bucket-time)
          end-ms (+ bucket-ms 60000)]

      ;; Single export with both histogram and gauge metrics
      (h/export-metrics!
        {:service-name "mixed-metrics-service"
         :meter-name "test-meter"
         :metrics [(h/build-histogram-metric
                     {:name "request.latency.mixed"
                      :unit "s"
                      :temporality :delta
                      :boundaries [0.01 0.1 1.0]
                      :data-points [{:bucket-counts [100 200 50 25]
                                     :count 375
                                     :sum 45.5
                                     :time-ns time-ns}]})
                   (h/build-gauge-metric
                     {:name "active.connections.mixed"
                      :unit "1"
                      :data-points [{:value 42.0 :time-ns time-ns}]})]})

      (let [response (h/post-json "/api/query/metrics"
                                  {:time_range {:start bucket-ms :end end-ms}
                                   :bucket_ms 60000
                                   :metrics [{:id "A"
                                              :name "request.latency.mixed"
                                              :agg "avg"}
                                             {:id "B"
                                              :name "active.connections.mixed"
                                              :agg "avg"}]})
            data (get-in response [:body :data])
            ;; Histogram avg = 45.5 / 375 ≈ 0.1213
            latency-value (get-in (first (filter #(= "A" (:id %)) (:series data))) [:data 0 :value])
            connections-value (get-in (first (filter #(= "B" (:id %)) (:series data))) [:data 0 :value])]
        (is (= 200 (h/status response)))
        (is (= 2 (count (:series data))))
        ;; Histogram avg should be ~0.1213
        (is (> latency-value 0.121))
        (is (< latency-value 0.122))
        ;; Gauge avg should be 42.0
        (is (= 42.0 connections-value))))))

(deftest metrics-query-histogram-invalid-aggregation-test
  (testing "Query histogram with invalid aggregation returns 400"
    ;; Setup: create a histogram metric metadata (no data needed for validation)
    (metadata/upsert-metrics! (sqlite)
                              {"http.duration.invalid"
                               {:metric_type :histogram
                                :unit "s"
                                :attributes #{}}})

    ;; last is not valid for histogram metrics
    (let [response (h/post-json "/api/query/metrics"
                                {:time_range {:start 1702000000000
                                              :end 1702003600000}
                                 :metrics [{:id "A"
                                            :name "http.duration.invalid"
                                            :agg "last"}]})]
      (is (= 400 (h/status response)))
      (is (re-find #"not valid for histogram" (get-in response [:body :error]))))))

(deftest metrics-query-histogram-quantile-and-rate-test
  (let [bucket-time (-> (t/instant) (t/truncate :minutes))
        bucket-ms (.toEpochMilli bucket-time)
        time-ns (instant->time-ns bucket-time)
        end-ms (+ bucket-ms 60000)
        quantile-metric "http.latency.quantile"
        boundaries [10 20 30]]

    ;; Two services in the same time bucket. Counts merge element-wise:
    ;; [10 10 10 10] + [0 20 0 0] = [10 30 10 10], total 60.
    (h/export-metrics!
      {:service-name "quantile-merge-a"
       :meter-name "test-meter"
       :metrics [(h/build-histogram-metric
                   {:name quantile-metric
                    :unit "ms"
                    :temporality :delta
                    :boundaries boundaries
                    :data-points [{:bucket-counts [10 10 10 10]
                                   :count 40
                                   :sum 1000
                                   :min 1
                                   :max 40
                                   :time-ns time-ns
                                   :attributes {"instance" "a"}}]})]})
    (h/export-metrics!
      {:service-name "quantile-merge-b"
       :meter-name "test-meter"
       :metrics [(h/build-histogram-metric
                   {:name quantile-metric
                    :unit "ms"
                    :temporality :delta
                    :boundaries boundaries
                    :data-points [{:bucket-counts [0 20 0 0]
                                   :count 20
                                   :sum 300
                                   :min 11
                                   :max 19
                                   :time-ns time-ns
                                   :attributes {"instance" "b"}}]})]})

    (testing "p50 merges bucket counts across series in the same bucket"
      (let [response (h/post-json
                       "/api/query/metrics"
                       {:time_range {:start bucket-ms :end end-ms}
                        :bucket_ms 60000
                        :metrics [{:id "A" :name quantile-metric :agg "p50"}]})
            series (get-in response [:body :data :series])]
        (is (= 200 (h/status response)))
        (is (= 1 (count series)))
        (is (= "p50(http.latency.quantile)" (:name (first series))))
        (is (= "ms" (:unit (first series))))
        ;; target = 0.50 * 60 = 30 in bucket (10, 20] after 10 observations
        ;; value = 10 + 10 * (30 - 10) / 30
        (is (< (Math/abs (- (get-in (first series) [:data 0 :value])
                            16.666666666666668))
               1e-9))
        (is (= bucket-ms (get-in (first series) [:data 0 :timestamp])))))

    (testing "p90 and p99 clamp the open-ended last bucket to the highest boundary"
      (doseq [agg ["p90" "p99"]]
        (let [response (h/post-json
                         "/api/query/metrics"
                         {:time_range {:start bucket-ms :end end-ms}
                          :bucket_ms 60000
                          :metrics [{:id "A" :name quantile-metric :agg agg}]})
              value (get-in response [:body :data :series 0 :data 0 :value])]
          (is (= 200 (h/status response)))
          (is (= 30.0 value) (str agg " should clamp to the last boundary")))))

    (testing "group_by keeps each series separate before interpolation"
      (let [response (h/post-json
                       "/api/query/metrics"
                       {:time_range {:start bucket-ms :end end-ms}
                        :bucket_ms 60000
                        :metrics [{:id "A" :name quantile-metric :agg "p50"}]
                        :group_by ["service"]})
            values-by-service (into {}
                                    (map (fn [series]
                                           [(get-in series [:labels :service])
                                            (get-in series [:data 0 :value])]))
                                    (get-in response [:body :data :series]))]
        (is (= 200 (h/status response)))
        ;; a: target 20 in (10,20] -> 20.0; b: target 10 in (10,20] -> 15.0
        (is (= {"quantile-merge-a" 20.0
                "quantile-merge-b" 15.0}
               values-by-service))))

    (testing "having filters interpolated quantile buckets"
      (let [failing (h/post-json
                      "/api/query/metrics"
                      {:time_range {:start bucket-ms :end end-ms}
                       :bucket_ms 60000
                       :metrics [{:id "A" :name quantile-metric :agg "p50"}]
                       :having {:ref "A" :op ">" :value 20}})
            passing (h/post-json
                      "/api/query/metrics"
                      {:time_range {:start bucket-ms :end end-ms}
                       :bucket_ms 60000
                       :metrics [{:id "A" :name quantile-metric :agg "p50"}]
                       :having {:ref "A" :op "<" :value 20}})]
        (is (= 200 (h/status failing)))
        (is (empty? (get-in failing [:body :data :series])))
        (is (= 200 (h/status passing)))
        (is (= 1 (count (get-in passing [:body :data :series]))))))

    (testing "missing data and unknown metrics yield no quantile series"
      (let [empty-histogram (h/post-json
                              "/api/query/metrics"
                              {:time_range {:start bucket-ms :end end-ms}
                               :bucket_ms 60000
                               :metrics [{:id "A" :name quantile-metric :agg "p50"}]
                               :filter {:field "service" :op "=" :value "no-such-service"}})
            unknown-metric (h/post-json
                             "/api/query/metrics"
                             {:time_range {:start bucket-ms :end end-ms}
                              :bucket_ms 60000
                              :metrics [{:id "A" :name "never.emitted" :agg "p50"}]})]
        (is (= 200 (h/status empty-histogram)))
        (is (empty? (get-in empty-histogram [:body :data :series])))
        (is (= 200 (h/status unknown-metric)))
        (is (empty? (get-in unknown-metric [:body :data :series])))))

    (testing "quantile time series omit buckets with no observations"
      (let [gap-metric "http.latency.gap"
            gap-start (+ bucket-ms 60000)
            gap-end (+ gap-start 120000)]
        (h/export-metrics!
          {:service-name "gap-service"
           :meter-name "test-meter"
           :metrics [(h/build-histogram-metric
                       {:name gap-metric
                        :unit "ms"
                        :temporality :delta
                        :boundaries [10 20]
                        :data-points [{:bucket-counts [10 0 0]
                                       :count 10
                                       :sum 50
                                       :time-ns (+ time-ns (* 60000 1000000))}]})]})
        (let [response (h/post-json
                         "/api/query/metrics"
                         {:time_range {:start gap-start :end gap-end}
                          :bucket_ms 60000
                          :metrics [{:id "A" :name gap-metric :agg "p50"}]})
              points (get-in response [:body :data :series 0 :data])]
          (is (= 200 (h/status response)))
          ;; Only the first of two buckets has data; the empty bucket is omitted.
          (is (= 1 (count points)))
          (is (= gap-start (:timestamp (first points))))
          (is (= 5.0 (:value (first points)))))))

    (testing "histogram rate sums observation counts and divides by bucket seconds"
      (let [rate-metric "http.latency.histogram.rate"]
        (doseq [service ["rate-service-a" "rate-service-b"]]
          (h/export-metrics!
            {:service-name service
             :meter-name "test-meter"
             :metrics [(h/build-histogram-metric
                         {:name rate-metric
                          :unit "ms"
                          :temporality :delta
                          :boundaries [1 2]
                          :data-points [{:bucket-counts [0 60 0]
                                         :count 60
                                         :sum 60
                                         :time-ns time-ns}]})]}))
        (let [response (h/post-json
                         "/api/query/metrics"
                         {:time_range {:start bucket-ms :end end-ms}
                          :bucket_ms 60000
                          :metrics [{:id "A" :name rate-metric :agg "rate"}]
                          :formulas [{:id "F1" :expr "A * 1"}]})
              grouped (h/post-json
                        "/api/query/metrics"
                        {:time_range {:start bucket-ms :end end-ms}
                         :bucket_ms 60000
                         :metrics [{:id "A" :name rate-metric :agg "rate"}]
                         :group_by ["service"]})
              series (get-in response [:body :data :series])
              a-series (first (filter #(= "A" (:id %)) series))
              f1-series (first (filter #(= "F1" (:id %)) series))]
          (is (= 200 (h/status response)))
          ;; 120 observations across both services / 60 second bucket = 2/s
          (is (= 2.0 (get-in a-series [:data 0 :value])))
          (is (= "1/s" (:unit a-series)))
          ;; Formula unit inference uses the corrected per-second unit
          (is (= "1/s" (:unit f1-series)))
          (is (= #{"rate-service-a" "rate-service-b"}
                 (set (map #(get-in % [:labels :service])
                           (get-in grouped [:body :data :series])))))
          (is (every? #(= 1.0 (get-in % [:data 0 :value]))
                      (get-in grouped [:body :data :series])))
          (is (every? #(= "1/s" (:unit %))
                      (get-in grouped [:body :data :series]))))))))

(deftest metrics-query-fractional-bucket-ms-test
  (let [bucket-time (-> (t/instant) (t/truncate :minutes))
        bucket-ms (.toEpochMilli bucket-time)
        time-ns (instant->time-ns bucket-time)
        subsecond-metric "http.requests.subsecond.rate"
        fractional-metric "http.requests.fractional.rate"
        bucket-500-start bucket-ms
        bucket-1500-start bucket-ms]

    (testing "500 ms buckets work for rate queries"
      (h/export-metrics!
        {:service-name "subsecond-service"
         :meter-name "test-meter"
         :metrics [(h/build-sum-metric
                     {:name subsecond-metric
                      :unit "1"
                      :temporality :delta
                      :monotonic? true
                      :data-points [{:value 10.0
                                     :time-ns (+ time-ns (* 100 1000000))}]})]})
      (let [response (h/post-json
                       "/api/query/metrics"
                       {:time_range {:start bucket-500-start
                                     :end (+ bucket-500-start 1000)}
                        :bucket_ms 500
                        :metrics [{:id "A" :name subsecond-metric :agg "rate"}]})
            data (get-in response [:body :data])]
        (is (= 200 (h/status response)))
        (is (= 500 (:bucket_ms data)))
        (is (= bucket-500-start (:start_ms data)))
        ;; Sub-second buckets clamp the rate divisor to the 1-second minimum.
        (is (= [{:timestamp bucket-500-start :value 10.0}]
               (get-in data [:series 0 :data])))))

    (testing "1500 ms buckets align at 1.5s and rate uses the 1.5s width"
      (doseq [[offset-ms value] [[600 30.0]
                                 [2100 15.0]]]
        (h/export-metrics!
          {:service-name "fractional-service"
           :meter-name "test-meter"
           :metrics [(h/build-sum-metric
                       {:name fractional-metric
                        :unit "1"
                        :temporality :delta
                        :monotonic? true
                        :data-points [{:value value
                                       :time-ns (+ time-ns (* offset-ms 1000000))}]})]}))
      (let [response (h/post-json
                       "/api/query/metrics"
                       {:time_range {:start bucket-1500-start
                                     :end (+ bucket-1500-start 3000)}
                        :bucket_ms 1500
                        :metrics [{:id "A" :name fractional-metric :agg "rate"}]})
            data (get-in response [:body :data])]
        (is (= 200 (h/status response)))
        (is (= 1500 (:bucket_ms data)))
        (is (= [{:timestamp bucket-1500-start :value 20.0}
                {:timestamp (+ bucket-1500-start 1500) :value 10.0}]
               (get-in data [:series 0 :data])))))

    (testing "700 ms buckets align with start_ms using the Unix epoch origin"
      (let [now-ms (System/currentTimeMillis)
            start-ms (- now-ms (mod now-ms 700))
            metric-name "http.requests.700ms.avg"]
        (h/export-metrics!
          {:service-name "700ms-service"
           :meter-name "test-meter"
           :metrics [(h/build-gauge-metric
                       {:name metric-name
                        :unit "1"
                        :data-points [{:value 42.0
                                       :time-ns (* (+ start-ms 100) 1000000)}
                                      {:value 43.0
                                       :time-ns (* (+ start-ms 800) 1000000)}]})]})
        (let [response (h/post-json
                         "/api/query/metrics"
                         {:time_range {:start start-ms
                                       :end (+ start-ms 1400)}
                          :bucket_ms 700
                          :metrics [{:id "A" :name metric-name :agg "avg"}]})
              data (get-in response [:body :data])
              points (get-in data [:series 0 :data])]
          (is (= 200 (h/status response)))
          (is (= 700 (:bucket_ms data)))
          (is (= start-ms (:start_ms data)))
          (is (= [{:timestamp start-ms :value 42.0}
                  {:timestamp (+ start-ms 700) :value 43.0}]
                 points))
          (is (every? #(zero? (mod (- (:timestamp %) (:start_ms data))
                                   (:bucket_ms data)))
                      points)))))))

;; ---------------------------------------------------------
;; Having (Post-Aggregation Filtering)

(deftest metrics-query-having-validation-test
  (testing "POST /api/query/metrics returns 400 when having ref doesn't match any metric"
    (let [response (h/post-json "/api/query/metrics"
                                {:time_range {:start 1702000000000
                                              :end 1702003600000}
                                 :metrics [{:id "A" :name "cpu.utilization" :agg "avg"}]
                                 :having {:ref "B" :op ">" :value 80}})]
      (is (= 400 (h/status response)))))

  (testing "POST /api/query/metrics accepts valid having clause"
    (let [response (h/post-json "/api/query/metrics"
                                {:time_range {:start 1702000000000
                                              :end 1702003600000}
                                 :metrics [{:id "A" :name "cpu.utilization" :agg "avg"}]
                                 :having {:ref "A" :op ">" :value 80}})]
      ;; Should return 200 (query succeeds, though with empty data since metric doesn't exist)
      (is (= 200 (h/status response)))))

  (testing "POST /api/query/metrics having filters time buckets"
    (let [bucket-1-time (-> (t/instant) (t/truncate :minutes))
          bucket-2-time (t/>> bucket-1-time (t/of-minutes 1))
          bucket-1-ms (.toEpochMilli bucket-1-time)
          time-ns-1 (instant->time-ns bucket-1-time)
          time-ns-2 (instant->time-ns bucket-2-time)
          end-ms (+ (.toEpochMilli bucket-2-time) 60000)]

      ;; Bucket 1: value 90 (should pass having > 80)
      (h/export-metrics!
        {:service-name "having-test-service"
         :meter-name "test-meter"
         :metrics [(h/build-gauge-metric
                     {:name "cpu.having.test"
                      :unit "%"
                      :data-points [{:value 90.0 :time-ns time-ns-1}]})]})

      ;; Bucket 2: value 50 (should NOT pass having > 80)
      (h/export-metrics!
        {:service-name "having-test-service"
         :meter-name "test-meter"
         :metrics [(h/build-gauge-metric
                     {:name "cpu.having.test"
                      :unit "%"
                      :data-points [{:value 50.0 :time-ns time-ns-2}]})]})

      (let [response (h/post-json "/api/query/metrics"
                                  {:time_range {:start bucket-1-ms :end end-ms}
                                   :metrics [{:id "A"
                                              :name "cpu.having.test"
                                              :agg "avg"}]
                                   :having {:ref "A" :op ">" :value 80}
                                   :bucket_ms 60000})
            data (get-in response [:body :data])
            series (:series data)]
        (is (= 200 (h/status response)))
        ;; Should have one series for metric A
        (is (= 1 (count series)))
        ;; Only the bucket with value > 80 should be present
        (let [data-points (:data (first series))]
          (is (= 1 (count data-points)))
          (is (= 90.0 (:value (first data-points)))))))))

;; ---------------------------------------------------------
;; Formulas

(deftest metrics-query-formula-test
  (testing "POST /api/query/metrics returns formula series alongside source series"
    (let [bucket-time (-> (t/instant) (t/truncate :minutes))
          bucket-ms (.toEpochMilli bucket-time)
          time-ns (instant->time-ns bucket-time)
          end-ms (+ bucket-ms 60000)]

      ;; Ingest two gauge metrics at the same bucket
      (h/export-metrics!
        {:service-name "formula-test-service"
         :meter-name "test-meter"
         :metrics [(h/build-gauge-metric
                     {:name "test.mem.free"
                      :unit "By"
                      :data-points [{:value 900.0 :time-ns time-ns}]})
                   (h/build-gauge-metric
                     {:name "test.mem.total"
                      :unit "By"
                      :data-points [{:value 1000.0 :time-ns time-ns}]})]})

      (let [response (h/post-json "/api/query/metrics"
                                  {:time_range {:start bucket-ms :end end-ms}
                                   :bucket_ms 60000
                                   :metrics [{:id "A" :name "test.mem.free" :agg "last"}
                                             {:id "B" :name "test.mem.total" :agg "last"}]
                                   :formulas [{:id "F1"
                                               :expr "A / B * 100"
                                               :name "free mem %"
                                               :unit "%"}
                                              {:id "F2"
                                               :expr "A - B"
                                               :name "mem diff"}]})
            series (get-in response [:body :data :series])
            ids (set (map :id series))
            f1 (first (filter #(= "F1" (:id %)) series))
            f2 (first (filter #(= "F2" (:id %)) series))]
        (is (= 200 (h/status response)))
        ;; Source series A and B preserved, plus formulas F1 and F2
        (is (= #{"A" "B" "F1" "F2"} ids))
        (is (some? f1))
        (is (= "F1: free mem %" (:name f1)))
        (is (= "A / B * 100" (:formula f1)))
        (is (nil? (:metric f1)))
        ;; A=900, B=1000 -> A/B*100 = 90.0
        (let [point (-> f1 :data first)]
          (is (some? point))
          (is (<= 89.9 (:value point) 90.1)))
        ;; Explicit unit on the series itself
        (is (= "%" (:unit f1)))
        ;; F2 has no explicit unit — inferred from operands (both "By")
        (is (some? f2))
        (is (= "By" (:unit f2))))))

  (testing "POST /api/query/metrics with no matching label combos returns no formula series"
    ;; Request a formula but ingest only one of the two referenced metrics.
    ;; This is a sanity check that the endpoint doesn't crash; no F1 series expected.
    (let [bucket-time (-> (t/instant) (t/truncate :minutes))
          bucket-ms (.toEpochMilli bucket-time)
          time-ns (instant->time-ns bucket-time)
          end-ms (+ bucket-ms 60000)]
      (h/export-metrics!
        {:service-name "formula-test-service-2"
         :meter-name "test-meter"
         :metrics [(h/build-gauge-metric
                     {:name "test.solo.metric"
                      :unit "%"
                      :data-points [{:value 50.0 :time-ns time-ns}]})]})
      (let [response (h/post-json "/api/query/metrics"
                                  {:time_range {:start bucket-ms :end end-ms}
                                   :bucket_ms 60000
                                   :metrics [{:id "A" :name "test.solo.metric" :agg "last"}
                                             {:id "B" :name "test.absent.metric" :agg "last"}]
                                   :formulas [{:id "F1" :expr "A / B"}]})
            series (get-in response [:body :data :series])
            f1-series (filter #(= "F1" (:id %)) series)]
        (is (= 200 (h/status response)))
        ;; A series present, B series empty/absent, F1 not emitted
        (is (empty? f1-series))))))

(deftest metrics-query-having-on-formula-test
  (testing "POST /api/query/metrics returns 400 when having references undeclared formula id"
    (let [response (h/post-json "/api/query/metrics"
                                {:time_range {:start 1702000000000
                                              :end 1702003600000}
                                 :metrics [{:id "A" :name "cpu.utilization" :agg "avg"}]
                                 :having {:ref "F1" :op ">" :value 50}})]
      (is (= 400 (h/status response)))))

  (testing "POST /api/query/metrics accepts having referencing a declared formula id"
    (let [response (h/post-json "/api/query/metrics"
                                {:time_range {:start 1702000000000
                                              :end 1702003600000}
                                 :metrics [{:id "A" :name "mem.free" :agg "last"}
                                           {:id "B" :name "mem.total" :agg "last"}]
                                 :formulas [{:id "F1" :expr "A / B * 100"}]
                                 :having {:ref "F1" :op ">" :value 50}})]
      (is (= 200 (h/status response)))))

  (testing "POST /api/query/metrics having on F1 filters formula buckets while preserving source series"
    (let [bucket-1-time (-> (t/instant) (t/truncate :minutes))
          bucket-2-time (t/>> bucket-1-time (t/of-minutes 1))
          bucket-1-ms (.toEpochMilli bucket-1-time)
          time-ns-1 (instant->time-ns bucket-1-time)
          time-ns-2 (instant->time-ns bucket-2-time)
          end-ms (+ (.toEpochMilli bucket-2-time) 60000)]

      ;; Bucket 1: free=900, total=1000 -> F1 = 90 (passes > 50)
      (h/export-metrics!
        {:service-name "having-formula-svc"
         :meter-name "test-meter"
         :metrics [(h/build-gauge-metric
                     {:name "having.formula.free"
                      :unit "By"
                      :data-points [{:value 900.0 :time-ns time-ns-1}]})
                   (h/build-gauge-metric
                     {:name "having.formula.total"
                      :unit "By"
                      :data-points [{:value 1000.0 :time-ns time-ns-1}]})]})

      ;; Bucket 2: free=100, total=1000 -> F1 = 10 (fails > 50)
      (h/export-metrics!
        {:service-name "having-formula-svc"
         :meter-name "test-meter"
         :metrics [(h/build-gauge-metric
                     {:name "having.formula.free"
                      :unit "By"
                      :data-points [{:value 100.0 :time-ns time-ns-2}]})
                   (h/build-gauge-metric
                     {:name "having.formula.total"
                      :unit "By"
                      :data-points [{:value 1000.0 :time-ns time-ns-2}]})]})

      (let [response (h/post-json "/api/query/metrics"
                                  {:time_range {:start bucket-1-ms :end end-ms}
                                   :bucket_ms 60000
                                   :metrics [{:id "A" :name "having.formula.free" :agg "last"}
                                             {:id "B" :name "having.formula.total" :agg "last"}]
                                   :formulas [{:id "F1" :expr "A / B * 100"}]
                                   :having {:ref "F1" :op ">" :value 50}})
            series (get-in response [:body :data :series])
            by-id (group-by :id series)]
        (is (= 200 (h/status response)))
        ;; Source series A and B are unaffected by having on F1 — both buckets present
        (is (= 2 (count (-> by-id (get "A") first :data))))
        (is (= 2 (count (-> by-id (get "B") first :data))))
        ;; Formula F1 has only bucket 1 (value 90 > 50), bucket 2 (value 10) dropped
        (let [f1 (-> by-id (get "F1") first)
              points (:data f1)]
          (is (some? f1))
          (is (= 1 (count points)))
          (is (<= 89.9 (-> points first :value) 90.1))))))

  (testing "POST /api/query/metrics having on F1 can drop the formula series entirely"
    (let [bucket-time (-> (t/instant) (t/truncate :minutes))
          bucket-ms (.toEpochMilli bucket-time)
          time-ns (instant->time-ns bucket-time)
          end-ms (+ bucket-ms 60000)]

      (h/export-metrics!
        {:service-name "having-formula-drop-svc"
         :meter-name "test-meter"
         :metrics [(h/build-gauge-metric
                     {:name "having.formula.drop.free"
                      :unit "By"
                      :data-points [{:value 100.0 :time-ns time-ns}]})
                   (h/build-gauge-metric
                     {:name "having.formula.drop.total"
                      :unit "By"
                      :data-points [{:value 1000.0 :time-ns time-ns}]})]})

      (let [response (h/post-json "/api/query/metrics"
                                  {:time_range {:start bucket-ms :end end-ms}
                                   :bucket_ms 60000
                                   :metrics [{:id "A" :name "having.formula.drop.free" :agg "last"}
                                             {:id "B" :name "having.formula.drop.total" :agg "last"}]
                                   :formulas [{:id "F1" :expr "A / B * 100"}]
                                   :having {:ref "F1" :op ">" :value 50}})
            series (get-in response [:body :data :series])
            f1-series (filter #(= "F1" (:id %)) series)]
        (is (= 200 (h/status response)))
        ;; F1 = 10, fails > 50 -> formula series dropped, but source series A and B remain
        (is (empty? f1-series))
        (is (= #{"A" "B"} (set (map :id series))))))))
