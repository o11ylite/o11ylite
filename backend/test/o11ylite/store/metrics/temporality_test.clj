;; ---------------------------------------------------------
;; o11ylite.store.metrics.temporality-test
;;
;; Unit tests for metric temporality normalization and interval start
;; timestamp derivation.
;; ---------------------------------------------------------

(ns o11ylite.store.metrics.temporality-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [o11ylite.components.metric-temporality-normalizer :as normalizer]
    [o11ylite.store.metrics.series :as series]
    [o11ylite.store.metrics.temporality :as temporality])
  (:import
    [java.time Instant]))

;; ---------------------------------------------------------
;; Helpers

(def ^:private source-end-key :o11ylite.metrics/source-end)
(def ^:private source-start-key :o11ylite.metrics/source-start)

(def ^:private sum-cumulative-meta
  {:metric_type :sum :temporality :cumulative :is_monotonic true})

(def ^:private sum-delta-meta
  {:metric_type :sum :temporality :delta :is_monotonic true})

(def ^:private histogram-cumulative-meta
  {:metric_type :histogram :temporality :cumulative})

(def ^:private histogram-delta-meta
  {:metric_type :histogram :temporality :delta})

(defn- new-normalizer
  []
  {:state (atom {})})

(defn- ts
  [s]
  (Instant/parse s))

(defn- cumulative-sum
  [metric-name value timestamp source-end]
  {:name metric-name
   :service "test-service"
   :timestamp timestamp
   :start_timestamp nil
   :value (double value)
   :meta.observed_time (Instant/now)
   :attr.host "h1"
   source-end-key source-end})

(defn- cumulative-histogram
  [metric-name bucket-counts timestamp source-end]
  {:name metric-name
   :service "test-service"
   :timestamp timestamp
   :start_timestamp nil
   :value 0.0
   :hist.counts bucket-counts
   :hist.count (reduce + bucket-counts)
   :hist.sum (double (reduce + bucket-counts))
   :meta.observed_time (Instant/now)
   :attr.host "h1"
   source-end-key source-end})

(defn- normalize!
  "Normalize one data point and commit cumulative state like a successful
   persist would."
  [norm dp meta]
  (let [{:keys [normalized cumulative-to-commit]}
        (temporality/normalize-temporality norm [dp] {(:name dp) meta})]
    (normalizer/commit-batch! norm cumulative-to-commit)
    normalized))

(defn- with-source-start
  [dp source-start]
  (assoc dp source-start-key source-start))

;; ---------------------------------------------------------
;; Tests

(deftest cumulative-sum-interval-start-test
  (testing "cumulative sum derives start_timestamp from previous persisted source end"
    (let [norm (new-normalizer)
          t1 (ts "2027-01-01T10:02:00Z")
          t2 (ts "2027-01-01T10:03:00Z")
          first-result (normalize! norm
                                   (cumulative-sum "requests.total" 250 t1 t1)
                                   sum-cumulative-meta)
          second-result (normalize! norm
                                    (cumulative-sum "requests.total" 330 t2 t2)
                                    sum-cumulative-meta)
          normalized (first second-result)
          state (get @(:state norm) (series/series-key (cumulative-sum "requests.total" 330 t2 t2)))]
      (is (empty? first-result) "first cumulative observation establishes baseline only")
      (is (= 1 (count second-result)))
      (is (= 80.0 (:value normalized)))
      (is (= t2 (:timestamp normalized)))
      (is (= t1 (:start_timestamp normalized)))
      (is (not (contains? normalized source-end-key)))
      (is (= t2 (:source-timestamp state)))
      (is (instance? Instant (:last-seen state)))
      (is (not= t2 (:last-seen state)) "last-seen remains processing time"))))

(deftest delta-sum-and-histogram-interval-test
  (testing "native delta sum and histogram preserve their validated OTLP start"
    (let [norm (new-normalizer)
          t1 (ts "2027-01-01T10:02:00Z")
          t2 (ts "2027-01-01T10:03:00Z")
          sum-dp {:name "delta.sum"
                  :service "test-service"
                  :timestamp t2
                  :start_timestamp t1
                  :value 80.0}
          hist-dp {:name "delta.hist"
                   :service "test-service"
                   :timestamp t2
                   :start_timestamp t1
                   :value 0.0
                   :hist.counts [1 2 3]
                   :hist.count 6
                   :hist.sum 1.5}
          sum-result (first (normalize! norm sum-dp sum-delta-meta))
          hist-result (first (normalize! norm hist-dp histogram-delta-meta))]
      (is (= t1 (:start_timestamp sum-result)))
      (is (= t2 (:timestamp sum-result)))
      (is (= 80.0 (:value sum-result)))
      (is (= t1 (:start_timestamp hist-result)))
      (is (= t2 (:timestamp hist-result)))
      (is (= [1 2 3] (:hist.counts hist-result))))))

(deftest cumulative-histogram-interval-start-test
  (testing "cumulative histogram derives start_timestamp and preserves deltas"
    (let [norm (new-normalizer)
          t1 (ts "2027-01-01T10:02:00Z")
          t2 (ts "2027-01-01T10:03:00Z")
          _ (normalize! norm
                        (cumulative-histogram "http.duration" [10 20 30] t1 t1)
                        histogram-cumulative-meta)
          normalized (first (normalize! norm
                                        (cumulative-histogram "http.duration" [15 35 45] t2 t2)
                                        histogram-cumulative-meta))]
      (is (= t1 (:start_timestamp normalized)))
      (is (= t2 (:timestamp normalized)))
      (is (= [5 15 15] (:hist.counts normalized)))
      (is (= 35 (:hist.count normalized)))
      (is (= 35.0 (:hist.sum normalized))))))

(deftest cumulative-reset-interval-test
  (testing "reset rows have no start_timestamp and the next interval starts at reset end"
    (let [norm (new-normalizer)
          t1 (ts "2027-01-01T10:02:00Z")
          t2 (ts "2027-01-01T10:03:00Z")
          t3 (ts "2027-01-01T10:04:00Z")
          _ (normalize! norm (cumulative-sum "reset.sum" 1000 t1 t1) sum-cumulative-meta)
          reset-row (first (normalize! norm (cumulative-sum "reset.sum" 50 t2 t2) sum-cumulative-meta))
          next-row (first (normalize! norm (cumulative-sum "reset.sum" 80 t3 t3) sum-cumulative-meta))]
      (is (= 50.0 (:value reset-row)))
      (is (nil? (:start_timestamp reset-row)))
      (is (= 30.0 (:value next-row)))
      (is (= t2 (:start_timestamp next-row)))))

  (testing "histogram reset clears start_timestamp and next interval uses reset end"
    (let [norm (new-normalizer)
          t1 (ts "2027-01-01T10:02:00Z")
          t2 (ts "2027-01-01T10:03:00Z")
          t3 (ts "2027-01-01T10:04:00Z")
          _ (normalize! norm
                        (cumulative-histogram "reset.hist" [10 20 30] t1 t1)
                        histogram-cumulative-meta)
          reset-row (first (normalize! norm
                                       (cumulative-histogram "reset.hist" [2 3 4] t2 t2)
                                       histogram-cumulative-meta))
          next-row (first (normalize! norm
                                      (cumulative-histogram "reset.hist" [4 6 8] t3 t3)
                                      histogram-cumulative-meta))]
      (is (= [2 3 4] (:hist.counts reset-row)))
      (is (nil? (:start_timestamp reset-row)))
      (is (= [2 3 4] (:hist.counts next-row)))
      (is (= t2 (:start_timestamp next-row))))))

(deftest cumulative-source-restart-interval-test
  (testing "positive delta after a source restart does not stitch across the gap"
    (let [norm (new-normalizer)
          t1 (ts "2027-01-01T10:02:00Z")
          restart-start (ts "2027-01-01T10:02:30Z")
          t2 (ts "2027-01-01T10:03:00Z")
          t3 (ts "2027-01-01T10:04:00Z")
          _ (normalize! norm
                        (with-source-start
                          (cumulative-sum "restart.sum" 100 t1 t1)
                          (ts "2027-01-01T10:00:00Z"))
                        sum-cumulative-meta)
          restart-row (first (normalize! norm
                                         (with-source-start
                                           (cumulative-sum "restart.sum" 150 t2 t2)
                                           restart-start)
                                         sum-cumulative-meta))
          next-row (first (normalize! norm
                                      (with-source-start
                                        (cumulative-sum "restart.sum" 180 t3 t3)
                                        restart-start)
                                      sum-cumulative-meta))]
      (is (= 50.0 (:value restart-row)))
      (is (nil? (:start_timestamp restart-row)))
      (is (= 30.0 (:value next-row)))
      (is (= t2 (:start_timestamp next-row)))))

  (testing "histogram restart with all-positive bucket deltas keeps NULL start"
    (let [norm (new-normalizer)
          t1 (ts "2027-01-01T10:02:00Z")
          restart-start (ts "2027-01-01T10:02:30Z")
          t2 (ts "2027-01-01T10:03:00Z")
          t3 (ts "2027-01-01T10:04:00Z")
          _ (normalize! norm
                        (with-source-start
                          (cumulative-histogram "restart.hist" [10 20 30] t1 t1)
                          (ts "2027-01-01T10:00:00Z"))
                        histogram-cumulative-meta)
          restart-row (first (normalize! norm
                                         (with-source-start
                                           (cumulative-histogram "restart.hist" [20 30 40] t2 t2)
                                           restart-start)
                                         histogram-cumulative-meta))
          next-row (first (normalize! norm
                                      (with-source-start
                                        (cumulative-histogram "restart.hist" [30 40 50] t3 t3)
                                        restart-start)
                                      histogram-cumulative-meta))]
      (is (= [10 10 10] (:hist.counts restart-row)))
      (is (nil? (:start_timestamp restart-row)))
      (is (= [10 10 10] (:hist.counts next-row)))
      (is (= t2 (:start_timestamp next-row))))))

(deftest cumulative-timestamp-edge-cases-test
  (testing "equal and out-of-order timestamps do not fabricate an interval"
    (let [norm (new-normalizer)
          t1 (ts "2027-01-01T10:02:00Z")
          t2 (ts "2027-01-01T10:03:00Z")
          _ (normalize! norm (cumulative-sum "edge.sum" 100 t1 t1) sum-cumulative-meta)
          equal-row (first (normalize! norm (cumulative-sum "edge.sum" 110 t1 t1) sum-cumulative-meta))
          valid-row (first (normalize! norm (cumulative-sum "edge.sum" 120 t2 t2) sum-cumulative-meta))]
      (is (= 10.0 (:value equal-row)))
      (is (nil? (:start_timestamp equal-row)))
      (is (= 10.0 (:value valid-row)))
      (is (= t1 (:start_timestamp valid-row))))
    (let [norm (new-normalizer)
          t1 (ts "2027-01-01T10:03:00Z")
          t2 (ts "2027-01-01T10:02:00Z")
          _ (normalize! norm (cumulative-sum "ooo.sum" 100 t1 t1) sum-cumulative-meta)
          out-of-order (first (normalize! norm (cumulative-sum "ooo.sum" 150 t2 t2) sum-cumulative-meta))]
      (is (= 50.0 (:value out-of-order)))
      (is (nil? (:start_timestamp out-of-order)))))

  (testing "missing source end breaks interval until a valid end is persisted"
    (let [norm (new-normalizer)
          t1 (ts "2027-01-01T10:02:00Z")
          t2 (ts "2027-01-01T10:03:00Z")
          t3 (ts "2027-01-01T10:04:00Z")
          t4 (ts "2027-01-01T10:05:00Z")
          _ (normalize! norm (cumulative-sum "gap.sum" 100 t1 nil) sum-cumulative-meta)
          first-missing (first (normalize! norm (cumulative-sum "gap.sum" 150 t2 nil) sum-cumulative-meta))
          valid-after-missing (first (normalize! norm (cumulative-sum "gap.sum" 200 t3 t3) sum-cumulative-meta))
          next-valid (first (normalize! norm (cumulative-sum "gap.sum" 260 t4 t4) sum-cumulative-meta))]
      (is (nil? (:start_timestamp first-missing)))
      (is (nil? (:start_timestamp valid-after-missing)))
      (is (= t3 (:start_timestamp next-valid)))
      (is (= 60.0 (:value next-valid))))))

(deftest gauge-and-unspecified-start-timestamp-test
  (testing "gauge, unspecified temporality, and cumulative non-monotonic gauges keep NULL start"
    (let [norm (new-normalizer)
          t1 (ts "2027-01-01T10:02:00Z")
          t2 (ts "2027-01-01T10:03:00Z")
          gauge-dp {:name "cpu"
                    :service "test-service"
                    :timestamp t2
                    :start_timestamp t1
                    :value 42.0
                    :attr.host "h1"}
          gauge-result (first (normalize! norm gauge-dp {:metric_type :gauge}))
          unspecified-dp {:name "unknown.temporality"
                          :service "test-service"
                          :timestamp t2
                          :start_timestamp t1
                          :value 0.0
                          :hist.counts [1 0]
                          :hist.count 1
                          :hist.sum 1.0}
          unspecified-result (first (normalize! norm unspecified-dp
                                                {:metric_type :histogram
                                                 :temporality :unspecified}))
          updown-dp {:name "updown"
                     :service "test-service"
                     :timestamp t2
                     :start_timestamp nil
                     :value 75.0
                     :meta.observed_time t2
                     :attr.host "h1"
                     source-end-key t2}
          updown-result (first (normalize! norm updown-dp {:metric_type :gauge}))]
      (is (= 42.0 (:value gauge-result)))
      (is (= t2 (:timestamp gauge-result)))
      (is (nil? (:start_timestamp gauge-result)))
      (is (nil? (:start_timestamp unspecified-result)))
      (is (= 75.0 (:value updown-result)))
      (is (nil? (:start_timestamp updown-result)))
      (is (not (contains? updown-result source-end-key))))))

;; ---------------------------------------------------------
;; Rich Comment
(comment
  (require '[clojure.test :refer [run-tests]])
  (run-tests 'o11ylite.store.metrics.temporality-test)
  #_())
