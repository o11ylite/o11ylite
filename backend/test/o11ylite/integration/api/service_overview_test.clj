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

(defn- -find-endpoint
  [endpoints method route]
  (first (filter #(and (= method (:method %))
                       (= route (:route %)))
                 endpoints)))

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

      (testing "endpoints group by method + route"
        (let [endpoints (:endpoints body)]
          (is (= 3 (count endpoints)))
          (doseq [route ["/" "/api/items" "/api/users/*"]]
            (let [endpoint (-find-endpoint endpoints "GET" route)]
              (is (some? endpoint) (str "missing endpoint " route))
              (is (= 29 (:requests endpoint)))
              (is (= 0 (:error_count endpoint)))
              (is (= 0.0 (:error_rate endpoint)))
              (is (-approx? 0.0025 (:latency_p50 endpoint)))))))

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
          endpoints (:endpoints body)]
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

      (testing "endpoint summary reports errors and quantiles per group"
        (let [get-orders (-find-endpoint endpoints "GET" "/orders")
              post-orders (-find-endpoint endpoints "POST" "/orders")
              unknown (-find-endpoint endpoints nil nil)]
          (is (= 8 (:requests get-orders)))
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
          (is (nil? (:method unknown)))
          (is (nil? (:route unknown))))))

    (testing "all-missing route attrs report missing"
      (-export-histogram!
        "no-route-service"
        [{:bucket-counts [1 0 0 0] :count 1 :sum 5
          :attributes {"http.response.status_code" "200"}}])
      (let [body (:body (-overview "no-route-service"
                                   fixture-start fixture-end {:bucket_ms 60000}))]
        (is (= "missing" (get-in body [:coverage :operation_attrs])))
        (let [endpoint (first (:endpoints body))]
          (is (= 1 (:requests endpoint)))
          (is (nil? (:method endpoint)))
          (is (nil? (:route endpoint))))))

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
            endpoint (first (:endpoints body))]
        (is (= 200 (h/status response)))
        (is (= "missing" (get-in body [:coverage :error_status])))
        (is (some #{"missing_error_status"} (get-in body [:coverage :issues])))
        (is (= 1 (:requests summary)))
        (is (nil? (:error_count summary)))
        (is (nil? (:error_rate summary)))
        (is (nil? (:client_error_count summary)))
        (is (nil? (:client_error_rate summary)))
        (is (nil? (:error_count endpoint)))
        (is (nil? (:error_rate endpoint)))
        (is (nil? (:client_error_count endpoint)))
        (is (nil? (:client_error_rate endpoint))))))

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
          endpoints (:endpoints body)
          unknown (-find-endpoint endpoints nil nil)
          padded (-find-endpoint endpoints "GET" "/padded")]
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
      (is (nil? (:method unknown)))
      (is (nil? (:route unknown)))))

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
      (is (= "missing_server_metric" (get-in body [:coverage :status])))
      (is (nil? (get-in body [:coverage :source])))
      (is (nil? (get-in body [:coverage :operation_attrs])))
      (is (nil? (get-in body [:coverage :error_status])))
      (is (nil? (get-in body [:provenance :source])))
      (is (true? (get-in body [:coverage :traces])))
      (is (false? (get-in body [:coverage :logs])))
      (is (nil? (get-in body [:summary :requests])))
      (is (nil? (get-in body [:summary :error_count])))
      (is (empty? (:series body)))
      (is (empty? (:endpoints body)))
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
      (is (nil? (get-in body [:latest_trace])))))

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
        (is (empty? (:endpoints body)))))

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
      (is (empty? (:endpoints body))))))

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
      (is (nil? (:latency_p50 (first (:endpoints body))))))))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (require '[kaocha.repl :as k])
  (k/run #'service-overview-obi-fixture-test)
  (k/run #'service-overview-custom-metrics-test)

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
