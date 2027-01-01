;; ---------------------------------------------------------
;; o11ylite.integration.api.service-overview-test
;;
;; Integration tests for GET /api/services/:service/overview.
;; Covers OBI fixture metrics/traces, HTTP/RPC/messaging activities,
;; span fallback, partial/unknown coverage, and no cross-activity summing.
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

(defn- -activity
  [body kind]
  (first (filter #(= kind (:kind %)) (:activities body))))

(defn- -find-operation
  [operations method route]
  (first (filter #(and (= method (:http_method %))
                       (= route (:http_route %)))
                 operations)))

(defn- -find-by-operation
  [activity operation]
  (first (filter #(= operation (:operation %)) (:operations activity))))

(defn- -approx?
  [expected actual]
  (and (number? actual)
       (< (Math/abs (- (double expected) (double actual))) 1e-9)))

;; ---------------------------------------------------------
;; Tests

(deftest service-overview-obi-fixture-test
  (testing "overview derives per-activity RED signals from OBI fixture"
    (-post-fixture-lines! "/v1/metrics"
                          (str/split-lines (slurp (-fixture-file "metrics.jsonl"))))
    (-post-fixture-lines! "/v1/traces"
                          (str/split-lines (slurp (-fixture-file "traces.jsonl"))))

    (let [response (-overview "edge" fixture-start fixture-end {:bucket_ms 60000})
          body (:body response)
          http (-activity body "http_server")
          coverage (:coverage body)]
      (is (= 200 (h/status response)))
      (is (= "edge" (:service body)))
      (is (= {:start_ms fixture-start :end_ms fixture-end :bucket_ms 60000}
             (:window body)))
      (is (= 1 (count (:activities body))))
      (is (= "http_server" (:kind http)))
      (is (= "HTTP server" (:label http)))
      (is (= "requests" (:unit http)))
      (is (= "Request rate" (:rate_label http)))
      (is (= "Request latency" (:latency_label http)))

      (testing "activity provenance describes metric source and units"
        (let [provenance (:provenance http)]
          (is (= "metrics" (:source provenance)))
          (is (= ["http"] (:protocols provenance)))
          (is (= ["http.server.request.duration"] (:metrics provenance)))
          (is (= "complete" (:sampling provenance)))
          (is (false? (:approximate provenance)))
          (is (= "s" (:latency_unit provenance)))
          (is (= ["s"] (:source_latency_units provenance)))
          (is (= "http.server.request.duration" (:rate_source provenance)))
          (is (= "http.response.status_code" (:error_source provenance)))
          (is (= "http.server.request.duration" (:latency_source provenance)))))

      (testing "activity definitions explain what is included and excluded"
        (let [definitions (:definitions http)]
          (is (= "Request rate" (get-in definitions [:rate :name])))
          (is (= "requests" (get-in definitions [:rate :unit])))
          (is (= "Error rate" (get-in definitions [:error :name])))
          (is (true? (get-in definitions [:error :client_errors_classified])))
          (is (false? (get-in definitions [:error :application_errors_included])))
          (is (= "s" (get-in definitions [:latency :unit])))))

      (testing "service and activity coverage reflect present metrics/traces"
        (is (= "ok" (:status coverage)))
        (is (true? (:traces coverage)))
        (is (false? (:logs coverage)))
        (is (true? (:has_metrics coverage)))
        (is (number? (:last_activity_at coverage)))
        (is (some #{"missing_logs"} (:issues coverage)))
        (is (not-any? #{"missing_operation_attrs" "missing_error_status"}
                      (:issues coverage)))
        (is (= "ok" (get-in http [:coverage :status])))
        (is (= "metrics" (get-in http [:coverage :source])))
        (is (= "complete" (get-in http [:coverage :operation_attrs])))
        (is (= "complete" (get-in http [:coverage :error_status])))
        (is (empty? (get-in http [:coverage :issues]))))

      (testing "activity summary counts all requests and errors"
        (let [summary (:summary http)]
          (is (= 87 (:count summary)))
          (is (< (Math/abs (- (:rate summary) 1.45)) 1e-9))
          (is (= 0 (:error_count summary)))
          (is (= 0.0 (:error_rate summary)))
          (is (= 0 (:client_error_count summary)))
          (is (= 0.0 (:client_error_rate summary)))
          (is (= "s" (:latency_unit summary)))
          (is (-approx? 0.0025 (:latency_p50 summary)))
          (is (-approx? 0.0045 (:latency_p90 summary)))
          (is (-approx? 0.00495 (:latency_p99 summary)))))

      (testing "activity series collapses into the single 60s bucket"
        (let [series (:series http)]
          (is (= 1 (count series)))
          (is (= fixture-start (:timestamp (first series))))
          (is (= 87 (:count (first series))))
          (is (< (Math/abs (- (:rate (first series)) 1.45)) 1e-9))
          (is (= 0 (:error_count (first series))))
          (is (= 0.0 (:error_rate (first series))))
          (is (-approx? 0.0025 (:latency_p50 (first series))))))

      (testing "operations group by method + route"
        (let [operations (:operations http)]
          (is (= 3 (count operations)))
          (doseq [route ["/" "/api/items" "/api/users/*"]]
            (let [operation (-find-operation operations "GET" route)]
              (is (some? operation) (str "missing operation " route))
              (is (= (str "GET " route) (:operation operation)))
              (is (= "GET" (:http_method operation)))
              (is (= route (:http_route operation)))
              (is (nil? (:rpc_service operation)))
              (is (nil? (:span_name operation)))
              (is (= 29 (:count operation)))
              (is (= 0 (:error_count operation)))
              (is (= 0.0 (:error_rate operation)))
              (is (-approx? 0.0025 (:latency_p50 operation)))))))

      (testing "latest trace is available for drilldown"
        (is (string? (get-in body [:latest_trace :trace_id])))
        (is (not (str/blank? (get-in body [:latest_trace :trace_id]))))
        (is (number? (get-in body [:latest_trace :timestamp])))))))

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
          http (-activity body "http_server")
          summary (:summary http)
          operations (:operations http)]
      (is (= 200 (h/status response)))
      (is (= "ok" (get-in body [:coverage :status])))
      (is (= 1 (count (:activities body))))

      (testing "4xx is classified as a client error, excluded from error rate"
        (is (= 11 (:count summary)))
        (is (= 6 (:error_count summary)))
        (is (< (Math/abs (- (:error_rate summary) (/ 6.0 11.0))) 1e-9))
        (is (= 2 (:client_error_count summary)))
        (is (< (Math/abs (- (:client_error_rate summary) (/ 2.0 11.0))) 1e-9))
        (is (= 6 (:error_count (first (:series http)))))
        (is (= 2 (:client_error_count (first (:series http))))))

      (testing "millisecond histogram units are normalized to seconds"
        (is (= "s" (:latency_unit summary)))
        (is (= ["ms"] (get-in http [:provenance :source_latency_units])))
        (is (= "metrics" (get-in http [:provenance :source])))
        (is (= ["http"] (get-in http [:provenance :protocols])))
        (is (= ["http.server.request.duration"]
               (get-in http [:provenance :metrics]))))

      (testing "missing route/method attrs yield a partial activity coverage warning"
        (is (= "partial" (get-in http [:coverage :operation_attrs])))
        (is (= "complete" (get-in http [:coverage :error_status])))
        (is (some #{"missing_operation_attrs"} (get-in http [:coverage :issues])))
        (is (not-any? #{"missing_operation_attrs"}
                      (get-in body [:coverage :issues]))))

      (testing "last activity includes non-server metrics"
        (is (= (+ fixture-start 40000)
               (get-in body [:coverage :last_activity_at]))))

      (testing "operation summary reports errors and quantiles per group"
        (let [get-orders (-find-operation operations "GET" "/orders")
              post-orders (-find-operation operations "POST" "/orders")
              unknown (-find-operation operations nil nil)]
          (is (= 8 (:count get-orders)))
          (is (= "GET /orders" (:operation get-orders)))
          (is (= 5 (:error_count get-orders)))
          (is (< (Math/abs (- (:error_rate get-orders) (/ 5.0 8.0))) 1e-9))
          (is (= 0 (:client_error_count get-orders)))
          (is (-approx? 0.0225 (:latency_p50 get-orders)))
          (is (-approx? 0.03 (:latency_p90 get-orders)))
          (is (-approx? 0.03 (:latency_p99 get-orders)))

          (is (= 2 (:count post-orders)))
          (is (= 0 (:error_count post-orders)))
          (is (= 0.0 (:error_rate post-orders)))
          (is (= 2 (:client_error_count post-orders)))
          (is (= 1.0 (:client_error_rate post-orders)))
          (is (-approx? 0.005 (:latency_p50 post-orders)))

          (is (= 1 (:count unknown)))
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
                                   fixture-start fixture-end {:bucket_ms 60000}))
            http (-activity body "http_server")]
        (is (= "missing" (get-in http [:coverage :operation_attrs])))
        (is (some #{"missing_operation_attrs"} (get-in http [:coverage :issues])))
        (let [operation (first (:operations http))]
          (is (= 1 (:count operation)))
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
            http (-activity body "http_server")
            summary (:summary http)
            operation (first (:operations http))]
        (is (= 200 (h/status response)))
        (is (= "missing" (get-in http [:coverage :error_status])))
        (is (some #{"missing_error_status"} (get-in http [:coverage :issues])))
        (is (not-any? #{"missing_error_status"}
                      (get-in body [:coverage :issues])))
        (is (= 1 (:count summary)))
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
          http (-activity body "http_server")
          operations (:operations http)
          unknown (-find-operation operations nil nil)
          padded (-find-operation operations "GET" "/padded")]
      (is (= "partial" (get-in http [:coverage :operation_attrs])))
      (is (= "partial" (get-in http [:coverage :error_status])))
      (is (= 2 (get-in http [:summary :count])))
      (is (nil? (get-in http [:summary :error_count])))
      (is (nil? (get-in http [:summary :error_rate])))
      (is (nil? (:error_count unknown)))
      (is (nil? (:error_rate unknown)))
      (is (some? padded))
      (is (= 1 (:count padded)))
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
                                 start end {:bucket_ms 30000}))
          http (-activity body "http_server")]
      (is (= 60 (get-in http [:summary :count])))
      (is (< (Math/abs (- 1.0 (get-in http [:summary :rate]))) 1e-9))
      (is (= 3 (count (:series http))))
      (is (every? #(< (Math/abs (- 1.0 (:rate %))) 1e-9)
                  (:series http)))))

  (testing "zero-observation histograms are not treated as activity data"
    (-export-histogram!
      "idle-populated-service"
      [{:bucket-counts [0 0 0 0] :count 0 :sum 0
        :attributes {"http.request.method" "GET"
                     "http.route" "/idle"
                     "http.response.status_code" "200"}}])
    (let [body (:body (-overview "idle-populated-service"
                                 fixture-start fixture-end {:bucket_ms 60000}))
          coverage (:coverage body)]
      (is (= "missing_activity_source" (:status coverage)))
      (is (empty? (:activities body)))
      (is (true? (:has_metrics coverage)))
      (is (false? (:traces coverage)))
      (is (false? (:logs coverage)))
      (is (number? (:last_activity_at coverage)))
      (is (some #{"missing_activity_source"} (:issues coverage))))

    (-export-histogram!
      "idle-absent-service"
      [{:bucket-counts [0 0 0 0] :count 0 :sum 0
        :attributes {"custom.attr" "x"}}])
    (let [body (:body (-overview "idle-absent-service"
                                 fixture-start fixture-end {:bucket_ms 60000}))
          coverage (:coverage body)]
      (is (= "missing_activity_source" (:status coverage)))
      (is (empty? (:activities body)))
      (is (true? (:has_metrics coverage)))
      (is (some #{"missing_activity_source"} (:issues coverage)))))

  (testing "missing activity metric falls back to server spans"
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
          body (:body response)
          http (-activity body "http_server")
          provenance (:provenance http)]
      (is (= 200 (h/status response)))
      (is (= "ok" (get-in body [:coverage :status])))
      (is (= "spans" (get-in http [:coverage :source])))
      (is (= "complete" (get-in http [:coverage :operation_attrs])))
      (is (= "complete" (get-in http [:coverage :error_status])))
      (is (= "spans" (:source provenance)))
      (is (= ["http"] (:protocols provenance)))
      (is (= [] (:metrics provenance)))
      (is (= "sampled" (:sampling provenance)))
      (is (true? (:approximate provenance)))
      (is (= ["ms"] (:source_latency_units provenance)))
      (is (= "server_spans" (:rate_source provenance)))
      (is (= "http.response.status_code/span.status_code" (:error_source provenance)))
      (is (true? (get-in body [:coverage :traces])))
      (is (false? (get-in body [:coverage :logs])))
      (is (= 1 (get-in http [:summary :count])))
      (is (< (Math/abs (- (get-in http [:summary :rate]) (/ 1.0 60.0))) 1e-9))
      (is (= 0 (get-in http [:summary :error_count])))
      (is (= 0.0 (get-in http [:summary :error_rate])))
      (is (= 0 (get-in http [:summary :client_error_count])))
      (is (= 0.0 (get-in http [:summary :client_error_rate])))
      (is (-approx? 0.1 (get-in http [:summary :latency_p50])))
      (is (-approx? 0.1 (get-in http [:summary :latency_p90])))
      (is (-approx? 0.1 (get-in http [:summary :latency_p99])))
      (is (= 1 (count (:series http))))
      (is (= 0 (:error_count (first (:series http)))))
      (is (-approx? 0.1 (:latency_p50 (first (:series http)))))
      (is (= 1 (count (:operations http))))
      (let [operation (first (:operations http))]
        (is (= "GET /x" (:operation operation)))
        (is (= "GET" (:http_method operation)))
        (is (= "/x" (:http_route operation)))
        (is (= 1 (:count operation)))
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
                                 fixture-start fixture-end {:bucket_ms 60000}))
          coverage (:coverage body)]
      (is (= "missing_activity_source" (:status coverage)))
      (is (empty? (:activities body)))
      (is (false? (:traces coverage)))
      (is (true? (:logs coverage)))
      (is (some #{"missing_activity_source"} (:issues coverage)))
      (is (nil? (:latest_trace body)))))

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
            body (:body response)
            coverage (:coverage body)]
        (is (= 200 (h/status response)))
        (is (= "stale" (:status coverage)))
        (is (empty? (:activities body)))
        (is (= stale-ts (:last_activity_at coverage)))
        (is (some #{"stale"} (:issues coverage)))))

    (services/upsert-services! (:db/sqlite h/*system*)
                               ["catalog-only-service"]
                               (System/currentTimeMillis))
    (let [body (:body (-overview "catalog-only-service"
                                 fixture-start fixture-end {:bucket_ms 60000}))
          coverage (:coverage body)]
      (is (= "no_data" (:status coverage)))
      (is (empty? (:activities body)))
      (is (nil? (:last_activity_at coverage)))
      (is (some #{"no_data"} (:issues coverage))))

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

(deftest service-overview-zero-metrics-with-spans-test
  (testing "zero-delta metric rows do not suppress server span fallback"
    ;; Two equal cumulative snapshots with zero observations persist a
    ;; zero-delta histogram row once the normalizer baseline is established.
    (let [metric (fn [t-ms]
                   (h/build-histogram-metric
                     {:name "http.server.request.duration"
                      :description "HTTP server request duration"
                      :unit "s"
                      :temporality :cumulative
                      :boundaries [0.005 0.01 0.025 0.05]
                      :data-points [{:time-ns (* t-ms 1000000)
                                     :bucket-counts [0 0 0 0 0]
                                     :count 0
                                     :sum 0
                                     :attributes {"http.request.method" "GET"
                                                  "http.route" "/zero"
                                                  "http.response.status_code" "200"}}]}))]
      (h/export-metrics!
        {:service-name "zero-metrics-spans-service"
         :meter-name "test-meter"
         :metrics [(metric (+ fixture-start 1000))]})
      (h/export-metrics!
        {:service-name "zero-metrics-spans-service"
         :meter-name "test-meter"
         :metrics [(metric (+ fixture-start 2000))]}))
    (h/export-traces!
      {:service-name "zero-metrics-spans-service"
       :tracer-name "test"
       :spans [{:trace-id "0000000000000000000000000000000e"
                :span-id "0000000000000021"
                :name "GET /span"
                :kind :server
                :start-time-ns (* (+ fixture-start 3000) 1000000)
                :end-time-ns (* (+ fixture-start 3050) 1000000)
                :attributes {"http.request.method" "GET"
                             "http.route" "/span"
                             "http.response.status_code" 500}
                :status :error}]})
    (let [response (-overview "zero-metrics-spans-service"
                              fixture-start fixture-end {:bucket_ms 60000})
          body (:body response)
          http (-activity body "http_server")]
      (is (= 200 (h/status response)))
      (is (= "ok" (get-in body [:coverage :status])))
      (is (true? (get-in body [:coverage :has_metrics])))
      (is (true? (get-in body [:coverage :traces])))
      (is (= "spans" (get-in http [:coverage :source])))
      (is (= "spans" (get-in http [:provenance :source])))
      (is (= 1 (get-in http [:summary :count])))
      (is (= 1 (get-in http [:summary :error_count])))
      (is (= 1.0 (get-in http [:summary :error_rate])))
      (is (= 1 (count (:operations http))))
      (is (= "GET /span" (:operation (first (:operations http)))))
      (is (not-any? #(= "/zero" (:http_route %)) (:operations http))))))

(deftest service-overview-zero-request-operations-test
  (testing "zero-request operations are excluded from operation aggregates"
    (-export-histogram!
      "mixed-zero-operations-service"
      [{:bucket-counts [3 0 0 0] :count 3 :sum 15
        :attributes {"http.request.method" "GET"
                     "http.route" "/api/users"
                     "http.response.status_code" "200"}}
       {:bucket-counts [0 0 0 0] :count 0 :sum 0
        :attributes {"http.request.method" "GET"
                     "http.route" "/health"
                     "http.response.status_code" "200"}}])
    (let [response (-overview "mixed-zero-operations-service"
                              fixture-start fixture-end {:bucket_ms 60000})
          body (:body response)
          http (-activity body "http_server")
          operations (:operations http)]
      (is (= 200 (h/status response)))
      (is (= 3 (get-in http [:summary :count])))
      (is (= 1 (count operations)))
      (is (= "GET /api/users" (:operation (first operations))))
      (is (= 3 (:count (first operations))))
      (is (not-any? #(= "/health" (:http_route %)) operations)))))

(deftest service-overview-non-histogram-server-metric-test
  (testing "a gauge named like the server histogram is not a supported activity source"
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
          body (:body response)
          coverage (:coverage body)]
      (is (= 200 (h/status response)))
      (is (= "missing_activity_source" (:status coverage)))
      (is (empty? (:activities body)))
      (is (true? (:has_metrics coverage)))
      (is (false? (:traces coverage)))
      (is (false? (:logs coverage)))
      (is (some #{"missing_activity_source"} (:issues coverage)))
      (is (number? (:last_activity_at coverage))))))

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
          http (-activity body "http_server")
          summary (:summary http)]
      (is (= 200 (h/status response)))
      (is (= 20 (:count summary)))
      (is (= 0 (:error_count summary)))
      (is (= "s" (:latency_unit summary)))
      (is (nil? (:latency_p50 summary)))
      (is (nil? (:latency_p90 summary)))
      (is (nil? (:latency_p99 summary)))
      (is (= ["furlongs"] (get-in http [:provenance :source_latency_units])))
      (is (nil? (:latency_p50 (first (:series http)))))
      (is (nil? (:latency_p50 (first (:operations http))))))))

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
          rpc (-activity body "rpc_server")
          summary (:summary rpc)
          operations (:operations rpc)
          get-order (first (filter #(= "orders.OrderService/GetOrder" (:operation %))
                                   operations))
          list-orders (first (filter #(= "orders.OrderService/ListOrders" (:operation %))
                                     operations))]
      (is (= 200 (h/status response)))
      (is (= 1 (count (:activities body))))
      (is (= "rpc_server" (:kind rpc)))
      (is (= "RPC/gRPC server" (:label rpc)))
      (is (= "requests" (:unit rpc)))
      (is (= 10 (:count summary)))
      (is (= 5 (:error_count summary)))
      (is (< (Math/abs (- (:error_rate summary) 0.5)) 1e-9))
      (is (nil? (:client_error_count summary)))
      (is (nil? (:client_error_rate summary)))
      (is (= "s" (:latency_unit summary)))
      (is (-approx? 0.02 (:latency_p50 summary)))
      (is (-approx? 0.03 (:latency_p90 summary)))
      (is (-approx? 0.03 (:latency_p99 summary)))
      (is (= "metrics" (get-in rpc [:provenance :source])))
      (is (= ["rpc"] (get-in rpc [:provenance :protocols])))
      (is (= ["rpc.server.call.duration"] (get-in rpc [:provenance :metrics])))
      (is (= ["ms"] (get-in rpc [:provenance :source_latency_units])))
      (is (= "complete" (get-in rpc [:coverage :operation_attrs])))
      (is (= "complete" (get-in rpc [:coverage :error_status])))
      (is (false? (get-in rpc [:definitions :error :client_errors_classified])))
      (is (= 2 (count operations)))
      (is (= "orders.OrderService/GetOrder" (:operation get-order)))
      (is (nil? (:http_method get-order)))
      (is (= "orders.OrderService" (:rpc_service get-order)))
      (is (= "GetOrder" (:rpc_method get-order)))
      (is (= 8 (:count get-order)))
      (is (= 5 (:error_count get-order)))
      (is (= 2 (:count list-orders)))
      (is (= 0 (:error_count list-orders)))
      (is (= 0.0 (:error_rate list-orders)))
      (is (= 1 (count (:series rpc))))
      (is (= 10 (:count (first (:series rpc)))))
      (is (= 5 (:error_count (first (:series rpc)))))))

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
          rpc (-activity body "rpc_server")
          summary (:summary rpc)]
      (is (= 2 (:count summary)))
      (is (= 1 (:error_count summary)))
      (is (= 0.5 (:error_rate summary)))
      (is (= ["rpc.server.duration"] (get-in rpc [:provenance :metrics])))
      (is (= ["ms"] (get-in rpc [:provenance :source_latency_units])))
      (is (= "legacy.Service/Call" (:operation (first (:operations rpc)))))))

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
          rpc (-activity body "rpc_server")
          summary (:summary rpc)
          operation (first (:operations rpc))]
      (is (= "partial" (get-in rpc [:coverage :error_status])))
      (is (some #{"missing_error_status"} (get-in rpc [:coverage :issues])))
      (is (= 2 (:count summary)))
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
                                 fixture-start fixture-end {:bucket_ms 60000}))
          rpc (-activity body "rpc_server")]
      (is (= "missing" (get-in rpc [:coverage :error_status])))
      (is (nil? (get-in rpc [:summary :error_count])))
      (is (nil? (get-in rpc [:summary :error_rate]))))))

(deftest service-overview-span-fallback-test
  (testing "span fallback splits HTTP, RPC, and generic activities without summing"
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
          http (-activity body "http_server")
          rpc (-activity body "rpc_server")
          generic (-activity body "generic")]
      (is (= 200 (h/status response)))
      (is (= "ok" (get-in body [:coverage :status])))
      (is (true? (get-in body [:coverage :traces])))
      (is (false? (get-in body [:coverage :logs])))
      (is (some #{"missing_logs"} (get-in body [:coverage :issues])))
      (is (= 3 (count (:activities body))))
      (is (= "spans" (get-in http [:coverage :source])))
      (is (= "complete" (get-in http [:coverage :operation_attrs])))
      (is (= "complete" (get-in http [:coverage :error_status])))
      (is (= "sampled" (get-in http [:provenance :sampling])))
      (is (true? (get-in http [:provenance :approximate])))
      (is (= ["http"] (get-in http [:provenance :protocols])))
      (is (= ["ms"] (get-in http [:provenance :source_latency_units])))
      (is (= "server_spans" (get-in http [:provenance :rate_source])))
      (is (= "http.response.status_code/span.status_code"
             (get-in http [:provenance :error_source])))

      (testing "HTTP span activity covers its own spans only"
        (let [summary (:summary http)
              operations (:operations http)
              get-orders (first (filter #(= "GET /orders" (:operation %)) operations))
              post-orders (first (filter #(= "POST /orders" (:operation %)) operations))]
          (is (= 3 (:count summary)))
          (is (< (Math/abs (- (:rate summary) 0.05)) 1e-9))
          (is (= 1 (:error_count summary)))
          (is (< (Math/abs (- (:error_rate summary) (/ 1.0 3.0))) 1e-9))
          (is (= 1 (:client_error_count summary)))
          (is (< (Math/abs (- (:client_error_rate summary) (/ 1.0 3.0))) 1e-9))
          (is (= "s" (:latency_unit summary)))
          (is (-approx? 0.02 (:latency_p50 summary)))
          (is (-approx? 0.028 (:latency_p90 summary)))
          (is (-approx? 0.0298 (:latency_p99 summary)))
          (is (= 1 (count (:series http))))
          (is (= 3 (:count (first (:series http)))))
          (is (= 1 (:error_count (first (:series http)))))
          (is (-approx? 0.02 (:latency_p50 (first (:series http)))))
          (is (= 2 (count operations)))
          (is (= 2 (:count get-orders)))
          (is (= 1 (:error_count get-orders)))
          (is (= 0.5 (:error_rate get-orders)))
          (is (= 0 (:client_error_count get-orders)))
          (is (= 1 (:count post-orders)))
          (is (= 0 (:error_count post-orders)))
          (is (= 1 (:client_error_count post-orders)))
          (is (= 1.0 (:client_error_rate post-orders)))))

      (testing "RPC span activity groups by rpc identity, not span name"
        (let [summary (:summary rpc)
              operations (:operations rpc)
              rpc-op (first operations)]
          (is (= ["rpc"] (get-in rpc [:provenance :protocols])))
          (is (= "rpc.status/span.status_code"
                 (get-in rpc [:provenance :error_source])))
          (is (= 2 (:count summary)))
          (is (< (Math/abs (- (:rate summary) (/ 2.0 60.0))) 1e-9))
          (is (= 1 (:error_count summary)))
          (is (= 0.5 (:error_rate summary)))
          (is (nil? (:client_error_count summary)))
          (is (nil? (:client_error_rate summary)))
          (is (-approx? 0.045 (:latency_p50 summary)))
          (is (= 1 (count operations)))
          (is (= "orders.OrderService/GetOrder" (:operation rpc-op)))
          (is (= "orders.OrderService" (:rpc_service rpc-op)))
          (is (= "GetOrder" (:rpc_method rpc-op)))
          (is (nil? (:span_name rpc-op)))
          (is (= 2 (:count rpc-op)))
          (is (= 1 (:error_count rpc-op)))
          (is (= 0.5 (:error_rate rpc-op)))
          (is (nil? (:client_error_count rpc-op)))))

      (testing "generic server spans form their own activity"
        (let [summary (:summary generic)
              background (first (:operations generic))]
          (is (= "Other server spans" (:label generic)))
          (is (= "operations" (:unit generic)))
          (is (= "span" (first (get-in generic [:provenance :protocols]))))
          (is (= "span.status_code" (get-in generic [:provenance :error_source])))
          (is (= 1 (:count summary)))
          (is (< (Math/abs (- (:rate summary) (/ 1.0 60.0))) 1e-9))
          (is (= 1 (:error_count summary)))
          (is (= 1.0 (:error_rate summary)))
          (is (nil? (:client_error_count summary)))
          (is (-approx? 0.06 (:latency_p50 summary)))
          (is (= 1 (count (:operations generic))))
          (is (= "background-job" (:operation background)))
          (is (= "background-job" (:span_name background)))
          (is (= 1 (:error_count background)))
          (is (= 1.0 (:error_rate background)))))

      (is (nil? (:summary body)))
      (is (nil? (:provenance body))))

    (testing "client-only traces do not fabricate activity signals"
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
        (is (= "missing_activity_source" (get-in body [:coverage :status])))
        (is (empty? (:activities body)))
        (is (true? (get-in body [:coverage :traces])))
        (is (some #{"missing_activity_source"} (get-in body [:coverage :issues])))))

    (testing "metrics win over spans within the same activity kind"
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
            http (-activity body "http_server")]
        (is (= 1 (count (:activities body))))
        (is (= 2 (get-in http [:summary :count])))
        (is (= 0 (get-in http [:summary :error_count])))
        (is (= "metrics" (get-in http [:provenance :source])))
        (is (= ["http.server.request.duration"]
               (get-in http [:provenance :metrics])))
        (is (= 1 (count (:operations http))))))))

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
          http (-activity body "http_server")
          rpc (-activity body "rpc_server")
          http-ops (into {} (map (juxt :operation identity)) (:operations http))
          rpc-ops (into {} (map (juxt :operation identity)) (:operations rpc))]
      (is (= 200 (h/status response)))
      (is (= 2 (count (:activities body))))
      (is (= "ok" (get-in body [:coverage :status])))
      (is (= "spans" (get-in http [:coverage :source])))
      (is (= "complete" (get-in http [:coverage :operation_attrs])))
      (is (= "complete" (get-in http [:coverage :error_status])))
      (is (= 2 (get-in http [:summary :count])))
      (is (= 1 (get-in http [:summary :error_count])))
      (is (= 0.5 (get-in http [:summary :error_rate])))
      (is (= 1 (get-in http [:summary :client_error_count])))
      (is (= 0.5 (get-in http [:summary :client_error_rate])))
      (is (= 2 (get-in rpc [:summary :count])))
      (is (= 1 (get-in rpc [:summary :error_count])))
      (is (= 0.5 (get-in rpc [:summary :error_rate])))
      (is (nil? (get-in rpc [:summary :client_error_count])))
      (is (nil? (get-in rpc [:summary :client_error_rate])))
      (is (= 1 (:error_count (http-ops "status-only-http-error"))))
      (is (= 0 (:client_error_count (http-ops "status-only-http-error"))))
      (is (= 0 (:error_count (http-ops "status-only-http-client"))))
      (is (= 0.0 (:error_rate (http-ops "status-only-http-client"))))
      (is (= 1 (:client_error_count (http-ops "status-only-http-client"))))
      (is (= 1.0 (:client_error_rate (http-ops "status-only-http-client"))))
      (is (= 1 (:error_count (rpc-ops "status-only-rpc-error"))))
      (is (= 0 (:error_count (rpc-ops "status-only-rpc-ok"))))
      (is (= 0.0 (:error_rate (rpc-ops "status-only-rpc-ok"))))
      (is (nil? (:client_error_count (rpc-ops "status-only-rpc-ok"))))
      (is (= 1 (:error_count (first (:series http)))))
      (is (= 1 (:client_error_count (first (:series http)))))
      (is (= 1 (:error_count (first (:series rpc)))))
      (is (nil? (:client_error_count (first (:series rpc)))))
      (is (= ["http"] (get-in http [:provenance :protocols])))
      (is (= ["rpc"] (get-in rpc [:provenance :protocols])))))

  (testing "series stay scoped to each activity's own time buckets"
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
          http (-activity body "http_server")
          rpc (-activity body "rpc_server")
          http-point (first (:series http))
          rpc-point (first (:series rpc))]
      (is (= 2 (count (:activities body))))
      (is (= 1 (count (:series http))))
      (is (= fixture-start (:timestamp http-point)))
      (is (= 1 (:count http-point)))
      (is (= 0 (:error_count http-point)))
      (is (= 0 (:client_error_count http-point)))
      (is (= 0.0 (:client_error_rate http-point)))
      (is (< (Math/abs (- (:rate http-point) 0.05)) 1e-9))
      (is (= 1 (count (:series rpc))))
      (is (= (+ fixture-start 20000) (:timestamp rpc-point)))
      (is (= 1 (:count rpc-point)))
      (is (= 0 (:error_count rpc-point)))
      (is (nil? (:client_error_count rpc-point)))
      (is (nil? (:client_error_rate rpc-point)))
      (is (< (Math/abs (- (:rate rpc-point) 0.05)) 1e-9))
      (is (= ["http"] (get-in http [:provenance :protocols])))
      (is (= ["rpc"] (get-in rpc [:provenance :protocols]))))))

(deftest service-overview-messaging-metrics-test
  (testing "Kafka consumer processing metrics use message units and error.type"
    (-export-delta-histogram!
      "kafka-consumer-service"
      "messaging.process.duration"
      "s"
      [0.01 0.02 0.03]
      [{:bucket-counts [1 2 0 0] :count 3 :sum 0.03
        :attributes {"messaging.system.name" "kafka"
                     "messaging.destination.name" "orders"
                     "messaging.destination.subscription.name" "orders-sub"
                     "messaging.consumer.group.name" "orders-cg"}}
       {:bucket-counts [0 0 4 1] :count 5 :sum 0.13
        :attributes {"messaging.system.name" "kafka"
                     "messaging.destination.name" "orders"
                     "messaging.destination.subscription.name" "orders-sub"
                     "messaging.consumer.group.name" "orders-cg"
                     "error.type" "processing_error"}}
       {:bucket-counts [2 0 0 0] :count 2 :sum 0.01
        :attributes {"messaging.system.name" "kafka"
                     "messaging.destination.name" "payments"}}])
    (let [response (-overview "kafka-consumer-service"
                              fixture-start fixture-end {:bucket_ms 60000})
          body (:body response)
          messaging (-activity body "messaging_consumer")
          summary (:summary messaging)
          provenance (:provenance messaging)]
      (is (= 200 (h/status response)))
      (is (= 1 (count (:activities body))))
      (is (= "Messaging consumer" (:label messaging)))
      (is (= "messages" (:unit messaging)))
      (is (= "Message rate" (:rate_label messaging)))
      (is (= "Processing latency" (:latency_label messaging)))
      (is (= "messages" (get-in messaging [:definitions :rate :unit])))
      (is (= "metrics" (:source provenance)))
      (is (= ["messaging"] (:protocols provenance)))
      (is (= ["messaging.process.duration"] (:metrics provenance)))
      (is (= "complete" (:sampling provenance)))
      (is (false? (:approximate provenance)))
      (is (= "s" (:latency_unit provenance)))
      (is (= ["s"] (:source_latency_units provenance)))
      (is (= "messaging.process.duration" (:rate_source provenance)))
      (is (= "error.type" (:error_source provenance)))
      (is (= "messaging.process.duration" (:latency_source provenance)))
      (is (= "complete" (get-in messaging [:coverage :operation_attrs])))
      (is (= "complete" (get-in messaging [:coverage :error_status])))
      (is (= 10 (:count summary)))
      (is (< (Math/abs (- (:rate summary) (/ 10.0 60.0))) 1e-9))
      (is (= 5 (:error_count summary)))
      (is (= 0.5 (:error_rate summary)))
      (is (nil? (:client_error_count summary)))
      (is (nil? (:client_error_rate summary)))
      (is (-approx? 0.02 (:latency_p50 summary)))
      (is (-approx? 0.03 (:latency_p90 summary)))
      (is (-approx? 0.03 (:latency_p99 summary)))
      (is (= 1 (count (:series messaging))))
      (is (= 10 (:count (first (:series messaging)))))
      (is (= 5 (:error_count (first (:series messaging)))))
      (is (= 2 (count (:operations messaging))))
      (let [orders (-find-by-operation messaging "kafka/orders/orders-sub/orders-cg")
            payments (-find-by-operation messaging "kafka/payments")]
        (is (some? orders))
        (is (= "kafka" (:messaging_system orders)))
        (is (= "orders" (:messaging_destination orders)))
        (is (= "orders-sub" (:messaging_subscription orders)))
        (is (= "orders-cg" (:messaging_consumer_group orders)))
        (is (= "process" (:messaging_operation_type orders)))
        (is (nil? (:span_name orders)))
        (is (nil? (:http_method orders)))
        (is (nil? (:rpc_service orders)))
        (is (= 8 (:count orders)))
        (is (= 5 (:error_count orders)))
        (is (< (Math/abs (- (:error_rate orders) (/ 5.0 8.0))) 1e-9))
        (is (-approx? 0.0225 (:latency_p50 orders)))
        (is (some? payments))
        (is (= "payments" (:messaging_destination payments)))
        (is (nil? (:messaging_subscription payments)))
        (is (nil? (:messaging_consumer_group payments)))
        (is (= 2 (:count payments)))
        (is (= 0 (:error_count payments)))
        (is (= 0.0 (:error_rate payments)))
        (is (-approx? 0.005 (:latency_p50 payments))))
      (is (true? (get-in body [:coverage :has_metrics])))
      (is (false? (get-in body [:coverage :traces])))))

  (testing "SQS client operation process rows exclude send/receive/settle"
    (-export-delta-histogram!
      "sqs-consumer-service"
      "messaging.client.operation.duration"
      "s"
      [0.01 0.02 0.03]
      [{:bucket-counts [1 3 0 0] :count 4 :sum 0.04
        :attributes {"messaging.system.name" "aws_sqs"
                     "messaging.destination.name" "orders-queue"
                     "messaging.operation.type" "process"}}
       {:bucket-counts [0 1 0 0] :count 1 :sum 0.015
        :attributes {"messaging.system.name" "aws_sqs"
                     "messaging.destination.name" "orders-queue"
                     "messaging.operation.type" "process"
                     "error.type" "TimeoutError"}}
       {:bucket-counts [100 0 0 0] :count 100 :sum 0.1
        :attributes {"messaging.system.name" "aws_sqs"
                     "messaging.destination.name" "orders-queue"
                     "messaging.operation.type" "send"}}
       {:bucket-counts [7 0 0 0] :count 7 :sum 0.07
        :attributes {"messaging.system.name" "aws_sqs"
                     "messaging.destination.name" "orders-queue"
                     "messaging.operation.type" "receive"}}
       {:bucket-counts [100 0 0 0] :count 100 :sum 0.1
        :attributes {"messaging.system.name" "aws_sqs"
                     "messaging.destination.name" "orders-queue"
                     "messaging.operation.type" "settle"}}])
    (let [body (:body (-overview "sqs-consumer-service"
                                 fixture-start fixture-end {:bucket_ms 60000}))
          messaging (-activity body "messaging_consumer")
          summary (:summary messaging)]
      (is (= 1 (count (:activities body))))
      (is (= 5 (:count summary)))
      (is (< (Math/abs (- (:rate summary) (/ 5.0 60.0))) 1e-9))
      (is (= 1 (:error_count summary)))
      (is (= 0.2 (:error_rate summary)))
      (is (nil? (:client_error_count summary)))
      (is (-approx? 0.01375 (:latency_p50 summary)))
      (is (-approx? 0.01875 (:latency_p90 summary)))
      (is (-approx? 0.019875 (:latency_p99 summary)))
      (is (= ["messaging.client.operation.duration"]
             (get-in messaging [:provenance :metrics])))
      (is (= "error.type" (get-in messaging [:provenance :error_source])))
      (is (= 1 (count (:operations messaging))))
      (let [operation (first (:operations messaging))]
        (is (= "aws_sqs/orders-queue" (:operation operation)))
        (is (= "aws_sqs" (:messaging_system operation)))
        (is (= "orders-queue" (:messaging_destination operation)))
        (is (= "process" (:messaging_operation_type operation)))
        (is (= 5 (:count operation)))
        (is (= 1 (:error_count operation)))
        (is (= 0.2 (:error_rate operation))))))

  (testing "receive variant is used only when no process rows exist"
    (-export-delta-histogram!
      "receive-only-service"
      "messaging.client.operation.duration"
      "s"
      [0.01 0.02 0.03]
      [{:bucket-counts [3 0 0 0] :count 3 :sum 0.015
        :attributes {"messaging.system.name" "aws_sqs"
                     "messaging.destination.name" "jobs"
                     "messaging.operation.type" "receive"}}
       {:bucket-counts [50 0 0 0] :count 50 :sum 0.25
        :attributes {"messaging.system.name" "aws_sqs"
                     "messaging.destination.name" "jobs"
                     "messaging.operation.type" "send"}}])
    (let [body (:body (-overview "receive-only-service"
                                 fixture-start fixture-end {:bucket_ms 60000}))
          messaging (-activity body "messaging_consumer")
          summary (:summary messaging)]
      (is (= 3 (:count summary)))
      (is (< (Math/abs (- (:rate summary) (/ 3.0 60.0))) 1e-9))
      (is (= 0 (:error_count summary)))
      (is (= 0.0 (:error_rate summary)))
      (is (-approx? 0.005 (:latency_p50 summary)))
      (is (= 1 (count (:operations messaging))))
      (let [operation (first (:operations messaging))]
        (is (= "aws_sqs/jobs" (:operation operation)))
        (is (= "receive" (:messaging_operation_type operation)))
        (is (= 3 (:count operation)))
        (is (= 0 (:error_count operation)))))))

(deftest service-overview-messaging-error-coverage-test
  (testing "messaging metrics without error.type metadata report unknown errors"
    (-export-delta-histogram!
      "unknown-error-service"
      "messaging.process.duration"
      "s"
      [0.01 0.02 0.03]
      [{:bucket-counts [1 2 0 0] :count 3 :sum 0.03
        :attributes {"messaging.system.name" "kafka"
                     "messaging.destination.name" "orders"}}
       {:bucket-counts [0 1 0 0] :count 1 :sum 0.015
        :attributes {"messaging.system.name" "kafka"}}])
    (let [response (-overview "unknown-error-service"
                              fixture-start fixture-end {:bucket_ms 60000})
          body (:body response)
          messaging (-activity body "messaging_consumer")
          summary (:summary messaging)
          issues (set (get-in messaging [:coverage :issues]))]
      (is (= 200 (h/status response)))
      (is (= 1 (count (:activities body))))
      (is (= "partial" (get-in messaging [:coverage :operation_attrs])))
      (is (= "missing" (get-in messaging [:coverage :error_status])))
      (is (contains? issues "missing_operation_attrs"))
      (is (contains? issues "missing_error_status"))
      (is (= 4 (:count summary)))
      (is (nil? (:error_count summary)))
      (is (nil? (:error_rate summary)))
      (is (nil? (:client_error_count summary)))
      (is (nil? (:client_error_rate summary)))
      (is (-approx? (/ 4.0 300.0) (:latency_p50 summary)))
      (is (= 2 (count (:operations messaging))))
      (let [orders (-find-by-operation messaging "kafka/orders")
            unknown (-find-by-operation messaging "kafka")]
        (is (some? orders))
        (is (= 3 (:count orders)))
        (is (nil? (:error_count orders)))
        (is (nil? (:error_rate orders)))
        (is (some? unknown))
        (is (= 1 (:count unknown)))
        (is (nil? (:messaging_destination unknown)))))))

(deftest service-overview-consumer-span-fallback-test
  (testing "consumer spans use error.type/span status and exclude producers"
    (h/export-traces!
      {:service-name "consumer-span-service"
       :tracer-name "test"
       :spans [{:trace-id "00000000000000000000000000000010"
                :span-id "0000000000000021"
                :name "process orders"
                :kind :consumer
                :start-time-ns (* (+ fixture-start 1000) 1000000)
                :end-time-ns (* (+ fixture-start 1100) 1000000)
                :attributes {"messaging.system.name" "kafka"
                             "messaging.destination.name" "orders"
                             "messaging.destination.subscription.name" "orders-sub"
                             "messaging.consumer.group.name" "orders-cg"
                             "error.type" "handler_error"}
                :status :unset}
               {:trace-id "00000000000000000000000000000010"
                :span-id "0000000000000022"
                :name "process orders"
                :kind :consumer
                :start-time-ns (* (+ fixture-start 2000) 1000000)
                :end-time-ns (* (+ fixture-start 2200) 1000000)
                :attributes {"messaging.system.name" "kafka"
                             "messaging.destination.name" "orders"
                             "messaging.destination.subscription.name" "orders-sub"
                             "messaging.consumer.group.name" "orders-cg"}
                :status :ok}
               {:trace-id "00000000000000000000000000000010"
                :span-id "0000000000000023"
                :name "process payments"
                :kind :consumer
                :start-time-ns (* (+ fixture-start 3000) 1000000)
                :end-time-ns (* (+ fixture-start 3300) 1000000)
                :attributes {"messaging.system.name" "kafka"
                             "messaging.destination.name" "payments"}
                :status :error}
               {:trace-id "00000000000000000000000000000010"
                :span-id "0000000000000024"
                :name "send orders"
                :kind :producer
                :start-time-ns (* (+ fixture-start 4000) 1000000)
                :end-time-ns (* (+ fixture-start 4050) 1000000)
                :attributes {"messaging.system.name" "kafka"
                             "messaging.destination.name" "orders"
                             "messaging.operation.type" "send"
                             "error.type" "send_failed"}
                :status :error}
               {:trace-id "00000000000000000000000000000010"
                :span-id "0000000000000025"
                :name "send orders client"
                :kind :client
                :start-time-ns (* (+ fixture-start 5000) 1000000)
                :end-time-ns (* (+ fixture-start 5050) 1000000)
                :attributes {"messaging.system.name" "kafka"
                             "messaging.destination.name" "orders"
                             "messaging.operation.type" "send"}
                :status :error}
               {:trace-id "00000000000000000000000000000010"
                :span-id "0000000000000026"
                :name "GET /health"
                :kind :server
                :start-time-ns (* (+ fixture-start 6000) 1000000)
                :end-time-ns (* (+ fixture-start 6020) 1000000)
                :attributes {"http.request.method" "GET"
                             "http.route" "/health"
                             "http.response.status_code" 200}
                :status :ok}
               {:trace-id "00000000000000000000000000000010"
                :span-id "0000000000000027"
                :name "background-job"
                :kind :server
                :start-time-ns (* (+ fixture-start 7000) 1000000)
                :end-time-ns (* (+ fixture-start 7010) 1000000)
                :status :error}]})
    (let [response (-overview "consumer-span-service"
                              fixture-start fixture-end {:bucket_ms 60000})
          body (:body response)
          messaging (-activity body "messaging_consumer")
          http (-activity body "http_server")
          generic (-activity body "generic")]
      (is (= 200 (h/status response)))
      (is (= 3 (count (:activities body))))
      (is (= "ok" (get-in body [:coverage :status])))
      (is (true? (get-in body [:coverage :traces])))
      (is (false? (get-in body [:coverage :has_metrics])))
      (is (= "Messaging consumer" (:label messaging)))
      (is (= "messages" (:unit messaging)))
      (is (= "spans" (get-in messaging [:provenance :source])))
      (is (= ["messaging"] (get-in messaging [:provenance :protocols])))
      (is (= [] (get-in messaging [:provenance :metrics])))
      (is (= "sampled" (get-in messaging [:provenance :sampling])))
      (is (true? (get-in messaging [:provenance :approximate])))
      (is (= ["ms"] (get-in messaging [:provenance :source_latency_units])))
      (is (= "consumer_spans" (get-in messaging [:provenance :rate_source])))
      (is (= "error.type/span.status_code"
             (get-in messaging [:provenance :error_source])))
      (is (= "spans" (get-in messaging [:coverage :source])))
      (is (= "complete" (get-in messaging [:coverage :operation_attrs])))
      (is (= "complete" (get-in messaging [:coverage :error_status])))
      (is (= 3 (get-in messaging [:summary :count])))
      (is (< (Math/abs (- (get-in messaging [:summary :rate]) 0.05)) 1e-9))
      (is (= 2 (get-in messaging [:summary :error_count])))
      (is (< (Math/abs (- (get-in messaging [:summary :error_rate]) (/ 2.0 3.0))) 1e-9))
      (is (nil? (get-in messaging [:summary :client_error_count])))
      (is (-approx? 0.2 (get-in messaging [:summary :latency_p50])))
      (is (-approx? 0.28 (get-in messaging [:summary :latency_p90])))
      (is (-approx? 0.298 (get-in messaging [:summary :latency_p99])))
      (is (= 2 (count (:operations messaging))))
      (let [orders (-find-by-operation messaging "kafka/orders/orders-sub/orders-cg")
            payments (-find-by-operation messaging "kafka/payments")]
        (is (some? orders))
        (is (= "kafka" (:messaging_system orders)))
        (is (= "orders" (:messaging_destination orders)))
        (is (= "orders-sub" (:messaging_subscription orders)))
        (is (= "orders-cg" (:messaging_consumer_group orders)))
        (is (= "process" (:messaging_operation_type orders)))
        (is (nil? (:span_name orders)))
        (is (= 2 (:count orders)))
        (is (= 1 (:error_count orders)))
        (is (= 0.5 (:error_rate orders)))
        (is (-approx? 0.15 (:latency_p50 orders)))
        (is (some? payments))
        (is (= "payments" (:messaging_destination payments)))
        (is (= 1 (:count payments)))
        (is (= 1 (:error_count payments)))
        (is (= 1.0 (:error_rate payments)))
        (is (-approx? 0.3 (:latency_p50 payments))))
      (is (= 1 (get-in http [:summary :count])))
      (is (= 1 (get-in generic [:summary :count])))))

  (testing "receive consumer spans are used when no process spans exist"
    (h/export-traces!
      {:service-name "consumer-receive-span-service"
       :tracer-name "test"
       :spans [{:trace-id "00000000000000000000000000000011"
                :span-id "0000000000000028"
                :name "receive jobs"
                :kind :client
                :start-time-ns (* (+ fixture-start 1000) 1000000)
                :end-time-ns (* (+ fixture-start 1050) 1000000)
                :attributes {"messaging.system.name" "aws_sqs"
                             "messaging.destination.name" "jobs"
                             "messaging.operation.type" "receive"}
                :status :ok}]})
    (let [body (:body (-overview "consumer-receive-span-service"
                                 fixture-start fixture-end {:bucket_ms 60000}))
          messaging (-activity body "messaging_consumer")]
      (is (= 1 (count (:activities body))))
      (is (= 1 (get-in messaging [:summary :count])))
      (is (= 0 (get-in messaging [:summary :error_count])))
      (is (= "spans" (get-in messaging [:provenance :source])))
      (is (= 1 (count (:operations messaging))))
      (let [operation (first (:operations messaging))]
        (is (= "aws_sqs/jobs" (:operation operation)))
        (is (= "receive" (:messaging_operation_type operation)))
        (is (= 1 (:count operation))))))

  (testing "producer-only spans do not fabricate messaging activity"
    (h/export-traces!
      {:service-name "producer-only-span-service"
       :tracer-name "test"
       :spans [{:trace-id "00000000000000000000000000000012"
                :span-id "0000000000000029"
                :name "send orders"
                :kind :producer
                :start-time-ns (* (+ fixture-start 1000) 1000000)
                :end-time-ns (* (+ fixture-start 1050) 1000000)
                :attributes {"messaging.system.name" "kafka"
                             "messaging.destination.name" "orders"
                             "messaging.operation.type" "send"}
                :status :error}]})
    (let [body (:body (-overview "producer-only-span-service"
                                 fixture-start fixture-end {:bucket_ms 60000}))]
      (is (= "missing_activity_source" (get-in body [:coverage :status])))
      (is (empty? (:activities body)))
      (is (true? (get-in body [:coverage :traces]))))))

(deftest service-overview-multi-activity-test
  (testing "heterogeneous metric activities stay separate and are never summed"
    (-export-delta-histogram!
      "mixed-metrics-service"
      "http.server.request.duration"
      "s"
      [0.01 0.02 0.03]
      [{:bucket-counts [4 0 0 0] :count 4 :sum 0.02
        :attributes {"http.request.method" "GET"
                     "http.route" "/orders"
                     "http.response.status_code" "200"}}
       {:bucket-counts [0 1 0 0] :count 1 :sum 0.015
        :attributes {"http.request.method" "GET"
                     "http.route" "/orders"
                     "http.response.status_code" "500"}}])
    (-export-delta-histogram!
      "mixed-metrics-service"
      "messaging.process.duration"
      "s"
      [0.01 0.02 0.03]
      [{:bucket-counts [0 6 0 0] :count 6 :sum 0.09
        :attributes {"messaging.system.name" "kafka"
                     "messaging.destination.name" "events"}}
       {:bucket-counts [0 0 2 0] :count 2 :sum 0.05
        :attributes {"messaging.system.name" "kafka"
                     "messaging.destination.name" "events"
                     "error.type" "poison"}}])
    (let [response (-overview "mixed-metrics-service"
                              fixture-start fixture-end {:bucket_ms 60000})
          body (:body response)
          http (-activity body "http_server")
          messaging (-activity body "messaging_consumer")]
      (is (= 200 (h/status response)))
      (is (= 2 (count (:activities body))))
      (is (= ["http_server" "messaging_consumer"]
             (mapv :kind (:activities body))))
      (is (= 5 (get-in http [:summary :count])))
      (is (= 1 (get-in http [:summary :error_count])))
      (is (= 0.2 (get-in http [:summary :error_rate])))
      (is (= 0 (get-in http [:summary :client_error_count])))
      (is (-approx? 0.00625 (get-in http [:summary :latency_p50])))
      (is (-approx? 0.015 (get-in http [:summary :latency_p90])))
      (is (-approx? 0.0195 (get-in http [:summary :latency_p99])))
      (is (= "requests" (:unit http)))
      (is (= "Request rate" (:rate_label http)))
      (is (= "metrics" (get-in http [:provenance :source])))
      (is (= ["http.server.request.duration"]
             (get-in http [:provenance :metrics])))
      (is (= 1 (count (:operations http))))
      (is (= 5 (:count (first (:operations http)))))

      (is (= 8 (get-in messaging [:summary :count])))
      (is (= 2 (get-in messaging [:summary :error_count])))
      (is (= 0.25 (get-in messaging [:summary :error_rate])))
      (is (nil? (get-in messaging [:summary :client_error_count])))
      (is (-approx? (/ 1.0 60.0) (get-in messaging [:summary :latency_p50])))
      (is (-approx? 0.026 (get-in messaging [:summary :latency_p90])))
      (is (-approx? 0.0296 (get-in messaging [:summary :latency_p99])))
      (is (= "messages" (:unit messaging)))
      (is (= "Message rate" (:rate_label messaging)))
      (is (= "metrics" (get-in messaging [:provenance :source])))
      (is (= ["messaging"] (get-in messaging [:provenance :protocols])))
      (is (= ["messaging.process.duration"]
             (get-in messaging [:provenance :metrics])))
      (is (= 1 (count (:operations messaging))))
      (is (= 8 (:count (first (:operations messaging)))))

      (is (not-any? #(= 13 (get-in % [:summary :count]))
                    (:activities body)))
      (is (not-any? #(= 3 (get-in % [:summary :error_count]))
                    (:activities body)))
      (is (true? (get-in body [:coverage :has_metrics])))
      (is (some #{"missing_traces"} (get-in body [:coverage :issues])))))

  (testing "metric and span fallback sources coexist for different activity kinds"
    (-export-delta-histogram!
      "hybrid-activity-service"
      "http.server.request.duration"
      "s"
      [0.01 0.02 0.03]
      [{:bucket-counts [2 0 0 0] :count 2 :sum 0.01
        :attributes {"http.request.method" "GET"
                     "http.route" "/hybrid"
                     "http.response.status_code" "200"}}])
    (h/export-traces!
      {:service-name "hybrid-activity-service"
       :tracer-name "test"
       :spans [{:trace-id "00000000000000000000000000000013"
                :span-id "0000000000000030"
                :name "process events"
                :kind :consumer
                :start-time-ns (* (+ fixture-start 1000) 1000000)
                :end-time-ns (* (+ fixture-start 1050) 1000000)
                :attributes {"messaging.system.name" "kafka"
                             "messaging.destination.name" "events"}
                :status :ok}
               {:trace-id "00000000000000000000000000000013"
                :span-id "0000000000000031"
                :name "process events"
                :kind :consumer
                :start-time-ns (* (+ fixture-start 2000) 1000000)
                :end-time-ns (* (+ fixture-start 2100) 1000000)
                :attributes {"messaging.system.name" "kafka"
                             "messaging.destination.name" "events"}
                :status :error}
               {:trace-id "00000000000000000000000000000013"
                :span-id "0000000000000032"
                :name "process events"
                :kind :consumer
                :start-time-ns (* (+ fixture-start 3000) 1000000)
                :end-time-ns (* (+ fixture-start 3150) 1000000)
                :attributes {"messaging.system.name" "kafka"
                             "messaging.destination.name" "events"}
                :status :ok}]})
    (let [body (:body (-overview "hybrid-activity-service"
                                 fixture-start fixture-end {:bucket_ms 60000}))
          http (-activity body "http_server")
          messaging (-activity body "messaging_consumer")]
      (is (= 2 (count (:activities body))))
      (is (= 2 (get-in http [:summary :count])))
      (is (= "metrics" (get-in http [:provenance :source])))
      (is (= "spans" (get-in messaging [:provenance :source])))
      (is (= "consumer_spans" (get-in messaging [:provenance :rate_source])))
      (is (= 3 (get-in messaging [:summary :count])))
      (is (= 1 (get-in messaging [:summary :error_count])))
      (is (< (Math/abs (- (get-in messaging [:summary :error_rate]) (/ 1.0 3.0))) 1e-9))
      (is (-approx? 0.1 (get-in messaging [:summary :latency_p50])))
      (is (= 1 (count (:operations messaging))))
      (let [operation (first (:operations messaging))]
        (is (= "kafka/events" (:operation operation)))
        (is (= 3 (:count operation)))
        (is (= 1 (:error_count operation))))
      (is (true? (get-in body [:coverage :has_metrics])))
      (is (true? (get-in body [:coverage :traces])))
      (is (not-any? #(= 5 (get-in % [:summary :count]))
                    (:activities body))))))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (require '[kaocha.repl :as k])
  (k/run #'service-overview-obi-fixture-test)
  (k/run #'service-overview-messaging-metrics-test)

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
