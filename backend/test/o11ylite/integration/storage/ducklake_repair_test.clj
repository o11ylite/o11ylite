;; ---------------------------------------------------------
;; o11ylite.integration.storage.ducklake-repair-test
;;
;; Integration tests for startup catalog repair and retention failure handling.
;; ---------------------------------------------------------

(ns o11ylite.integration.storage.ducklake-repair-test
  (:require
    [clojure.java.io :as io]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [next.jdbc :as jdbc]
    [o11ylite.store.ducklake :as ducklake]
    [o11ylite.test-helpers :as h])
  (:import
    [java.io File FileOutputStream RandomAccessFile]
    [java.nio.file Files]
    [java.nio.file.attribute FileAttribute]
    [java.time Instant]))

;; ---------------------------------------------------------
;; Helpers

(defn- temp-data-path
  []
  (str (Files/createTempDirectory "o11ylite-repair-"
                                  (make-array FileAttribute 0))))

(defn- parquet-files
  [data-path]
  (let [root (io/file data-path "o11ylite.ducklake.files")]
    (->> (file-seq root)
         (filter #(and (.isFile ^File %)
                       (str/ends-with? (.getName ^File %) ".parquet")))
         vec)))

(defn- truncate-file!
  [^File file]
  (with-open [out (FileOutputStream. file)]
    (.getFD out)
    (.sync (.getFD out))))

(defn- truncate-file-to-half!
  [^File file]
  (with-open [raf (RandomAccessFile. file "rw")]
    (.setLength raf (max 1 (quot (.length file) 2)))))

(defn- event-count
  [sys]
  (:c (jdbc/execute-one! (:db/duckdb-reader sys)
                         ["SELECT count(*) AS c FROM o11ylite.events"])))

(defn- metric-count
  [sys]
  (:c (jdbc/execute-one! (:db/duckdb-reader sys)
                         ["SELECT count(*) AS c FROM o11ylite.metrics"])))

;; ---------------------------------------------------------
;; Tests

(deftest startup-sweep-quarantines-corrupt-data-files-test
  (let [data-path (temp-data-path)
        old-timestamp (Instant/parse "2026-11-29T05:15:00Z")
        first-system (h/start-partial-system!
                       h/event-ingest-components
                       {:config/core {:data-path data-path}})]
    (try
      (binding [h/*system* first-system]
        (dotimes [i 4]
          (h/ingest-sample-events!
            1 {:service "repair-svc"
               :timestamp old-timestamp
               :name (str "event-" i)})))
      (finally
        (h/stop-system! first-system)))

    (let [files (parquet-files data-path)]
      (is (= 4 (count files)) "four separate inserts produce four data files")
      (truncate-file! (first files))
      (io/delete-file (second files) true)
      (truncate-file-to-half! (nth files 2)))

    (let [second-system (h/start-partial-system!
                          [:storage/init :db/duckdb-reader]
                          {:config/core {:data-path data-path}})]
      (try
        (testing "startup sweep drops missing and truncated files from the catalog"
          (is (= 1 (event-count second-system)))
          (is (= 1 (count (jdbc/execute! (:db/duckdb-reader second-system)
                                         ["SELECT name FROM o11ylite.events"])))))

        (testing "unreadable files are quarantined rather than left as .parquet"
          (let [quarantined (->> (file-seq (io/file data-path "o11ylite.ducklake.files"))
                                 (filter #(and (.isFile ^File %)
                                               (str/includes? (.getName ^File %) ".quarantined-")))
                                 vec)]
            (is (= 2 (count quarantined)) "zero-byte and truncated files are quarantined")))

        (testing "retention DELETE works after the sweep"
          (is (true? (ducklake/delete-old-data!
                       (:db/duckdb-writer-events second-system)
                       (:db/duckdb-writer-metrics second-system)
                       0)))
          (is (= 0 (event-count second-system))))
        (finally
          (h/stop-system! second-system))))))

(deftest retention-failure-does-not-block-other-table-test
  (let [data-path (temp-data-path)
        old-timestamp (Instant/parse "2026-11-29T05:15:00Z")
        sys (h/start-partial-system!
              h/ingest-components
              {:config/core {:data-path data-path}})]
    (try
      (binding [h/*system* sys]
        (h/ingest-sample-events!
          1 {:service "retention-svc"
             :timestamp old-timestamp
             :name "old-event"})
        (h/ingest-sample-metrics!
          1 {:name "retention.metric"
             :timestamp old-timestamp}))
      (let [event-file (first (filter #(str/includes? (.getPath ^File %) "/events/")
                                      (parquet-files data-path)))]
        (is (some? event-file))
        (truncate-file! event-file))

      (testing "events failure is surfaced and metrics retention still runs"
        (let [error (try
                      (ducklake/delete-old-data!
                        (:db/duckdb-writer-events sys)
                        (:db/duckdb-writer-metrics sys)
                        0)
                      nil
                      (catch Exception e e))]
          (is (some? error))
          (is (str/includes? (or (.getMessage error) "") "events"))
          (is (= 0 (metric-count sys)))
          (is (= 1 (event-count sys)))))
      (finally
        (h/stop-system! sys)))))

(deftest unavailable-data-directory-does-not-drop-registrations-test
  (let [data-path (temp-data-path)
        old-timestamp (Instant/parse "2026-11-29T05:15:00Z")
        first-system (h/start-partial-system!
                       h/event-ingest-components
                       {:config/core {:data-path data-path}})]
    (try
      (binding [h/*system* first-system]
        (h/ingest-sample-events!
          2 {:service "unavailable-svc"
             :timestamp old-timestamp
             :name "keep-me"}))
      (finally
        (h/stop-system! first-system)))

    (let [files-dir (io/file data-path "o11ylite.ducklake.files")
          offline-dir (io/file data-path "o11ylite.ducklake.files.offline")]
      (is (.renameTo files-dir offline-dir))
      ;; Simulate an unmounted Parquet volume whose empty mountpoint remains.
      (is (.mkdirs files-dir))
      (try
        (testing "startup sweep skips destructive repair when the data directory is unavailable"
          (let [unavailable-system
                (h/start-partial-system!
                  [:storage/init :db/duckdb-reader]
                  {:config/core {:data-path data-path}})]
            (h/stop-system! unavailable-system)))
        (finally
          (is (.delete files-dir))
          (is (.renameTo offline-dir files-dir))))

      (let [recovered-system
            (h/start-partial-system!
              [:storage/init :db/duckdb-reader]
              {:config/core {:data-path data-path}})]
        (try
          (testing "catalog registrations survive and remain queryable once the directory is back"
            (is (= 2 (event-count recovered-system)))
            (is (= 2 (count (jdbc/execute! (:db/duckdb-reader recovered-system)
                                           ["SELECT id FROM o11ylite.events"])))))
          (finally
            (h/stop-system! recovered-system)))))))

(deftest partially-deleted-corrupt-file-preserves-healthy-count-test
  (let [data-path (temp-data-path)
        old-timestamp (Instant/parse "2026-11-29T05:15:00Z")
        sys (h/start-partial-system!
              h/event-ingest-components
              {:config/core {:data-path data-path}})
        corrupt-path
        (try
          (binding [h/*system* sys]
            (h/ingest-sample-events!
              2 {:service "partial-svc"
                 :timestamp old-timestamp
                 :name "file-a"})
            (h/ingest-sample-events!
              2 {:service "partial-svc"
                 :timestamp old-timestamp
                 :name "file-b"}))
          (let [reader (:db/duckdb-reader sys)
                writer (:db/duckdb-writer-events sys)
                row-id (:id (jdbc/execute-one!
                              reader
                              ["SELECT min(id) AS id FROM o11ylite.events
                                WHERE name = 'file-a'"]))]
            (is (some? row-id))
            (jdbc/execute! writer ["DELETE FROM o11ylite.events WHERE id = ?" row-id])
            (let [path (:data_file
                         (jdbc/execute-one!
                           reader
                           ["SELECT data_file
                             FROM ducklake_list_files('o11ylite', 'events')
                             WHERE delete_file IS NOT NULL"]))]
              (is (some? path) "partial delete creates a delete file on file-a")
              path))
          (finally
            (h/stop-system! sys)))]
    (truncate-file! (io/file corrupt-path))
    (let [restarted
          (h/start-partial-system!
            [:storage/init :db/duckdb-reader]
            {:config/core {:data-path data-path}})]
      (try
        (let [reader (:db/duckdb-reader restarted)
              metadata-count (:c (jdbc/execute-one!
                                   reader
                                   ["SELECT count(*) AS c FROM o11ylite.events"]))
              physical-rows (jdbc/execute! reader
                                           ["SELECT id, name FROM o11ylite.events"])]
          (is (= 2 metadata-count))
          (is (= 2 (count physical-rows)))
          (is (every? #(= "file-b" (:name %)) physical-rows)
              "the healthy file survives with its live rows intact"))
        (finally
          (h/stop-system! restarted))))))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (require '[clojure.test :refer [run-tests]])
  (run-tests 'o11ylite.integration.storage.ducklake-repair-test)

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
