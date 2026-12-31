;; ---------------------------------------------------------
;; o11ylite.integration.api.services-test
;;
;; Integration tests for services API endpoint.
;; ---------------------------------------------------------

(ns o11ylite.integration.api.services-test
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [o11ylite.store.services :as services]
    [o11ylite.test-helpers :as h]))

(use-fixtures :each h/with-system)

;; ---------------------------------------------------------
;; GET /api/services

(deftest list-services-empty-test
  (testing "GET /api/services returns empty array when no services registered"
    (let [response (h/get-json "/api/services")]
      (is (= 200 (h/status response)))
      (is (h/json-response? response))
      (is (= [] (:body response))))))

(deftest list-services-returns-registered-test
  (testing "GET /api/services returns registered services"
    (let [sqlite (:db/sqlite h/*system*)]
      (services/upsert-services! sqlite
                                 ["test-service-a" "test-service-b"]
                                 (System/currentTimeMillis)))

    (let [response (h/get-json "/api/services")
          service-names (->> (:body response) (map :name) set)]
      (is (= 200 (h/status response)))
      (is (h/json-response? response))
      (is (contains? service-names "test-service-a"))
      (is (contains? service-names "test-service-b")))))

(deftest list-services-discovery-test
  (testing "resource-less target.info is stored as unknown_service but not listed"
    (h/export-metrics!
      {:meter-name "obi"
       :metrics [(h/build-sum-metric
                   {:name "target.info"
                    :temporality :cumulative
                    :monotonic? false
                    :data-points [{:value 1.0
                                   :time-ns (* (System/currentTimeMillis) 1000000)
                                   :attributes {"service.name" "api"}}]})]})
    (h/wait-until
      (fn []
        (some #(= "target.info" (:name %))
              (:body (h/get-json "/api/metrics"))))
      {:label "target.info metric metadata"})
    (h/wait-until
      (fn []
        (some #(= "unknown_service" (:name %))
              (services/get-services (:db/sqlite h/*system*))))
      {:label "unknown_service catalog row"})
    (let [service-names (->> (:body (h/get-json "/api/services")) (map :name) set)]
      (is (not (contains? service-names "unknown_service")))))

  (testing "newly ingested telemetry appears without waiting for catalog sweep"
    (let [now-ns (* (System/currentTimeMillis) 1000000)]
      (h/export-metrics!
        {:service-name "prompt-metrics-service"
         :meter-name "test-meter"
         :metrics [(h/build-gauge-metric
                     {:name "prompt.gauge"
                      :data-points [{:value 1.0 :time-ns now-ns}]})]})
      (h/ingest-sample-events! 1 {:service "prompt-events-service"})

      ;; The catalog buffer receives track-* messages asynchronously; poll the
      ;; API instead of forcing the 5-minute sweep.
      (h/wait-until
        (fn []
          (let [names (set (map :name (:body (h/get-json "/api/services"))))]
            (and (contains? names "prompt-metrics-service")
                 (contains? names "prompt-events-service"))))
        {:label "prompt service discovery"})

      (let [response (h/get-json "/api/services")
            service-names (->> (:body response) (map :name) set)]
        (is (= 200 (h/status response)))
        (is (contains? service-names "prompt-metrics-service"))
        (is (contains? service-names "prompt-events-service")))))

  (testing "placeholder and whitespace-only service names are excluded"
    (services/upsert-services! (:db/sqlite h/*system*)
                               ["real-service" "unknown_service" " " "\t\n" "  \t "]
                               (System/currentTimeMillis))
    (let [response (h/get-json "/api/services")
          service-names (->> (:body response) (map :name) set)]
      (is (= 200 (h/status response)))
      (is (contains? service-names "real-service"))
      (is (not (contains? service-names "unknown_service")))
      (is (not (contains? service-names " ")))
      (is (not (contains? service-names "\t\n")))
      (is (not (contains? service-names "  \t "))))))
