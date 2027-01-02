;; ---------------------------------------------------------
;; o11ylite.store.ducklake
;;
;; DuckLake-specific maintenance functions.
;; ---------------------------------------------------------

(ns o11ylite.store.ducklake
  (:require
    [clojure.string :as str]
    [com.brunobonacci.mulog :as mulog]
    [next.jdbc :as jdbc]
    [o11ylite.kv :as kv]
    [o11ylite.util.sql :as sql]
    [steffan-westcott.clj-otel.api.trace.span :as span])
  (:import
    [java.time Instant]))

;; ---------------------------------------------------------
;; Writer coordination
;;
;; All writes against a DuckLake table must be serialized through that table's
;; writer pool (size 1). Per-table operations (e.g. DELETE FROM events) use
;; just the matching writer. Catalog-wide operations (compaction, checkpoint,
;; snapshot cleanup, inlined-data flush) touch both tables and must block
;; both writers for the duration of the call.
;;
;; Always acquire the events writer first, then the metrics writer, to avoid
;; lock-order deadlocks. with-both-writers enforces this convention.

(defmacro ^:private with-both-writers
  "Bind `conn-sym` to a JDBC connection on the events writer and run `body`
   while also holding the metrics writer's connection. The events connection
   is the one used for the actual SQL — DuckLake catalog ops are
   namespace-scoped to o11ylite so either writer's connection will see the
   same catalog state."
  [[conn-sym events-writer metrics-writer] & body]
  `(with-open [~conn-sym (jdbc/get-connection ~events-writer)
               _mw# (jdbc/get-connection ~metrics-writer)]
     ~@body))

;; ---------------------------------------------------------
;; Public API

(defn flush-inlined-data!
  "Flush all inlined data in DuckLake to Parquet files.

   DuckLake stores small writes directly in the metadata catalog (data inlining).
   This function flushes that inlined data to Parquet files in the data path.

   Catalog-wide operation: holds both writer pools so concurrent INSERTs into
   either table can't conflict with the flush.

   See: https://ducklake.select/docs/stable/duckdb/advanced_features/data_inlining"
  [writer-events writer-metrics]
  (span/with-span! [::flush-inlined-data]
    (with-both-writers [conn writer-events writer-metrics]
      (jdbc/with-transaction [tx conn]
        (jdbc/execute! tx ["CALL ducklake_flush_inlined_data('o11ylite')"])))))

(defn- -set-target-file-size!
  "Set the DuckLake target_file_size for the next merge operation."
  [tx target-size]
  (jdbc/execute! tx [(format "CALL ducklake_set_option('o11ylite', 'target_file_size', '%s')" target-size)]))

(defn- -build-merge-sql
  "Build the ducklake_merge_adjacent_files SQL with optional parameters."
  [{:keys [max-compacted-files min-file-size max-file-size newer-than]}]
  (let [params (cond-> []
                 max-compacted-files (conj (format "max_compacted_files => %d" max-compacted-files))
                 min-file-size       (conj (format "min_file_size => %d" min-file-size))
                 max-file-size       (conj (format "max_file_size => %d" max-file-size))
                 newer-than          (conj (format "newer_than => TIMESTAMPTZ '%s'" newer-than)))]
    (if (seq params)
      (format "CALL ducklake_merge_adjacent_files('o11ylite', %s)" (str/join ", " params))
      "CALL ducklake_merge_adjacent_files('o11ylite')")))

(defn- -merge-once!
  "Run a single merge call. Returns a map of :files-created and :files-processed.
   Runs on the events writer connection while also holding the metrics writer
   to serialize against all ingest writers."
  [writer-events writer-metrics opts]
  (let [sql (-build-merge-sql opts)
        rows (with-both-writers [conn writer-events writer-metrics]
               (jdbc/with-transaction [tx conn]
                 (jdbc/execute! tx [sql])))]
    {:files-created (count rows)
     :files-processed (reduce + 0 (map :files_processed rows))}))

(defn- -merge-loop!
  "Repeatedly merge in bounded batches until a batch produces fewer output
   files than max-compacted-files, meaning the backlog is drained."
  [writer-events writer-metrics {:keys [max-compacted-files] :as opts}]
  (loop [total-created 0 total-processed 0]
    (let [{:keys [files-created files-processed]} (-merge-once! writer-events writer-metrics opts)]
      (if (< files-created max-compacted-files)
        {:files-created   (+ total-created files-created)
         :files-processed (+ total-processed files-processed)}
        (recur (+ total-created files-created)
               (+ total-processed files-processed))))))

(defn merge-adjacent-files!
  "Merge small Parquet files into larger ones for better query performance.

   Two modes depending on whether :max-compacted-files is provided:

   - Without :max-compacted-files — runs a single unbounded merge call.
     DuckLake merges all eligible files in one pass. Use for the small tier
     where file count is bounded by ingestion rate × compaction interval.

   - With :max-compacted-files — loops in bounded batches until the backlog
     is drained. Use for medium/large tiers where output file count is
     inherently bounded.

   Catalog-wide operation: holds both writer pools.

   Options:
     :target-file-size    - target output size, e.g. \"5MB\" (required)
     :max-compacted-files - max output files per batch (optional)
     :min-file-size       - exclude files smaller than this (bytes, optional)
     :max-file-size       - exclude files at or larger than this (bytes, optional)
     :newer-than          - only consider files created at or after this
                            Instant (optional)

   See: https://ducklake.select/docs/stable/duckdb/maintenance/merge_adjacent_files"
  [writer-events writer-metrics {:keys [max-compacted-files target-file-size tier-name newer-than] :as opts}]
  (span/with-span! [::merge-adjacent-files {:o11ylite.ducklake.compaction.max_compacted_files (:max-compacted-files opts)
                                            :o11ylite.ducklake.compaction.target_file_size    (:target-file-size opts)
                                            :o11ylite.ducklake.compaction.min_file_size       (:min-file-size opts)
                                            :o11ylite.ducklake.compaction.max_file_size       (:max-file-size opts)
                                            :o11ylite.ducklake.compaction.newer_than          (some-> newer-than str)}]
    ;; Set target file size before merging (catalog-level setting). Run on
    ;; the events writer with both held — set_option mutates ducklake_metadata.
    (with-both-writers [conn writer-events writer-metrics]
      (jdbc/with-transaction [tx conn]
        (-set-target-file-size! tx target-file-size)))
    (let [{:keys [files-created files-processed]} (if max-compacted-files
                                                    (-merge-loop! writer-events writer-metrics opts)
                                                    (-merge-once! writer-events writer-metrics opts))]
      (when tier-name
        (span/add-span-data! {:attributes {:o11ylite.ducklake.compaction.tier_name       (name tier-name)
                                           :o11ylite.ducklake.compaction.files_created   files-created
                                           :o11ylite.ducklake.compaction.files_processed files-processed}}))
      {:files-created files-created :files-processed files-processed})))

;; ---------------------------------------------------------
;; Tiered Compaction
;;
;; ## Why tiers?
;;
;; Streaming ingestion produces many tiny parquet files (one per flush per
;; table). DuckLake's ducklake_merge_adjacent_files merges them, but its
;; memory cost is proportional to the number of files it scans — not the
;; amount of data it outputs. Tested with 333K files totaling 2.5 GB, a
;; single merge call consumed 30 GB of RAM because DuckLake loads all
;; matching file metadata into memory at bind time.
;;
;; Tiered compaction keeps the file count low at every level:
;;   Small:  files < 1MB      → ~5MB targets   (runs every 5 min)
;;   Medium: files 1-10MB     → ~32MB targets   (runs every 15 min)
;;   Large:  files 10-128MB   → ~256MB targets  (runs every 60 min)
;;
;; ## Why the small tier is unbounded (no max_compacted_files, no loop)
;;
;; The small tier must drain all new files every run. If it falls behind,
;; files accumulate and the catalog scan becomes the bottleneck — the exact
;; death spiral we hit in production. A single unbounded call lets DuckLake
;; plan one pass over all eligible files. At steady state, the file count
;; per run is bounded by (ingestion rate × compaction interval), typically
;; a few hundred files — well within DuckLake's capacity.
;;
;; ## Why medium/large tiers loop with max_compacted_files
;;
;; These tiers operate on the output of previous tiers, so the file
;; count is inherently small. max_compacted_files bounds the merge/write
;; memory per call (it does not help with the catalog scan — see above),
;; and the loop drains any remaining backlog.
;;
;; ## Sequential execution
;;
;; target_file_size is a catalog-level setting (persisted in
;; ducklake_metadata), so tiers must run sequentially to avoid races.
;; Per-tier cadence is tracked in the KV store so it survives restarts.
;;
;; ## max_file_size < target_file_size
;;
;; Every tier sets max_file_size below its target so that output files
;; from one call are excluded from subsequent calls.
;;
;; ## Bounding tier scans
;;
;; Each tier passes newer_than = now - <lookback>. Small uses 6h; medium and
;; large use 25h (one partition day plus an hour of margin).
;;
;; Medium and large need a full partition window so chunks produced earlier in
;; the day can still merge into target-size files before the partition closes.
;;
;; Small needs a longer window than its 5m cadence would suggest. A small-tier
;; output inherits its oldest input's begin_snapshot, so the window also caps
;; how long that output can keep accumulating: once the snapshot ages out, the
;; output can never merge again. At 1h, a low-volume partition can strand
;; sub-1MB outputs below medium's min_file_size forever. Six hours gives it six
;; times as long to reach 1MB. It is still bounded; if 6h is not enough for a
;; very low-volume partition, lower medium's min_file_size or accept that the
;; file is small anyway.
;;
;; The windows are deliberately finite. newer_than compares against a file's
;; begin_snapshot, and DuckLake reuses old snapshot ids when it creates files:
;; a merge output inherits its oldest input's snapshot. So a file outside the
;; window is not a candidate, even if it was written recently. That is an
;; accepted trade-off for a time-series store: the window bounds work and
;; intentionally stops compacting old data. Data inlining is disabled (see
;; core_config.clj); if it is enabled, the small window must cover the
;; inlining flush delay because flushed files carry their original insert
;; snapshot.

(def compaction-tiers
  "Tiered compaction definitions, run sequentially from smallest to largest.
   :interval-key maps to an app-config setting (minutes).
   :loop? true means the tier uses max-compacted-files and loops until drained.
   :newer-than-lookback-minutes bounds the tier's scan to files whose
   begin_snapshot is within that many minutes of now.
   See: https://ducklake.select/docs/stable/duckdb/maintenance/merge_adjacent_files"
  [{:tier-name     :small
    :interval-key  :compaction-small-interval-minutes
    :target-file-size "5MB"
    :max-file-size    1048576
    :loop?            false
    :newer-than-lookback-minutes 360}
   {:tier-name     :medium
    :interval-key  :compaction-medium-interval-minutes
    :target-file-size "32MB"
    :min-file-size    1048576
    :max-file-size    10485760
    :loop?            true
    :newer-than-lookback-minutes 1500}
   {:tier-name     :large
    :interval-key  :compaction-large-interval-minutes
    :target-file-size "256MB"
    :min-file-size    10485760
    :max-file-size    134217728       ; 128MB — below target to avoid re-merging outputs
    :loop?            true
    :newer-than-lookback-minutes 1500}])

(defn tier-kv-key
  "KV store key for a tier's last-run timestamp."
  [tier-name]
  (str "compaction-last-run:" (name tier-name)))

(defn- -tier-due?
  "Check if a tier's interval has elapsed since its last run."
  [sqlite tier-name interval-ms]
  (let [last-run (kv/get-value sqlite (tier-kv-key tier-name))]
    (or (nil? last-run)
        (>= (- (inst-ms (Instant/now)) (inst-ms last-run))
            interval-ms))))

(defn- -record-tier-run!
  "Record the current time as a tier's last-run timestamp."
  [sqlite tier-name]
  (kv/set-value! sqlite (tier-kv-key tier-name) (Instant/now)))

(defn- -tier-merge-opts
  "Build merge options for a tier. Looping tiers include max-compacted-files;
   non-looping tiers omit it for a single unbounded call. A non-nil
   newer-than adds the time filter."
  [{:keys [target-file-size min-file-size max-file-size loop? tier-name]} max-compacted-files newer-than]
  (cond-> {:target-file-size target-file-size
           :min-file-size    min-file-size
           :max-file-size    max-file-size
           :tier-name        tier-name}
    loop?      (assoc :max-compacted-files max-compacted-files)
    newer-than (assoc :newer-than newer-than)))

(defn run-tiered-compaction!
  "Run due compaction tiers sequentially.

   The small tier runs a single unbounded merge (no max_compacted_files) to
   compact all new small files in one pass. Every tier bounds its scan with
   newer_than = now - lookback; see compaction-tiers for the per-tier window.
   Medium and large tiers use max_compacted_files and loop until their
   backlogs are drained.

   Each tier checks whether its interval has elapsed (via KV store) and
   skips if not due. Tiers run sequentially because target_file_size is a
   catalog-level setting that must not be mutated concurrently.

   tier-intervals is a map of interval-key to interval in minutes,
   e.g. {:compaction-small-interval-minutes 5, ...}"
  [writer-events writer-metrics sqlite max-compacted-files tier-intervals]
  (span/with-span! [::run-tiered-compaction {:o11ylite.ducklake.compaction.max_compacted_files max-compacted-files}]
    (doseq [{:keys [tier-name interval-key newer-than-lookback-minutes] :as tier} compaction-tiers]
      (let [interval-ms (* (get tier-intervals interval-key 60) 60000)
            newer-than  (when newer-than-lookback-minutes
                          (.minusMillis (Instant/now) (* newer-than-lookback-minutes 60000)))]
        (when (-tier-due? sqlite tier-name interval-ms)
          (merge-adjacent-files! writer-events writer-metrics
                                 (-tier-merge-opts tier max-compacted-files newer-than))
          (-record-tier-run! sqlite tier-name))))))

;; ---------------------------------------------------------
;; Failure collection

(defmacro ^:private -attempt-all!
  "Evaluate each label/form pair in order. If any form throws, throw one
   ex-info covering every failure, with the first exception as its cause and
   the rest suppressed. Every form runs regardless of earlier failures."
  [summary & clauses]
  (when (odd? (count clauses))
    (throw (IllegalArgumentException. "-attempt-all! expects label/form pairs")))
  `(let [failures#
         (vec
           (remove nil?
                   [~@(for [[label form] (partition 2 clauses)
                            :let [error (gensym "error")]]
                        `(try
                           ~form
                           nil
                           (catch Exception ~error
                             [~label ~error])))]))]
     (when (seq failures#)
       (let [[_# first-error#] (first failures#)
             failure#
             (ex-info (str ~summary ": "
                           (str/join "; " (map (fn [[label# error#]]
                                                 (str (name label#) ": "
                                                      (.getMessage ^Throwable error#)))
                                               failures#)))
                      {}
                      first-error#)]
         (doseq [[_# error#] (rest failures#)]
           (.addSuppressed ^Throwable failure# error#))
         (throw failure#)))))

(defn- -delete-table-older-than!
  "Delete rows from `table` whose `timestamp` column is older than
   retention-days. The threshold is cast to `ts-type` to match the
   column's type.

   `writer-ds` must be the matching table's writer pool, so the DELETE
   serializes with concurrent INSERTs going through the same pool. This
   eliminates the DuckLake table-level conflict that previously surfaced
   as 'cannot rollback - no transaction is active'."
  [writer-ds table retention-days ts-type]
  (jdbc/with-transaction [tx writer-ds]
    (jdbc/execute! tx [(format "DELETE FROM o11ylite.%s WHERE timestamp < ((NOW() - INTERVAL '%d days')::TIMESTAMP)::%s"
                               table retention-days ts-type)])))

(defn delete-old-data!
  "Delete events and metrics older than retention-days.

   Each table is deleted on its own writer pool. The events DELETE serializes
   with the event-batcher; the metrics DELETE serializes with the
   metric-batcher. Cross-table writes can run in parallel because DuckLake
   conflict-checks per table.

   Both tables are attempted even if one fails, so a corrupt events file
   cannot stop metrics retention. Failures are combined and thrown so the
   caller (the scheduler job wrapper) reports them."
  [writer-events writer-metrics retention-days]
  (span/with-span! [::delete-old-data {:o11ylite.ducklake.retention_days retention-days}]
    ;; NOW() is TIMESTAMP WITH TIME ZONE; cast to each column's type.
    (-attempt-all! "Retention DELETE failed"
                   :events (-delete-table-older-than!
                             writer-events "events" retention-days "TIMESTAMP_NS")
                   :metrics (-delete-table-older-than!
                              writer-metrics "metrics" retention-days "TIMESTAMP"))
    true))

(defn- -delete-services-from-table!
  "Delete rows for `service-names` from `table` via its writer pool."
  [writer-ds table service-names]
  (let [stmt (str "DELETE FROM o11ylite." table " WHERE \"service\" IN ("
                  (sql/in-placeholders (count service-names)) ")")]
    (jdbc/with-transaction [tx writer-ds]
      (jdbc/execute! tx (into [stmt] service-names)))))

(defn delete-services-data!
  "Delete all events and metrics rows belonging to `service-names`.

   Each table DELETE runs on its own writer pool so it serializes with
   concurrent INSERTs from the corresponding batcher."
  [writer-events writer-metrics service-names]
  (span/with-span!
    [::delete-services-data {:o11ylite.ducklake.service_count (count service-names)
                             :o11ylite.ducklake.service_names (vec service-names)}]
    (when (seq service-names)
      (-delete-services-from-table! writer-events "events" service-names)
      (-delete-services-from-table! writer-metrics "metrics" service-names))
    true))

(defn run-checkpoint!
  "Run DuckLake maintenance operations for comprehensive cleanup.

   Executes the key maintenance operations with aggressive 1-day cleanup
   since observability data is append-only and time travel has minimal value.

   Operations performed:
   - Expire old snapshots (1-day threshold)
   - Rewrite data files with deletions to reclaim storage
   - Clean up old/orphaned files (1-day threshold)

   Catalog-wide operation: holds both writer pools across the four steps.

   Note: Does not call ducklake_flush_inlined_data or ducklake_merge_adjacent_files
   since those already run via their own scheduled jobs.

   Note: DuckLake documents a CHECKPOINT command that runs all maintenance
   operations, but it's not available in the DuckDB extension API. We call
   individual ducklake_* functions instead.

   See: https://ducklake.select/docs/stable/duckdb/maintenance/checkpoint"
  [writer-events writer-metrics]
  (span/with-span! [::run-checkpoint]
    (with-both-writers [conn writer-events writer-metrics]
      ;; Each operation runs in its own transaction to avoid DuckLake scanning issues
      (jdbc/with-transaction [tx conn]
        (jdbc/execute! tx ["CALL ducklake_expire_snapshots('o11ylite', older_than := NOW() - INTERVAL '1 day')"]))
      (jdbc/with-transaction [tx conn]
        (jdbc/execute! tx ["CALL ducklake_rewrite_data_files('o11ylite')"]))
      (jdbc/with-transaction [tx conn]
        (jdbc/execute! tx ["CALL ducklake_cleanup_old_files('o11ylite', older_than := NOW() - INTERVAL '1 day')"]))
      (jdbc/with-transaction [tx conn]
        (jdbc/execute! tx ["CALL ducklake_delete_orphaned_files('o11ylite')"])))))

(defn run-daily-maintenance!
  "Run retention DELETE and checkpoint maintenance, attempting both even if
   one fails so a retention error cannot skip catalog cleanup. Failures are
   combined in the thrown exception with both steps included."
  [writer-events writer-metrics retention-days]
  (-attempt-all! "Daily maintenance failed"
                 :retention (delete-old-data! writer-events writer-metrics retention-days)
                 :checkpoint (run-checkpoint! writer-events writer-metrics)))

(defn run-snapshot-cleanup!
  "Expire old snapshots and remove superseded files on a shorter cadence
   than daily maintenance. Keeps the DuckLake catalog lean between daily
   runs, preventing unbounded metadata growth.

   Catalog-wide operation: holds both writer pools."
  [writer-events writer-metrics]
  (span/with-span! [::run-snapshot-cleanup]
    (with-both-writers [conn writer-events writer-metrics]
      (jdbc/with-transaction [tx conn]
        (jdbc/execute! tx ["CALL ducklake_expire_snapshots('o11ylite', older_than := NOW() - INTERVAL '1 hour')"]))
      (jdbc/with-transaction [tx conn]
        (jdbc/execute! tx ["CALL ducklake_cleanup_old_files('o11ylite', older_than := NOW() - INTERVAL '1 hour')"]))
      (jdbc/with-transaction [tx conn]
        (jdbc/execute! tx ["CALL ducklake_delete_orphaned_files('o11ylite')"])))))

;; ---------------------------------------------------------
;; Rich Comment
(comment
  ;; Requires dev system running via (user/go)
  (require '[integrant.repl.state :refer [system]])
  (def we (:db/duckdb-writer-events system))
  (def wm (:db/duckdb-writer-metrics system))
  (def sqlite (:db/sqlite system))

  ;; Flush inlined data to Parquet files (catalog-wide)
  (flush-inlined-data! we wm)

  ;; Run tiered compaction (skips tiers not yet due)
  (run-tiered-compaction! we wm sqlite 10
                          {:compaction-small-interval-minutes 5
                           :compaction-medium-interval-minutes 15
                           :compaction-large-interval-minutes 60})

  ;; Single unbounded merge (small tier style — no loop, no max_compacted_files)
  (merge-adjacent-files! we wm {:target-file-size "5MB"
                                :max-file-size 1048576})

  ;; Bounded looping merge (medium/large tier style)
  (merge-adjacent-files! we wm {:max-compacted-files 10
                                :target-file-size "32MB"
                                :min-file-size 1048576
                                :max-file-size 10485760})

  ;; Delete old data (retention) — each table on its own writer
  (delete-old-data! we wm 30)

  ;; Run checkpoint (comprehensive maintenance)
  (run-checkpoint! we wm)

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
