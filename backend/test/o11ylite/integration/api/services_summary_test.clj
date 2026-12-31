;; ---------------------------------------------------------
;; o11ylite.integration.api.services-summary-test
;;
;; Integration tests for GET /api/services/summary batch endpoint.
;; Uses the real OBI fixture plus seeded coverage-state cases.
;; ---------------------------------------------------------

(ns o11ylite.integration.api.services-summary-test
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
(def ^:private fixture-end (+ fixture-start 60000))

(defn- -summary-url
  [params]
  (let [query (str/join "&"
                        (map (fn [[k v]]
                               (str (name k) "=" (java.net.URLEncoder/encode (str v) "UTF-8")))
                             params))]
    (str "/api/services/summary?" query)))

(defn- -summary
  [start end]
  (h/get-json (-summary-url {:start start :end end})))

(defn- -find-service
  [services name]
  (first (filter #(= name (:name %)) services)))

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

(def ^:private obi-boundaries
  [0.0 0.005 0.01 0.025 0.05 0.075 0.1 0.25 0.5 0.75 1.0 2.5 5.0 7.5 10.0])

(defn- -bucket-counts
  "16 bucket counts matching the OBI fixture, all observations in (1.0, 2.5]."
  [total]
  (assoc (vec (repeat 16 0)) 11 total))

(defn- -export-histogram!
  "Export cumulative histogram snapshots matching the OBI fixture metadata.
   First snapshot initializes normalizer state; second produces delta rows."
  [service data-points]
  (let [metric (fn [t-ms dps]
                 (h/build-histogram-metric
                   {:name "http.server.request.duration"
                    :description "HTTP server request duration"
                    :unit "s"
                    :temporality :cumulative
                    :boundaries obi-boundaries
                    :data-points (mapv #(assoc % :time-ns (* t-ms 1000000))
                                       dps)}))
        zero-dps (mapv #(-> %
                            (assoc :bucket-counts
                                   (vec (repeat (count (:bucket-counts %)) 0))
                                   :count 0
                                   :sum 0))
                       data-points)]
    (h/export-metrics!
      {:service-name service
       :meter-name "test-meter"
       :metrics [(metric (+ fixture-start 1000) zero-dps)]})
    (h/export-metrics!
      {:service-name service
       :meter-name "test-meter"
       :metrics [(metric (+ fixture-start 2000) data-points)]})))

(defn- -approx?
  [expected actual]
  (and (number? actual)
       (< (Math/abs (- (double expected) (double actual))) 1e-9)))

(defn- -seed-summary-fixtures!
  []
  (-post-fixture-lines! "/v1/metrics"
                        (str/split-lines (slurp (-fixture-file "metrics.jsonl"))))
  (-post-fixture-lines! "/v1/traces"
                        (str/split-lines (slurp (-fixture-file "traces.jsonl"))))

  (-export-histogram!
    "orders-api"
    [{:bucket-counts (-bucket-counts 3) :count 3 :sum 30
      :attributes {"http.request.method" "GET"
                   "http.route" "/orders"
                   "http.response.status_code" "200"}}
     {:bucket-counts (-bucket-counts 5) :count 5 :sum 130
      :attributes {"http.request.method" "GET"
                   "http.route" "/orders"
                   "http.response.status_code" "500"}}
     {:bucket-counts (-bucket-counts 2) :count 2 :sum 10
      :attributes {"http.request.method" "POST"
                   "http.route" "/orders"
                   "http.response.status_code" "404"}}
     {:bucket-counts (-bucket-counts 1) :count 1 :sum 15
      :attributes {"http.response.status_code" "503"}}])

  (-export-histogram!
    "idle-service"
    [{:bucket-counts (-bucket-counts 0) :count 0 :sum 0
      :attributes {"http.request.method" "GET"
                   "http.route" "/idle"
                   "http.response.status_code" "200"}}])

  (-export-histogram!
    "mixed-bucket-service"
    [{:bucket-counts (-bucket-counts 5) :count 5 :sum 10
      :attributes {"http.request.method" "GET"
                   "http.route" "/valid"
                   "http.response.status_code" "200"}}
     {:bucket-counts [100 0 0 0] :count 100 :sum 1000
      :attributes {"http.request.method" "GET"
                   "http.route" "/malformed"
                   "http.response.status_code" "200"}}])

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

  (h/export-traces!
    {:service-name "internal-span-service"
     :tracer-name "test"
     :spans [{:trace-id "00000000000000000000000000000002"
              :span-id "0000000000000002"
              :name "background job"
              :kind :internal
              :start-time-ns (* (+ fixture-start 1000) 1000000)
              :end-time-ns (* (+ fixture-start 1100) 1000000)
              :status :ok}]})

  (h/export-traces!
    {:service-name "span-fallback-service"
     :tracer-name "test"
     :spans [{:trace-id "00000000000000000000000000000003"
              :span-id "0000000000000003"
              :name "GET /span"
              :kind :server
              :start-time-ns (* (+ fixture-start 1000) 1000000)
              :end-time-ns (* (+ fixture-start 1010) 1000000)
              :attributes {"http.request.method" "GET"
                           "http.route" "/span"
                           "http.response.status_code" 200}
              :status :ok}
             {:trace-id "00000000000000000000000000000003"
              :span-id "0000000000000004"
              :name "GET /span"
              :kind :server
              :start-time-ns (* (+ fixture-start 2000) 1000000)
              :end-time-ns (* (+ fixture-start 2030) 1000000)
              :attributes {"http.request.method" "GET"
                           "http.route" "/span"
                           "http.response.status_code" 500}
              :status :error}
             {:trace-id "00000000000000000000000000000003"
              :span-id "0000000000000005"
              :name "POST /span"
              :kind :server
              :start-time-ns (* (+ fixture-start 3000) 1000000)
              :end-time-ns (* (+ fixture-start 3020) 1000000)
              :attributes {"http.request.method" "POST"
                           "http.route" "/span"
                           "http.response.status_code" 404}
              :status :ok}
             {:trace-id "00000000000000000000000000000003"
              :span-id "0000000000000006"
              :name "GET downstream"
              :kind :client
              :start-time-ns (* (+ fixture-start 4000) 1000000)
              :end-time-ns (* (+ fixture-start 4999) 1000000)
              :status :error}
             {:trace-id "00000000000000000000000000000003"
              :span-id "0000000000000007"
              :name "internal work"
              :kind :internal
              :start-time-ns (* (+ fixture-start 5000) 1000000)
              :end-time-ns (* (+ fixture-start 5888) 1000000)
              :status :error}]})

  (h/export-traces!
    {:service-name "status-only-spans-service"
     :tracer-name "test"
     :spans [{:trace-id "0000000000000000000000000000000b"
              :span-id "000000000000001b"
              :name "status-only-http-error"
              :kind :server
              :start-time-ns (* (+ fixture-start 1000) 1000000)
              :end-time-ns (* (+ fixture-start 1010) 1000000)
              :attributes {"http.response.status_code" 503}
              :status :unset}
             {:trace-id "0000000000000000000000000000000b"
              :span-id "000000000000001c"
              :name "status-only-http-client"
              :kind :server
              :start-time-ns (* (+ fixture-start 2000) 1000000)
              :end-time-ns (* (+ fixture-start 2020) 1000000)
              :attributes {"http.response.status_code" 404}
              :status :error}
             {:trace-id "0000000000000000000000000000000b"
              :span-id "000000000000001d"
              :name "status-only-rpc-error"
              :kind :server
              :start-time-ns (* (+ fixture-start 3000) 1000000)
              :end-time-ns (* (+ fixture-start 3030) 1000000)
              :attributes {"rpc.grpc.status_code" "2"}
              :status :unset}]})

  (h/export-metrics!
    {:service-name "rpc-service"
     :meter-name "test-meter"
     :metrics [(h/build-histogram-metric
                 {:name "rpc.server.call.duration"
                  :description "RPC server call duration"
                  :unit "ms"
                  :temporality :delta
                  :boundaries [10 20 30]
                  :data-points
                  [{:bucket-counts [1 2 0 0] :count 3 :sum 30
                    :time-ns (* (+ fixture-start 1000) 1000000)
                    :attributes {"rpc.service" "orders.OrderService"
                                 "rpc.method" "GetOrder"
                                 "rpc.grpc.status_code" "0"}}
                   {:bucket-counts [0 0 4 1] :count 5 :sum 130
                    :time-ns (* (+ fixture-start 1000) 1000000)
                    :attributes {"rpc.service" "orders.OrderService"
                                 "rpc.method" "GetOrder"
                                 "rpc.grpc.status_code" "2"}}
                   {:bucket-counts [2 0 0 0] :count 2 :sum 10
                    :time-ns (* (+ fixture-start 1000) 1000000)
                    :attributes {"rpc.service" "orders.OrderService"
                                 "rpc.method" "ListOrders"
                                 "rpc.response.status_code" "OK"}}]})]})

  (h/export-metrics!
    {:service-name "rpc-legacy-service"
     :meter-name "test-meter"
     :metrics [(h/build-histogram-metric
                 {:name "rpc.server.duration"
                  :description "Legacy RPC server duration"
                  :unit "ms"
                  :temporality :delta
                  :boundaries [10 20 30]
                  :data-points
                  [{:bucket-counts [1 0 0 0] :count 1 :sum 5
                    :time-ns (* (+ fixture-start 1000) 1000000)
                    :attributes {"rpc.service" "legacy.LegacyService"
                                 "rpc.method" "Call"
                                 "rpc.grpc.status_code" "0"}}
                   {:bucket-counts [0 0 1 0] :count 1 :sum 25
                    :time-ns (* (+ fixture-start 1000) 1000000)
                    :attributes {"rpc.service" "legacy.LegacyService"
                                 "rpc.method" "Call"
                                 "rpc.grpc.status_code" "9"}}]})]})

  (-export-histogram!
    "dual-signal-service"
    [{:bucket-counts (-bucket-counts 2) :count 2 :sum 20
      :attributes {"http.request.method" "GET"
                   "http.route" "/dual"
                   "http.response.status_code" "200"}}])

  (h/export-traces!
    {:service-name "dual-signal-service"
     :tracer-name "test"
     :spans [{:trace-id "00000000000000000000000000000004"
              :span-id "0000000000000008"
              :name "GET /dual"
              :kind :server
              :start-time-ns (* (+ fixture-start 1000) 1000000)
              :end-time-ns (* (+ fixture-start 1100) 1000000)
              :attributes {"http.request.method" "GET"
                           "http.route" "/dual"
                           "http.response.status_code" 500}
              :status :error}
             {:trace-id "00000000000000000000000000000004"
              :span-id "0000000000000009"
              :name "GET /dual"
              :kind :server
              :start-time-ns (* (+ fixture-start 1200) 1000000)
              :end-time-ns (* (+ fixture-start 1300) 1000000)
              :attributes {"http.request.method" "GET"
                           "http.route" "/dual"
                           "http.response.status_code" 200}
              :status :ok}]})

  (h/export-logs!
    {:service-name "logs-only-service"
     :logger-name "test"
     :logs [{:body "hello"
             :time-ns (* (+ fixture-start 1000) 1000000)
             :severity :info}]})

  (h/export-metrics!
    {:service-name "gauge-only-service"
     :meter-name "test-meter"
     :metrics [(h/build-gauge-metric
                 {:name "other.gauge"
                  :unit "1"
                  :data-points [{:value 1.0
                                 :time-ns (* (+ fixture-start 1000) 1000000)}]})]})

  (h/export-metrics!
    {:service-name "stale-service"
     :meter-name "test-meter"
     :metrics [(h/build-gauge-metric
                 {:name "other.gauge"
                  :unit "1"
                  :data-points [{:value 1.0
                                 :time-ns (* (- fixture-start 60000) 1000000)}]})]})

  (services/upsert-services! (:db/sqlite h/*system*)
                             ["catalog-only-service"]
                             (System/currentTimeMillis)))

;; ---------------------------------------------------------
;; Tests

(deftest services-summary-test
  (-seed-summary-fixtures!)

  (let [response (-summary fixture-start fixture-end)
        body (:body response)
        services (:services body)
        headers (set (map :name services))]
    (is (= 200 (h/status response)))
    (is (h/json-response? response))
    (is (= {:start_ms fixture-start :end_ms fixture-end} (:window body)))
    (is (= "Error rate" (get-in body [:definitions :error :name])))
    (is (false? (get-in body [:definitions :error :application_errors_included])))
    (is (= (map :name services) (sort (map :name services))))
    (is (not (contains? headers "unknown_service")))

    (testing "OBI edge service summary merges instances and reports coverage"
      (let [edge (-find-service services "edge")
            summary (:summary edge)
            coverage (:coverage edge)
            provenance (:provenance edge)]
        (is (some? edge))
        (is (= 87 (:requests summary)))
        (is (< (Math/abs (- 1.45 (:request_rate summary))) 1e-9))
        (is (= 0 (:error_count summary)))
        (is (= 0.0 (:error_rate summary)))
        (is (= 0 (:client_error_count summary)))
        (is (= 0.0 (:client_error_rate summary)))
        (is (= "s" (:latency_unit summary)))
        (is (-approx? 0.0025 (:latency_p50 summary)))
        (is (-approx? 0.0045 (:latency_p90 summary)))
        (is (-approx? 0.00495 (:latency_p99 summary)))
        (is (= "ok" (:status coverage)))
        (is (= "metrics" (:source coverage)))
        (is (true? (:traces coverage)))
        (is (false? (:logs coverage)))
        (is (true? (:has_metrics coverage)))
        (is (= "complete" (:operation_attrs coverage)))
        (is (= "complete" (:error_status coverage)))
        (is (some #{"missing_logs"} (:issues coverage)))
        (is (number? (:last_telemetry_at edge)))
        (is (= (:last_telemetry_at edge) (:last_activity_at coverage)))
        (is (= "metrics" (:source provenance)))
        (is (= ["http"] (:protocols provenance)))
        (is (= ["http.server.request.duration"] (:metrics provenance)))
        (is (= "complete" (:sampling provenance)))
        (is (false? (:approximate provenance)))
        (is (= ["s"] (:source_latency_units provenance)))
        (is (= 0 (:error_5xx_count summary)))
        (is (= 0.0 (:error_5xx_ratio summary)))
        (is (true? (:server_metric coverage)))
        (is (= "complete" (:route_attrs coverage)))
        (is (= "complete" (:status_codes coverage)))))

    (testing "orders-api applies error/client-error classification and operation coverage"
      (let [orders (-find-service services "orders-api")
            summary (:summary orders)
            coverage (:coverage orders)]
        (is (= 11 (:requests summary)))
        (is (< (Math/abs (- (:request_rate summary) (/ 11.0 60.0))) 1e-9))
        (is (= 6 (:error_count summary)))
        (is (< (Math/abs (- (:error_rate summary) (/ 6.0 11.0))) 1e-9))
        (is (= 2 (:client_error_count summary)))
        (is (< (Math/abs (- (:client_error_rate summary) (/ 2.0 11.0))) 1e-9))
        (is (= "s" (:latency_unit summary)))
        (is (-approx? 1.75 (:latency_p50 summary)))
        (is (-approx? 2.35 (:latency_p90 summary)))
        (is (-approx? 2.485 (:latency_p99 summary)))
        (is (= "ok" (:status coverage)))
        (is (= "metrics" (:source coverage)))
        (is (= "partial" (:operation_attrs coverage)))
        (is (= "complete" (:error_status coverage)))
        (is (some #{"missing_operation_attrs"} (:issues coverage)))
        (is (= 6 (:error_5xx_count summary)))
        (is (< (Math/abs (- (:error_5xx_ratio summary) (/ 6.0 11.0))) 1e-9))
        (is (= "partial" (:route_attrs coverage)))))

    (testing "malformed histogram bucket vectors are excluded from batch quantiles"
      (let [entry (-find-service services "mixed-bucket-service")
            summary (:summary entry)]
        (is (= 105 (:requests summary)))
        (is (-approx? 1.75 (:latency_p50 summary)))
        (is (-approx? 2.35 (:latency_p90 summary)))
        (is (-approx? 2.485 (:latency_p99 summary)))))

    (testing "idle histogram remains healthy with zero requests"
      (let [idle (-find-service services "idle-service")
            summary (:summary idle)
            coverage (:coverage idle)]
        (is (= "ok" (:status coverage)))
        (is (= 0 (:requests summary)))
        (is (= 0.0 (:request_rate summary)))
        (is (nil? (:error_count summary)))
        (is (nil? (:error_rate summary)))
        (is (nil? (:client_error_count summary)))
        (is (nil? (:client_error_rate summary)))
        (is (= "metrics" (:source coverage)))
        (is (= "complete" (:operation_attrs coverage)))
        (is (= "complete" (:error_status coverage)))))

    (testing "RPC metrics support gRPC status, aliases, and unit conversion"
      (let [rpc (-find-service services "rpc-service")
            summary (:summary rpc)
            coverage (:coverage rpc)
            provenance (:provenance rpc)]
        (is (= 10 (:requests summary)))
        (is (= 5 (:error_count summary)))
        (is (< (Math/abs (- (:error_rate summary) 0.5)) 1e-9))
        (is (nil? (:client_error_count summary)))
        (is (nil? (:client_error_rate summary)))
        (is (= "s" (:latency_unit summary)))
        (is (-approx? 0.02 (:latency_p50 summary)))
        (is (-approx? 0.03 (:latency_p90 summary)))
        (is (= "metrics" (:source coverage)))
        (is (= "complete" (:operation_attrs coverage)))
        (is (= "complete" (:error_status coverage)))
        (is (= "metrics" (:source provenance)))
        (is (= ["rpc"] (:protocols provenance)))
        (is (= ["rpc.server.call.duration"] (:metrics provenance)))
        (is (= ["ms"] (:source_latency_units provenance)))
        (is (nil? (:error_5xx_count summary)))
        (is (nil? (:error_5xx_ratio summary))))

      (let [legacy (-find-service services "rpc-legacy-service")
            summary (:summary legacy)
            provenance (:provenance legacy)]
        (is (= 2 (:requests summary)))
        (is (= 1 (:error_count summary)))
        (is (< (Math/abs (- (:error_rate summary) 0.5)) 1e-9))
        (is (= ["rpc.server.duration"] (:metrics provenance)))
        (is (= ["ms"] (:source_latency_units provenance)))))

    (testing "server spans are the fallback when no server metric exists"
      (let [traces-only (-find-service services "traces-only-service")
            summary (:summary traces-only)
            coverage (:coverage traces-only)
            provenance (:provenance traces-only)]
        (is (= "ok" (:status coverage)))
        (is (= "spans" (:source coverage)))
        (is (= 1 (:requests summary)))
        (is (= 0 (:error_count summary)))
        (is (= 0.0 (:error_rate summary)))
        (is (-approx? 0.1 (:latency_p50 summary)))
        (is (= "spans" (:source provenance)))
        (is (= ["http"] (:protocols provenance)))
        (is (= "sampled" (:sampling provenance)))
        (is (true? (:approximate provenance)))
        (is (= ["ms"] (:source_latency_units provenance))))

      (let [span-service (-find-service services "span-fallback-service")
            summary (:summary span-service)
            coverage (:coverage span-service)]
        (is (= 3 (:requests summary)))
        (is (= 1 (:error_count summary)))
        (is (< (Math/abs (- (:error_rate summary) (/ 1.0 3.0))) 1e-9))
        (is (= 1 (:client_error_count summary)))
        (is (< (Math/abs (- (:client_error_rate summary) (/ 1.0 3.0))) 1e-9))
        (is (-approx? 0.02 (:latency_p50 summary)))
        (is (= "ok" (:status coverage)))
        (is (= "spans" (:source coverage)))
        (is (= "complete" (:operation_attrs coverage)))
        (is (= "complete" (:error_status coverage)))))

    (testing "protocol metrics take precedence over server spans without double counting"
      (let [dual (-find-service services "dual-signal-service")
            summary (:summary dual)
            coverage (:coverage dual)]
        (is (= 2 (:requests summary)))
        (is (= 0 (:error_count summary)))
        (is (= 0.0 (:error_rate summary)))
        (is (= "metrics" (:source coverage)))
        (is (= ["http"] (get-in dual [:provenance :protocols])))))

    (testing "status-only HTTP/RPC spans classify errors in batch summaries"
      (let [entry (-find-service services "status-only-spans-service")
            summary (:summary entry)
            coverage (:coverage entry)
            provenance (:provenance entry)]
        (is (= 3 (:requests summary)))
        (is (= 2 (:error_count summary)))
        (is (< (Math/abs (- (:error_rate summary) (/ 2.0 3.0))) 1e-9))
        (is (= 1 (:client_error_count summary)))
        (is (< (Math/abs (- (:client_error_rate summary) (/ 1.0 3.0))) 1e-9))
        (is (= "ok" (:status coverage)))
        (is (= "spans" (:source coverage)))
        (is (= "complete" (:operation_attrs coverage)))
        (is (= "complete" (:error_status coverage)))
        (is (= ["http" "rpc"] (:protocols provenance)))
        (is (false? (:server_metric coverage)))
        (is (nil? (:error_5xx_count summary)))
        (is (nil? (:error_5xx_ratio summary)))))

    (testing "telemetry-only services report missing server metric without zeroes"
      (doseq [[service-name expected]
              [["logs-only-service" {:traces false :logs true}]
               ["internal-span-service" {:traces true :logs false}]
               ["gauge-only-service" {:traces false :logs false}]]]
        (let [entry (-find-service services service-name)
              summary (:summary entry)
              coverage (:coverage entry)
              provenance (:provenance entry)]
          (is (some? entry) service-name)
          (is (= "missing_server_metric" (:status coverage)) service-name)
          (is (nil? (:source coverage)) service-name)
          (is (nil? (:operation_attrs coverage)) service-name)
          (is (nil? (:error_status coverage)) service-name)
          (is (= (:traces expected) (:traces coverage)) service-name)
          (is (= (:logs expected) (:logs coverage)) service-name)
          (is (= (= service-name "gauge-only-service")
                 (:has_metrics coverage))
              service-name)
          (is (nil? (:source provenance)) service-name)
          (is (= "unknown" (:sampling provenance)) service-name)
          (is (nil? (:requests summary)) service-name)
          (is (nil? (:request_rate summary)) service-name)
          (is (nil? (:error_count summary)) service-name)
          (is (nil? (:error_rate summary)) service-name)
          (is (nil? (:client_error_count summary)) service-name)
          (is (nil? (:client_error_rate summary)) service-name)
          (is (nil? (:latency_p99 summary)) service-name)
          (is (number? (:last_telemetry_at entry)) service-name))))

    (testing "stale and catalog-only services"
      (let [stale (-find-service services "stale-service")
            catalog-only (-find-service services "catalog-only-service")]
        (is (= "stale" (get-in stale [:coverage :status])))
        (is (nil? (get-in stale [:coverage :source])))
        (is (= (- fixture-start 60000) (:last_telemetry_at stale)))
        (is (nil? (get-in stale [:summary :requests])))

        (is (= "no_data" (get-in catalog-only [:coverage :status])))
        (is (nil? (get-in catalog-only [:coverage :source])))
        (is (nil? (:last_telemetry_at catalog-only)))
        (is (nil? (get-in catalog-only [:summary :requests])))
        (is (nil? (get-in catalog-only [:summary :request_rate])))
        (is (nil? (get-in catalog-only [:summary :error_rate])))
        (is (nil? (get-in catalog-only [:summary :latency_p99])))))

    (testing "invalid query params return 400"
      (is (= 400 (h/status (h/get-json (-summary-url {:start fixture-start})))))
      (is (= 400 (h/status (h/get-json (-summary-url {:start fixture-end
                                                      :end fixture-start})))))
      (is (= 400 (h/status (h/get-json (-summary-url {:start "bad"
                                                      :end fixture-end}))))))))

(deftest services-summary-unit-conversion-test
  (testing "batch summary normalizes millisecond histograms to seconds"
    (h/export-metrics!
      {:service-name "millisecond-service"
       :meter-name "test-meter"
       :metrics [(h/build-histogram-metric
                   {:name "http.server.request.duration"
                    :description "HTTP server request duration"
                    :unit "ms"
                    :temporality :delta
                    :boundaries [10 20 30]
                    :data-points [{:bucket-counts [4 8 4 4]
                                   :count 20
                                   :sum 350
                                   :time-ns (* (+ fixture-start 1000) 1000000)
                                   :attributes {"http.request.method" "GET"
                                                "http.route" "/ms"
                                                "http.response.status_code" "200"}}]})]})
    (let [response (-summary fixture-start fixture-end)
          entry (-find-service (:services (:body response)) "millisecond-service")
          summary (:summary entry)
          provenance (:provenance entry)]
      (is (= 200 (h/status response)))
      (is (= 20 (:requests summary)))
      (is (= 0 (:error_count summary)))
      (is (= 0.0 (:error_rate summary)))
      (is (= "s" (:latency_unit summary)))
      (is (-approx? 0.0175 (:latency_p50 summary)))
      (is (-approx? 0.03 (:latency_p90 summary)))
      (is (-approx? 0.03 (:latency_p99 summary)))
      (is (= ["ms"] (:source_latency_units provenance))))))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (require '[kaocha.repl :as k])
  (k/run #'services-summary-test)

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
