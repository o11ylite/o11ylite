;; ---------------------------------------------------------
;; o11ylite.integration.api.service-dependencies-test
;;
;; Integration tests for observed cross-service dependencies on
;; GET /api/services/:service/overview. Covers the real OBI Kubernetes
;; capture (edge parent -> api child without a Host-header self-edge) and
;; synthetic multiple targets, internal/same-service filtering, sampled
;; status/latency shaping, and missing-trace empty states.
;; ---------------------------------------------------------

(ns o11ylite.integration.api.service-dependencies-test
  (:require
    [clojure.java.io :as io]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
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

(defn- -overview-url
  [service]
  (str "/api/services/" (java.net.URLEncoder/encode service "UTF-8")
       "/overview?start=" fixture-start
       "&end=" fixture-end
       "&bucket_ms=60000"))

(defn- -overview
  [service]
  (h/get-json (-overview-url service)))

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

(defn- -ts-ns
  [offset-ms]
  (* (+ fixture-start offset-ms) 1000000))

(defn- -dependency
  [body target]
  (first (filter #(= target (:target_service %))
                 (get-in body [:observed_dependencies :dependencies]))))

(defn- -approx?
  [expected actual]
  (and (number? actual)
       (< (Math/abs (- (double expected) (double actual))) 1e-7)))

;; ---------------------------------------------------------
;; Tests

(deftest observed-dependencies-obi-fixture-test
  (testing "real OBI capture edge caller -> api callee, never Host-header self-edge"
    (-post-fixture-lines! "/v1/metrics"
                          (str/split-lines (slurp (-fixture-file "metrics.jsonl"))))
    (-post-fixture-lines! "/v1/traces"
                          (str/split-lines (slurp (-fixture-file "traces.jsonl"))))

    (let [response (-overview "edge")
          body (:body response)
          deps (:observed_dependencies body)
          provenance (:provenance deps)
          coverage (:coverage deps)
          dependency (first (:dependencies deps))]
      (is (= 200 (h/status response)))
      (is (some? deps))
      (is (= "traces" (:source provenance)))
      (is (= "span_parent_child" (:method provenance)))
      (is (= "sampled" (:sampling provenance)))
      (is (true? (:approximate provenance)))
      (is (false? (:uses_client_metrics provenance)))
      (is (= "callee_span_service" (:destination_source provenance)))
      (is (= "caller_span_duration" (:latency_source provenance)))
      (is (= "caller_callee_span_status" (:error_source provenance)))
      (is (= "s" (:latency_unit provenance)))

      (is (= "ok" (:status coverage)))
      (is (true? (:traces coverage)))
      (is (= 10 (:spans_in_range coverage)))
      (is (= 6 (:traces_in_range coverage)))
      (is (= 4 (:cross_service_edges coverage)))
      (is (empty? (:issues coverage)))
      (is (nil? (:empty_reason deps)))

      (is (= 1 (count (:dependencies deps))))
      (is (= "outbound" (:direction dependency)))
      (is (= "edge" (:source_service dependency)))
      (is (= "api" (:target_service dependency)))
      (is (= 4 (:call_count dependency)))
      (is (-approx? (/ 4.0 60.0) (:call_rate dependency)))
      (is (<= fixture-start (:last_observed_at dependency) fixture-end))
      (is (= "complete" (:error_status dependency)))
      (is (= 0 (:error_count dependency)))
      (is (= 0.0 (:error_rate dependency)))
      (is (= "complete" (:latency_status dependency)))
      (is (= 4 (:latency_observed_count dependency)))
      (is (-approx? 0.0001048525 (:latency_p50 dependency)))
      (is (-approx? 0.0001168365 (:latency_p90 dependency)))
      (is (-approx? 0.000120545 (:latency_p99 dependency)))
      (is (= "s" (:latency_unit dependency)))
      (is (= "traces" (:source dependency)))
      (is (= "span_parent_child" (:evidence dependency)))
      (is (nil? (-dependency body "edge"))))

    (testing "direction is caller -> callee: api has no reverse edge to edge"
      (let [body (:body (-overview "api"))
            deps (:observed_dependencies body)
            coverage (:coverage deps)]
        (is (= "empty" (:status coverage)))
        (is (true? (:traces coverage)))
        (is (= 4 (:spans_in_range coverage)))
        (is (= 4 (:traces_in_range coverage)))
        (is (= 0 (:cross_service_edges coverage)))
        (is (= ["no_cross_service_edges"] (:issues coverage)))
        (is (= "no_cross_service_edges" (:empty_reason deps)))
        (is (empty? (:dependencies deps)))))))

(deftest observed-dependencies-synthetic-test
  (let [trace-a "000000000000000000000000000000a1"]
    (h/export-traces!
      {:service-name "frontend"
       :tracer-name "test"
       :spans [{:trace-id trace-a
                :span-id "0000000000000001"
                :name "GET /checkout"
                :kind :server
                :start-time-ns (-ts-ns 1000)
                :end-time-ns (-ts-ns 1100)
                :status :ok}
               {:trace-id trace-a
                :span-id "0000000000000002"
                :parent-span-id "0000000000000001"
                :name "in queue"
                :kind :internal
                :start-time-ns (-ts-ns 1001)
                :end-time-ns (-ts-ns 1002)
                :status :ok}
               {:trace-id trace-a
                :span-id "0000000000000003"
                :parent-span-id "0000000000000002"
                :name "GET /backend-a"
                :kind :client
                :start-time-ns (-ts-ns 1001)
                :end-time-ns (-ts-ns 1041)
                :status :ok}
               {:trace-id trace-a
                :span-id "0000000000000005"
                :parent-span-id "0000000000000002"
                :name "GET /backend-b"
                :kind :client
                :start-time-ns (-ts-ns 1002)
                :end-time-ns (-ts-ns 1017)
                :status :ok}
               {:trace-id trace-a
                :span-id "0000000000000007"
                :parent-span-id "0000000000000001"
                :name "same-service client"
                :kind :client
                :start-time-ns (-ts-ns 1020)
                :end-time-ns (-ts-ns 1030)
                :status :ok}
               {:trace-id trace-a
                :span-id "0000000000000008"
                :parent-span-id "0000000000000002"
                :name "GET /unobserved-target"
                :kind :client
                :start-time-ns (-ts-ns 1030)
                :end-time-ns (-ts-ns 1040)
                :status :ok
                :attributes {"server.address" "backend-a"
                             "http.response.status_code" 200}}
               {:trace-id trace-a
                :span-id "0000000000000009"
                :parent-span-id "0000000000000002"
                :name "processing"
                :kind :internal
                :start-time-ns (-ts-ns 1003)
                :end-time-ns (-ts-ns 1004)
                :status :ok}]})
    (h/export-traces!
      {:service-name "backend-a"
       :tracer-name "test"
       :spans [{:trace-id trace-a
                :span-id "0000000000000004"
                :parent-span-id "0000000000000003"
                :name "GET /a"
                :kind :server
                :start-time-ns (-ts-ns 1010)
                :end-time-ns (-ts-ns 1040)
                :status :ok}]})
    (h/export-traces!
      {:service-name "backend-b"
       :tracer-name "test"
       :spans [{:trace-id trace-a
                :span-id "0000000000000006"
                :parent-span-id "0000000000000005"
                :name "GET /b"
                :kind :server
                :start-time-ns (-ts-ns 1005)
                :end-time-ns (-ts-ns 1015)
                :status :error}]})
    (h/export-traces!
      {:service-name "hidden-internal"
       :tracer-name "test"
       :spans [{:trace-id trace-a
                :span-id "000000000000000a"
                :parent-span-id "0000000000000009"
                :name "in queue"
                :kind :internal
                :start-time-ns (-ts-ns 1003)
                :end-time-ns (-ts-ns 1004)
                :status :ok}]})

    (testing "multiple targets, internal/same-service filtering, and no client-metric guessing"
      (let [response (-overview "frontend")
            body (:body response)
            deps (:observed_dependencies body)
            coverage (:coverage deps)
            backend-a (-dependency body "backend-a")
            backend-b (-dependency body "backend-b")]
        (is (= 200 (h/status response)))
        (is (= "ok" (:status coverage)))
        (is (true? (:traces coverage)))
        (is (= 5 (:spans_in_range coverage)))
        (is (= 1 (:traces_in_range coverage)))
        (is (= 2 (:cross_service_edges coverage)))
        (is (nil? (:empty_reason deps)))
        (is (= ["backend-a" "backend-b"]
               (mapv :target_service (:dependencies deps))))
        (is (nil? (-dependency body "hidden-internal")))
        (is (nil? (-dependency body "frontend")))
        (is (nil? (-dependency body "unobserved-target")))))

    (testing "per-target observed calls, latency from caller span, and error coverage"
      (let [body (:body (-overview "frontend"))
            backend-a (-dependency body "backend-a")
            backend-b (-dependency body "backend-b")]
        (is (= 1 (:call_count backend-a)))
        (is (-approx? (/ 1.0 60.0) (:call_rate backend-a)))
        (is (= (+ fixture-start 1001) (:last_observed_at backend-a)))
        (is (= "complete" (:error_status backend-a)))
        (is (= 0 (:error_count backend-a)))
        (is (= 0.0 (:error_rate backend-a)))
        (is (= "complete" (:latency_status backend-a)))
        (is (= 1 (:latency_observed_count backend-a)))
        (is (-approx? 0.04 (:latency_p50 backend-a)))
        (is (-approx? 0.04 (:latency_p90 backend-a)))
        (is (-approx? 0.04 (:latency_p99 backend-a)))
        (is (= 1 (:call_count backend-b)))
        (is (= (+ fixture-start 1002) (:last_observed_at backend-b)))
        (is (= "complete" (:error_status backend-b)))
        (is (= 1 (:error_count backend-b)))
        (is (= 1.0 (:error_rate backend-b)))
        (is (-approx? 0.015 (:latency_p50 backend-b)))
        (is (= "complete" (:latency_status backend-b)))
        (is (= 1 (:latency_observed_count backend-b))))))

  (testing "missing traces and no-cross-service-edge empty states are explicit"
    (h/export-logs!
      {:service-name "logs-only-service"
       :logger-name "test"
       :logs [{:body "hello"
               :time-ns (-ts-ns 1000)
               :severity :info}]})
    (let [body (:body (-overview "logs-only-service"))
          deps (:observed_dependencies body)
          coverage (:coverage deps)]
      (is (= "empty" (:status coverage)))
      (is (false? (:traces coverage)))
      (is (= 0 (:spans_in_range coverage)))
      (is (= 0 (:traces_in_range coverage)))
      (is (= 0 (:cross_service_edges coverage)))
      (is (= ["missing_traces"] (:issues coverage)))
      (is (= "missing_traces" (:empty_reason deps)))
      (is (empty? (:dependencies deps)))
      (is (= "sampled" (get-in deps [:provenance :sampling])))
      (is (true? (get-in deps [:provenance :approximate]))))

    (h/export-traces!
      {:service-name "leaf-service"
       :tracer-name "test"
       :spans [{:trace-id "000000000000000000000000000000b1"
                :span-id "0000000000000011"
                :name "GET /leaf"
                :kind :server
                :start-time-ns (-ts-ns 2000)
                :end-time-ns (-ts-ns 2010)
                :status :ok}]})
    (let [body (:body (-overview "leaf-service"))
          deps (:observed_dependencies body)
          coverage (:coverage deps)]
      (is (= "empty" (:status coverage)))
      (is (true? (:traces coverage)))
      (is (= 1 (:spans_in_range coverage)))
      (is (= 1 (:traces_in_range coverage)))
      (is (= ["no_cross_service_edges"] (:issues coverage)))
      (is (= "no_cross_service_edges" (:empty_reason deps)))
      (is (empty? (:dependencies deps)))))

  (testing "unknown span outcomes keep error fields nil instead of fabricating zero"
    (let [trace-id "000000000000000000000000000000c1"]
      (h/export-traces!
        {:service-name "statusless-service"
         :tracer-name "test"
         :spans [{:trace-id trace-id
                  :span-id "0000000000000021"
                  :name "GET /statusless"
                  :kind :client
                  :start-time-ns (-ts-ns 3000)
                  :end-time-ns (-ts-ns 3025)
                  :status :unset}]})
      (h/export-traces!
        {:service-name "statusless-target"
         :tracer-name "test"
         :spans [{:trace-id trace-id
                  :span-id "0000000000000022"
                  :parent-span-id "0000000000000021"
                  :name "GET /target"
                  :kind :server
                  :start-time-ns (-ts-ns 3005)
                  :end-time-ns (-ts-ns 3015)
                  :status :unset}]}))
    (let [body (:body (-overview "statusless-service"))
          dependency (-dependency body "statusless-target")]
      (is (some? dependency))
      (is (= 1 (:call_count dependency)))
      (is (= "missing" (:error_status dependency)))
      (is (nil? (:error_count dependency)))
      (is (nil? (:error_rate dependency)))
      (is (= "complete" (:latency_status dependency)))
      (is (-approx? 0.025 (:latency_p50 dependency)))))

  (testing "mixed HTTP/RPC failure signals are independent and HTTP 4xx stays excluded"
    (let [mixed-trace "000000000000000000000000000000d1"
          not-found-trace "000000000000000000000000000000d2"
          rpc-4xx-trace "000000000000000000000000000000d3"]
      (h/export-traces!
        {:service-name "mixed-signal-service"
         :tracer-name "test"
         :spans [{:trace-id mixed-trace
                  :span-id "0000000000000031"
                  :name "GET /mixed"
                  :kind :client
                  :start-time-ns (-ts-ns 4000)
                  :end-time-ns (-ts-ns 4020)
                  :status :ok
                  :attributes {"http.response.status_code" 200}}]})
      (h/export-traces!
        {:service-name "grpc-target"
         :tracer-name "test"
         :spans [{:trace-id mixed-trace
                  :span-id "0000000000000032"
                  :parent-span-id "0000000000000031"
                  :name "orders.OrderService/GetOrder"
                  :kind :server
                  :start-time-ns (-ts-ns 4005)
                  :end-time-ns (-ts-ns 4015)
                  :status :ok
                  :attributes {"http.response.status_code" 200
                               "rpc.grpc.status_code" "13"}}]})
      (h/export-traces!
        {:service-name "http-404-service"
         :tracer-name "test"
         :spans [{:trace-id not-found-trace
                  :span-id "0000000000000041"
                  :name "GET /not-found"
                  :kind :client
                  :start-time-ns (-ts-ns 4100)
                  :end-time-ns (-ts-ns 4120)
                  :status :ok
                  :attributes {"http.response.status_code" 404
                               "error.type" "404"}}]})
      (h/export-traces!
        {:service-name "web-target"
         :tracer-name "test"
         :spans [{:trace-id not-found-trace
                  :span-id "0000000000000042"
                  :parent-span-id "0000000000000041"
                  :name "GET /missing"
                  :kind :server
                  :start-time-ns (-ts-ns 4105)
                  :end-time-ns (-ts-ns 4115)
                  :status :error
                  :attributes {"http.response.status_code" 404}}]})
      (h/export-traces!
        {:service-name "http-404-rpc-service"
         :tracer-name "test"
         :spans [{:trace-id rpc-4xx-trace
                  :span-id "0000000000000061"
                  :name "GET /rpc-with-404"
                  :kind :client
                  :start-time-ns (-ts-ns 4200)
                  :end-time-ns (-ts-ns 4220)
                  :status :ok
                  :attributes {"http.response.status_code" 404
                               "error.type" "404"
                               "rpc.grpc.status_code" "13"}}]})
      (h/export-traces!
        {:service-name "rpc-404-target"
         :tracer-name "test"
         :spans [{:trace-id rpc-4xx-trace
                  :span-id "0000000000000062"
                  :parent-span-id "0000000000000061"
                  :name "orders.OrderService/NotFound"
                  :kind :server
                  :start-time-ns (-ts-ns 4205)
                  :end-time-ns (-ts-ns 4215)
                  :status :ok
                  :attributes {"http.response.status_code" 404}}]}))
    (let [mixed-body (:body (-overview "mixed-signal-service"))
          mixed-dependency (-dependency mixed-body "grpc-target")
          not-found-body (:body (-overview "http-404-service"))
          not-found-dependency (-dependency not-found-body "web-target")
          rpc-4xx-body (:body (-overview "http-404-rpc-service"))
          rpc-4xx-dependency (-dependency rpc-4xx-body "rpc-404-target")]
      (is (some? mixed-dependency))
      (is (= "complete" (:error_status mixed-dependency)))
      (is (= 1 (:error_count mixed-dependency)))
      (is (= 1.0 (:error_rate mixed-dependency)))
      (is (some? not-found-dependency))
      (is (= "complete" (:error_status not-found-dependency)))
      (is (= 0 (:error_count not-found-dependency)))
      (is (= 0.0 (:error_rate not-found-dependency)))
      (is (some? rpc-4xx-dependency))
      (is (= "complete" (:error_status rpc-4xx-dependency)))
      (is (= 1 (:error_count rpc-4xx-dependency)))
      (is (= 1.0 (:error_rate rpc-4xx-dependency)))))

  (testing "span_event-only window reports missing_traces for dependencies"
    (h/export-traces!
      {:service-name "event-only-service"
       :tracer-name "test"
       :spans [{:trace-id "000000000000000000000000000000e1"
                :span-id "0000000000000051"
                :name "GET /event-only"
                :kind :server
                :start-time-ns (* (- fixture-start 10000) 1000000)
                :end-time-ns (* (- fixture-start 5000) 1000000)
                :status :ok
                :events [{:name "exception"
                          :time-ns (-ts-ns 5000)
                          :attributes {"exception.type" "TimeoutError"}}]}]})
    (let [response (-overview "event-only-service")
          body (:body response)
          deps (:observed_dependencies body)
          coverage (:coverage deps)]
      (is (= 200 (h/status response)))
      (is (true? (get-in body [:coverage :traces])))
      (is (= "empty" (:status coverage)))
      (is (false? (:traces coverage)))
      (is (= 0 (:spans_in_range coverage)))
      (is (= 0 (:traces_in_range coverage)))
      (is (= ["missing_traces"] (:issues coverage)))
      (is (= "missing_traces" (:empty_reason deps)))
      (is (empty? (:dependencies deps))))))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (require '[kaocha.repl :as k])
  (k/run #'observed-dependencies-obi-fixture-test)
  (k/run #'observed-dependencies-synthetic-test)

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
