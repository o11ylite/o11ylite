;; ---------------------------------------------------------
;; o11ylite.store.ducklake-repair
;;
;; Startup repair for corrupt DuckLake data files.
;;
;; TEMPORARY WORKAROUND: DuckLake compaction writes Parquet files directly to
;; their final paths, so a crash can leave missing, zero-byte, or truncated
;; files registered in the catalog and break every scan (including retention
;; DELETE). The DuckLake bundled with DuckDB 2.0.1 has no official
;; ducklake_remove_data_files function yet, so before ATTACH we emulate a
;; whole-file drop directly in DuckLake 1.x catalog metadata. Replace this
;; namespace with the official function once the pinned DuckLake includes it
;; (upstream PR duckdb/ducklake#1927).
;; ---------------------------------------------------------

(ns o11ylite.store.ducklake-repair
  (:require
    [clojure.java.io :as io]
    [clojure.string :as str]
    [com.brunobonacci.mulog :as mulog]
    [next.jdbc :as jdbc]
    [next.jdbc.result-set :as rs]
    [o11ylite.util.telemetry :as telemetry])
  (:import
    [java.io File IOException]
    [java.nio.file Files LinkOption NoSuchFileException]
    [java.nio.file.attribute BasicFileAttributes]))

;; ---------------------------------------------------------
;; Catalog Queries

(def ^:private catalog-live-data-files-sql
  "SELECT f.data_file_id, f.table_id, f.path, f.path_is_relative,
          f.file_size_bytes, f.record_count,
          s.path AS schema_path, s.path_is_relative AS schema_path_is_relative,
          t.path AS table_path, t.path_is_relative AS table_path_is_relative,
          (SELECT value FROM ducklake_metadata
           WHERE key = 'data_path' AND scope IS NULL) AS data_path
   FROM ducklake_data_file AS f
   JOIN ducklake_table AS t
     ON t.table_id = f.table_id AND t.end_snapshot IS NULL
   JOIN ducklake_schema AS s
     ON s.schema_id = t.schema_id AND s.end_snapshot IS NULL
   WHERE f.end_snapshot IS NULL")

(defn- -catalog-table-names
  [conn]
  (->> (jdbc/execute! conn ["SELECT table_name FROM duckdb_tables()"]
                      {:builder-fn rs/as-unqualified-lower-maps})
       (map :table_name)
       set))

(defn- -catalog-metadata-version
  [conn]
  (some-> (jdbc/execute-one!
            conn
            ["SELECT value FROM ducklake_metadata WHERE key = 'version' AND scope IS NULL"]
            {:builder-fn rs/as-unqualified-lower-maps})
          :value))

;; ---------------------------------------------------------
;; Data File Paths

(defn- -join-path
  [base child]
  (let [base (or base "")
        child (or child "")]
    (cond
      (str/blank? base) child
      (str/ends-with? base "/") (str base child)
      :else (str base "/" child))))

(defn- -resolve-table-directory
  "Resolve the local directory of a catalog table. Returns nil for remote data
   paths, which this startup sweep does not inspect."
  ^String [row]
  (when-let [data-path (:data_path row)]
    (when-not (re-find #"^[a-zA-Z][a-zA-Z0-9+.-]*://" data-path)
      (let [schema-path (if (false? (:schema_path_is_relative row))
                          (:schema_path row)
                          (-join-path data-path (:schema_path row)))
            table-path  (if (false? (:table_path_is_relative row))
                          (:table_path row)
                          (-join-path schema-path (:table_path row)))]
        table-path))))

(defn- -resolve-data-file-path
  "Resolve a catalog data-file row to an absolute local path. Returns nil for
   remote data paths, which this startup sweep does not inspect."
  ^String [row]
  (when-let [table-path (-resolve-table-directory row)]
    (if (false? (:path_is_relative row))
      (:path row)
      (-join-path table-path (:path row)))))

;; ---------------------------------------------------------
;; Filesystem Checks

(defn- -data-directory-status
  "Check that the data directory exists and can be listed. A missing or
   inaccessible directory must skip the sweep rather than treat every file as
   deleted."
  [^String path]
  (try
    (let [p (.toPath (io/file path))]
      (if-not (Files/isDirectory p (make-array LinkOption 0))
        {:available? false :reason :missing}
        (with-open [_ (Files/newDirectoryStream p)]
          {:available? true})))
    (catch IOException e
      {:available? false :reason :inaccessible :error e})))

(defn- -read-file-attributes
  "Read basic attributes, distinguishing confirmed absence from I/O errors."
  [^String path]
  (try
    (let [attrs (Files/readAttributes (.toPath (io/file path))
                                      BasicFileAttributes
                                      (make-array LinkOption 0))]
      {:exists? true
       :regular-file? (.isRegularFile attrs)
       :size (.size attrs)})
    (catch NoSuchFileException _
      {:exists? false})
    (catch IOException e
      {:error e})))

(defn- -data-file-problem
  "Return {:problem ...} for a data file, or nil when it looks readable.

   :inaccessible means the filesystem could not be inspected and must abort
   the sweep; only a confirmed missing file or a readable zero-byte/truncated
   file is repairable."
  [row path]
  (let [{:keys [exists? regular-file? size error]} (-read-file-attributes path)
        stored-size (:file_size_bytes row)]
    (cond
      error {:problem :inaccessible :error error}
      (not exists?) {:problem :missing}
      (not regular-file?) {:problem :unreadable}
      (zero? size) {:problem :empty}
      (and (number? stored-size)
           (pos? stored-size)
           (< size stored-size)) {:problem :truncated}
      :else nil)))

(defn- -directories-to-check
  [rows]
  (distinct
    (concat
      (keep #(some-> (:data_path %) not-empty) rows)
      (keep #(some-> (:resolved_table_path %) not-empty) rows)
      (keep #(some-> (:resolved_path %) io/file .getParent str) rows))))

(defn- -unavailable-directory
  [rows]
  (some (fn [directory]
          (let [status (-data-directory-status directory)]
            (when-not (:available? status)
              (assoc status :data_path directory))))
        (-directories-to-check rows)))

;; ---------------------------------------------------------
;; Catalog Cleanup

(def ^:private file-metadata-tables
  ["ducklake_file_column_stats"
   "ducklake_file_partition_value"
   "ducklake_file_variant_stats"
   "ducklake_delete_file"
   "ducklake_files_scheduled_for_deletion"])

(defn- -inlined-row-count
  "Count stored inlined rows for a table across its inlined data tables."
  [tx tables table-id]
  (if (contains? tables "ducklake_inlined_data_tables")
    (->> (jdbc/execute! tx
                        ["SELECT table_name FROM ducklake_inlined_data_tables
                          WHERE table_id = ?"
                         table-id]
                        {:builder-fn rs/as-unqualified-lower-maps})
         (map :table_name)
         (filter #(contains? tables %))
         (map (fn [table-name]
                (let [quoted (str "\""
                                  (str/replace table-name "\"" "\"\"")
                                  "\"")]
                  (:c (jdbc/execute-one!
                        tx
                        [(str "SELECT COUNT(*) AS c FROM " quoted)]
                        {:builder-fn rs/as-unqualified-lower-maps})))))
         (reduce + 0))
    0))

(defn- -recompute-table-stats!
  "Recompute table stats from remaining live files and stored inlined rows.

   DuckLake's `ducklake_table_stats.record_count` is the gross
   total-ever-inserted count for live files; delete-file counts are subtracted
   at read time (see DuckLake's `ducklake_scan.cpp`), so active deletions on
   healthy files must stay in their delete-file metadata."
  [tx tables table-id]
  (when (contains? tables "ducklake_table_stats")
    (let [remaining (jdbc/execute-one!
                      tx
                      ["SELECT CAST(COALESCE(SUM(record_count), 0) AS BIGINT) AS record_count,
                               CAST(COALESCE(SUM(file_size_bytes), 0) AS BIGINT) AS file_size_bytes
                        FROM ducklake_data_file
                        WHERE table_id = ? AND end_snapshot IS NULL"
                       table-id]
                      {:builder-fn rs/as-unqualified-lower-maps})
          record-count (+ (or (:record_count remaining) 0)
                          (-inlined-row-count tx tables table-id))
          file-size (or (:file_size_bytes remaining) 0)]
      (jdbc/execute! tx
                     ["UPDATE ducklake_table_stats
                       SET record_count = CASE
                             WHEN record_count IS NULL THEN NULL
                             ELSE ?
                           END,
                           file_size_bytes = ?
                       WHERE table_id = ?"
                      record-count file-size table-id]))))

(defn- -drop-corrupt-file-registrations!
  [conn tables corrupt]
  (jdbc/with-transaction [tx conn]
    (doseq [{:keys [data_file_id table_id]} corrupt]
      (doseq [table file-metadata-tables]
        (when (contains? tables table)
          (jdbc/execute! tx [(str "DELETE FROM " table " WHERE data_file_id = ?")
                             data_file_id])))
      (when-let [inlined-delete-tables
                 (seq (filter #(str/starts-with? % (str "ducklake_inlined_delete_" table_id))
                              tables))]
        (doseq [table inlined-delete-tables]
          (jdbc/execute! tx [(str "DELETE FROM " table " WHERE file_id = ?")
                             data_file_id])))
      (jdbc/execute! tx ["DELETE FROM ducklake_data_file WHERE data_file_id = ?"
                         data_file_id]))
    (doseq [[table-id _] (group-by :table_id corrupt)]
      (when (contains? tables "ducklake_table_column_stats")
        (jdbc/execute! tx ["DELETE FROM ducklake_table_column_stats WHERE table_id = ?"
                           table-id]))
      (-recompute-table-stats! tx tables table-id)))
  nil)

;; ---------------------------------------------------------
;; Reporting and Quarantine

(defn- -log-sweep-skipped!
  [reason data-path path error]
  (if error
    (telemetry/report-error! ::corrupt-data-files-sweep-skipped error
                             :o11ylite.ducklake.reason (name reason)
                             :o11ylite.ducklake.data_path data-path
                             :o11ylite.ducklake.file path)
    (mulog/log ::corrupt-data-files-sweep-skipped
               :o11ylite.ducklake.reason (name reason)
               :o11ylite.ducklake.data_path data-path
               :o11ylite.ducklake.file path)))

(defn- -quarantine-file!
  [path problem]
  (if (= :missing problem)
    nil
    (let [quarantine-path (str path ".quarantined-" (System/currentTimeMillis))
          ^File source (io/file path)
          ^File target (io/file quarantine-path)]
      (try
        (if (.renameTo source target)
          quarantine-path
          (do
            (mulog/log ::data-file-quarantine-failed
                       :o11ylite.ducklake.file path
                       :o11ylite.ducklake.quarantine_path quarantine-path)
            nil))
        (catch Exception e
          (mulog/log ::data-file-quarantine-failed
                     :o11ylite.ducklake.file path
                     :o11ylite.ducklake.quarantine_path quarantine-path
                     :exception.type (-> e class .getName)
                     :exception.message (.getMessage e))
          nil)))))

;; ---------------------------------------------------------
;; Public API

(defn- -sweep-catalog!
  [conn tables rows]
  (if-let [bad-directory (-unavailable-directory rows)]
    (do
      (-log-sweep-skipped! (:reason bad-directory)
                           (:data_path bad-directory)
                           nil
                           (:error bad-directory))
      nil)
    (let [problems (->> rows
                        (keep (fn [row]
                                (when-let [{:keys [problem error]}
                                           (-data-file-problem row (:resolved_path row))]
                                  (assoc row :problem problem :error error))))
                        vec)
          inaccessible (first (filter #(= :inaccessible (:problem %)) problems))]
      (if inaccessible
        (do
          (-log-sweep-skipped! :inaccessible
                               (:resolved_path inaccessible)
                               (:resolved_path inaccessible)
                               (:error inaccessible))
          nil)
        (when (seq problems)
          (-drop-corrupt-file-registrations! conn tables problems)
          (let [repaired (mapv (fn [{:keys [resolved_path problem data_file_id table_id]}]
                                 {:path resolved_path
                                  :reason (name problem)
                                  :data_file_id data_file_id
                                  :table_id table_id
                                  :quarantined_path (-quarantine-file! resolved_path problem)})
                               problems)]
            (mulog/log ::corrupt-data-files-quarantined
                       :o11ylite.ducklake.corrupt_file_count (count repaired)
                       :o11ylite.ducklake.corrupt_files repaired)
            {:scanned (count rows)
             :repaired (count repaired)
             :files repaired}))))))

(defn repair-corrupt-data-files!
  "Drop catalog registrations for live data files that are missing, zero-byte,
   or shorter than their recorded size, and quarantine unreadable files.

   Meant to run once at startup before DuckLake is attached, while no writers
   are active. Only DuckLake 1.x metadata is touched; newer/unknown catalog
   formats are left alone. Any failure is logged and swallowed so a best-effort
   repair cannot prevent the service from starting.

   Returns a summary map {:scanned N :repaired M :files [...]}, or nil when
   there was nothing to inspect."
  [ducklake-file]
  (try
    (let [^File catalog-file (io/file ducklake-file)]
      (when (.isFile catalog-file)
        (with-open [conn (java.sql.DriverManager/getConnection
                           (str "jdbc:duckdb:" ducklake-file))]
          (let [tables  (-catalog-table-names conn)
                version (-catalog-metadata-version conn)]
            (when (and (contains? tables "ducklake_data_file")
                       (string? version)
                       (str/starts-with? version "1."))
              (let [rows (jdbc/execute! conn [catalog-live-data-files-sql]
                                        {:builder-fn rs/as-unqualified-lower-maps})
                    resolved-rows (->> rows
                                       (keep (fn [row]
                                               (when-let [path (-resolve-data-file-path row)]
                                                 (assoc row
                                                        :resolved_path path
                                                        :resolved_table_path (-resolve-table-directory row)))))
                                       vec)]
                (-sweep-catalog! conn tables resolved-rows)))))))
    (catch Exception e
      (telemetry/report-error! ::repair-corrupt-data-files-failed e
                               :o11ylite.ducklake.file ducklake-file)
      nil)))

;; ---------------------------------------------------------
;; Rich Comment
(comment
  ;; Startup repair runs automatically before DuckLake ATTACH. The entry point
  ;; expects a path to the DuckLake catalog database file.
  (repair-corrupt-data-files! "/tmp/o11ylite-data/o11ylite.ducklake")
  #_()) ; End of rich comment block
;; ---------------------------------------------------------
