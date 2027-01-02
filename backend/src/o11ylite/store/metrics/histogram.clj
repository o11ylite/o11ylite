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
;; Boundary Normalization

(def raw-boundaries-key
  "Internal data-point key carrying the histogram's original explicit
   boundaries from OTLP parsing until ingest chooses the stored layout."
  ::raw-boundaries)

(defn normalize-boundaries
  "Normalize explicit histogram boundaries by dropping a leading zero edge.

   OTel semantic-convention histograms often include 0 as their first explicit
   boundary while SDKs such as the OTel Java agent omit it. Both describe the
   same buckets for non-negative measurements. Boundaries are stored and
   compared in this canonical form."
  [boundaries]
  (let [b (mapv double (or boundaries []))]
    (if (and (> (count b) 1) (zero? (first b)))
      (subvec b 1)
      b)))

(defn boundaries-equivalent?
  "Whether two explicit boundary vectors describe the same buckets modulo a
   leading zero boundary and numeric representation."
  [a b]
  (and (some? a)
       (some? b)
       (= (normalize-boundaries a) (normalize-boundaries b))))

(defn convert-counts
  "Convert bucket counts from `source-boundaries` layout to
   `target-boundaries` layout.

   When the layouts are identical, counts are preserved exactly, including a
   non-zero first bucket in a legacy leading-zero layout. When only a leading
   zero differs, removing it merges the first two buckets, and adding it
   prepends a zero-count first bucket (valid for non-negative measurements).
   Incompatible layouts or malformed counts are returned unchanged."
  [source-boundaries counts target-boundaries]
  (let [source (mapv double (or source-boundaries []))
        target (mapv double (or target-boundaries []))
        counts (vec counts)
        valid-counts? (= (count counts) (inc (count source)))]
    (cond
      (= source target) counts

      (and valid-counts?
           (> (count source) 1)
           (zero? (first source))
           (= (normalize-boundaries source) (normalize-boundaries target)))
      (assoc (subvec counts 1) 0 (+ (nth counts 0) (nth counts 1)))

      (and valid-counts?
           (not= (normalize-boundaries source) (normalize-boundaries target)))
      counts

      (and valid-counts?
           (> (count target) 1)
           (zero? (first target))
           (= (normalize-boundaries source) (normalize-boundaries target)))
      (into [0] counts)

      :else counts)))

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
;; Bucket Rebucketing

(defn rebucket-counts
  "Rebucket explicit histogram counts from `source-boundaries` onto
   `target-boundaries`. Both boundary vectors must be sorted ascending and
   `counts` must have one entry per source bucket (including the open-ended
   bucket). Finite source buckets are distributed uniformly across overlapping
   target buckets; the open-ended final source bucket maps to the final target
   bucket. Returns nil for invalid inputs."
  [source-boundaries counts target-boundaries]
  (let [source-b (mapv double source-boundaries)
        target-b (mapv double target-boundaries)
        counts (when counts (mapv double counts))
        n (count source-b)
        m (count target-b)]
    (when (and (seq source-b)
               (seq target-b)
               counts
               (= (count counts) (inc n)))
      (if (= source-b target-b)
        counts
        (let [target-counts (double-array (inc m))
              target-intervals (mapv (fn [j]
                                       (let [upper (nth target-b j)
                                             lower (if (zero? j)
                                                     (if (pos? upper) 0.0 upper)
                                                     (nth target-b (dec j)))]
                                         [lower upper]))
                                     (range m))]
          (dotimes [i n]
            (let [c (nth counts i)
                  upper (nth source-b i)
                  lower (if (zero? i)
                          (if (pos? upper) 0.0 upper)
                          (nth source-b (dec i)))
                  width (- upper lower)]
              (when (not= 0.0 c)
                (if (pos? width)
                  (let [remaining
                        (reduce
                          (fn [rem [j [t-lower t-upper]]]
                            (let [overlap (- (min upper t-upper)
                                             (max lower t-lower))]
                              (if (pos? overlap)
                                (let [share (* c (/ overlap width))]
                                  (aset target-counts j
                                        (+ (aget target-counts j) share))
                                  (- rem share))
                                rem)))
                          c
                          (map-indexed vector target-intervals))
                        boundary-idx (first (keep-indexed
                                              (fn [j b] (when (== b upper) j))
                                              target-b))]
                    (when (> (Math/abs (double remaining)) 1e-9)
                      (if boundary-idx
                        (aset target-counts boundary-idx
                              (+ (aget target-counts boundary-idx) remaining))
                        (aset target-counts m
                              (+ (aget target-counts m) remaining)))))
                  (if-let [boundary-idx (first (keep-indexed
                                                 (fn [j b] (when (== b upper) j))
                                                 target-b))]
                    (aset target-counts boundary-idx
                          (+ (aget target-counts boundary-idx) c))
                    (aset target-counts m (+ (aget target-counts m) c)))))))
          (let [c (nth counts n)]
            (when (not= 0.0 c)
              (aset target-counts m (+ (aget target-counts m) c))))
          (vec target-counts))))))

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

  (rebucket-counts [10 20 30] [4 8 4 4] [10 15 20 30])
  ;; => [4.0 4.0 4.0 4.0 4.0]

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
