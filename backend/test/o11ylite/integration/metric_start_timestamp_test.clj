;; ---------------------------------------------------------
;; o11ylite.integration.metric-start-timestamp-test
;;
;; Integration tests for Phase A metrics start_timestamp:
;; - nullable storage column and upgrade path
;; - delta / gauge / cumulative interval rules in DuckDB
;; - write failure does not advance cached source end time
;; - existing metrics/Services query results are unchanged
;; ---------------------------------------------------------

(ns o11ylite.integration.metric-start-timestamp-test
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [next.jdbc :as jdbc]
    [o11ylite.store.ingest-util :as ingest-util]
    [o11ylite.store.init :as store]
    [o11ylite.store.schema :as schema]
    [o11ylite.test-helpers :as h])
  (:import
    [java.time Instant LocalDateTime ZoneOffset]))

(use-fixtures :each (h/with-partial-system
                      [:server/web :server/otel-grpc]
                      {:router/routes {:scheduler-registry nil
                                       :scheduler-executor nil}}))

;; ---------------------------------------------------------
;; Helpers

(defn- ts
  [s]
  (Instant/parse s))

(defn- to-ns
  [instant]
  (* (.toEpochMilli instant) 1000000))

(defn- epoch-ms
  [instant]
  (double (.toEpochMilli instant)))

(defn- rows
  [metric-name]
  (jdbc/execute! (:db/duckdb-reader h/*system*)
                 ["SELECT timestamp, start_timestamp, value, \"hist.count\", \"hist.sum\",
                          \"meta.observed_time\"
                   FROM o11ylite.metrics
                   WHERE name = ?
                   ORDER BY timestamp"
                  metric-name]))

(defn- row-at
  [metric-name instant]
  (first (filter #(= (epoch-ms instant) (:timestamp %)) (rows metric-name))))

(defn- export-sum!
  [service metric-name temporality dp]
  (h/export-metrics!
    {:service-name service
     :meter-name "test-meter"
     :metrics [(h/build-sum-metric
                 {:name metric-name
                  :description metric-name
                  :unit "1"
                  :temporality temporality
                  :monotonic? true
                  :data-points [dp]})]}))

(defn- export-histogram!
  [service metric-name temporality dp]
  (h/export-metrics!
    {:service-name service
     :meter-name "test-meter"
     :metrics [(h/build-histogram-metric
                 {:name metric-name
                  :description metric-name
                  :unit "s"
                  :temporality temporality
                  :boundaries [0.1 0.5]
                  :data-points [dp]})]}))

;; ---------------------------------------------------------
;; Storage rules

(deftest metric-start-timestamp-storage-test
  (let [t10-00 (ts "2026-12-31T10:00:00Z")
        t10-02 (ts "2026-12-31T10:02:00Z")
        t10-03 (ts "2026-12-31T10:03:00Z")
        t10-02-30 (ts "2026-12-31T10:02:30Z")
        t10-04 (ts "2026-12-31T10:04:00Z")
        t10-05 (ts "2026-12-31T10:05:00Z")]

    (testing "nullable column exists on fresh install"
      (let [desc (jdbc/execute! (:db/duckdb-reader h/*system*)
                                ["DESCRIBE o11ylite.metrics"])
            column (first (filter #(= "start_timestamp" (:column_name %)) desc))]
        (is (some? column))
        (is (= "TIMESTAMP" (:column_type column)))
        (is (= "YES" (:null column)))))

    (testing "delta sum and histogram store validated start and end timestamps"
      (export-sum! "phase-a-storage" "phase-a.delta.sum" :delta
                   {:value 80
                    :start-time-ns (to-ns t10-02)
                    :time-ns (to-ns t10-03)})
      (let [row (row-at "phase-a.delta.sum" t10-03)]
        (is (some? row))
        (is (= (epoch-ms t10-02) (:start_timestamp row)))
        (is (= 80.0 (:value row))))

      (export-histogram! "phase-a-storage" "phase-a.delta.hist" :delta
                         {:bucket-counts [1 2 3]
                          :count 6
                          :sum 1.5
                          :start-time-ns (to-ns t10-02)
                          :time-ns (to-ns t10-03)})
      (let [row (row-at "phase-a.delta.hist" t10-03)]
        (is (some? row))
        (is (= (epoch-ms t10-02) (:start_timestamp row)))
        (is (= 6 (:hist.count row)))
        (is (= 1.5 (:hist.sum row))))

      (testing "invalid delta start is stored as NULL"
        (export-sum! "phase-a-storage" "phase-a.delta.reversed" :delta
                     {:value 1
                      :start-time-ns (to-ns t10-04)
                      :time-ns (to-ns t10-03)})
        (let [row (row-at "phase-a.delta.reversed" t10-03)]
          (is (some? row))
          (is (nil? (:start_timestamp row))))))

    (testing "gauge keeps measurement time and leaves start_timestamp NULL"
      (h/export-metrics!
        {:service-name "phase-a-storage"
         :meter-name "test-meter"
         :metrics [(h/build-gauge-metric
                     {:name "phase-a.gauge"
                      :unit "1"
                      :data-points [{:value 42
                                     :start-time-ns (to-ns t10-02)
                                     :time-ns (to-ns t10-03)}
                                    {:value 43
                                     :start-time-ns (to-ns t10-02)
                                     :time-ns 0}]})]})
      (let [rows (rows "phase-a.gauge")
            timed (first (filter #(= (epoch-ms t10-03) (:timestamp %)) rows))
            fallback (first (filter #(not= (epoch-ms t10-03) (:timestamp %)) rows))]
        (is (= 2 (count rows)))
        (is (= 42.0 (:value timed)))
        (is (nil? (:start_timestamp timed)))
        (is (= 43.0 (:value fallback)))
        (is (= (:timestamp fallback) (:meta.observed_time fallback))
            "missing OTLP time falls back to receive time")
        (is (nil? (:start_timestamp fallback)))))

    (testing "cumulative sum matches equivalent native delta"
      (export-sum! "phase-a-storage" "phase-a.cum.sum" :cumulative
                   {:value 250
                    :start-time-ns (to-ns t10-00)
                    :time-ns (to-ns t10-02)})
      (is (empty? (rows "phase-a.cum.sum"))
          "first cumulative snapshot establishes baseline only")
      (export-sum! "phase-a-storage" "phase-a.cum.sum" :cumulative
                   {:value 330
                    :start-time-ns (to-ns t10-00)
                    :time-ns (to-ns t10-03)})
      (export-sum! "phase-a-storage" "phase-a.native.sum" :delta
                   {:value 80
                    :start-time-ns (to-ns t10-02)
                    :time-ns (to-ns t10-03)})
      (let [cumulative-row (row-at "phase-a.cum.sum" t10-03)
            native-row (row-at "phase-a.native.sum" t10-03)
            project #(select-keys % [:timestamp :start_timestamp :value])]
        (is (= (epoch-ms t10-02) (:start_timestamp cumulative-row)))
        (is (= 80.0 (:value cumulative-row)))
        (is (= (project native-row) (project cumulative-row)))))

    (testing "cumulative histogram matches equivalent native delta"
      (export-histogram! "phase-a-storage" "phase-a.cum.hist" :cumulative
                         {:bucket-counts [10 20 30]
                          :count 60
                          :sum 10.0
                          :start-time-ns (to-ns t10-00)
                          :time-ns (to-ns t10-02)})
      (is (empty? (rows "phase-a.cum.hist")))
      (export-histogram! "phase-a-storage" "phase-a.cum.hist" :cumulative
                         {:bucket-counts [15 35 45]
                          :count 95
                          :sum 15.0
                          :start-time-ns (to-ns t10-00)
                          :time-ns (to-ns t10-03)})
      (export-histogram! "phase-a-storage" "phase-a.native.hist" :delta
                         {:bucket-counts [5 15 15]
                          :count 35
                          :sum 5.0
                          :start-time-ns (to-ns t10-02)
                          :time-ns (to-ns t10-03)})
      (let [cumulative-row (row-at "phase-a.cum.hist" t10-03)
            native-row (row-at "phase-a.native.hist" t10-03)
            project #(select-keys % [:timestamp :start_timestamp :hist.count :hist.sum])]
        (is (= (epoch-ms t10-02) (:start_timestamp cumulative-row)))
        (is (= 35 (:hist.count cumulative-row)))
        (is (= 5.0 (:hist.sum cumulative-row)))
        (is (= (project native-row) (project cumulative-row)))))

    (testing "cumulative sum reset clears start and next interval uses reset end"
      (export-sum! "phase-a-storage" "phase-a.reset.sum" :cumulative
                   {:value 1000 :start-time-ns (to-ns t10-00) :time-ns (to-ns t10-02)})
      (export-sum! "phase-a-storage" "phase-a.reset.sum" :cumulative
                   {:value 50 :start-time-ns (to-ns t10-00) :time-ns (to-ns t10-03)})
      (export-sum! "phase-a-storage" "phase-a.reset.sum" :cumulative
                   {:value 80 :start-time-ns (to-ns t10-00) :time-ns (to-ns t10-04)})
      (let [reset-row (row-at "phase-a.reset.sum" t10-03)
            next-row (row-at "phase-a.reset.sum" t10-04)]
        (is (= 50.0 (:value reset-row)))
        (is (nil? (:start_timestamp reset-row)))
        (is (= 30.0 (:value next-row)))
        (is (= (epoch-ms t10-03) (:start_timestamp next-row)))))

    (testing "cumulative histogram reset clears start and next interval uses reset end"
      (export-histogram! "phase-a-storage" "phase-a.reset.hist" :cumulative
                         {:bucket-counts [10 20 30] :count 60 :sum 10.0
                          :start-time-ns (to-ns t10-00) :time-ns (to-ns t10-02)})
      (export-histogram! "phase-a-storage" "phase-a.reset.hist" :cumulative
                         {:bucket-counts [2 3 4] :count 9 :sum 2.0
                          :start-time-ns (to-ns t10-00) :time-ns (to-ns t10-03)})
      (export-histogram! "phase-a-storage" "phase-a.reset.hist" :cumulative
                         {:bucket-counts [4 6 8] :count 18 :sum 4.0
                          :start-time-ns (to-ns t10-00) :time-ns (to-ns t10-04)})
      (let [reset-row (row-at "phase-a.reset.hist" t10-03)
            next-row (row-at "phase-a.reset.hist" t10-04)]
        (is (= 9 (:hist.count reset-row)))
        (is (nil? (:start_timestamp reset-row)))
        (is (= 9 (:hist.count next-row)))
        (is (= (epoch-ms t10-03) (:start_timestamp next-row)))))

    (testing "equal or out-of-order timestamps do not fabricate an interval"
      (export-sum! "phase-a-storage" "phase-a.equal.sum" :cumulative
                   {:value 100 :start-time-ns (to-ns t10-00) :time-ns (to-ns t10-02)})
      (export-sum! "phase-a-storage" "phase-a.equal.sum" :cumulative
                   {:value 110 :start-time-ns (to-ns t10-00) :time-ns (to-ns t10-02)})
      (let [row (row-at "phase-a.equal.sum" t10-02)]
        (is (= 10.0 (:value row)))
        (is (nil? (:start_timestamp row))))

      (export-sum! "phase-a-storage" "phase-a.ooo.sum" :cumulative
                   {:value 100 :start-time-ns (to-ns t10-00) :time-ns (to-ns t10-03)})
      (export-sum! "phase-a-storage" "phase-a.ooo.sum" :cumulative
                   {:value 150 :start-time-ns (to-ns t10-00) :time-ns (to-ns t10-02)})
      (let [row (row-at "phase-a.ooo.sum" t10-02)]
        (is (= 50.0 (:value row)))
        (is (nil? (:start_timestamp row)))))

    (testing "missing source end timestamps do not fabricate intervals"
      (export-sum! "phase-a-storage" "phase-a.missing.sum" :cumulative
                   {:value 100 :start-time-ns (to-ns t10-00) :time-ns (to-ns t10-02)})
      (export-sum! "phase-a-storage" "phase-a.missing.sum" :cumulative
                   {:value 150 :start-time-ns (to-ns t10-00) :time-ns 0})
      (export-sum! "phase-a-storage" "phase-a.missing.sum" :cumulative
                   {:value 200 :start-time-ns (to-ns t10-00) :time-ns (to-ns t10-04)})
      (export-sum! "phase-a-storage" "phase-a.missing.sum" :cumulative
                   {:value 260 :start-time-ns (to-ns t10-00) :time-ns (to-ns t10-05)})
      (let [all-rows (rows "phase-a.missing.sum")
            fallback-row (first (filter #(= (:timestamp %) (:meta.observed_time %))
                                        all-rows))
            row-1004 (row-at "phase-a.missing.sum" t10-04)
            row-1005 (row-at "phase-a.missing.sum" t10-05)]
        (is (= 3 (count all-rows))
            "first baseline is dropped; three deltas are persisted")
        (is (some? fallback-row))
        (is (= 50.0 (:value fallback-row)))
        (is (nil? (:start_timestamp fallback-row)))
        (is (= 50.0 (:value row-1004)))
        (is (nil? (:start_timestamp row-1004))
            "previous persisted source end was missing")
        (is (= 60.0 (:value row-1005)))
        (is (= (epoch-ms t10-04) (:start_timestamp row-1005)))))

    (testing "cumulative source restart with positive numeric delta keeps NULL start"
      (export-sum! "phase-a-storage" "phase-a.restart.sum" :cumulative
                   {:value 100 :start-time-ns (to-ns t10-00) :time-ns (to-ns t10-02)})
      (export-sum! "phase-a-storage" "phase-a.restart.sum" :cumulative
                   {:value 150 :start-time-ns (to-ns t10-02-30) :time-ns (to-ns t10-03)})
      (export-sum! "phase-a-storage" "phase-a.restart.sum" :cumulative
                   {:value 180 :start-time-ns (to-ns t10-02-30) :time-ns (to-ns t10-04)})
      (let [restart-row (row-at "phase-a.restart.sum" t10-03)
            next-row (row-at "phase-a.restart.sum" t10-04)]
        (is (= 50.0 (:value restart-row)))
        (is (nil? (:start_timestamp restart-row)))
        (is (= 30.0 (:value next-row)))
        (is (= (epoch-ms t10-03) (:start_timestamp next-row))))

      (export-histogram! "phase-a-storage" "phase-a.restart.hist" :cumulative
                         {:bucket-counts [10 20 30] :count 60 :sum 10.0
                          :start-time-ns (to-ns t10-00) :time-ns (to-ns t10-02)})
      (export-histogram! "phase-a-storage" "phase-a.restart.hist" :cumulative
                         {:bucket-counts [20 30 40] :count 90 :sum 20.0
                          :start-time-ns (to-ns t10-02-30) :time-ns (to-ns t10-03)})
      (export-histogram! "phase-a-storage" "phase-a.restart.hist" :cumulative
                         {:bucket-counts [30 40 50] :count 120 :sum 30.0
                          :start-time-ns (to-ns t10-02-30) :time-ns (to-ns t10-04)})
      (let [restart-row (row-at "phase-a.restart.hist" t10-03)
            next-row (row-at "phase-a.restart.hist" t10-04)]
        (is (= 30 (:hist.count restart-row)))
        (is (nil? (:start_timestamp restart-row)))
        (is (= 30 (:hist.count next-row)))
        (is (= (epoch-ms t10-03) (:start_timestamp next-row)))))))

(deftest metric-persist-failure-does-not-advance-interval-test
  (let [t10-02 (ts "2026-12-31T10:02:00Z")
        t10-03 (ts "2026-12-31T10:03:00Z")
        t10-04 (ts "2026-12-31T10:04:00Z")]
    (testing "failed batch is not cached as previous persisted source end"
      (export-sum! "phase-a-failure" "phase-a.failure.sum" :cumulative
                   {:value 100 :start-time-ns (to-ns t10-02) :time-ns (to-ns t10-02)})
      (is (thrown? Exception
            (with-redefs [ingest-util/insert-staged!
                          (fn [& _]
                            (throw (ex-info "simulated write failure" {})))]
              (export-sum! "phase-a-failure" "phase-a.failure.sum" :cumulative
                           {:value 200 :start-time-ns (to-ns t10-02) :time-ns (to-ns t10-03)}))))
      (is (empty? (rows "phase-a.failure.sum")))
      (export-sum! "phase-a-failure" "phase-a.failure.sum" :cumulative
                   {:value 300 :start-time-ns (to-ns t10-02) :time-ns (to-ns t10-04)})
      (let [row (row-at "phase-a.failure.sum" t10-04)]
        (is (some? row))
        (is (= 200.0 (:value row))
            "delta is measured from the last successfully persisted baseline")
        (is (= (epoch-ms t10-02) (:start_timestamp row)))
        (is (= 1 (count (rows "phase-a.failure.sum"))))))))

;; ---------------------------------------------------------
;; Existing query and Services results stay unchanged

(def ^:private validation-boundaries
  [0.0 0.005 0.01 0.025 0.05 0.075 0.1 0.25 0.5 0.75 1.0 2.5 5.0 7.5 10.0])

(defn- -bucket-counts
  [total]
  (assoc (vec (repeat 16 0)) 11 total))

(defn- -validation-snapshot
  "Export one cumulative snapshot of the validation run's four series."
  [t-ms cumulative-counts]
  (let [start-ns (to-ns (ts "2027-01-01T07:30:00Z"))
        time-ns (* t-ms 1000000)
        points
        (mapv (fn [[route status total]]
                {:bucket-counts (-bucket-counts total)
                 :count total
                 :sum (* total 1.5)
                 :start-time-ns start-ns
                 :time-ns time-ns
                 :attributes {"http.request.method" "GET"
                              "http.route" route
                              "http.response.status_code" status}})
              [["/api/users/*" "200" (:users cumulative-counts)]
               ["/api/orders/*/items" "200" (:orders-200 cumulative-counts)]
               ["/api/orders/*/items" "503" (:orders-503 cumulative-counts)]
               ["/api/missing" "404" (:missing cumulative-counts)]])]
    (h/export-metrics!
      {:service-name "phase-a-validation-service"
       :meter-name "test-meter"
       :metrics [(h/build-histogram-metric
                   {:name "http.server.request.duration"
                    :description "HTTP server request duration"
                    :unit "s"
                    :temporality :cumulative
                    :boundaries validation-boundaries
                    :data-points points})]})))

(defn- -metric-query-count
  [start end]
  (let [response (h/post-json
                   "/api/query/metrics"
                   {:time_range {:start start :end end}
                    :metrics [{:id "A"
                               :name "http.server.request.duration"
                               :agg "count"}]})
        data (get-in response [:body :data])]
    (is (= 200 (h/status response)))
    (reduce + (mapcat #(map :value (get % :data)) (:series data)))))

(defn- -service-activity
  [response]
  (let [services (get-in response [:body :services])
        entry (first (filter #(= "phase-a-validation-service" (:name %))
                             services))]
    (first (:activities entry))))

(deftest metric-query-and-services-unchanged-test
  (testing "three validation batches keep previous exact/full window results"
    (-validation-snapshot 1798788680000
                          {:users 0 :orders-200 0 :orders-503 0 :missing 0})
    (-validation-snapshot 1798788740000
                          {:users 189 :orders-200 0 :orders-503 3 :missing 5})
    (-validation-snapshot 1798788800000
                          {:users 600 :orders-200 146 :orders-503 15 :missing 23})
    (-validation-snapshot 1798788860000
                          {:users 600 :orders-200 350 :orders-503 20 :missing 30})

    (testing "start_timestamp records interval starts without changing row timestamps"
      (let [reader (:db/duckdb-reader h/*system*)
            rows (jdbc/execute! reader
                                ["SELECT timestamp, start_timestamp, \"attr.http.route\",
                                         \"attr.http.response.status_code\"
                                  FROM o11ylite.metrics
                                  WHERE name = 'http.server.request.duration'
                                    AND \"attr.http.route\" = '/api/users/*'
                                  ORDER BY timestamp"])]
        (is (= 3 (count rows)))
        (is (= (epoch-ms (ts "2027-01-01T07:32:20Z"))
               (:timestamp (nth rows 0))))
        (is (= (epoch-ms (ts "2027-01-01T07:33:20Z"))
               (:timestamp (nth rows 1))))
        (is (= (epoch-ms (ts "2027-01-01T07:34:20Z"))
               (:timestamp (nth rows 2))))
        (is (= (epoch-ms (ts "2027-01-01T07:31:20Z"))
               (:start_timestamp (nth rows 0))))
        (is (= (epoch-ms (ts "2027-01-01T07:32:20Z"))
               (:start_timestamp (nth rows 1))))
        (is (= (epoch-ms (ts "2027-01-01T07:33:20Z"))
               (:start_timestamp (nth rows 2))))))

    (let [exact-start 1798788722730
          exact-end 1798788822696
          full-start 1798788722730
          full-end 1798788942696
          exact-summary (h/get-json
                          (str "/api/services/summary?start=" exact-start
                               "&end=" exact-end))
          full-summary (h/get-json
                         (str "/api/services/summary?start=" full-start
                              "&end=" full-end))
          exact-overview (h/get-json
                           (str "/api/services/phase-a-validation-service/overview?start="
                                exact-start "&end=" exact-end))
          exact-activity (-service-activity exact-summary)
          full-activity (-service-activity full-summary)
          exact-overview-activity (first (:activities (:body exact-overview)))]
      (testing "fixed 100s window still yields 784 requests, 15 5xx, 23 4xx"
        (is (= 784 (get-in exact-activity [:summary :count])))
        (is (= 15 (get-in exact-activity [:summary :error_count])))
        (is (= 23 (get-in exact-activity [:summary :client_error_count])))
        (is (< (Math/abs (- (get-in exact-activity [:summary :error_rate])
                            (/ 15.0 784.0)))
               1e-9))
        (is (= "metrics" (get-in exact-activity [:coverage :source])))
        (is (= 784 (get-in exact-overview-activity [:summary :count])))
        (is (= 15 (get-in exact-overview-activity [:summary :error_count])))
        (is (= 784 (-metric-query-count exact-start exact-end))))

      (testing "including the final snapshot still yields 1000 requests, 20 5xx, 30 4xx"
        (is (= 1000 (get-in full-activity [:summary :count])))
        (is (= 20 (get-in full-activity [:summary :error_count])))
        (is (= 30 (get-in full-activity [:summary :client_error_count])))
        (is (= 0.02 (get-in full-activity [:summary :error_rate])))
        (is (= 1000 (-metric-query-count full-start full-end))))

      (testing "start_timestamp is hidden from the public query protocol"
        (doseq [query [{:time_range {:start exact-start :end exact-end}
                        :group_by ["start_timestamp"]
                        :metrics [{:id "A"
                                   :name "http.server.request.duration"
                                   :agg "count"}]}
                       {:time_range {:start exact-start :end exact-end}
                        :filter {:field "start_timestamp" :op "=" :value "yes"}
                        :metrics [{:id "A"
                                   :name "http.server.request.duration"
                                   :agg "count"}]}]]
          (let [response (h/post-json "/api/query/metrics" query)]
            (is (= 400 (h/status response)))
            (is (= "Field 'start_timestamp' does not exist"
                   (get-in response [:body :error]))))))

      (testing "metric metadata attributes do not expose start_timestamp"
        (let [response (h/get-json "/api/metrics/http.server.request.duration")]
          (is (= 200 (h/status response)))
          (is (not-any? #{"start_timestamp"} (get-in response [:body :attributes]))))))))

;; ---------------------------------------------------------
;; Upgrade path

(deftest metric-start-timestamp-upgrade-test
  (testing "old metrics table gains nullable start_timestamp without backfill"
    (let [writer (:db/duckdb-writer-metrics h/*system*)
          reader (:db/duckdb-reader h/*system*)
          legacy-time (ts "2026-12-31T09:00:00Z")
          new-start (ts "2026-12-31T09:02:00Z")
          new-end (ts "2026-12-31T09:03:00Z")]
      (jdbc/execute! writer ["ALTER TABLE o11ylite.metrics DROP COLUMN IF EXISTS start_timestamp"])
      (is (not (contains? (schema/fetch-metrics-field-names reader) :start_timestamp)))

      (let [legacy-ts (LocalDateTime/ofInstant legacy-time ZoneOffset/UTC)
            observed-ts (LocalDateTime/ofInstant legacy-time ZoneOffset/UTC)]
        (jdbc/execute! writer
                       ["INSERT INTO o11ylite.metrics
                         (name, service, timestamp, value, \"meta.observed_time\")
                         VALUES (?, ?, ?, ?, ?)"
                        "phase-a.mixed" "legacy-svc" legacy-ts 7.0 observed-ts]))

      (store/init-store! (:db/duckdb-writer-events h/*system*)
                         writer
                         (:config/core h/*system*))
      (let [fields (schema/fetch-metrics-field-names reader)
            desc (jdbc/execute! reader ["DESCRIBE o11ylite.metrics"])
            column (first (filter #(= "start_timestamp" (:column_name %)) desc))]
        (is (contains? fields :start_timestamp))
        (is (= "TIMESTAMP" (:column_type column)))
        (is (= "YES" (:null column))))

      (let [legacy-row (first (jdbc/execute! reader
                                             ["SELECT timestamp, start_timestamp, value
                                               FROM o11ylite.metrics
                                               WHERE name = 'phase-a.mixed'"]))]
        (is (= (epoch-ms legacy-time) (:timestamp legacy-row)))
        (is (nil? (:start_timestamp legacy-row)))
        (is (= 7.0 (:value legacy-row))))

      (export-sum! "phase-a-new" "phase-a.mixed" :delta
                   {:value 5
                    :start-time-ns (to-ns new-start)
                    :time-ns (to-ns new-end)})
      (let [mixed-rows (jdbc/execute! reader
                                      ["SELECT service, timestamp, start_timestamp, value
                                        FROM o11ylite.metrics
                                        WHERE name = 'phase-a.mixed'
                                        ORDER BY timestamp"])]
        (is (= 2 (count mixed-rows)))
        (is (= "legacy-svc" (:service (first mixed-rows))))
        (is (nil? (:start_timestamp (first mixed-rows))))
        (is (= "phase-a-new" (:service (second mixed-rows))))
        (is (= (epoch-ms new-start) (:start_timestamp (second mixed-rows))))
        (is (= (epoch-ms new-end) (:timestamp (second mixed-rows)))))

      (testing "old and new rows are both readable through the metrics query API"
        (let [start (long (epoch-ms (ts "2026-12-31T08:59:00Z")))
              end (long (epoch-ms (ts "2026-12-31T09:04:00Z")))
              response (h/post-json
                         "/api/query/metrics"
                         {:time_range {:start start :end end}
                          :metrics [{:id "A"
                                     :name "phase-a.mixed"
                                     :agg "sum"}]})
              values (mapcat #(map :value (get % :data))
                             (get-in response [:body :data :series]))]
          (is (= 200 (h/status response)))
          (is (= 12.0 (reduce + values))))))))

;; ---------------------------------------------------------
;; Rich Comment
(comment
  (require '[clojure.test :refer [run-tests]])
  (run-tests 'o11ylite.integration.metric-start-timestamp-test)
  #_())
