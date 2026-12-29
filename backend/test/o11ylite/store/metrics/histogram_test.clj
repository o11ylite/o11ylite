;; ---------------------------------------------------------
;; o11ylite.store.metrics.histogram-test
;;
;; Unit tests for histogram bucket merging and quantile interpolation.
;; ---------------------------------------------------------

(ns o11ylite.store.metrics.histogram-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [o11ylite.store.metrics.histogram :as histogram]))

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
