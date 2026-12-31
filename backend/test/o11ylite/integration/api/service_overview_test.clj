;; ---------------------------------------------------------
;; o11ylite.integration.api.service-overview-test
;;
;; Integration tests for GET /api/services/:service/overview.
;; Covers OBI real fixture metrics/traces, 5xx classification, missing
;; route/status attributes, and all coverage states.
;; ---------------------------------------------------------

(ns o11ylite.integration.api.service-overview-test
  (:require
    [clojure.java.io :as io]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [o11ylite.store.services :as services]
    [o11ylite.test-helpers :as h]
    [o11ylite.test-helpers.http :as http]))

(use-fixtures :each (h/with-partial-system
                      [:server/web :server/otel-grpc]
                      {:router/routes {:scheduler-registry nil
                                       :scheduler-executor nil}}))

;; ---------------------------------------------------------
;; Helpers

(def ^:private fixture-start 1798532640000)
(def ^:private fixture-end (+ fixture-start 60000)) ; 60 seconds

(defn- -url
  [service params]
  (let [query (str/join "&"
                        (map (fn [[k v]]
                               (str (name k) "=" (java.net.URLEncoder/encode (str v) "UTF-8")))
                             params))]
    (str "/api/services/" (java.net.URLEncoder/encode service "UTF-8")
         "/overview?" query)))

(defn- -overview
  ([service] (-overview service fixture-start fixture-end {}))
  ([service start end extra]
   (h/get-json (-url service (merge {:start start :end end} extra)))))

(defn- -fixture-file
  [name]
  (or (io/resource (str "o11ylite/fixtures/obi-kubernetes/" name))
      (io/file "test/o11ylite/fixtures/obi-kubernetes/" name)))

(defn- -post-fixture-lines!
  [path lines]
  (doseq [line lines]
    (let [response (http/post path
                              {:headers {"Content-Type" "application/json"}
                               :body line})]
      (is (= 200 (:status response))))))

(defn- -export-histogram!
  [service data-points]
  (h/export-metrics!
    {:service-name service
     :meter-name "test-meter"
     :metrics [(h/build-histogram-metric
                 {:name "http.server.request.duration"
                  :description "HTTP server request duration"
                  :unit "ms"
                  :temporality :delta
                  :boundaries [10 20 30]
                  :data-points (mapv #(-> %
                                          (dissoc :time-ms)
                                          (assoc :time-ns
                                                 (* (long (or (:time-ms %)
                                                              (+ fixture-start 1000)))
                                                    1000000)))
                                     data-points)})]}))

(defn- -find-operation
  [operations method route]
  (first (filter #(and (= method (:http_method %))
                       (= route (:http_route %)))
                 operations)))

(defn- -approx?
  [expected actual]
  (and (number? actual)
       (< (Math/abs (- (double expected) (double actual))) 1e-9)))

;; ---------------------------------------------------------
;; Tests

(deftest service-overview-obi-fixture-test
  (testing "overview derives RED signals and endpoints from OBI fixture"
    (-post-fixture-lines! "/v1/metrics"
                          (str/split-lines (slurp (-fixture-file "metrics.jsonl"))))
    (-post-fixture-lines! "/v1/traces"
                          (str/split-lines (slurp (-fixture-file "traces.jsonl"))))

    (let [response (-overview "edge" fixture-start fixture-end {:bucket_ms 60000})
          body (:body response)]
      (is (= 200 (h/status response)))
      (is (= "edge" (:service body)))
      (is (= {:start_ms fixture-start :end_ms fixture-end :bucket_ms 60000}
             (:window body)))
      (is (= "metrics" (get-in body [:provenance :source])))
      (is (= ["http"] (get-in body [:provenance :protocols])))
      (is (= ["http.server.request.duration"] (get-in body [:provenance :metrics])))
      (is (= "complete" (get-in body [:provenance :sampling])))
      (is (false? (get-in body [:provenance :approximate])))
      (is (= "s" (get-in body [:provenance :latency_unit])))
      (is (= ["s"] (get-in body [:provenance :source_latency_units])))

      (testing "RED definitions explain what is included and excluded"
        (is (= "Request rate" (get-in body [:definitions :request :name])))
        (is (= "Error rate" (get-in body [:definitions :error :name])))
        (is (true? (get-in body [:definitions :error :client_errors_excluded])))
        (is (false? (get-in body [:definitions :error :application_errors_included])))
        (is (= "s" (get-in body [:definitions :latency :unit]))))

      (testing "coverage reflects present metrics/traces and missing logs"
        (let [coverage (:coverage body)]
          (is (= "ok" (:status coverage)))
          (is (= "metrics" (:source coverage)))
          (is (true? (:traces coverage)))
          (is (false? (:logs coverage)))
          (is (= "complete" (:operation_attrs coverage)))
          (is (= "complete" (:error_status coverage)))
          (is (number? (:last_activity_at coverage)))
          (is (some #{"missing_logs"} (:issues coverage)))
          (is (not-any? #{"missing_operation_attrs"} (:issues coverage)))))

      (testing "summary counts all requests and errors"
        (let [summary (:summary body)]
          (is (= 87 (:requests summary)))
          (is (< (Math/abs (- (:request_rate summary) 1.45)) 1e-9))
          (is (= 0 (:error_count summary)))
          (is (= 0.0 (:error_rate summary)))
          (is (= 0 (:client_error_count summary)))
          (is (= 0.0 (:client_error_rate summary)))
          (is (= "s" (:latency_unit summary)))
          (is (-approx? 0.0025 (:latency_p50 summary)))
          (is (-approx? 0.0045 (:latency_p90 summary)))
          (is (-approx? 0.00495 (:latency_p99 summary)))))

      (testing "series collapses into the single 60s bucket"
        (let [series (:series body)]
          (is (= 1 (count series)))
          (is (= fixture-start (:timestamp (first series))))
          (is (= 87 (:requests (first series))))
          (is (< (Math/abs (- (:request_rate (first series)) 1.45)) 1e-9))
          (is (= 0 (:error_count (first series))))
          (is (= 0.0 (:error_rate (first series))))
          (is (-approx? 0.0025 (:latency_p50 (first series))))))

      (testing "operations group by method + route"
        (let [operations (:operations body)]
          (is (= 3 (count operations)))
          (doseq [route ["/" "/api/items" "/api/users/*"]]
            (let [operation (-find-operation operations "GET" route)]
              (is (some? operation) (str "missing operation " route))
              (is (= "http" (:protocol operation)))
              (is (= (str "GET " route) (:operation operation)))
              (is (= 29 (:requests operation)))
              (is (= 0 (:error_count operation)))
              (is (= 0.0 (:error_rate operation)))
              (is (-approx? 0.0025 (:latency_p50 operation)))))))

      (testing "latest trace is available for drilldown"
        (is (string? (get-in body [:latest_trace :trace_id])))
        (is (not (str/blank? (get-in body [:latest_trace :trace_id]))))
        (is (number? (get-in body [:latest_trace :timestamp]))))

      (testing "deprecated compatibility aliases remain until the UI migrates"
        (is (= {:name "http.server.request.duration" :unit "s"}
               (:metric body)))
        (is (= 0 (get-in body [:summary :error_5xx_count])))
        (is (= 0.0 (get-in body [:summary :error_5xx_ratio])))
        (is (= 0 (:error_5xx_count (first (:series body)))))
        (is (= 0.0 (:error_5xx_ratio (first (:endpoints body)))))
        (is (true? (get-in body [:coverage :server_metric])))
        (is (= "complete" (get-in body [:coverage :route_attrs])))
        (is (= "complete" (get-in body [:coverage :status_codes])))))))

(deftest service-overview-custom-metrics-test
  (testing "error classification, unit conversion, and attribute coverage"
    (-export-histogram!
      "orders-api"
      [{:bucket-counts [1 2 0 0] :count 3 :sum 30
        :attributes {"http.request.method" "GET"
                     "http.route" "/orders"
                     "http.response.status_code" "200"}}
       {:bucket-counts [0 0 4 1] :count 5 :sum 130
        :attributes {"http.request.method" "GET"
                     "http.route" "/orders"
                     "http.response.status_code" "500"}}
       {:bucket-counts [2 0 0 0] :count 2 :sum 10
        :attributes {"http.request.method" "POST"
                     "http.route" "/orders"
                     "http.response.status_code" "404"}}
       {:bucket-counts [0 1 0 0] :count 1 :sum 15
        :attributes {"http.response.status_code" "503"}}])
    (h/export-metrics!
      {:service-name "orders-api"
       :meter-name "test-meter"
       :metrics [(h/build-gauge-metric
                   {:name "orders.gauge"
                    :unit "1"
                    :data-points [{:value 1.0
                                   :time-ns (* (+ fixture-start 40000) 1000000)}]})]})

    (let [response (-overview "orders-api" fixture-start fixture-end {:bucket_ms 60000})
          body (:body response)
          summary (:summary body)
          operations (:operations body)]
      (is (= 200 (h/status response)))
      (is (= "ok" (get-in body [:coverage :status])))

      (testing "4xx is classified as a client error, excluded from error rate"
        (is (= 11 (:requests summary)))
        (is (= 6 (:error_count summary)))
        (is (< (Math/abs (- (:error_rate summary) (/ 6.0 11.0))) 1e-9))
        (is (= 2 (:client_error_count summary)))
        (is (< (Math/abs (- (:client_error_rate summary) (/ 2.0 11.0))) 1e-9))
        (is (= 6 (:error_count (first (:series body)))))
        (is (= 2 (:client_error_count (first (:series body))))))

      (testing "millisecond histogram units are normalized to seconds"
        (is (= "s" (:latency_unit summary)))
        (is (= ["ms"] (get-in body [:provenance :source_latency_units]))))

      (testing "missing route/method attrs yield a partial coverage warning"
        (is (= "partial" (get-in body [:coverage :operation_attrs])))
        (is (some #{"missing_operation_attrs"} (get-in body [:coverage :issues]))))

      (testing "last activity includes non-server metrics"
        (is (= (+ fixture-start 40000)
               (get-in body [:coverage :last_activity_at]))))

      (testing "operation summary reports errors and quantiles per group"
        (let [get-orders (-find-operation operations "GET" "/orders")
              post-orders (-find-operation operations "POST" "/orders")
              unknown (-find-operation operations nil nil)]
          (is (= 8 (:requests get-orders)))
          (is (= "GET /orders" (:operation get-orders)))
          (is (= 5 (:error_count get-orders)))
          (is (< (Math/abs (- (:error_rate get-orders) (/ 5.0 8.0))) 1e-9))
          (is (= 0 (:client_error_count get-orders)))
          (is (-approx? 0.0225 (:latency_p50 get-orders)))
          (is (-approx? 0.03 (:latency_p90 get-orders)))
          (is (-approx? 0.03 (:latency_p99 get-orders)))

          (is (= 2 (:requests post-orders)))
          (is (= 0 (:error_count post-orders)))
          (is (= 0.0 (:error_rate post-orders)))
          (is (= 2 (:client_error_count post-orders)))
          (is (= 1.0 (:client_error_rate post-orders)))
          (is (-approx? 0.005 (:latency_p50 post-orders)))

          (is (= 1 (:requests unknown)))
          (is (= 1 (:error_count unknown)))
          (is (= 1.0 (:error_rate unknown)))
          (is (nil? (:operation unknown)))
          (is (nil? (:http_method unknown)))
          (is (nil? (:http_route unknown))))))

    (testing "all-missing route attrs report missing"
      (-export-histogram!
        "no-route-service"
        [{:bucket-counts [1 0 0 0] :count 1 :sum 5
          :attributes {"http.response.status_code" "200"}}])
      (let [body (:body (-overview "no-route-service"
                                   fixture-start fixture-end {:bucket_ms 60000}))]
        (is (= "missing" (get-in body [:coverage :operation_attrs])))
        (let [operation (first (:operations body))]
          (is (= 1 (:requests operation)))
          (is (nil? (:operation operation)))
          (is (nil? (:http_method operation)))
          (is (nil? (:http_route operation))))))

    (testing "missing status code attrs never fabricate zero errors"
      (-export-histogram!
        "no-status-service"
        [{:bucket-counts [1 0 0 0] :count 1 :sum 5
          :attributes {"http.request.method" "GET"
                       "http.route" "/ping"}}])
      (let [response (-overview "no-status-service"
                                fixture-start fixture-end {:bucket_ms 60000})
            body (:body response)
            summary (:summary body)
            operation (first (:operations body))]
        (is (= 200 (h/status response)))
        (is (= "missing" (get-in body [:coverage :error_status])))
        (is (some #{"missing_error_status"} (get-in body [:coverage :issues])))
        (is (= 1 (:requests summary)))
        (is (nil? (:error_count summary)))
        (is (nil? (:error_rate summary)))
        (is (nil? (:client_error_count summary)))
        (is (nil? (:client_error_rate summary)))
        (is (nil? (:error_count operation)))
        (is (nil? (:error_rate operation)))
        (is (nil? (:client_error_count operation)))
        (is (nil? (:client_error_rate operation))))))

  (testing "whitespace-only and padded attributes are trimmed consistently"
    (-export-histogram!
      "whitespace-attrs-service"
      [{:bucket-counts [1 0 0 0] :count 1 :sum 5
        :attributes {"http.request.method" " "
                     "http.route" " \t "
                     "http.response.status_code" " "}}
       {:bucket-counts [0 1 0 0] :count 1 :sum 15
        :attributes {"http.request.method" " GET "
                     "http.route" " /padded "
                     "http.response.status_code" " 500 "}}])
    (let [body (:body (-overview "whitespace-attrs-service"
                                 fixture-start fixture-end {:bucket_ms 60000}))
          operations (:operations body)
          unknown (-find-operation operations nil nil)
          padded (-find-operation operations "GET" "/padded")]
      (is (= "partial" (get-in body [:coverage :operation_attrs])))
      (is (= "partial" (get-in body [:coverage :error_status])))
      (is (= 2 (get-in body [:summary :requests])))
      (is (nil? (get-in body [:summary :error_count])))
      (is (nil? (get-in body [:summary :error_rate])))
      (is (nil? (:error_count unknown)))
      (is (nil? (:error_rate unknown)))
      (is (some? padded))
      (is (= 1 (:requests padded)))
      (is (= 1 (:error_count padded)))
      (is (= 1.0 (:error_rate padded)))
      (is (= 0 (:client_error_count padded)))
      (is (= 0.0 (:client_error_rate padded)))
      (is (nil? (:operation unknown)))
      (is (nil? (:http_method unknown)))
      (is (nil? (:http_route unknown)))))

  (testing "series bucket rates clip bucket duration to the requested window"
    (doseq [[offset count] [[26000 5] [40000 30] [80000 25]]]
      (-export-histogram!
        "unaligned-window-service"
        [{:time-ms (+ fixture-start offset)
          :bucket-counts [count 0 0 0] :count count :sum (* count 5)
          :attributes {"http.request.method" "GET"
                       "http.route" "/a"
                       "http.response.status_code" "200"}}]))
    (let [start (+ fixture-start 25000)
          end (+ fixture-start 85000)
          body (:body (-overview "unaligned-window-service"
                                 start end {:bucket_ms 30000}))]
      (is (= 60 (get-in body [:summary :requests])))
      (is (< (Math/abs (- 1.0 (get-in body [:summary :request_rate]))) 1e-9))
      (is (= 3 (count (:series body))))
      (is (every? #(< (Math/abs (- 1.0 (:request_rate %))) 1e-9)
                  (:series body)))))

  (testing "idle zero-request histograms derive coverage from row attribute presence"
    (-export-histogram!
      "idle-populated-service"
      [{:bucket-counts [0 0 0 0] :count 0 :sum 0
        :attributes {"http.request.method" "GET"
                     "http.route" "/idle"
                     "http.response.status_code" "200"}}])
    (let [body (:body (-overview "idle-populated-service"
                                 fixture-start fixture-end {:bucket_ms 60000}))
          issues (set (get-in body [:coverage :issues]))]
      (is (= "ok" (get-in body [:coverage :status])))
      (is (= 0 (get-in body [:summary :requests])))
      (is (nil? (get-in body [:summary :error_count])))
      (is (nil? (get-in body [:summary :error_rate])))
      (is (= "complete" (get-in body [:coverage :operation_attrs])))
      (is (= "complete" (get-in body [:coverage :error_status])))
      (is (not (contains? issues "missing_operation_attrs")))
      (is (not (contains? issues "missing_error_status"))))

    (-export-histogram!
      "idle-absent-service"
      [{:bucket-counts [0 0 0 0] :count 0 :sum 0
        :attributes {"custom.attr" "x"}}])
    (let [body (:body (-overview "idle-absent-service"
                                 fixture-start fixture-end {:bucket_ms 60000}))
          issues (set (get-in body [:coverage :issues]))]
      (is (= "ok" (get-in body [:coverage :status])))
      (is (= "missing" (get-in body [:coverage :operation_attrs])))
      (is (= "missing" (get-in body [:coverage :error_status])))
      (is (contains? issues "missing_operation_attrs"))
      (is (contains? issues "missing_error_status"))))

  (testing "missing server metric with traces/logs present"
    (h/export-traces!
      {:service-name "traces-only-service"
       :tracer-name "test"
       :spans [{:trace-id "00000000000000000000000000000001"
                :span-id "0000000000000001"
                :name "GET /x"
                :kind :server
                :start-time-ns (* (+ fixture-start 1000) 1000000)
                :end-time-ns (* (+ fixture-start 1100) 1000000)
                :attributes {"http.request.method" "GET"
                             "http.route" "/x"}
                :status :ok}]})
    (let [response (-overview "traces-only-service"
                              fixture-start fixture-end {:bucket_ms 60000})
          body (:body response)]
      (is (= 200 (h/status response)))
      (is (= "ok" (get-in body [:coverage :status])))
      (is (= "spans" (get-in body [:coverage :source])))
      (is (= "complete" (get-in body [:coverage :operation_attrs])))
      (is (= "complete" (get-in body [:coverage :error_status])))
      (is (= "spans" (get-in body [:provenance :source])))
      (is (= ["http"] (get-in body [:provenance :protocols])))
      (is (= [] (get-in body [:provenance :metrics])))
      (is (= "sampled" (get-in body [:provenance :sampling])))
      (is (true? (get-in body [:provenance :approximate])))
      (is (= ["ms"] (get-in body [:provenance :source_latency_units])))
      (is (true? (get-in body [:coverage :traces])))
      (is (false? (get-in body [:coverage :logs])))
      (is (= 1 (get-in body [:summary :requests])))
      (is (< (Math/abs (- (get-in body [:summary :request_rate]) (/ 1.0 60.0))) 1e-9))
      (is (= 0 (get-in body [:summary :error_count])))
      (is (= 0.0 (get-in body [:summary :error_rate])))
      (is (= 0 (get-in body [:summary :client_error_count])))
      (is (= 0.0 (get-in body [:summary :client_error_rate])))
      (is (-approx? 0.1 (get-in body [:summary :latency_p50])))
      (is (-approx? 0.1 (get-in body [:summary :latency_p90])))
      (is (-approx? 0.1 (get-in body [:summary :latency_p99])))
      (is (= 1 (count (:series body))))
      (is (= 0 (:error_count (first (:series body)))))
      (is (-approx? 0.1 (:latency_p50 (first (:series body)))))
      (is (= 1 (count (:operations body))))
      (let [operation (first (:operations body))]
        (is (= "http" (:protocol operation)))
        (is (= "GET /x" (:operation operation)))
        (is (= "GET" (:http_method operation)))
        (is (= "/x" (:http_route operation)))
        (is (= 1 (:requests operation)))
        (is (= 0 (:error_count operation)))
        (is (= 0.0 (:error_rate operation)))
        (is (-approx? 0.1 (:latency_p50 operation))))
      (is (= "00000000000000000000000000000001"
             (get-in body [:latest_trace :trace_id]))))

    (h/export-logs!
      {:service-name "logs-only-service"
       :logger-name "test"
       :logs [{:body "hello"
               :time-ns (* (+ fixture-start 1000) 1000000)
               :severity :info}]})
    (let [body (:body (-overview "logs-only-service"
                                 fixture-start fixture-end {:bucket_ms 60000}))]
      (is (= "missing_server_metric" (get-in body [:coverage :status])))
      (is (nil? (get-in body [:coverage :source])))
      (is (false? (get-in body [:coverage :traces])))
      (is (true? (get-in body [:coverage :logs])))
      (is (nil? (get-in body [:latest_trace])))
      (is (empty? (:operations body)))))

  (testing "stale, no_data, unknown and invalid requests"
    (let [stale-ts (- fixture-start 60000)]
      (h/export-metrics!
        {:service-name "stale-service"
         :meter-name "test-meter"
         :metrics [(h/build-gauge-metric
                     {:name "other.gauge"
                      :unit "1"
                      :data-points [{:value 1.0
                                     :time-ns (* stale-ts 1000000)}]})]})
      (let [response (-overview "stale-service"
                                fixture-start fixture-end {:bucket_ms 60000})
            body (:body response)]
        (is (= 200 (h/status response)))
        (is (= "stale" (get-in body [:coverage :status])))
        (is (nil? (get-in body [:coverage :source])))
        (is (= stale-ts (get-in body [:coverage :last_activity_at])))
        (is (nil? (get-in body [:summary :requests])))
        (is (nil? (get-in body [:summary :error_rate])))
        (is (empty? (:series body)))
        (is (empty? (:operations body)))))

    (services/upsert-services! (:db/sqlite h/*system*)
                               ["catalog-only-service"]
                               (System/currentTimeMillis))
    (let [body (:body (-overview "catalog-only-service"
                                 fixture-start fixture-end {:bucket_ms 60000}))]
      (is (= "no_data" (get-in body [:coverage :status])))
      (is (nil? (get-in body [:coverage :source])))
      (is (nil? (get-in body [:coverage :last_activity_at])))
      (is (nil? (get-in body [:summary :requests]))))

    (let [response (-overview "never-seen-service"
                              fixture-start fixture-end {:bucket_ms 60000})]
      (is (= 404 (h/status response)))
      (is (= "service_not_found" (get-in response [:body :error]))))

    (testing "invalid query params return 400"
      (is (= 400 (h/status (h/get-json (-url "edge" {:start fixture-start})))))
      (is (= 400 (h/status (h/get-json (-url "edge" {:start fixture-end
                                                     :end fixture-start})))))
      (is (= 400 (h/status (h/get-json (-url "edge" {:start fixture-start
                                                     :end fixture-end
                                                     :bucket_ms 0}))))))))

(deftest service-overview-non-histogram-server-metric-test
  (testing "a gauge named like the server histogram is not treated as server metric"
    (h/export-metrics!
      {:service-name "gauge-server-metric-service"
       :meter-name "test-meter"
       :metrics [(h/build-gauge-metric
                   {:name "http.server.request.duration"
                    :unit "s"
                    :data-points [{:value 5.0
                                   :time-ns (* (+ fixture-start 1000) 1000000)}]})]})
    (let [response (-overview "gauge-server-metric-service"
                              fixture-start fixture-end {:bucket_ms 60000})
          body (:body response)]
      (is (= 200 (h/status response)))
      (is (= "missing_server_metric" (get-in body [:coverage :status])))
      (is (nil? (get-in body [:coverage :source])))
      (is (nil? (get-in body [:coverage :operation_attrs])))
      (is (nil? (get-in body [:coverage :error_status])))
      (is (nil? (get-in body [:provenance :source])))
      (is (some #{"missing_server_metric"} (get-in body [:coverage :issues])))
      (is (nil? (get-in body [:summary :requests])))
      (is (nil? (get-in body [:summary :request_rate])))
      (is (nil? (get-in body [:summary :error_count])))
      (is (nil? (get-in body [:summary :error_rate])))
      (is (empty? (:series body)))
      (is (empty? (:operations body))))))

(deftest service-overview-unsupported-unit-test
  (testing "unsupported duration units preserve provenance and omit latency"
    (h/export-metrics!
      {:service-name "unknown-unit-service"
       :meter-name "test-meter"
       :metrics [(h/build-histogram-metric
                   {:name "http.server.request.duration"
                    :description "HTTP server request duration"
                    :unit "furlongs"
                    :temporality :delta
                    :boundaries [10 20 30]
                    :data-points [{:bucket-counts [4 8 4 4]
                                   :count 20
                                   :sum 350
                                   :time-ns (* (+ fixture-start 1000) 1000000)
                                   :attributes {"http.request.method" "GET"
                                                "http.route" "/unit"
                                                "http.response.status_code" "200"}}]})]})
    (let [response (-overview "unknown-unit-service"
                              fixture-start fixture-end {:bucket_ms 60000})
          body (:body response)
          summary (:summary body)]
      (is (= 200 (h/status response)))
      (is (= 20 (:requests summary)))
      (is (= 0 (:error_count summary)))
      (is (= "s" (:latency_unit summary)))
      (is (nil? (:latency_p50 summary)))
      (is (nil? (:latency_p90 summary)))
      (is (nil? (:latency_p99 summary)))
      (is (= ["furlongs"] (get-in body [:provenance :source_latency_units])))
      (is (nil? (:latency_p50 (first (:series body)))))
      (is (nil? (:latency_p50 (first (:operations body))))))))

(defn- -export-delta-histogram!
  [service metric-name unit boundaries data-points]
  (h/export-metrics!
    {:service-name service
     :meter-name "test-meter"
     :metrics [(h/build-histogram-metric
                 {:name metric-name
                  :description metric-name
                  :unit unit
                  :temporality :delta
                  :boundaries boundaries
                  :data-points
                  (mapv (fn [dp]
                          (update dp :time-ns
                                  #(or % (* (+ fixture-start 1000) 1000000))))
                        data-points)})]}))

(deftest service-overview-rpc-metrics-test
  (testing "RPC server metrics use gRPC status semantics and aliases"
    (-export-delta-histogram!
      "rpc-detail-service"
      "rpc.server.call.duration"
      "ms"
      [10 20 30]
      [{:bucket-counts [1 2 0 0] :count 3 :sum 30
        :attributes {"rpc.service" "orders.OrderService"
                     "rpc.method" "GetOrder"
                     "rpc.grpc.status_code" "0"}}
       {:bucket-counts [0 0 4 1] :count 5 :sum 130
        :attributes {"rpc.service" "orders.OrderService"
                     "rpc.method" "GetOrder"
                     "rpc.grpc.status_code" "2"}}
       {:bucket-counts [2 0 0 0] :count 2 :sum 10
        :attributes {"rpc.service" "orders.OrderService"
                     "rpc.method" "ListOrders"
                     "rpc.response.status_code" "OK"}}])
    (-export-delta-histogram!
      "rpc-detail-service"
      "rpc.server.duration"
      "ms"
      [10 20 30]
      [{:bucket-counts [9 0 0 0] :count 9 :sum 45
        :attributes {"rpc.service" "orders.OrderService"
                     "rpc.method" "GetOrder"
                     "rpc.grpc.status_code" "0"}}])
    (h/export-traces!
      {:service-name "rpc-detail-service"
       :tracer-name "test"
       :spans [{:trace-id "00000000000000000000000000000005"
                :span-id "000000000000000a"
                :name "orders.OrderService/GetOrder"
                :kind :server
                :start-time-ns (* (+ fixture-start 1000) 1000000)
                :end-time-ns (* (+ fixture-start 1999) 1000000)
                :attributes {"rpc.service" "orders.OrderService"
                             "rpc.method" "GetOrder"
                             "rpc.grpc.status_code" "2"}
                :status :error}]})
    (let [response (-overview "rpc-detail-service"
                              fixture-start fixture-end {:bucket_ms 60000})
          body (:body response)
          summary (:summary body)
          operations (:operations body)
          get-order (first (filter #(= "orders.OrderService/GetOrder" (:operation %))
                                   operations))
          list-orders (first (filter #(= "orders.OrderService/ListOrders" (:operation %))
                                     operations))]
      (is (= 200 (h/status response)))
      (is (= 10 (:requests summary)))
      (is (= 5 (:error_count summary)))
      (is (< (Math/abs (- (:error_rate summary) 0.5)) 1e-9))
      (is (nil? (:client_error_count summary)))
      (is (nil? (:client_error_rate summary)))
      (is (= "s" (:latency_unit summary)))
      (is (-approx? 0.02 (:latency_p50 summary)))
      (is (-approx? 0.03 (:latency_p90 summary)))
      (is (-approx? 0.03 (:latency_p99 summary)))
      (is (= "metrics" (get-in body [:provenance :source])))
      (is (= ["rpc"] (get-in body [:provenance :protocols])))
      (is (= ["rpc.server.call.duration"] (get-in body [:provenance :metrics])))
      (is (= ["ms"] (get-in body [:provenance :source_latency_units])))
      (is (= "complete" (get-in body [:coverage :operation_attrs])))
      (is (= "complete" (get-in body [:coverage :error_status])))
      (is (nil? (get-in body [:summary :error_5xx_count])))
      (is (nil? (get-in body [:summary :error_5xx_ratio])))
      (is (= 2 (count operations)))
      (is (= "rpc" (:protocol get-order)))
      (is (= "orders.OrderService/GetOrder" (:operation get-order)))
      (is (nil? (:http_method get-order)))
      (is (= "orders.OrderService" (:rpc_service get-order)))
      (is (= "GetOrder" (:rpc_method get-order)))
      (is (= 8 (:requests get-order)))
      (is (= 5 (:error_count get-order)))
      (is (= 2 (:requests list-orders)))
      (is (= 0 (:error_count list-orders)))
      (is (= 0.0 (:error_rate list-orders)))
      (is (= 1 (count (:series body))))
      (is (= 10 (:requests (first (:series body)))))
      (is (= 5 (:error_count (first (:series body)))))))

  (testing "RPC legacy metric alias and non-OK response status"
    (-export-delta-histogram!
      "rpc-legacy-detail-service"
      "rpc.server.duration"
      "ms"
      [10 20 30]
      [{:bucket-counts [1 0 0 0] :count 1 :sum 5
        :attributes {"rpc.service" "legacy.Service"
                     "rpc.method" "Call"
                     "rpc.grpc.status_code" "0"}}
       {:bucket-counts [0 0 1 0] :count 1 :sum 25
        :attributes {"rpc.service" "legacy.Service"
                     "rpc.method" "Call"
                     "rpc.response.status_code" "UNAVAILABLE"}}])
    (let [body (:body (-overview "rpc-legacy-detail-service"
                                 fixture-start fixture-end {:bucket_ms 60000}))
          summary (:summary body)]
      (is (= 2 (:requests summary)))
      (is (= 1 (:error_count summary)))
      (is (= 0.5 (:error_rate summary)))
      (is (= ["rpc.server.duration"] (get-in body [:provenance :metrics])))
      (is (= ["ms"] (get-in body [:provenance :source_latency_units])))
      (is (= "legacy.Service/Call" (:operation (first (:operations body)))))))

  (testing "partial and missing RPC status coverage never fabricates zero errors"
    (-export-delta-histogram!
      "rpc-partial-status-service"
      "rpc.server.call.duration"
      "ms"
      [10 20 30]
      [{:bucket-counts [1 0 0 0] :count 1 :sum 5
        :attributes {"rpc.service" "orders.OrderService"
                     "rpc.method" "GetOrder"
                     "rpc.grpc.status_code" "0"}}
       {:bucket-counts [1 0 0 0] :count 1 :sum 5
        :attributes {"rpc.service" "orders.OrderService"
                     "rpc.method" "GetOrder"}}])
    (let [body (:body (-overview "rpc-partial-status-service"
                                 fixture-start fixture-end {:bucket_ms 60000}))
          summary (:summary body)
          operation (first (:operations body))]
      (is (= "partial" (get-in body [:coverage :error_status])))
      (is (some #{"missing_error_status"} (get-in body [:coverage :issues])))
      (is (= 2 (:requests summary)))
      (is (nil? (:error_count summary)))
      (is (nil? (:error_rate summary)))
      (is (nil? (:client_error_count summary)))
      (is (nil? (:error_count operation)))
      (is (nil? (:error_rate operation))))

    (-export-delta-histogram!
      "rpc-missing-status-service"
      "rpc.server.call.duration"
      "ms"
      [10 20 30]
      [{:bucket-counts [1 0 0 0] :count 1 :sum 5
        :attributes {"rpc.service" "orders.OrderService"
                     "rpc.method" "Ping"}}])
    (let [body (:body (-overview "rpc-missing-status-service"
                                 fixture-start fixture-end {:bucket_ms 60000}))]
      (is (= "missing" (get-in body [:coverage :error_status])))
      (is (nil? (get-in body [:summary :error_count])))
      (is (nil? (get-in body [:summary :error_rate]))))))

(deftest service-overview-span-fallback-test
  (testing "server-span fallback uses only server spans and generalizes operations"
    (h/export-traces!
      {:service-name "span-only-service"
       :tracer-name "test"
       :spans [{:trace-id "00000000000000000000000000000006"
                :span-id "000000000000000b"
                :name "GET /orders"
                :kind :server
                :start-time-ns (* (+ fixture-start 1000) 1000000)
                :end-time-ns (* (+ fixture-start 1010) 1000000)
                :attributes {"http.request.method" "GET"
                             "http.route" "/orders"}
                :status :error}
               {:trace-id "00000000000000000000000000000006"
                :span-id "000000000000000c"
                :name "GET /orders (proxy)"
                :kind :server
                :start-time-ns (* (+ fixture-start 2000) 1000000)
                :end-time-ns (* (+ fixture-start 2030) 1000000)
                :attributes {"http.request.method" "GET"
                             "http.route" "/orders"
                             "http.response.status_code" 200}
                :status :ok}
               {:trace-id "00000000000000000000000000000006"
                :span-id "000000000000000d"
                :name "POST /orders"
                :kind :server
                :start-time-ns (* (+ fixture-start 3000) 1000000)
                :end-time-ns (* (+ fixture-start 3020) 1000000)
                :attributes {"http.request.method" "POST"
                             "http.route" "/orders"
                             "http.response.status_code" 404}
                :status :ok}
               {:trace-id "00000000000000000000000000000006"
                :span-id "000000000000000e"
                :name "orders.OrderService/GetOrder"
                :kind :server
                :start-time-ns (* (+ fixture-start 4000) 1000000)
                :end-time-ns (* (+ fixture-start 4040) 1000000)
                :attributes {"rpc.service" "orders.OrderService"
                             "rpc.method" "GetOrder"
                             "rpc.grpc.status_code" "0"}
                :status :ok}
               {:trace-id "00000000000000000000000000000006"
                :span-id "000000000000000f"
                :name "grpc GetOrder"
                :kind :server
                :start-time-ns (* (+ fixture-start 5000) 1000000)
                :end-time-ns (* (+ fixture-start 5050) 1000000)
                :attributes {"rpc.service" "orders.OrderService"
                             "rpc.method" "GetOrder"
                             "rpc.grpc.status_code" "2"}
                :status :error}
               {:trace-id "00000000000000000000000000000006"
                :span-id "0000000000000010"
                :name "background-job"
                :kind :server
                :start-time-ns (* (+ fixture-start 6000) 1000000)
                :end-time-ns (* (+ fixture-start 6060) 1000000)
                :status :error}
               {:trace-id "00000000000000000000000000000006"
                :span-id "0000000000000011"
                :name "GET downstream"
                :kind :client
                :start-time-ns (* (+ fixture-start 7000) 1000000)
                :end-time-ns (* (+ fixture-start 7999) 1000000)
                :status :error}
               {:trace-id "00000000000000000000000000000006"
                :span-id "0000000000000012"
                :name "internal work"
                :kind :internal
                :start-time-ns (* (+ fixture-start 8000) 1000000)
                :end-time-ns (* (+ fixture-start 8888) 1000000)
                :status :error}]})
    (let [response (-overview "span-only-service"
                              fixture-start fixture-end {:bucket_ms 60000})
          body (:body response)
          summary (:summary body)
          operations (:operations body)
          get-orders (first (filter #(= "GET /orders" (:operation %)) operations))
          post-orders (first (filter #(= "POST /orders" (:operation %)) operations))
          rpc-op (first (filter #(= "orders.OrderService/GetOrder" (:operation %))
                                operations))
          background (first (filter #(= "background-job" (:operation %)) operations))]
      (is (= 200 (h/status response)))
      (is (= "ok" (get-in body [:coverage :status])))
      (is (= "spans" (get-in body [:coverage :source])))
      (is (= "complete" (get-in body [:coverage :operation_attrs])))
      (is (= "complete" (get-in body [:coverage :error_status])))
      (is (= "spans" (get-in body [:provenance :source])))
      (is (= ["http" "rpc" "span"] (get-in body [:provenance :protocols])))
      (is (= "sampled" (get-in body [:provenance :sampling])))
      (is (true? (get-in body [:provenance :approximate])))
      (is (= ["ms"] (get-in body [:provenance :source_latency_units])))
      (is (= 6 (:requests summary)))
      (is (< (Math/abs (- (:request_rate summary) 0.1)) 1e-9))
      (is (= 3 (:error_count summary)))
      (is (= 0.5 (:error_rate summary)))
      (is (= 1 (:client_error_count summary)))
      (is (< (Math/abs (- (:client_error_rate summary) (/ 1.0 6.0))) 1e-9))
      (is (= "s" (:latency_unit summary)))
      (is (-approx? 0.035 (:latency_p50 summary)))
      (is (-approx? 0.055 (:latency_p90 summary)))
      (is (-approx? 0.0595 (:latency_p99 summary)))
      (is (= 1 (count (:series body))))
      (is (= 6 (:requests (first (:series body)))))
      (is (= 3 (:error_count (first (:series body)))))
      (is (-approx? 0.035 (:latency_p50 (first (:series body)))))
      (is (= 4 (count operations)))
      (is (= "GET /orders" (:operation get-orders)))
      (is (= "http" (:protocol get-orders)))
      (is (= 2 (:requests get-orders)))
      (is (= 1 (:error_count get-orders)))
      (is (= 0.5 (:error_rate get-orders)))
      (is (= 0 (:client_error_count get-orders)))
      (is (= "POST /orders" (:operation post-orders)))
      (is (= 1 (:requests post-orders)))
      (is (= 0 (:error_count post-orders)))
      (is (= 1 (:client_error_count post-orders)))
      (is (= 1.0 (:client_error_rate post-orders)))
      (is (= "orders.OrderService/GetOrder" (:operation rpc-op)))
      (is (= "rpc" (:protocol rpc-op)))
      (is (= "orders.OrderService" (:rpc_service rpc-op)))
      (is (= "GetOrder" (:rpc_method rpc-op)))
      (is (= 2 (:requests rpc-op)))
      (is (= 1 (:error_count rpc-op)))
      (is (= 0.5 (:error_rate rpc-op)))
      (is (nil? (:client_error_count rpc-op)))
      (is (= "background-job" (:operation background)))
      (is (= "span" (:protocol background)))
      (is (= "background-job" (:span_name background)))
      (is (= 1 (:error_count background)))
      (is (= 1.0 (:error_rate background)))
      (is (nil? (:error_5xx_count summary)))
      (is (nil? (:error_5xx_count (first (:series body)))))
      (is (nil? (:error_5xx_count (first (:endpoints body)))))))

  (testing "traces without server spans do not fabricate request signals"
    (h/export-traces!
      {:service-name "client-only-traces-service"
       :tracer-name "test"
       :spans [{:trace-id "00000000000000000000000000000007"
                :span-id "0000000000000013"
                :name "GET downstream"
                :kind :client
                :start-time-ns (* (+ fixture-start 1000) 1000000)
                :end-time-ns (* (+ fixture-start 2000) 1000000)
                :status :ok}]})
    (let [body (:body (-overview "client-only-traces-service"
                                 fixture-start fixture-end {:bucket_ms 60000}))]
      (is (= "missing_server_metric" (get-in body [:coverage :status])))
      (is (nil? (get-in body [:coverage :source])))
      (is (true? (get-in body [:coverage :traces])))
      (is (nil? (get-in body [:summary :requests])))
      (is (empty? (:operations body)))))

  (testing "metrics win over server spans for the same service"
    (-export-delta-histogram!
      "dual-signal-detail-service"
      "http.server.request.duration"
      "s"
      [0.01 0.02 0.03]
      [{:bucket-counts [2 0 0 0] :count 2 :sum 0.01
        :attributes {"http.request.method" "GET"
                     "http.route" "/dual"
                     "http.response.status_code" "200"}}])
    (-export-delta-histogram!
      "dual-signal-detail-service"
      "http.client.request.duration"
      "s"
      [0.01 0.02 0.03]
      [{:bucket-counts [100 0 0 0] :count 100 :sum 0.5
        :attributes {"http.request.method" "GET"
                     "http.route" "/dual"
                     "http.response.status_code" "500"}}])
    (h/export-traces!
      {:service-name "dual-signal-detail-service"
       :tracer-name "test"
       :spans [{:trace-id "00000000000000000000000000000008"
                :span-id "0000000000000014"
                :name "GET /dual"
                :kind :server
                :start-time-ns (* (+ fixture-start 1000) 1000000)
                :end-time-ns (* (+ fixture-start 1100) 1000000)
                :attributes {"http.request.method" "GET"
                             "http.route" "/dual"
                             "http.response.status_code" 500}
                :status :error}]})
    (let [body (:body (-overview "dual-signal-detail-service"
                                 fixture-start fixture-end {:bucket_ms 60000}))
          summary (:summary body)]
      (is (= 2 (:requests summary)))
      (is (= 0 (:error_count summary)))
      (is (= "metrics" (get-in body [:provenance :source])))
      (is (= ["http.server.request.duration"]
             (get-in body [:provenance :metrics])))
      (is (= 1 (count (:operations body)))))))

(deftest service-overview-span-status-fallback-test
  (testing "status-only HTTP and RPC spans classify errors independently of operation attrs"
    (h/export-traces!
      {:service-name "status-only-spans-service"
       :tracer-name "test"
       :spans [{:trace-id "00000000000000000000000000000009"
                :span-id "0000000000000015"
                :name "status-only-http-error"
                :kind :server
                :start-time-ns (* (+ fixture-start 1000) 1000000)
                :end-time-ns (* (+ fixture-start 1010) 1000000)
                :attributes {"http.response.status_code" 503}
                :status :unset}
               {:trace-id "00000000000000000000000000000009"
                :span-id "0000000000000016"
                :name "status-only-http-client"
                :kind :server
                :start-time-ns (* (+ fixture-start 2000) 1000000)
                :end-time-ns (* (+ fixture-start 2020) 1000000)
                :attributes {"http.response.status_code" 404}
                :status :error}
               {:trace-id "00000000000000000000000000000009"
                :span-id "0000000000000017"
                :name "status-only-rpc-error"
                :kind :server
                :start-time-ns (* (+ fixture-start 3000) 1000000)
                :end-time-ns (* (+ fixture-start 3030) 1000000)
                :attributes {"rpc.grpc.status_code" "2"}
                :status :unset}
               {:trace-id "00000000000000000000000000000009"
                :span-id "0000000000000018"
                :name "status-only-rpc-ok"
                :kind :server
                :start-time-ns (* (+ fixture-start 4000) 1000000)
                :end-time-ns (* (+ fixture-start 4040) 1000000)
                :attributes {"rpc.response.status_code" "OK"}
                :status :error}]})
    (let [response (-overview "status-only-spans-service"
                              fixture-start fixture-end {:bucket_ms 60000})
          body (:body response)
          summary (:summary body)
          operations (:operations body)
          by-name (into {} (map (juxt :operation identity)) operations)]
      (is (= 200 (h/status response)))
      (is (= "ok" (get-in body [:coverage :status])))
      (is (= "spans" (get-in body [:coverage :source])))
      (is (= "complete" (get-in body [:coverage :operation_attrs])))
      (is (= "complete" (get-in body [:coverage :error_status])))
      (is (= ["http" "rpc"] (get-in body [:provenance :protocols])))
      (is (= 4 (:requests summary)))
      (is (= 2 (:error_count summary)))
      (is (= 0.5 (:error_rate summary)))
      (is (= 1 (:client_error_count summary)))
      (is (= 0.25 (:client_error_rate summary)))
      (is (= 1 (:error_count (by-name "status-only-http-error"))))
      (is (= 0 (:error_count (by-name "status-only-http-client"))))
      (is (= 0.0 (:error_rate (by-name "status-only-http-client"))))
      (is (= 1 (:client_error_count (by-name "status-only-http-client"))))
      (is (= 1.0 (:client_error_rate (by-name "status-only-http-client"))))
      (is (= 1 (:error_count (by-name "status-only-rpc-error"))))
      (is (= 0 (:error_count (by-name "status-only-rpc-ok"))))
      (is (= 0.0 (:error_rate (by-name "status-only-rpc-ok"))))
      (is (= 2 (:error_count (first (:series body)))))
      (is (= 1 (:client_error_count (first (:series body)))))
      (is (false? (get-in body [:coverage :server_metric])))
      (is (nil? (:error_5xx_count summary)))
      (is (nil? (:error_5xx_count (first (:series body)))))
      (is (nil? (:error_5xx_count (first (:endpoints body)))))))

  (testing "client-error applicability is determined per time bucket"
    (h/export-traces!
      {:service-name "mixed-span-buckets-service"
       :tracer-name "test"
       :spans [{:trace-id "0000000000000000000000000000000a"
                :span-id "0000000000000019"
                :name "GET /mixed"
                :kind :server
                :start-time-ns (* (+ fixture-start 5000) 1000000)
                :end-time-ns (* (+ fixture-start 5010) 1000000)
                :attributes {"http.request.method" "GET"
                             "http.route" "/mixed"
                             "http.response.status_code" 200}
                :status :ok}
               {:trace-id "0000000000000000000000000000000a"
                :span-id "000000000000001a"
                :name "orders.Service/Ping"
                :kind :server
                :start-time-ns (* (+ fixture-start 30000) 1000000)
                :end-time-ns (* (+ fixture-start 30020) 1000000)
                :attributes {"rpc.service" "orders.Service"
                             "rpc.method" "Ping"
                             "rpc.grpc.status_code" "0"}
                :status :ok}]})
    (let [body (:body (-overview "mixed-span-buckets-service"
                                 fixture-start fixture-end {:bucket_ms 20000}))
          series (:series body)
          [http-point rpc-point] series]
      (is (= 2 (count series)))
      (is (= fixture-start (:timestamp http-point)))
      (is (= 1 (:requests http-point)))
      (is (= 0 (:error_count http-point)))
      (is (= 0 (:client_error_count http-point)))
      (is (= 0.0 (:client_error_rate http-point)))
      (is (< (Math/abs (- (:request_rate http-point) 0.05)) 1e-9))
      (is (= (+ fixture-start 20000) (:timestamp rpc-point)))
      (is (= 1 (:requests rpc-point)))
      (is (= 0 (:error_count rpc-point)))
      (is (nil? (:client_error_count rpc-point)))
      (is (nil? (:client_error_rate rpc-point)))
      (is (< (Math/abs (- (:request_rate rpc-point) 0.05)) 1e-9))
      (is (= ["http" "rpc"] (get-in body [:provenance :protocols]))))))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (require '[kaocha.repl :as k])
  (k/run #'service-overview-obi-fixture-test)
  (k/run #'service-overview-custom-metrics-test)

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
