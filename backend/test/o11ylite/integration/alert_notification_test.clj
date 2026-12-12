;; ---------------------------------------------------------
;; o11ylite.integration.alert-notification-test
;;
;; What the Alertmanager webhook receives over an alert's life. A fake
;; receiver stands in for Alertmanager and records every POST.
;;
;;   - a sustained firing alert is re-sent on every resend pass, each time
;;     with the same labels and startsAt and an endsAt in the future
;;   - a resolved alert is sent with its resolve time as endsAt, re-sent
;;     inside the retention window, and stops being re-sent after it
;;   - an absence rule that fires, resolves and fires again starts the new
;;     episode with a fresh startsAt
;;   - a restart re-sends firing alerts at once
;; ---------------------------------------------------------

(ns o11ylite.integration.alert-notification-test
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [o11ylite.alert-rule :as alert-rule]
    [o11ylite.alert-rule.instance-store :as instance-store]
    [o11ylite.alert-rule.resend :as resend]
    [o11ylite.alert-rule.store :as store]
    [o11ylite.test-helpers :as h]
    [o11ylite.test-helpers.fake-webhook :as fake-webhook])
  (:import
    [com.github.f4b6a3.uuid UuidCreator]
    [java.nio.file Files]
    [java.nio.file.attribute FileAttribute]
    [java.time Instant]))

;; ---------------------------------------------------------
;; Fixture: fake Alertmanager receiver

(def ^:private ^:dynamic *receiver* nil)

(defn- with-receiver
  [f]
  (let [receiver (fake-webhook/start-server)]
    (try
      (binding [*receiver* receiver] (f))
      (finally (fake-webhook/stop-server receiver)))))

(use-fixtures :each with-receiver)

;; ---------------------------------------------------------
;; Helpers

(def ^:private storage-components
  "Storage only: migrations, no scheduler, so nothing sends on its own."
  [:storage/init])

(def ^:private scheduler-components
  [:scheduler/executor])

(def ^:private eval-components
  "Storage plus event ingestion, for tests that drive evaluation by hand."
  (into h/event-ingest-components [:db/sqlite]))

(defn- webhook-url
  []
  (:url *receiver*))

(defn- received
  "Every alert entry POSTed so far, flattened, in arrival order."
  []
  (mapcat identity @(:received *receiver*)))

(defn- ->ms
  "Epoch milliseconds of an RFC3339 timestamp."
  [rfc3339]
  (.toEpochMilli (Instant/parse rfc3339)))

(defn- with-system
  "Run `f` against `components` wired to the fake receiver, then stop it.
   `overrides` are integrant component overrides; `:app` overrides the app
   config."
  [components {:keys [app] :as overrides} f]
  (let [sys (h/start-partial-system!
              components
              (-> overrides
                  (dissoc :app)
                  (assoc :config/app (merge {:webhook-url (webhook-url)} app))))]
    (try
      (binding [h/*system* sys] (f sys))
      (finally (h/stop-system! sys)))))

(defn- sqlite
  []
  (:db/sqlite h/*system*))

(defn- duckdb
  []
  (:db/duckdb-reader h/*system*))

(defn- create-absence-rule!
  "Ungrouped absence rule: fires whenever its query returns no rows.
   eval_interval_ms 0 keeps it due on every manual cycle."
  [overrides]
  (let [id (str (UuidCreator/getTimeOrderedEpoch))
        rule (merge {:name "Node down"
                     :description "t"
                     :query_mode "events"
                     :alert_on "no_result"
                     :query {:filter {:field "service" :op "=" :value "node-svc"}
                             :visualization {:type "table"}}
                     :eval_window_ms 7200000
                     :eval_interval_ms 0}
                    overrides)]
    (store/create! (sqlite) id rule)
    id))

(defn- hide-group!
  "Rewrite the rule so its group leaves the results. Events cannot be
   deleted, so this is how a test makes an absence group disappear."
  [rule-id]
  (store/update! (sqlite) rule-id
                 {:name "Node down" :description "t" :enabled true
                  :query_mode "events" :alert_on "no_result"
                  :query {:filter {:field "service" :op "=" :value "gone-svc"}
                          :visualization {:type "table"}}
                  :eval_window_ms 7200000 :eval_interval_ms 0}))

(defn- instance
  "The rule's single (empty-fingerprint) instance."
  [rule-id]
  (first (instance-store/list-by-rule (sqlite) rule-id)))

(defn- evaluate!
  "Run one evaluation cycle, sending to the fake receiver."
  []
  (alert-rule/run-evaluation-cycle! (duckdb) (sqlite) (webhook-url)))

(defn- resend!
  "Run one resend pass, sending to the fake receiver."
  ([] (resend! {}))
  ([opts] (alert-rule/run-resend-cycle! (sqlite) (webhook-url) opts)))

(defn- seed-firing-alert!
  "Persist a rule with one firing instance, as if it had fired before the
   process stopped. The rule is marked evaluated and is not due for an hour,
   so every POST in these tests comes from the resend pass."
  []
  (let [id (str (UuidCreator/getTimeOrderedEpoch))
        started-at (- (System/currentTimeMillis) 60000)]
    (store/create! (sqlite) id
                   {:name "Node down" :description "t"
                    :query_mode "events" :alert_on "no_result"
                    :query {:visualization {:type "table"}}
                    :eval_window_ms 7200000 :eval_interval_ms 3600000})
    (instance-store/upsert! (sqlite) {:rule_id id :fingerprint "" :labels {}
                                      :state :firing :first_seen started-at
                                      :last_seen started-at :started_at started-at})
    (store/update-eval-result! (sqlite) id :firing nil :ok)
    {:rule-id id :started-at started-at}))

;; ---------------------------------------------------------
;; Tests

(deftest sustained-firing-alert-is-resent-test
  (with-system eval-components {}
               (fn [_]
                 (let [rule-id (create-absence-rule! {})]
                   (evaluate!)
                   (resend!)
                   (let [before (System/currentTimeMillis)]
                     (resend!)
                     (let [after (System/currentTimeMillis)
                           alerts (received)]
                       (is (= 3 (count alerts)) "one send when it fires, one per resend pass")
                       (testing "every send is firing, with the same labels and startsAt"
                         (is (every? #(= "firing" (:status %)) alerts))
                         (is (apply = (map :labels alerts)))
                         (is (apply = (map :startsAt alerts)))
                         (is (= (:started_at (instance rule-id)) (->ms (:startsAt (first alerts))))))
                       (testing "endsAt is in the future on every send, never the zero time"
                         (doseq [alert alerts]
                           (is (pos? (- (->ms (:endsAt alert)) (System/currentTimeMillis))))))
                       (testing "endsAt is now + 4 x max(resend interval, rule eval interval)"
                         ;; resend interval 60s (default), rule eval interval 0
                         (let [ends-at (->ms (:endsAt (last alerts)))]
                           (is (<= (+ before 240000) ends-at (+ after 240000)))))))))))

(deftest resolved-alert-is-sent-with-resolve-time-test
  (with-system eval-components {}
               (fn [_]
                 (let [rule-id (create-absence-rule! {})]
                   (evaluate!)
                   (is (= "firing" (:status (first (received)))))

                   (h/ingest-sample-events! 3 {:service "node-svc"})
                   (evaluate!)
                   (let [resolved-alert (last (received))
                         resolved-at (->ms (:endsAt resolved-alert))]
                     (is (= "resolved" (:status resolved-alert)))
                     (is (not= "0001-01-01T00:00:00Z" (:endsAt resolved-alert)))
                     (is (<= (- (System/currentTimeMillis) 60000)
                             resolved-at
                             (System/currentTimeMillis))
                         "endsAt is the time it resolved, not a horizon in the future")

                     (testing "inside the retention window the resolve is re-sent unchanged"
                       (let [sent (count (received))]
                         (resend!)
                         (is (= (inc sent) (count (received))))
                         (is (= resolved-alert (last (received))))))

                     (testing "after the retention window it stops being re-sent"
                       (let [sent (count (received))]
                         (resend! {:now-ms (+ resolved-at resend/resolved-retention-ms 1)})
                         (is (= sent (count (received)))))))))))

(deftest absence-rule-refire-gets-fresh-starts-at-test
  (with-system eval-components {}
               (fn [_]
                 (let [rule-id (create-absence-rule! {})]
                   (evaluate!)
                   (let [first-start (:started_at (instance rule-id))]
                     (is (some? first-start) "sanity: the first episode has a start time")

                     (h/ingest-sample-events! 3 {:service "node-svc"})
                     (evaluate!)
                     (is (= "ok" (:state (instance rule-id))) "sanity: resolved back to ok")

                     (hide-group! rule-id)
                     (let [refire-at (System/currentTimeMillis)]
                       (evaluate!)
                       (let [second-start (:started_at (instance rule-id))]
                         (is (= "firing" (:state (instance rule-id))) "sanity: firing again")
                         (is (>= second-start refire-at)
                             "started_at is when the new episode began, not the first one")
                         (is (> second-start first-start))
                         (testing "the webhook sees the new startsAt"
                           (is (= second-start (->ms (:startsAt (last (received)))))))
                         (testing "the resolve of the previous episode is no longer re-sent"
                           (let [sent (count (received))]
                             (resend!)
                             (is (= (inc sent) (count (received))))
                             (is (= "firing" (:status (last (received))))))))))))))

(deftest firing-alerts-are-resent-on-each-interval-test
  (with-system scheduler-components {:app {:alert-resend-interval-ms 200}}
               (fn [_]
                 (let [{:keys [started-at]} (seed-firing-alert!)]
                   (h/wait-until #(>= (count (received)) 3)
                                 {:timeout-ms 5000 :label "three resends"})
                   (let [alerts (received)]
                     (testing "the scheduler re-sends on its interval, without any evaluation"
                       (is (every? #(= "firing" (:status %)) alerts))
                       (is (apply = (map :labels alerts)))
                       (is (apply = (map :startsAt alerts)))
                       (is (= started-at (->ms (:startsAt (first alerts)))))
                       (doseq [alert alerts]
                         (is (pos? (- (->ms (:endsAt alert)) (System/currentTimeMillis)))))))))))

(deftest firing-alerts-are-resent-at-startup-test
  (let [data-path (str (Files/createTempDirectory "o11ylite-restart-"
                                                  (make-array FileAttribute 0)))
        first-run (h/start-partial-system! storage-components {:config/core {:data-path data-path}})
        seeded (try
                 (binding [h/*system* first-run]
                   (seed-firing-alert!))
                 (finally
                   (h/stop-system! first-run)))]
    (reset! (:received *receiver*) [])
    ;; The resend interval is an hour, so a POST that arrives within seconds
    ;; of the restart can only come from the startup pass.
    (with-system scheduler-components
      {:config/core {:data-path data-path}
       :app {:alert-resend-interval-ms 3600000}}
      (fn [_]
        (h/wait-until #(seq (received)) {:timeout-ms 5000 :label "startup resend"})
        (let [alert (first (received))]
          (is (= "firing" (:status alert)))
          (is (= "Node down" (get-in alert [:labels :alertname])))
          (is (= (:started-at seeded) (->ms (:startsAt alert))))
          (is (pos? (- (->ms (:endsAt alert)) (System/currentTimeMillis)))))))))
