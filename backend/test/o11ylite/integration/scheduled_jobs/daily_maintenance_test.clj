;; ---------------------------------------------------------
;; o11ylite.integration.scheduled-jobs.daily-maintenance-test
;;
;; Integration tests for the daily-maintenance scheduled job.
;; Tests that the scheduler correctly triggers the maintenance job
;; (data retention + checkpoint) and records its execution status.
;; ---------------------------------------------------------

(ns o11ylite.integration.scheduled-jobs.daily-maintenance-test
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [o11ylite.components.scheduler :as scheduler]
    [o11ylite.store.ducklake :as ducklake]
    [o11ylite.test-helpers :as h :refer [ingest-sample-events! ingest-sample-metrics!]]))

;; Start scheduler and ingest components for these tests
(use-fixtures :each (h/with-partial-system
                      (into [:scheduler/executor] h/ingest-components)))

;; ---------------------------------------------------------
;; Helpers

(defn- sqlite
  []
  (:db/sqlite h/*system*))
(defn- writer-events
  []
  (:db/duckdb-writer-events h/*system*))
(defn- writer-metrics
  []
  (:db/duckdb-writer-metrics h/*system*))

(defn- get-maintenance-job-status
  []
  (->> (scheduler/get-job-status (sqlite))
       (filter #(= "daily-maintenance" (:job_name %)))
       first))

;; ---------------------------------------------------------
;; Tests

(deftest maintenance-job-registered-test
  (testing "Scheduler registers the daily-maintenance job on startup"
    (let [job (get-maintenance-job-status)]
      (is (some? job) "Job should be registered")
      (is (= "daily-maintenance" (:job_name job)))
      (is (pos? (:interval_ms job)) "Interval should be positive")
      (is (= 1 (:enabled job)) "Job should be enabled"))))

(deftest maintenance-job-runs-periodically-test
  (testing "Scheduler triggers the maintenance job and records success"
    ;; Poll until the scheduler tick has fired the job and the job's
    ;; future has recorded a result. Avoids fixed-sleep flakiness when
    ;; the tick + DuckDB checkpoint takes longer than expected.
    (let [job (h/wait-until #(let [j (get-maintenance-job-status)]
                               (when (some? (:last_run_at j)) j))
                            {:label "daily-maintenance first run"})]
      (is (some? (:last_run_at job)) "Job should have run")
      (is (some? (:last_success_at job)) "Job should have succeeded")
      (is (nil? (:last_error job)) "Job should have no error"))))

(deftest manual-delete-old-data-test
  (testing "Manual data retention via ducklake/delete-old-data! works"
    ;; Insert data so DELETE actually evaluates the WHERE clause type casts
    (ingest-sample-events! 1)
    (ingest-sample-metrics! 1)
    ;; Should not throw, returns JDBC result (array)
    (is (ducklake/delete-old-data! (writer-events) (writer-metrics) 30))))

(deftest manual-checkpoint-test
  (testing "Manual checkpoint via ducklake/run-checkpoint! works"
    ;; Should not error (even with nothing to checkpoint), returns JDBC result
    (is (ducklake/run-checkpoint! (writer-events) (writer-metrics)))))

(deftest daily-maintenance-dual-failure-reports-both-test
  (testing "retention and checkpoint failures are both included in the scheduler error"
    (let [delete-error (ex-info "retention failed" {})
          checkpoint-error (ex-info "checkpoint failed" {})
          handler (get-in h/*system* [:scheduler/registry :daily-maintenance :handler])
          thrown (try
                   (with-redefs [ducklake/delete-old-data! (fn [& _]
                                                             (throw delete-error))
                                 ducklake/run-checkpoint! (fn [& _]
                                                            (throw checkpoint-error))]
                     (handler)
                     nil)
                   (catch Exception e e))]
      (is (some? thrown))
      (is (re-find #"retention failed" (.getMessage ^Throwable thrown)))
      (is (re-find #"checkpoint failed" (.getMessage ^Throwable thrown)))
      (is (identical? delete-error (.getCause ^Throwable thrown)))
      (is (some #(identical? checkpoint-error %)
                (.getSuppressed ^Throwable thrown))))))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (require '[clojure.test :refer [run-tests]])
  (run-tests 'o11ylite.integration.scheduled-jobs.daily-maintenance-test)

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
