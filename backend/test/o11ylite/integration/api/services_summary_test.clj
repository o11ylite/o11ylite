;; ---------------------------------------------------------
;; o11ylite.integration.api.services-summary-test
;;
;; Integration tests for GET /api/services/summary batch endpoint.
;; Uses the real OBI fixture plus seeded coverage-state, messaging, and
;; multi-activity cases.
;; ---------------------------------------------------------

(ns o11ylite.integration.api.services-summary-test
  (:require
    [clojure.java.io :as io]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [o11ylite.store.services :as services]
    [o11ylite.store.metrics.ingest :as metrics-ingest]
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

(defn- -activity
  [entry kind]
  (first (filter #(= kind (:kind %)) (:activities entry))))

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

(defn- -export-messaging-metric!
  [service metric-name data-points]
  (h/export-metrics!
    {:service-name service
     :meter-name "test-meter"
     :metrics [(h/build-histogram-metric
                 {:name metric-name
                  :description metric-name
                  :unit "s"
                  :temporality :delta
                  :boundaries [0.01 0.02 0.03]
                  :data-points (mapv #(update %
                                              :time-ns
                                              (fn [t]
                                                (or t (* (+ fixture-start 1000)
                                                         1000000))))
                                     data-points)})]}))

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
    "zero-metric-span-service"
    [{:bucket-counts (-bucket-counts 0) :count 0 :sum 0
      :attributes {"http.request.method" "GET"
                   "http.route" "/idle"
                   "http.response.status_code" "200"}}])
  (h/export-traces!
    {:service-name "zero-metric-span-service"
     :tracer-name "test"
     :spans [{:trace-id "0000000000000000000000000000000e"
              :span-id "0000000000000021"
              :name "GET /span"
              :kind :server
              :start-time-ns (* (+ fixture-start 1000) 1000000)
              :end-time-ns (* (+ fixture-start 1100) 1000000)
              :attributes {"http.request.method" "GET"
                           "http.route" "/span"
                           "http.response.status_code" 500}
              :status :error}]})

  (-export-histogram!
    "mixed-bucket-service"
    [{:bucket-counts (-bucket-counts 5) :count 5 :sum 10
      :attributes {"http.request.method" "GET"
                   "http.route" "/valid"
                   "http.response.status_code" "200"}}])

  ;; New ingestion rejects malformed bucket-count vectors, but legacy rows may
  ;; already exist. Seed one directly to cover query-side exclusion.
  (metrics-ingest/persist-batch!
    (:db/duckdb-writer-metrics h/*system*)
    (:db/sqlite h/*system*)
    nil
    [{:name "http.server.request.duration"
      :service "mixed-bucket-service"
      :timestamp (java.time.Instant/ofEpochMilli (+ fixture-start 2000))
      :value 0.0
      :hist.counts [100 0 0 0]
      :hist.count 100
      :hist.sum 1000.0
      :scope.name "test-meter"
      :scope.version ""
      :meta.observed_time (java.time.Instant/now)
      :attr.service.name "mixed-bucket-service"
      :attr.http.request.method "GET"
      :attr.http.route "/malformed"
      :attr.http.response.status_code "200"}]
    (set [:name :service :timestamp :value :hist.counts :hist.count :hist.sum
          :scope.name :scope.version :meta.observed_time
          :attr.service.name :attr.http.request.method :attr.http.route
          :attr.http.response.status_code])
    {}
    [])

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

  (-export-histogram!
    "mixed-service"
    [{:bucket-counts (-bucket-counts 4) :count 4 :sum 40
      :attributes {"http.request.method" "GET"
                   "http.route" "/mixed"
                   "http.response.status_code" "200"}}
     {:bucket-counts (-bucket-counts 1) :count 1 :sum 15
      :attributes {"http.request.method" "GET"
                   "http.route" "/mixed"
                   "http.response.status_code" "500"}}])
  (-export-messaging-metric!
    "mixed-service"
    "messaging.process.duration"
    [{:bucket-counts [0 6 0 0] :count 6 :sum 0.09
      :attributes {"messaging.system.name" "kafka"
                   "messaging.destination.name" "events"}}
     {:bucket-counts [0 0 2 0] :count 2 :sum 0.05
      :attributes {"messaging.system.name" "kafka"
                   "messaging.destination.name" "events"
                   "error.type" "poison"}}])

  (-export-histogram!
    "hybrid-service"
    [{:bucket-counts (-bucket-counts 2) :count 2 :sum 20
      :attributes {"http.request.method" "GET"
                   "http.route" "/hybrid"
                   "http.response.status_code" "200"}}])
  (h/export-traces!
    {:service-name "hybrid-service"
     :tracer-name "test"
     :spans [{:trace-id "0000000000000000000000000000000c"
              :span-id "000000000000001e"
              :name "process events"
              :kind :consumer
              :start-time-ns (* (+ fixture-start 1000) 1000000)
              :end-time-ns (* (+ fixture-start 1050) 1000000)
              :attributes {"messaging.system.name" "kafka"
                           "messaging.destination.name" "events"}
              :status :ok}
             {:trace-id "0000000000000000000000000000000c"
              :span-id "000000000000001f"
              :name "process events"
              :kind :consumer
              :start-time-ns (* (+ fixture-start 2000) 1000000)
              :end-time-ns (* (+ fixture-start 2100) 1000000)
              :attributes {"messaging.system.name" "kafka"
                           "messaging.destination.name" "events"}
              :status :error}
             {:trace-id "0000000000000000000000000000000c"
              :span-id "0000000000000020"
              :name "process events"
              :kind :consumer
              :start-time-ns (* (+ fixture-start 3000) 1000000)
              :end-time-ns (* (+ fixture-start 3150) 1000000)
              :attributes {"messaging.system.name" "kafka"
                           "messaging.destination.name" "events"}
              :status :ok}]})

  (-export-messaging-metric!
    "kafka-metrics-service"
    "messaging.process.duration"
    [{:bucket-counts [1 5 0 0] :count 6 :sum 0.05
      :attributes {"messaging.system.name" "kafka"
                   "messaging.destination.name" "orders"}}])

  (h/export-traces!
    {:service-name "consumer-span-service"
     :tracer-name "test"
     :spans [{:trace-id "0000000000000000000000000000000d"
              :span-id "0000000000000033"
              :name "process orders"
              :kind :consumer
              :start-time-ns (* (+ fixture-start 1000) 1000000)
              :end-time-ns (* (+ fixture-start 1100) 1000000)
              :attributes {"messaging.system.name" "kafka"
                           "messaging.destination.name" "orders"}
              :status :ok}
             {:trace-id "0000000000000000000000000000000d"
              :span-id "0000000000000034"
              :name "process orders"
              :kind :consumer
              :start-time-ns (* (+ fixture-start 2000) 1000000)
              :end-time-ns (* (+ fixture-start 2200) 1000000)
              :attributes {"messaging.system.name" "kafka"
                           "messaging.destination.name" "orders"}
              :status :error}]})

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
    (is (nil? (:definitions body)))
    (is (= (map :name services) (sort (map :name services))))
    (is (not (contains? headers "unknown_service")))

    (testing "OBI edge service summary exposes one HTTP activity"
      (let [edge (-find-service services "edge")
            http (-activity edge "http_server")
            summary (:summary http)
            coverage (:coverage edge)]
        (is (some? edge))
        (is (= 1 (count (:activities edge))))
        (is (= "HTTP server" (:label http)))
        (is (= "requests" (:unit http)))
        (is (= 87 (:count summary)))
        (is (< (Math/abs (- (:rate summary) 1.45)) 1e-9))
        (is (= 0 (:error_count summary)))
        (is (= 0.0 (:error_rate summary)))
        (is (= 0 (:client_error_count summary)))
        (is (= 0.0 (:client_error_rate summary)))
        (is (= "s" (:latency_unit summary)))
        (is (-approx? 0.0025 (:latency_p50 summary)))
        (is (-approx? 0.0045 (:latency_p90 summary)))
        (is (-approx? 0.00495 (:latency_p99 summary)))
        (is (= "complete" (get-in http [:coverage :operation_attrs])))
        (is (= "complete" (get-in http [:coverage :error_status])))
        (is (= "metrics" (get-in http [:provenance :source])))
        (is (= ["http"] (get-in http [:provenance :protocols])))
        (is (= ["http.server.request.duration"]
               (get-in http [:provenance :metrics])))
        (is (= "complete" (get-in http [:provenance :sampling])))
        (is (false? (get-in http [:provenance :approximate])))
        (is (= ["s"] (get-in http [:provenance :source_latency_units])))
        (is (= "ok" (:status coverage)))
        (is (true? (:traces coverage)))
        (is (false? (:logs coverage)))
        (is (true? (:has_metrics coverage)))
        (is (some #{"missing_logs"} (:issues coverage)))
        (is (not-any? #{"missing_operation_attrs" "missing_error_status"}
                      (:issues coverage)))
        (is (number? (:last_telemetry_at edge)))
        (is (= (:last_telemetry_at edge) (:last_activity_at coverage)))))

    (testing "orders-api applies error/client-error classification and activity coverage"
      (let [orders (-find-service services "orders-api")
            http (-activity orders "http_server")
            summary (:summary http)]
        (is (= 11 (:count summary)))
        (is (< (Math/abs (- (:rate summary) (/ 11.0 60.0))) 1e-9))
        (is (= 6 (:error_count summary)))
        (is (< (Math/abs (- (:error_rate summary) (/ 6.0 11.0))) 1e-9))
        (is (= 2 (:client_error_count summary)))
        (is (< (Math/abs (- (:client_error_rate summary) (/ 2.0 11.0))) 1e-9))
        (is (= "s" (:latency_unit summary)))
        (is (-approx? 1.75 (:latency_p50 summary)))
        (is (-approx? 2.35 (:latency_p90 summary)))
        (is (-approx? 2.485 (:latency_p99 summary)))
        (is (= "partial" (get-in http [:coverage :operation_attrs])))
        (is (= "complete" (get-in http [:coverage :error_status])))
        (is (some #{"missing_operation_attrs"} (get-in http [:coverage :issues])))
        (is (= "ok" (get-in orders [:coverage :status])))
        (is (true? (get-in orders [:coverage :has_metrics])))))

    (testing "malformed histogram bucket vectors are excluded from batch quantiles"
      (let [entry (-find-service services "mixed-bucket-service")
            http (-activity entry "http_server")
            summary (:summary http)]
        (is (= 105 (:count summary)))
        (is (-approx? 1.75 (:latency_p50 summary)))
        (is (-approx? 2.35 (:latency_p90 summary)))
        (is (-approx? 2.485 (:latency_p99 summary)))))

    (testing "zero-observation histograms are not treated as activity data"
      (let [idle (-find-service services "idle-service")
            coverage (:coverage idle)]
        (is (= "missing_activity_source" (:status coverage)))
        (is (empty? (:activities idle)))
        (is (nil? (-activity idle "http_server")))
        (is (true? (:has_metrics coverage)))
        (is (some #{"missing_activity_source"} (:issues coverage)))
        (is (number? (:last_telemetry_at idle)))))

    (testing "zero-observation metric rows fall back to server spans"
      (let [entry (-find-service services "zero-metric-span-service")
            http (-activity entry "http_server")]
        (is (= "ok" (get-in entry [:coverage :status])))
        (is (true? (get-in entry [:coverage :has_metrics])))
        (is (= "spans" (get-in http [:coverage :source])))
        (is (= "spans" (get-in http [:provenance :source])))
        (is (= 1 (get-in http [:summary :count])))
        (is (= 1 (get-in http [:summary :error_count])))
        (is (= 1.0 (get-in http [:summary :error_rate])))))

    (testing "RPC metrics support gRPC status, aliases, and unit conversion"
      (let [rpc (-find-service services "rpc-service")
            activity (-activity rpc "rpc_server")
            summary (:summary activity)]
        (is (= "rpc_server" (:kind activity)))
        (is (= 10 (:count summary)))
        (is (= 5 (:error_count summary)))
        (is (< (Math/abs (- (:error_rate summary) 0.5)) 1e-9))
        (is (nil? (:client_error_count summary)))
        (is (nil? (:client_error_rate summary)))
        (is (= "s" (:latency_unit summary)))
        (is (-approx? 0.02 (:latency_p50 summary)))
        (is (-approx? 0.03 (:latency_p90 summary)))
        (is (= "metrics" (get-in activity [:coverage :source])))
        (is (= "complete" (get-in activity [:coverage :operation_attrs])))
        (is (= "complete" (get-in activity [:coverage :error_status])))
        (is (= "metrics" (get-in activity [:provenance :source])))
        (is (= ["rpc"] (get-in activity [:provenance :protocols])))
        (is (= ["rpc.server.call.duration"]
               (get-in activity [:provenance :metrics])))
        (is (= ["ms"] (get-in activity [:provenance :source_latency_units]))))

      (let [legacy (-find-service services "rpc-legacy-service")
            activity (-activity legacy "rpc_server")
            summary (:summary activity)]
        (is (= 2 (:count summary)))
        (is (= 1 (:error_count summary)))
        (is (< (Math/abs (- (:error_rate summary) 0.5)) 1e-9))
        (is (= ["rpc.server.duration"]
               (get-in activity [:provenance :metrics])))
        (is (= ["ms"] (get-in activity [:provenance :source_latency_units])))))

    (testing "server spans are the fallback for their activity kind"
      (let [traces-only (-find-service services "traces-only-service")
            activity (-activity traces-only "http_server")
            summary (:summary activity)]
        (is (= "ok" (get-in traces-only [:coverage :status])))
        (is (= "spans" (get-in activity [:coverage :source])))
        (is (= 1 (:count summary)))
        (is (= 0 (:error_count summary)))
        (is (= 0.0 (:error_rate summary)))
        (is (-approx? 0.1 (:latency_p50 summary)))
        (is (= "spans" (get-in activity [:provenance :source])))
        (is (= ["http"] (get-in activity [:provenance :protocols])))
        (is (= "sampled" (get-in activity [:provenance :sampling])))
        (is (true? (get-in activity [:provenance :approximate])))
        (is (= ["ms"] (get-in activity [:provenance :source_latency_units]))))

      (let [span-service (-find-service services "span-fallback-service")
            activity (-activity span-service "http_server")
            summary (:summary activity)]
        (is (= 3 (:count summary)))
        (is (= 1 (:error_count summary)))
        (is (< (Math/abs (- (:error_rate summary) (/ 1.0 3.0))) 1e-9))
        (is (= 1 (:client_error_count summary)))
        (is (< (Math/abs (- (:client_error_rate summary) (/ 1.0 3.0))) 1e-9))
        (is (-approx? 0.02 (:latency_p50 summary)))
        (is (= "ok" (get-in span-service [:coverage :status])))
        (is (= "spans" (get-in activity [:coverage :source])))
        (is (= "complete" (get-in activity [:coverage :operation_attrs])))
        (is (= "complete" (get-in activity [:coverage :error_status])))))

    (testing "protocol metrics take precedence over spans within the same activity kind"
      (let [dual (-find-service services "dual-signal-service")
            activity (-activity dual "http_server")]
        (is (= 1 (count (:activities dual))))
        (is (= 2 (get-in activity [:summary :count])))
        (is (= 0 (get-in activity [:summary :error_count])))
        (is (= 0.0 (get-in activity [:summary :error_rate])))
        (is (= "metrics" (get-in activity [:coverage :source])))
        (is (= ["http"] (get-in activity [:provenance :protocols])))))

    (testing "status-only HTTP/RPC spans split into separate batch activities"
      (let [entry (-find-service services "status-only-spans-service")
            http (-activity entry "http_server")
            rpc (-activity entry "rpc_server")]
        (is (= 2 (count (:activities entry))))
        (is (= 2 (get-in http [:summary :count])))
        (is (= 1 (get-in http [:summary :error_count])))
        (is (= 0.5 (get-in http [:summary :error_rate])))
        (is (= 1 (get-in http [:summary :client_error_count])))
        (is (= 0.5 (get-in http [:summary :client_error_rate])))
        (is (= 1 (get-in rpc [:summary :count])))
        (is (= 1 (get-in rpc [:summary :error_count])))
        (is (= 1.0 (get-in rpc [:summary :error_rate])))
        (is (nil? (get-in rpc [:summary :client_error_count])))
        (is (not-any? #(= 3 (get-in % [:summary :count]))
                      (:activities entry)))
        (is (= "spans" (get-in http [:coverage :source])))
        (is (= "spans" (get-in rpc [:coverage :source])))
        (is (= ["http"] (get-in http [:provenance :protocols])))
        (is (= ["rpc"] (get-in rpc [:provenance :protocols])))))

    (testing "messaging metrics, span fallback, and multi-activity services"
      (let [mixed (-find-service services "mixed-service")
            http (-activity mixed "http_server")
            messaging (-activity mixed "messaging_consumer")]
        (is (= 2 (count (:activities mixed))))
        (is (= ["http_server" "messaging_consumer"]
               (mapv :kind (:activities mixed))))
        (is (= 5 (get-in http [:summary :count])))
        (is (= 1 (get-in http [:summary :error_count])))
        (is (= 0.2 (get-in http [:summary :error_rate])))
        (is (= "requests" (:unit http)))
        (is (= 8 (get-in messaging [:summary :count])))
        (is (= 2 (get-in messaging [:summary :error_count])))
        (is (= 0.25 (get-in messaging [:summary :error_rate])))
        (is (= "messages" (:unit messaging)))
        (is (= "Message rate" (:rate_label messaging)))
        (is (= "Processing latency" (:latency_label messaging)))
        (is (= ["messaging.process.duration"]
               (get-in messaging [:provenance :metrics])))
        (is (= "error.type" (get-in messaging [:provenance :error_source])))
        (is (not-any? #(= 13 (get-in % [:summary :count]))
                      (:activities mixed)))
        (is (not-any? #(= 3 (get-in % [:summary :error_count]))
                      (:activities mixed))))

      (let [hybrid (-find-service services "hybrid-service")
            http (-activity hybrid "http_server")
            messaging (-activity hybrid "messaging_consumer")]
        (is (= 2 (count (:activities hybrid))))
        (is (= 2 (get-in http [:summary :count])))
        (is (= "metrics" (get-in http [:provenance :source])))
        (is (= "spans" (get-in messaging [:provenance :source])))
        (is (= "consumer_spans" (get-in messaging [:provenance :rate_source])))
        (is (= 3 (get-in messaging [:summary :count])))
        (is (= 1 (get-in messaging [:summary :error_count])))
        (is (< (Math/abs (- (get-in messaging [:summary :error_rate])
                            (/ 1.0 3.0)))
               1e-9)))

      (let [kafka (-find-service services "kafka-metrics-service")
            messaging (-activity kafka "messaging_consumer")]
        (is (= 6 (get-in messaging [:summary :count])))
        (is (< (Math/abs (- (get-in messaging [:summary :rate])
                            (/ 6.0 60.0)))
               1e-9))
        (is (= 0 (get-in messaging [:summary :error_count])))
        (is (= "metrics" (get-in messaging [:provenance :source])))
        (is (= ["messaging.process.duration"]
               (get-in messaging [:provenance :metrics]))))

      (let [consumer (-find-service services "consumer-span-service")
            messaging (-activity consumer "messaging_consumer")]
        (is (= 2 (get-in messaging [:summary :count])))
        (is (= 1 (get-in messaging [:summary :error_count])))
        (is (= 0.5 (get-in messaging [:summary :error_rate])))
        (is (= "spans" (get-in messaging [:provenance :source])))
        (is (= "consumer_spans" (get-in messaging [:provenance :rate_source])))
        (is (= ["messaging"] (get-in messaging [:provenance :protocols])))))

    (testing "telemetry-only services report missing activity source without zeroes"
      (doseq [[service-name expected]
              [["logs-only-service" {:traces false :logs true}]
               ["internal-span-service" {:traces true :logs false}]
               ["gauge-only-service" {:traces false :logs false}]]]
        (let [entry (-find-service services service-name)
              coverage (:coverage entry)]
          (is (some? entry) service-name)
          (is (= "missing_activity_source" (:status coverage)) service-name)
          (is (empty? (:activities entry)) service-name)
          (is (some #{"missing_activity_source"} (:issues coverage)) service-name)
          (is (= (:traces expected) (:traces coverage)) service-name)
          (is (= (:logs expected) (:logs coverage)) service-name)
          (is (= (= service-name "gauge-only-service")
                 (:has_metrics coverage))
              service-name)
          (is (number? (:last_telemetry_at entry)) service-name))))

    (testing "stale and catalog-only services"
      (let [stale (-find-service services "stale-service")
            catalog-only (-find-service services "catalog-only-service")]
        (is (= "stale" (get-in stale [:coverage :status])))
        (is (empty? (:activities stale)))
        (is (some #{"stale"} (get-in stale [:coverage :issues])))
        (is (= (- fixture-start 60000) (:last_telemetry_at stale)))
        (is (= (- fixture-start 60000)
               (get-in stale [:coverage :last_activity_at])))

        (is (= "no_data" (get-in catalog-only [:coverage :status])))
        (is (empty? (:activities catalog-only)))
        (is (some #{"no_data"} (get-in catalog-only [:coverage :issues])))
        (is (nil? (:last_telemetry_at catalog-only)))
        (is (nil? (get-in catalog-only [:coverage :last_activity_at])))))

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
          http (-activity entry "http_server")
          summary (:summary http)]
      (is (= 200 (h/status response)))
      (is (= 20 (:count summary)))
      (is (= 0 (:error_count summary)))
      (is (= 0.0 (:error_rate summary)))
      (is (= "s" (:latency_unit summary)))
      (is (-approx? 0.0175 (:latency_p50 summary)))
      (is (-approx? 0.03 (:latency_p90 summary)))
      (is (-approx? 0.03 (:latency_p99 summary)))
      (is (= ["ms"] (get-in http [:provenance :source_latency_units]))))))

(deftest services-summary-messaging-unknown-error-test
  (testing "batch messaging metrics without error.type report unknown errors"
    (h/export-metrics!
      {:service-name "summary-unknown-error"
       :meter-name "test-meter"
       :metrics [(h/build-histogram-metric
                   {:name "messaging.process.duration"
                    :description "Messaging process duration"
                    :unit "s"
                    :temporality :delta
                    :boundaries [0.01 0.02 0.03]
                    :data-points [{:bucket-counts [1 2 0 0]
                                   :count 3
                                   :sum 0.03
                                   :time-ns (* (+ fixture-start 1000) 1000000)
                                   :attributes {"messaging.system.name" "kafka"
                                                "messaging.destination.name" "orders"}}]})]})
    (let [response (-summary fixture-start fixture-end)
          entry (-find-service (:services (:body response)) "summary-unknown-error")
          messaging (-activity entry "messaging_consumer")]
      (is (= 200 (h/status response)))
      (is (some? entry))
      (is (= 1 (count (:activities entry))))
      (is (= "missing" (get-in messaging [:coverage :error_status])))
      (is (some #{"missing_error_status"} (get-in messaging [:coverage :issues])))
      (is (= 3 (get-in messaging [:summary :count])))
      (is (nil? (get-in messaging [:summary :error_count])))
      (is (nil? (get-in messaging [:summary :error_rate])))
      (is (nil? (get-in messaging [:summary :client_error_count])))
      (is (number? (get-in messaging [:summary :latency_p50]))))))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (require '[kaocha.repl :as k])
  (k/run #'services-summary-test)

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
