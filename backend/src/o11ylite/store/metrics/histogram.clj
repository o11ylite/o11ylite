;; ---------------------------------------------------------
;; o11ylite.store.metrics.histogram
;;
;; Pure helpers for computing quantiles from explicit-bucket histograms.
;; Stored histogram rows contain bucket counts, while explicit boundaries
;; live in metric metadata. Quantile queries merge bucket counts across
;; rows sharing a time bucket and label set before interpolating.
;; ---------------------------------------------------------

(ns o11ylite.store.metrics.histogram)

;; ---------------------------------------------------------
;; Bucket Merging

(defn merge-bucket-counts
  "Merge histogram bucket count sequences element-wise.

   `boundaries` are the metric's explicit bucket upper bounds; each valid
   counts vector has (inc (count boundaries)) entries. Nil counts and
   mismatched lengths are ignored. Returns a vector of summed counts, or nil
   when no valid counts vectors remain."
  [boundaries counts-seq]
  (let [expected-count (inc (count boundaries))
        valid-counts (keep (fn [counts]
                             (when counts
                               (let [counts (vec counts)]
                                 (when (= expected-count (count counts))
                                   counts))))
                           counts-seq)]
    (when (seq valid-counts)
      (vec (apply map + valid-counts)))))

;; ---------------------------------------------------------
;; Quantile Interpolation

(defn quantile
  "Compute a linearly interpolated quantile from explicit histogram buckets.

   `boundaries` are the explicit upper bounds and `counts` has one more entry
   than boundaries (the final entry is the +Inf bucket). `q` is in [0, 1].

   Returns nil when the quantile is undefined: q out of range, no boundaries,
   mismatched counts length, or zero total observations.

   Bucket i covers (boundaries[i-1], boundaries[i]], with the first bucket's
   lower bound treated as 0 when its upper bound is positive. Values in the
   open-ended final bucket are reported at the highest boundary."
  [boundaries counts q]
  (let [boundaries (mapv double boundaries)
        counts (mapv double counts)]
    (when (and (number? q)
               (<= 0.0 q 1.0)
               (seq boundaries)
               (= (count counts) (inc (count boundaries))))
      (let [total (reduce + 0.0 counts)]
        (when (pos? total)
          (let [target (* q total)
                cumulatives (reductions + counts)
                idx (first (keep-indexed
                             (fn [i cumulative]
                               (when (and (pos? (nth counts i))
                                          (>= cumulative target))
                                 i))
                             cumulatives))]
            (when (some? idx)
              (if (= idx (count boundaries))
                (peek boundaries)
                (let [upper (nth boundaries idx)
                      lower (if (zero? idx)
                              (if (pos? upper) 0.0 upper)
                              (nth boundaries (dec idx)))]
                  (if (or (<= upper lower)
                          (not (pos? (nth counts idx))))
                    upper
                    (let [cum-before (reduce + 0.0 (take idx counts))
                          count-in-bucket (nth counts idx)
                          fraction (/ (- target cum-before) count-in-bucket)
                          value (+ lower (* (- upper lower) fraction))]
                      (max lower (min upper value)))))))))))))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (merge-bucket-counts [10 20 30] [[1 2 3 4] [3 4 5 6]])
  ;; => [4 6 8 10]

  (quantile [10 20 30] [4 8 4 4] 0.5)
  ;; => 17.5

  (quantile [10 20 30] [4 8 4 4] 0.9)
  ;; => 30.0

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
