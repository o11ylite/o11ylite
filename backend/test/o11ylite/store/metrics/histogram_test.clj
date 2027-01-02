;; ---------------------------------------------------------
;; o11ylite.store.metrics.histogram-test
;;
;; Unit tests for histogram bucket merging and quantile interpolation.
;; ---------------------------------------------------------

(ns o11ylite.store.metrics.histogram-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [o11ylite.store.metrics.histogram :as histogram]
    [o11ylite.store.metrics.histogram-query :as histogram-query]))

;; ---------------------------------------------------------
;; Boundary Normalization

(deftest normalize-boundaries-test
  (testing "drops a leading zero boundary"
    (is (= [0.005 0.01 0.1]
           (histogram/normalize-boundaries [0.0 0.005 0.01 0.1])))
    (is (= [0.005 0.01 0.1]
           (histogram/normalize-boundaries [0 0.005 0.01 0.1]))))

  (testing "leaves boundary lists without a leading zero unchanged"
    (is (= [0.005 0.01 0.1]
           (histogram/normalize-boundaries [0.005 0.01 0.1])))
    (is (= [1.0 2.0] (histogram/normalize-boundaries [1 2]))))

  (testing "keeps a single zero boundary because removing it leaves no bucket edge"
    (is (= [0.0] (histogram/normalize-boundaries [0.0])))
    (is (= [] (histogram/normalize-boundaries []))))

  (testing "nil boundaries normalize to an empty vector"
    (is (= [] (histogram/normalize-boundaries nil)))))

(deftest convert-counts-test
  (testing "identical leading-zero layouts preserve counts, including a non-zero first bucket"
    (is (= [2 3 4 1]
           (histogram/convert-counts [0 5 10] [2 3 4 1] [0 5 10]))))

  (testing "removing a leading zero merges the first two buckets"
    (is (= [5 4 1]
           (histogram/convert-counts [0 5 10] [2 3 4 1] [5 10])))
    (is (= [5 0 0 0]
           (histogram/convert-counts [0 0.005 0.01 0.025] [2 3 0 0 0] [0.005 0.01 0.025]))
        "counts are returned as a vector"))

  (testing "adding a leading zero prepends an empty first bucket"
    (is (= [0 5 4 1]
           (histogram/convert-counts [5 10] [5 4 1] [0 5 10])))
    (is (= [0 1 2 3]
           (histogram/convert-counts [0.005 0.01] [1 2 3] [0 0.005 0.01]))))

  (testing "identical canonical layouts preserve counts"
    (is (= [246 0 0 0]
           (histogram/convert-counts [0.005 0.01 0.025] [246 0 0 0] [0.005 0.01 0.025]))))

  (testing "incompatible layouts and mismatched counts are left alone"
    (is (= [1 2 3]
           (histogram/convert-counts [0 0.005 0.01] [1 2 3] [0 0.01 0.02])))
    (is (= [1 2 3]
           (histogram/convert-counts [0 0.005 0.01] [1 2 3] [0.005 0.01])))))

(deftest boundaries-equivalent-test
  (testing "leading zero does not make boundaries conflict"
    (is (histogram/boundaries-equivalent?
          [0.0 0.005 0.01 2.5 5.0 10.0]
          [0.005 0.01 2.5 5.0 10.0]))
    (is (histogram/boundaries-equivalent?
          [0.005 0.01 2.5 5.0 10.0]
          [0 0.005 0.01 2.5 5.0 10.0])))

  (testing "different bucket sets still conflict"
    (is (not (histogram/boundaries-equivalent?
               [0.005 0.01 0.1]
               [0.005 0.02 0.1])))
    (is (not (histogram/boundaries-equivalent?
               [0.005 0.01]
               [0.005 0.01 0.1]))))

  (testing "nil boundaries are not equivalent"
    (is (not (histogram/boundaries-equivalent? nil [0.005])))
    (is (not (histogram/boundaries-equivalent? [0.005] nil)))))

;; ---------------------------------------------------------
;; Merge Bucket Counts

(deftest merge-bucket-counts-test
  (testing "merges counts element-wise across series"
    (is (= [4 6 8 10]
           (histogram/merge-bucket-counts
             [10 20 30]
             [[1 2 3 4] [3 4 5 6]]))))

  (testing "ignores nil and mismatched count arrays"
    (is (= [5 5 5 5]
           (histogram/merge-bucket-counts
             [10 20 30]
             [nil [5 5 5 5] [1 2 3]]))))

  (testing "returns nil when no valid counts remain"
    (is (nil? (histogram/merge-bucket-counts [10 20] nil)))
    (is (nil? (histogram/merge-bucket-counts [10 20] [[1 2]])))))

(deftest rebucket-counts-test
  (testing "identical boundaries preserve counts exactly"
    (is (= [4.0 8.0 4.0 4.0]
           (histogram/rebucket-counts [10 20 30] [4 8 4 4] [10 20 30]))))

  (testing "finer target boundaries split finite buckets uniformly"
    (is (= [4.0 4.0 4.0 4.0 4.0]
           (histogram/rebucket-counts
             [10 20 30] [4 8 4 4] [10 15 20 30]))))

  (testing "zero boundary and open-ended bucket handling"
    (is (= [0.0 5.0 5.0 0.0 0.0]
           (histogram/rebucket-counts
             [0 10 20] [0 10 0 0] [0 5 10 20]))))

  (testing "invalid inputs return nil"
    (is (nil? (histogram/rebucket-counts [10 20] [1 2] [10 20])))
    (is (nil? (histogram/rebucket-counts [] [1] [10])))
    (is (nil? (histogram/rebucket-counts [10] [1 2] [])))))

;; ---------------------------------------------------------
;; Quantile Interpolation

(deftest quantile-linear-interpolation-test
  (testing "interpolates within the target bucket"
    ;; total=20, p50 target=10 falls in bucket (10, 20] with 8 observations
    (is (= 17.5 (histogram/quantile [10 20 30] [4 8 4 4] 0.5))))

  (testing "first bucket starts at 0 for positive bounds"
    (is (= 5.0 (histogram/quantile [10 20 30] [10 0 0 0] 0.5)))
    ;; OBI-style boundaries starting at 0
    (is (= 0.0025 (histogram/quantile [0 0.005] [0 29 0] 0.5))))

  (testing "first bucket with non-positive upper bound returns the bound"
    (is (= -5.0 (histogram/quantile [-5 5] [2 0 0] 0.5))))

  (testing "open-ended final bucket clamps to the highest boundary"
    (is (= 30.0 (histogram/quantile [10 20 30] [4 8 4 4] 0.99)))
    (is (= 20.0 (histogram/quantile [10 20] [0 0 4] 0.5))))

  (testing "quantile landing on a cumulative boundary returns the bucket upper bound"
    (is (= 10.0 (histogram/quantile [10 20 30] [5 5 0 0] 0.5))))

  (testing "undefined cases return nil"
    (is (nil? (histogram/quantile [10 20] [0 0 0] 0.5)))
    (is (nil? (histogram/quantile [] [10] 0.5)))
    (is (nil? (histogram/quantile [10 20] [1 2] 0.5)))
    (is (nil? (histogram/quantile [10 20] [1 1 1] 1.5)))
    (is (nil? (histogram/quantile [10 20] [1 1 1] -0.1)))))

;; ---------------------------------------------------------
;; Query Rows -> Quantiles

(deftest rows->quantiles-test
  (testing "computes quantiles from merged counts and drops hist_counts"
    (is (= [{:bucket 1000 :value 17.5}]
           (vec (histogram-query/rows->quantiles
                  [{:bucket 1000 :hist_counts [[4 0 0 0]
                                               [0 8 4 4]]}]
                  {:hist_boundaries [10 20 30]}
                  "p50")))))

  (testing "omits rows with zero observations or missing boundaries"
    (is (empty? (histogram-query/rows->quantiles
                  [{:bucket 1000 :hist_counts [[0 0 0 0]]}]
                  {:hist_boundaries [10 20 30]}
                  "p50")))
    (is (empty? (histogram-query/rows->quantiles
                  [{:bucket 1000 :hist_counts [[1 2 3 4]]}]
                  {}
                  "p50"))))

  (testing "percentile-agg? recognizes supported names"
    (is (histogram-query/percentile-agg? "p50"))
    (is (histogram-query/percentile-agg? "p99"))
    (is (not (histogram-query/percentile-agg? "avg")))))

(deftest rows->merged-counts-test
  (testing "merges valid stored hist.counts rows and ignores malformed ones"
    (is (= [4 6 8 10]
           (histogram-query/rows->merged-counts
             [{:hist_counts [[1 2 3 4]]}
              {:hist_counts [[3 4 5 6]]}
              {:hist_counts [[1 2]]}
              {:hist_counts nil}]
             [10 20 30])))
    (is (nil? (histogram-query/rows->merged-counts
                [{:hist_counts [[1 2]]}] [10 20 30])))))

(deftest quantiles-from-merged-counts-test
  (testing "computes all percentiles from one merged count vector"
    (is (= {:latency_p50 17.5
            :latency_p90 30.0
            :latency_p99 30.0}
           (histogram-query/quantiles-from-merged-counts
             {:hist_boundaries [10 20 30]}
             [4 8 4 4]))))

  (testing "returns nil values when boundaries or observations are missing"
    (is (= {:latency_p50 nil :latency_p90 nil :latency_p99 nil}
           (histogram-query/quantiles-from-merged-counts
             {:hist_boundaries [10 20 30]}
             [0 0 0 0])))))
