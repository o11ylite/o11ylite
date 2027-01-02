;; ---------------------------------------------------------
;; o11ylite.store.metrics.ingest
;;
;; Metrics ingestion: validation and storage for time-series metrics.
;;
;; Flow:
;;   gRPC/HTTP handler
;;       │
;;       v
;;   ingest-metrics! (hot path)
;;       1. Canonicalize histogram metadata and select new histogram layout
;;       2. Partition metadata: valid vs immutable-field-conflicts
;;       3. Reject metric-wide and per-point histogram boundary conflicts
;;       4. Deduplicate accepted data points (keep latest timestamp)
;;       5. Normalize histogram counts and temporality
;;       6. Extract field names and submit to batcher
;;       │
;;       v
;;   batcher accumulates {:data-points [...] :fields #{...} :metadata {...}}
;;       │
;;       v (periodic flush)
;;   persist-batch! (cold path)
;;       1. Schema evolution - ALTER TABLE ADD COLUMN for new attr.* fields
;;       2. UPSERT metadata to SQLite (only changed entries)
;;       3. Insert via staged Appender bulk load into DuckDB
;;       4. Update normalizer state (commit-batch!)
;;
;; Immutable metadata fields (rejected if changed):
;;   - unit, metric_type, temporality
;; Histogram boundaries are validated per data point against the stored
;; boundaries (or incoming metadata for a new metric); incompatible points
;; are rejected individually.
;;
;; Mutable metadata fields (updated on change):
;;   - description, attributes
;; ---------------------------------------------------------

(ns o11ylite.store.metrics.ingest
  (:require
    [clojure.set :as set]
    [clojure.string :as str]
    [com.brunobonacci.mulog :as mulog]
    [o11ylite.components.blocked-fields :as blocked-fields]
    [o11ylite.components.metric-temporality-normalizer :as normalizer]
    [o11ylite.store.batcher :as batcher]
    [o11ylite.store.metrics.dedupe :as dedupe]
    [o11ylite.store.metrics.histogram :as histogram]
    [o11ylite.store.ingest-util :as ingest-util]
    [o11ylite.store.metrics.metadata :as metadata]
    [o11ylite.store.metrics.temporality :as temporality]
    [o11ylite.store.schema :as schema]
    [steffan-westcott.clj-otel.api.trace.span :as span])
  (:import
    [java.time Instant LocalDateTime ZoneOffset]))

;; ---------------------------------------------------------
;; Private Helpers - Column Types

(def ^:private core-column-types
  "DuckDB types for core metric columns. Dynamic attr.* columns are all VARCHAR."
  {:name "VARCHAR"
   :service "VARCHAR"
   :timestamp "TIMESTAMP"
   :value "DOUBLE"
   :hist.counts "BIGINT[]"
   :hist.count "BIGINT"
   :hist.sum "DOUBLE"
   :hist.min "DOUBLE"
   :hist.max "DOUBLE"
   :scope.name "VARCHAR"
   :scope.version "VARCHAR"
   :meta.observed_time "TIMESTAMP"})

;; ---------------------------------------------------------
;; Private Helpers - Field Extraction

(defn- -extract-fields
  "Extract all field names from data points.
   Returns a set of keywords."
  [data-points]
  (->> data-points
       (mapcat keys)
       (map keyword)
       set))

(defn- -attr-fields
  "Filter to only attr.* fields."
  [fields]
  (into #{} (filter #(.startsWith (name %) "attr.")) fields))

(defn- -strip-blocked-attrs
  "Remove blocked attr.* keys from each data point.
   blocked-kws is a pre-computed set of keyword keys (e.g. #{:attr.bad.field})."
  [data-points blocked-kws]
  (if (empty? blocked-kws)
    data-points
    (mapv (fn [dp] (apply dissoc dp blocked-kws)) data-points)))

;; ---------------------------------------------------------
;; Private Helpers - Metadata

(defn- -immutable-fields-conflict?
  "Check if incoming metadata has immutable field conflicts with existing metric.
   Immutable fields: unit, metric_type, temporality. Histogram boundaries are
   validated per point against stored metadata instead.
   Returns error message string if conflict, nil if OK (new metric or no conflict)."
  [existing incoming]
  (when existing
    (let [conflicts (cond-> []
                      (and (:unit existing) (:unit incoming)
                           (not= (:unit existing) (:unit incoming)))
                      (conj (format "unit: %s → %s" (:unit existing) (:unit incoming)))

                      (and (:metric_type existing) (:metric_type incoming)
                           (not= (:metric_type existing) (:metric_type incoming)))
                      (conj (format "metric_type: %s → %s" (name (:metric_type existing)) (name (:metric_type incoming))))

                      (and (:temporality existing) (:temporality incoming)
                           (not= (:temporality existing) (:temporality incoming)))
                      (conj (format "temporality: %s → %s" (name (:temporality existing)) (name (:temporality incoming)))))]
      (when (seq conflicts)
        (str/join ", " conflicts)))))

(defn- -normalize-histogram-metadata
  "Canonicalize histogram boundaries in incoming metadata by dropping a
   leading zero edge."
  [metrics-metadata]
  (reduce-kv
    (fn [acc metric-name meta-entry]
      (if-let [boundaries (:hist_boundaries meta-entry)]
        (assoc acc metric-name
               (assoc meta-entry :hist_boundaries
                      (histogram/normalize-boundaries boundaries)))
        (assoc acc metric-name meta-entry)))
    {}
    metrics-metadata))

(defn- -histogram-point-structurally-valid?
  [dp]
  (when-let [boundaries (get dp histogram/raw-boundaries-key)]
    (let [counts (:hist.counts dp)]
      (and (some? counts)
           (histogram/strictly-increasing? boundaries)
           (or (and (empty? counts) (empty? boundaries))
               (= (count counts) (inc (count boundaries))))))))

(defn- -select-incoming-histogram-layouts
  "For new metrics, choose the registered histogram layout from the first
   structurally valid data point. Incoming metadata may come from a malformed
   point or same-name entry, so it cannot be trusted as the validation target
   until a structurally valid point establishes the layout."
  [data-points metrics-metadata existing-metadata]
  (let [points-by-metric (group-by :name data-points)]
    (reduce-kv
      (fn [acc metric-name meta-entry]
        (if (and (nil? (get existing-metadata metric-name))
                 (= :histogram (:metric_type meta-entry)))
          (if-let [dp (first (filter -histogram-point-structurally-valid?
                                     (get points-by-metric metric-name)))]
            (let [selected-raw (get dp histogram/raw-boundaries-key)
                  normalized (histogram/normalize-boundaries selected-raw)]
              (-> acc
                  (assoc-in [:metrics-metadata metric-name :hist_boundaries] normalized)
                  (assoc-in [:layout-updates metric-name] normalized)))
            acc)
          acc))
      {:metrics-metadata metrics-metadata
       :layout-updates {}}
      metrics-metadata)))

(defn- -normalize-histogram-counts
  "Normalize accepted histogram points to the canonical boundary layout before
   temporality normalization, so normalizer state and stored rows always use
   the same layout. Retains original leading-zero counts as a reset-detection
   hint for cumulative histograms and drops the source-boundaries marker."
  [data-points metrics-metadata]
  (mapv (fn [dp]
          (let [metric-name (:name dp)
                source-b (or (get dp histogram/raw-boundaries-key)
                             (get-in metrics-metadata [metric-name :hist_boundaries]))
                counts (:hist.counts dp)
                leading-zero? (and source-b
                                   (> (count source-b) 1)
                                   (zero? (first source-b)))
                cumulative? (= :cumulative
                               (get-in metrics-metadata [metric-name :temporality]))]
            (cond-> (dissoc dp histogram/raw-boundaries-key)
              (and counts source-b)
              (assoc :hist.counts (histogram/normalize-counts source-b counts))

              (and cumulative? leading-zero? counts source-b
                   (= (count counts) (inc (count source-b))))
              (assoc histogram/leading-zero-counts-key (vec counts)))))
        data-points))

(defn- -categorize-metadata
  "Categorize metrics-metadata into changed (new or mutable updates) and invalid (immutable field conflicts).
   Returns {:changed-metadata {...} :invalid-metrics #{...} :errors [...]
            :existing-metadata {...}}."
  [sqlite metrics-metadata]
  (reduce-kv
    (fn [acc metric-name meta-entry]
      (let [existing (metadata/get-metric sqlite metric-name)
            acc (assoc-in acc [:existing-metadata metric-name] existing)
            conflict (or (:o11ylite.metric_metadata.conflict meta-entry)
                         (-immutable-fields-conflict? existing meta-entry))]
        (if-let [conflict conflict]
          ;; Immutable field conflict - mark metric as invalid
          (-> acc
              (update :invalid-metrics conj metric-name)
              (update :errors conj (format "'%s': %s" metric-name conflict)))
          ;; Check if metadata actually changed (for new metrics or mutable field changes)
          (if (or (nil? existing)
                  (not= (:description meta-entry) (:description existing))
                  (not= (:attributes meta-entry) (:attributes existing)))
            (update acc :changed-metadata assoc metric-name meta-entry)
            acc))))
    {:changed-metadata {} :invalid-metrics #{} :errors [] :existing-metadata {}}
    metrics-metadata))

(def ^:private max-error-details 20)

(def ^:private max-error-message-chars 2048)

(def ^:private max-diagnostic-metric-names 20)

(def ^:private max-diagnostic-metric-name-chars 256)

(def ^:private max-diagnostic-message-chars 512)

(def ^:private max-boundary-preview-count 16)

(defn- -truncate-text
  [text max-chars]
  (if (<= (count text) max-chars)
    text
    (let [suffix " ... (truncated)"]
      (str (subs text 0 (max 0 (- max-chars (count suffix)))) suffix))))

(defn- -boundary-preview
  [boundaries]
  (let [boundaries (or boundaries [])
        total (count boundaries)
        shown (vec (take max-boundary-preview-count boundaries))]
    (if (<= total max-boundary-preview-count)
      (pr-str shown)
      (str (pr-str shown) " ... (" total " boundaries)"))))

(defn- -histogram-point-problem
  [dp metrics-metadata existing-metadata]
  (when-let [counts (:hist.counts dp)]
    (let [metric-name (:name dp)
          point-b (get dp histogram/raw-boundaries-key)
          target-b (or (get-in existing-metadata [metric-name :hist_boundaries])
                       (get-in metrics-metadata [metric-name :hist_boundaries]))
          source-b (or point-b target-b)]
      (cond
        (and point-b (not (histogram/strictly-increasing? point-b)))
        {:type :invalid-boundaries
         :metric-name metric-name
         :boundaries point-b}

        (and source-b
             (not (and (empty? counts) (empty? source-b)))
             (not= (count counts) (inc (count source-b))))
        {:type :malformed-counts
         :metric-name metric-name
         :boundaries source-b
         :counts-count (count counts)}

        (and point-b target-b
             (not= (histogram/normalize-boundaries point-b) target-b))
        {:type :incompatible-boundaries
         :metric-name metric-name
         :point-boundaries point-b
         :target-boundaries target-b}))))

(defn- -problem->diagnostic
  [{:keys [type metric-name boundaries counts-count point-boundaries target-boundaries]}]
  (case type
    :invalid-boundaries
    (let [preview (-boundary-preview boundaries)]
      {:key [metric-name :invalid-boundaries preview]
       :message (format "'%s': explicit boundaries must be strictly increasing: %s"
                        metric-name preview)})

    :malformed-counts
    (let [preview (-boundary-preview boundaries)]
      {:key [metric-name :bucket-counts preview counts-count]
       :message (format "'%s': data point has %d bucket counts for %d explicit boundaries"
                        metric-name counts-count (count boundaries))})

    :incompatible-boundaries
    (let [point-preview (-boundary-preview (histogram/normalize-boundaries point-boundaries))
          target-preview (-boundary-preview target-boundaries)]
      {:key [metric-name point-preview target-preview]
       :message (format "'%s': data point boundaries %s incompatible with metric boundaries %s"
                        metric-name point-preview target-preview)})))

(defn- -reject-invalid-metrics
  "Reject points belonging to metrics with metric-wide immutable conflicts
   before deduplication so every incoming point is counted."
  [data-points invalid-metrics]
  (reduce
    (fn [acc dp]
      (if (contains? invalid-metrics (:name dp))
        (update acc :rejected conj dp)
        (update acc :valid conj dp)))
    {:valid [] :rejected []}
    data-points))

(defn- -reject-incompatible-points
  "Reject histogram points whose own boundaries conflict with their metric's
   stored/incoming boundaries. Returns {:valid [...] :rejected [...]
   :errors [...] :extra-omitted N}. Only the first max-error-details distinct
   diagnostics are collected; remaining conflicts are counted as omitted."
  [data-points metrics-metadata existing-metadata]
  (let [{:keys [valid rejected errors extra-omitted]}
        (reduce
          (fn [acc dp]
            (if-let [problem (-histogram-point-problem dp metrics-metadata existing-metadata)]
              (let [acc (update acc :rejected conj dp)]
                (if (< (count (:errors acc)) max-error-details)
                  (let [{:keys [key message]} (-problem->diagnostic problem)]
                    (if (contains? (:conflict-keys acc) key)
                      acc
                      (-> acc
                          (update :conflict-keys conj key)
                          (update :errors conj message))))
                  (update acc :extra-omitted inc)))
              (update acc :valid conj dp)))
          {:valid [] :rejected [] :errors [] :conflict-keys #{} :extra-omitted 0}
          data-points)
        rejected (vec rejected)]
    {:valid valid
     :rejected rejected
     :errors errors
     :extra-omitted extra-omitted}))

(defn- -rejection-feedback
  "Build bounded partial-success diagnostics and emit the rejection log/span
   event. Returns {:rejected-count N :error-message ...}."
  [rejected-points invalid-metrics metadata-errors point-errors extra-omitted]
  (let [rejected-count (count rejected-points)
        all-metric-names (vec (distinct (concat (map :name rejected-points)
                                                invalid-metrics)))
        shown-metric-names (->> all-metric-names
                                (take max-diagnostic-metric-names)
                                (mapv #(-truncate-text (str %) max-diagnostic-metric-name-chars)))
        omitted-metric-names (- (count all-metric-names)
                                (count shown-metric-names))
        invalid-metric-names (cond-> shown-metric-names
                               (pos? omitted-metric-names)
                               (conj (format "... and %d more metric(s)"
                                             omitted-metric-names)))
        unique-errors (vec (distinct (concat metadata-errors point-errors)))
        shown-errors (->> unique-errors
                          (take max-error-details)
                          (mapv #(-truncate-text % max-diagnostic-message-chars)))
        omitted (+ extra-omitted (- (count unique-errors) (count shown-errors)))
        reported-errors (cond-> shown-errors
                          (pos? omitted)
                          (conj (format "... and %d more conflict(s)" omitted)))
        conflict? (or (seq invalid-metric-names) (seq unique-errors))]
    (if conflict?
      (do
        (span/add-span-data!
          {:attributes {:o11ylite.ingest.rejected_count rejected-count
                        :o11ylite.ingest.metric_names invalid-metric-names
                        :o11ylite.ingest.errors reported-errors}})
        (mulog/log ::data-points-rejected
                   :o11ylite.ingest.rejected_count rejected-count
                   :o11ylite.ingest.metric_names invalid-metric-names
                   :o11ylite.ingest.errors reported-errors)
        {:rejected-count rejected-count
         :error-message (-truncate-text
                          (format "Rejected %d data points due to immutable field conflicts or incompatible histogram boundaries: %s"
                                  rejected-count (str/join "; " reported-errors))
                          max-error-message-chars)})
      {:rejected-count 0 :error-message nil})))

(defn- -attr-fields-of
  [data-points]
  (into #{}
        (comp (mapcat keys)
              (filter #(and (keyword? %)
                            (.startsWith (name %) "attr."))))
        data-points))

(defn- -filter-changed-metadata
  "Drop metadata for metrics whose points were all rejected, and derive
   attribute names from accepted points when only part of a metric's points
   were rejected.

   For partial rejection the existing stored description is preserved because
   the incoming description may have come from the rejected same-name metric
   entry (metadata merge is last-write-wins)."
  [changed-metadata all-data-points accepted-data-points existing-metadata]
  (let [total-counts (frequencies (map :name all-data-points))
        accepted-by-metric (group-by :name accepted-data-points)]
    (reduce-kv
      (fn [acc metric-name meta-entry]
        (let [ambiguous-description?
              (:o11ylite.metric_metadata.ambiguous_description meta-entry)
              meta-entry (dissoc meta-entry
                                 :o11ylite.metric_metadata.ambiguous_description)]
          (if-not (contains? total-counts metric-name)
            (assoc acc metric-name meta-entry)
            (if-let [accepted (seq (get accepted-by-metric metric-name))]
              (if (< (count accepted) (get total-counts metric-name))
                (let [existing (get existing-metadata metric-name)]
                  (assoc acc metric-name
                         (cond-> (assoc meta-entry :attributes (-attr-fields-of accepted))
                           (contains? existing :description)
                           (assoc :description (:description existing))

                           (and (nil? existing) ambiguous-description?)
                           (dissoc :description))))
                (assoc acc metric-name meta-entry))
              acc))))
      {}
      changed-metadata)))

;; ---------------------------------------------------------
;; Private Helpers - Value Coercion

(defn- -coerce-value
  "Coerce a value for JDBC insertion.
   - Keywords are converted to strings
   - Instants are converted to LocalDateTime at UTC
   - Vectors (for hist.counts) are converted to native long[] arrays
   - Other values pass through unchanged"
  [v]
  (cond
    (keyword? v) (name v)
    (instance? Instant v) (LocalDateTime/ofInstant v ZoneOffset/UTC)
    (vector? v) (long-array v)
    :else v))

(defn- -data-point->row
  "Convert data point to a row vector for insert-multi!.
   Values are ordered by columns, missing keys become nil."
  [dp columns]
  (mapv (fn [k] (-coerce-value (get dp k))) columns))

(defn- -data-points->rows
  "Convert data points to row vectors for insert-multi!."
  [data-points columns]
  (into [] (map #(-data-point->row % columns)) data-points))

;; ---------------------------------------------------------
;; Public API

(defn ingest-metrics!
  "Ingest metrics into the observability store (hot path).

   Called by gRPC handlers to submit metrics. Performs CPU-bound work
   (deduplication, metadata validation, blocked-field stripping, temporality
   normalization, field extraction) then submits to batcher. Blocks until
   the batch is flushed by persist-batch!.

   Design rationale - CPU vs IO split:
     The batcher exists to batch IO operations (one flush per second).
     CPU work (validation, filtering) happens here in the hot path because:
     - Multiple virtual threads can do CPU work concurrently while waiting
     - Keeps persist-batch! focused on pure IO operations
     - Validation errors can be returned to client (they're waiting on flush)
     - TTL-cached lookups are effectively IO-free after first call per second

   Arguments:
     metric-batcher   - The metric batcher component
     blocked-fields   - Blocked-fields cache component (atom deref, no I/O)
     sqlite           - SQLite datasource (for cached metadata lookups)
     norm             - Temporality normalizer component (for cumulative→delta)
     data-points      - Collection of data point maps (with attr.* keys)
     metrics-metadata - Map of metric-name -> {:description :unit :metric_type :attributes :hist_boundaries}

   Returns:
     {:success true/false
      :rejected-count N
      :error-message \"...\" or nil}"
  [metric-batcher blocked-fields sqlite norm data-points metrics-metadata]
  (let [;; Step 0: Read blocked metric fields as keywords (cached, no I/O, no conversion)
        blocked-set (blocked-fields/get-blocked-metric-fields-kw blocked-fields)
        ;; Canonicalize histogram boundaries (leading zero edge)
        metrics-metadata (-normalize-histogram-metadata metrics-metadata)
        ;; Step 1: Categorize metadata into changed vs immutable-field-conflicts
        {:keys [changed-metadata invalid-metrics existing-metadata]
         metadata-errors :errors}
        (-categorize-metadata sqlite metrics-metadata)
        ;; For new histogram metrics, a malformed point or same-name entry
        ;; must not determine the layout that validates its valid siblings.
        {:keys [metrics-metadata layout-updates]}
        (-select-incoming-histogram-layouts data-points metrics-metadata existing-metadata)
        changed-metadata (reduce-kv
                           (fn [m metric-name boundaries]
                             (if (contains? m metric-name)
                               (assoc-in m [metric-name :hist_boundaries] boundaries)
                               m))
                           changed-metadata
                           layout-updates)
        ;; Step 2: Reject metric-wide conflicts before deduplicating remaining series
        {:keys [valid rejected]} (-reject-invalid-metrics data-points invalid-metrics)
        metric-rejected rejected
        metric-valid valid
        ;; Step 3: Validate per-point boundaries before series deduplication
        {:keys [valid rejected errors extra-omitted]}
        (-reject-incompatible-points metric-valid metrics-metadata existing-metadata)
        boundary-valid valid
        all-rejected (into metric-rejected rejected)
        {:keys [rejected-count error-message]}
        (-rejection-feedback all-rejected invalid-metrics metadata-errors errors extra-omitted)
        ;; Rejected points must not create or mutate metric metadata.
        changed-metadata (-filter-changed-metadata changed-metadata metric-valid boundary-valid existing-metadata)
        ;; Step 4: Deduplicate accepted series (sums/histograms keep latest timestamp)
        deduped (dedupe/dedupe-by-series boundary-valid metrics-metadata)
        ;; Canonicalize histogram bucket counts before temporality so cumulative
        ;; state and stored rows share one layout.
        valid (-normalize-histogram-counts deduped metrics-metadata)
        ;; Step 4: Normalize temporality (cumulative → delta, with reset detection)
        {:keys [normalized cumulative-to-commit]} (temporality/normalize-temporality norm valid metrics-metadata)
        normalized (mapv #(dissoc % histogram/leading-zero-counts-key) normalized)
        ;; Step 5: Strip blocked attr.* fields from data points.
        ;; Done before -extract-fields so blocked attrs are excluded from
        ;; the fields set too (no need to filter fields separately).
        normalized (-strip-blocked-attrs normalized blocked-set)
        ;; Step 6: Extract fields from (already stripped) data points
        fields (-extract-fields normalized)
        ;; Step 7: Send to batcher if we have data to persist or cumulative state to track
        success (if (or (seq normalized) (seq cumulative-to-commit))
                  (batcher/->batcher! metric-batcher {:data-points normalized
                                                      :fields fields
                                                      :metadata changed-metadata
                                                      :cumulative-to-commit cumulative-to-commit})
                  true)]
    {:success success
     :rejected-count rejected-count
     :error-message error-message}))

(defn persist-batch!
  "Persist a batch of metrics to storage (cold path).

   Called by the metric batcher during flush. Performs IO-bound work:
     1. Schema diff - DESCRIBE TABLE to find new attr.* columns needed
     2. Schema evolution - ALTER TABLE ADD COLUMN for new attr.* fields
     3. Metadata upsert - UPSERT metric metadata to SQLite
     4. Staged insert - temp table + DuckDB Appender + INSERT FROM SELECT
     5. Update normalizer state - commit cumulative values for next delta calc

   Blocked-field filtering is NOT done here. The hot path (ingest-metrics!)
   strips blocked attr.* keys from data points before they reach the batcher,
   so they never appear in the fields set.

   Arguments:
     duckdb               - DuckDB datasource (must be the metrics single-writer pool;
                            DESCRIBE, ALTER, and INSERT run through it)
     sqlite               - SQLite datasource
     norm                 - Temporality normalizer component
     data-points          - Collection of data point maps to persist
     fields               - Set of field names in this batch
     metrics-metadata     - Map of metric-name -> {:description :unit :metric_type :attributes}
     cumulative-to-commit - Cumulative data points with original values (for normalizer)

   Returns:
     true on success

   Throws:
     Exception on failure (batcher will catch and notify callers)."
  [duckdb sqlite norm data-points fields metrics-metadata cumulative-to-commit]
  (span/with-span!
    [::persist-batch {:o11ylite.ingest.data_point_count (count data-points)
                      :o11ylite.ingest.field_count (count fields)
                      :o11ylite.ingest.metadata_count (count metrics-metadata)}]
    ;; Step 1: Schema evolution - add new attr.* columns if needed.
    (let [existing-columns (schema/fetch-metrics-field-names duckdb)
          batch-attr-fields (-attr-fields fields)
          new-attr-fields (set/difference batch-attr-fields existing-columns)]
      (when (seq new-attr-fields)
        (schema/add-metrics-fields! duckdb new-attr-fields)))

    ;; Step 2: UPSERT metadata to SQLite
    (when (seq metrics-metadata)
      (metadata/upsert-metrics! sqlite metrics-metadata))

    ;; Step 3: Insert via staged Appender bulk load
    (when (seq data-points)
      (let [columns (vec fields)
            rows (-data-points->rows data-points columns)]
        (ingest-util/insert-staged! duckdb
                                    {:target-table "o11ylite.metrics"
                                     :columns columns
                                     :column-type-fn (fn [col] (get core-column-types col "VARCHAR"))
                                     :rows rows})))

    ;; Step 4: Update normalizer state AFTER successful persistence
    ;; Commit all cumulative data points (original values) for next delta calculation
    (when (seq cumulative-to-commit)
      (normalizer/commit-batch! norm cumulative-to-commit))

    true))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  ;; Example data point (from metric-proto/parse-metrics-request)
  ;; Note: includes attr.* keys that become VARCHAR columns
  {:name "cpu.utilization"
   :service "my-service"
   :timestamp #inst "2024-01-15T10:30:00Z"
   :value 42.5
   :scope.name "system-metrics"
   :scope.version "1.0.0"
   :meta.observed_time #inst "2024-01-15T10:30:01Z"
   :attr.host.name "server-1"
   :attr.cpu.core "0"}

   ;; Example metadata (keyed by metric name)
  {"cpu.utilization"
   {:description "CPU utilization percentage"
    :unit "%"
    :metric_type :gauge
    :attributes #{"attr.host.name" "attr.cpu.core"}}}

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
