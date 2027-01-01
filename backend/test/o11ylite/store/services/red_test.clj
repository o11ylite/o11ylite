;; ---------------------------------------------------------
;; o11ylite.store.services.red-test
;;
;; Unit tests for RED semantics, activity metadata, unit normalization, and
;; error/coverage rules.
;; ---------------------------------------------------------

(ns o11ylite.store.services.red-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [o11ylite.store.services.red :as red]))

(deftest activity-config-test
  (testing "activity metadata exposes explicit units and RED definitions"
    (let [http (red/activity-config :http_server)
          rpc (red/activity-config :rpc_server)
          messaging (red/activity-config :messaging_consumer)
          generic (red/activity-config :generic)]
      (is (= "http_server" (:kind http)))
      (is (= "HTTP server" (:label http)))
      (is (= "requests" (:unit http)))
      (is (= "Request rate" (:rate_label http)))
      (is (= "Request latency" (:latency_label http)))
      (is (= "Request rate" (get-in http [:definitions :rate :name])))
      (is (= "requests" (get-in http [:definitions :rate :unit])))
      (is (= "Error rate" (get-in http [:definitions :error :name])))
      (is (= "Request latency" (get-in http [:definitions :latency :name])))
      (is (= "s" (get-in http [:definitions :latency :unit])))
      (is (true? (get-in http [:definitions :error :client_errors_classified])))
      (is (false? (get-in http [:definitions :error :application_errors_included])))
      (is (some #(= "http.response.status_code" (:attribute %))
                (get-in http [:definitions :error :rules])))
      (is (some #(and (= "span.status_code" (:attribute %)) (:fallback %))
                (get-in http [:definitions :error :rules])))

      (is (= "RPC/gRPC server" (:label rpc)))
      (is (= "requests" (:unit rpc)))
      (is (false? (get-in rpc [:definitions :error :client_errors_classified])))
      (is (some #(= ["rpc.response.status_code" "rpc.grpc.status_code"]
                    (:attributes %))
                (get-in rpc [:definitions :error :rules])))

      (is (= "Messaging consumer" (:label messaging)))
      (is (= "messages" (:unit messaging)))
      (is (= "Message rate" (:rate_label messaging)))
      (is (= "Processing latency" (:latency_label messaging)))
      (is (= "messages" (get-in messaging [:definitions :rate :unit])))
      (is (= "messaging.process.duration"
             (first (get-in messaging [:definitions :rate :source_priority]))))
      (is (some #{"messaging.client.operation.duration (process)"}
                (get-in messaging [:definitions :rate :source_priority])))
      (is (= "consumer_spans"
             (last (get-in messaging [:definitions :rate :source_priority]))))
      (is (false? (get-in messaging [:definitions :error :client_errors_classified])))
      (is (some #(and (= "error.type" (:attribute %)) (= "present" (:match %)))
                (get-in messaging [:definitions :error :rules])))

      (is (= "Other server spans" (:label generic)))
      (is (= "operations" (:unit generic)))
      (is (= "Operation rate" (:rate_label generic)))
      (is (= "Operation latency" (:latency_label generic)))
      (is (= ["server_spans"]
             (get-in generic [:definitions :rate :source_priority]))))))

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
  (testing "complete coverage with counts computes error and client-error fields"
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

  (testing "zero counts produce nil error fields"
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
  (testing "combines neutral count/rate, errors, quantiles, and canonical latency unit"
    (let [summary (red/summary-metrics
                    5
                    2000
                    {:latency_p50 0.01 :latency_p90 0.02 :latency_p99 0.03}
                    (red/error-metrics 5 1 0 "complete"))]
      (is (= 5 (:count summary)))
      (is (= 2.5 (:rate summary)))
      (is (= 1 (:error_count summary)))
      (is (= 0.2 (:error_rate summary)))
      (is (= 0.01 (:latency_p50 summary)))
      (is (= "s" (:latency_unit summary))))))

(deftest provenance-test
  (testing "metric provenance describes adapter, units, and signal sources"
    (let [provenance (red/metric-provenance
                       [{:protocol "messaging"
                         :metric-name "messaging.process.duration"
                         :source-unit "s"
                         :error-source "error.type"}])]
      (is (= "metrics" (:source provenance)))
      (is (= ["messaging"] (:protocols provenance)))
      (is (= ["messaging.process.duration"] (:metrics provenance)))
      (is (= ["s"] (:source_latency_units provenance)))
      (is (= "complete" (:sampling provenance)))
      (is (false? (:approximate provenance)))
      (is (= "messaging.process.duration" (:rate_source provenance)))
      (is (= "error.type" (:error_source provenance)))
      (is (= "messaging.process.duration" (:latency_source provenance))))

    (let [provenance (red/metric-provenance
                       [{:protocol "http"
                         :metric-name "http.server.request.duration"
                         :source-unit "s"
                         :error-source "http.response.status_code"}
                        {:protocol "rpc"
                         :metric-name "rpc.server.call.duration"
                         :source-unit "ms"
                         :error-source "rpc.response.status_code/rpc.grpc.status_code"}])]
      (is (= ["http" "rpc"] (:protocols provenance)))
      (is (= ["http.server.request.duration" "rpc.server.call.duration"]
             (:metrics provenance)))
      (is (= ["s" "ms"] (:source_latency_units provenance)))
      (is (= "http.server.request.duration, rpc.server.call.duration"
             (:rate_source provenance)))
      (is (= "http.response.status_code, rpc.response.status_code/rpc.grpc.status_code"
             (:error_source provenance)))
      (is (= "http.server.request.duration, rpc.server.call.duration"
             (:latency_source provenance)))))

  (testing "span provenance marks sampled/approximate activity fallback"
    (doseq [[kind protocol rate-source error-source]
            [[:http_server "http" "server_spans" "http.response.status_code/span.status_code"]
             [:rpc_server "rpc" "server_spans" "rpc.status/span.status_code"]
             [:messaging_consumer "messaging" "consumer_spans" "error.type/span.status_code"]
             [:generic "span" "server_spans" "span.status_code"]]]
      (let [provenance (red/span-provenance kind)]
        (is (= "spans" (:source provenance)) (name kind))
        (is (= [protocol] (:protocols provenance)) (name kind))
        (is (= [] (:metrics provenance)) (name kind))
        (is (= "sampled" (:sampling provenance)) (name kind))
        (is (true? (:approximate provenance)) (name kind))
        (is (= ["ms"] (:source_latency_units provenance)) (name kind))
        (is (= rate-source (:rate_source provenance)) (name kind))
        (is (= error-source (:error_source provenance)) (name kind))
        (is (= rate-source (:latency_source provenance)) (name kind))))))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (require '[kaocha.repl :as k])
  (k/run #'activity-config-test)

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
