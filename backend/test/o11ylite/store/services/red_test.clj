;; ---------------------------------------------------------
;; o11ylite.store.services.red-test
;;
;; Unit tests for RED semantics, unit normalization, and error/coverage rules.
;; ---------------------------------------------------------

(ns o11ylite.store.services.red-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [o11ylite.store.services.red :as red]))

(deftest definitions-test
  (testing "definitions explain RED signals and exclusions"
    (is (= "Request rate" (get-in red/definitions [:request :name])))
    (is (= "Error rate" (get-in red/definitions [:error :name])))
    (is (= "Request latency" (get-in red/definitions [:latency :name])))
    (is (true? (get-in red/definitions [:error :client_errors_excluded])))
    (is (false? (get-in red/definitions [:error :application_errors_included])))
    (is (= "s" (get-in red/definitions [:latency :unit])))
    (is (= ["protocol_server_metrics" "server_spans"]
           (get-in red/definitions [:request :source_priority])))
    (is (some #(= "rpc" (:protocol %))
              (get-in red/definitions [:error :rules])))
    (is (some #(and (= "span" (:protocol %)) (:fallback %))
              (get-in red/definitions [:error :rules])))))

(deftest duration-unit-test
  (testing "known duration units normalize to factors relative to seconds"
    (is (= 1.0 (red/duration-unit-factor "s")))
    (is (= 0.001 (red/duration-unit-factor "ms")))
    (is (= 1.0e-6 (red/duration-unit-factor "us")))
    (is (= 1.0e-6 (red/duration-unit-factor "µs")))
    (is (= 1.0e-6 (red/duration-unit-factor "μs")))
    (is (= 0.001 (red/duration-unit-factor "milliseconds")))
    (is (= 1.0e-9 (red/duration-unit-factor "ns")))
    (is (= "ms" (red/normalize-duration-unit " MS "))))

  (testing "blank or unsupported units are not mislabeled as seconds"
    (is (nil? (red/duration-unit-factor nil)))
    (is (nil? (red/duration-unit-factor "")))
    (is (nil? (red/duration-unit-factor "furlongs")))
    (is (nil? (red/source-duration-unit nil)))
    (is (= "furlongs" (red/source-duration-unit " furlongs ")))
    (is (= "us" (red/source-duration-unit "µs"))))

  (testing "quantiles from counts are converted to seconds"
    (is (= {:latency_p50 0.0175
            :latency_p90 0.03
            :latency_p99 0.03}
           (red/quantiles-from-counts [10 20 30] [4 8 4 4] "ms")))
    (is (= {:latency_p50 nil
            :latency_p90 nil
            :latency_p99 nil}
           (red/quantiles-from-counts [10 20 30] [0 0 0 0] "ms")))
    (is (= {:latency_p50 nil
            :latency_p90 nil
            :latency_p99 nil}
           (red/quantiles-from-counts [10 20 30] [4 8 4 4] "furlongs")))))

(deftest merged-quantiles-test
  (testing "a single histogram computes quantiles in seconds"
    (is (= {:latency_p50 0.0175
            :latency_p90 0.03
            :latency_p99 0.03}
           (red/merged-quantiles
             [{:boundaries [0.01 0.02 0.03]
               :counts [4 8 4 4]}]))))

  (testing "multiple histograms merge onto the union of boundaries"
    (let [result (red/merged-quantiles
                   [{:boundaries [0.01 0.02]
                     :counts [5 5 0]}
                    {:boundaries [0.02 0.03]
                     :counts [0 5 0]}])]
      (is (< (Math/abs (- 0.015 (:latency_p50 result))) 1e-9))
      (is (< (Math/abs (- 0.027 (:latency_p90 result))) 1e-9))
      (is (< (Math/abs (- 0.0297 (:latency_p99 result))) 1e-9))))

  (testing "invalid sources yield nil quantiles"
    (is (= {:latency_p50 nil
            :latency_p90 nil
            :latency_p99 nil}
           (red/merged-quantiles [])))
    (is (= {:latency_p50 nil
            :latency_p90 nil
            :latency_p99 nil}
           (red/merged-quantiles
             [{:boundaries [] :counts [1]}
              {:boundaries [1] :counts [1 2 3]}])))))

(deftest attribute-coverage-test
  (testing "request-weighted coverage"
    (is (= "complete"
           (red/attribute-coverage true 10 10 10 10)))
    (is (= "partial"
           (red/attribute-coverage true 10 10 4 4)))
    (is (= "missing"
           (red/attribute-coverage true 10 10 nil nil)))
    (is (= "missing"
           (red/attribute-coverage false 10 10 nil nil))))

  (testing "idle rows use row counts"
    (is (= "complete"
           (red/attribute-coverage true 2 0 0 2)))
    (is (= "partial"
           (red/attribute-coverage true 2 0 0 1)))
    (is (= "missing"
           (red/attribute-coverage true 2 0 0 0)))))

(deftest error-metrics-test
  (testing "complete coverage with requests computes error and client-error fields"
    (is (= {:error_count 6
            :error_rate (/ 6.0 11.0)
            :client_error_count 2
            :client_error_rate (/ 2.0 11.0)}
           (red/error-metrics 11 6 2 "complete"))))

  (testing "partial or missing coverage never fabricates zeroes"
    (doseq [coverage ["partial" "missing" nil]]
      (is (= {:error_count nil
              :error_rate nil
              :client_error_count nil
              :client_error_rate nil}
             (red/error-metrics 11 0 0 coverage)))))

  (testing "zero requests produce nil error fields"
    (is (= {:error_count nil
            :error_rate nil
            :client_error_count nil
            :client_error_rate nil}
           (red/error-metrics 0 0 0 "complete"))))

  (testing "client-error fields stay nil when the source does not classify them"
    (let [errors (red/error-metrics 10 2 nil "complete")]
      (is (= 2 (:error_count errors)))
      (is (= 0.2 (:error_rate errors)))
      (is (nil? (:client_error_count errors)))
      (is (nil? (:client_error_rate errors))))))

(deftest summary-metrics-test
  (testing "combines request rate, errors, quantiles, and canonical latency unit"
    (let [summary (red/summary-metrics
                    5
                    2000
                    {:latency_p50 0.01 :latency_p90 0.02 :latency_p99 0.03}
                    (red/error-metrics 5 1 0 "complete"))]
      (is (= 5 (:requests summary)))
      (is (= 2.5 (:request_rate summary)))
      (is (= 1 (:error_count summary)))
      (is (= 0.2 (:error_rate summary)))
      (is (= 0.01 (:latency_p50 summary)))
      (is (= "s" (:latency_unit summary))))))

(deftest provenance-test
  (testing "metric provenance describes adapters, units, and signal sources"
    (let [provenance (red/metric-provenance
                       [{:protocol "http"
                         :metric-name "http.server.request.duration"
                         :source-unit "s"
                         :error-source "http.response.status_code"}
                        {:protocol "rpc"
                         :metric-name "rpc.server.call.duration"
                         :source-unit "ms"
                         :error-source "rpc.response.status_code/rpc.grpc.status_code"}])]
      (is (= "metrics" (:source provenance)))
      (is (= ["http" "rpc"] (:protocols provenance)))
      (is (= ["http.server.request.duration" "rpc.server.call.duration"]
             (:metrics provenance)))
      (is (= ["s" "ms"] (:source_latency_units provenance)))
      (is (= "complete" (:sampling provenance)))
      (is (false? (:approximate provenance)))
      (is (= "http.server.request.duration, rpc.server.call.duration"
             (:request_source provenance)))
      (is (= "http.response.status_code, rpc.response.status_code/rpc.grpc.status_code"
             (:error_source provenance)))
      (is (= "http.server.request.duration, rpc.server.call.duration"
             (:latency_source provenance)))))

  (testing "span provenance marks sampled/approximate server-span fallback"
    (let [provenance (red/span-provenance ["rpc" "http"])]
      (is (= "spans" (:source provenance)))
      (is (= ["http" "rpc"] (:protocols provenance)))
      (is (= [] (:metrics provenance)))
      (is (= "sampled" (:sampling provenance)))
      (is (true? (:approximate provenance)))
      (is (= ["ms"] (:source_latency_units provenance)))
      (is (= "server_spans" (:request_source provenance)))
      (is (= "server_span_status" (:error_source provenance)))
      (is (= "server_spans" (:latency_source provenance))))))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (require '[kaocha.repl :as k])
  (k/run #'definitions-test)

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
