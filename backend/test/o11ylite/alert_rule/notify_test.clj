;; ---------------------------------------------------------
;; o11ylite.alert-rule.notify-test
;;
;; Pure tests for the Alertmanager payload builder. The builder is a
;; data -> data transform, so no system fixture is needed.
;; ---------------------------------------------------------

(ns o11ylite.alert-rule.notify-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [o11ylite.alert-rule.notify :as notify])
  (:import
    [java.time Instant]))

(def ^:private rule-ctx
  {:id "rule-1"
   :name "High error rate"
   :description "errors spiked"
   :rule-labels {}
   :generator-url "/alert-rules/rule-1/edit"})

(defn- ->ms
  "Epoch milliseconds of an RFC3339 timestamp."
  [rfc3339]
  (.toEpochMilli (Instant/parse rfc3339)))

(deftest array-shape-test
  (testing "payload is an Alertmanager array, one entry per notification"
    (let [payload (notify/build-payload
                    rule-ctx
                    [{:status "firing" :labels {:service "api"} :fingerprint "a" :started_at 1000}
                     {:status "firing" :labels {:service "web"} :fingerprint "b" :started_at 1000}])]
      (is (vector? payload))
      (is (= 2 (count payload)))
      (is (= #{"api" "web"} (set (map #(get-in % [:labels "service"]) payload)))))))

(deftest ungrouped-degenerates-to-array-of-one-test
  (testing "an ungrouped rule produces a single entry with empty fingerprint"
    (let [payload (notify/build-payload
                    rule-ctx
                    [{:status "firing" :labels {} :fingerprint "" :started_at 1000}])]
      (is (= 1 (count payload)))
      (is (= "" (:fingerprint (first payload)))))))

(deftest label-merge-test
  (testing "group-by labels merge over the rule's base labels"
    (let [alert (first (notify/build-payload
                         rule-ctx
                         [{:status "firing" :labels {:service "api" :region "us"}
                           :fingerprint "a" :started_at 1000}]))]
      (is (= "High error rate" (get-in alert [:labels "alertname"])))
      (is (= "o11ylite" (get-in alert [:labels "source"])))
      (is (= "api" (get-in alert [:labels "service"])))
      (is (= "us" (get-in alert [:labels "region"]))))))

(deftest value-annotation-test
  (testing "scalar last_value renders bare in the value annotation"
    (let [alert (first (notify/build-payload
                         rule-ctx
                         [{:status "firing" :labels {} :value "2/5 ready"
                           :fingerprint "" :started_at 1000}]))]
      (is (= "2/5 ready" (get-in alert [:annotations "value"])))))
  (testing "map last_value renders as sorted k=v pairs"
    (let [alert (first (notify/build-payload
                         rule-ctx
                         [{:status "firing" :labels {} :value {:error_rate 0.12 :count 5}
                           :fingerprint "" :started_at 1000}]))]
      (is (= "count=5, error_rate=0.12" (get-in alert [:annotations "value"])))))
  (testing "absent value omits the annotation"
    (let [alert (first (notify/build-payload
                         rule-ctx
                         [{:status "firing" :labels {} :fingerprint "" :started_at 1000}]))]
      (is (not (contains? (:annotations alert) "value"))))))

(deftest timestamps-test
  (let [now 1700000300000
        [firing resolved]
        (notify/build-payload
          rule-ctx
          [{:status "firing" :labels {} :fingerprint "" :started_at 1700000000000}
           {:status "resolved" :labels {} :fingerprint ""
            :started_at 1700000000000 :resolved_at 1700000600000}]
          {:now-ms now})]
    (testing "startsAt is the instance's start time"
      (is (= 1700000000000 (->ms (:startsAt firing))))
      (is (= 1700000000000 (->ms (:startsAt resolved)))))
    (testing "firing endsAt is a real time in the future, never the zero time"
      (is (= (+ now (* 4 60000)) (->ms (:endsAt firing)))))
    (testing "resolved endsAt is the resolve time"
      (is (= 1700000600000 (->ms (:endsAt resolved)))))))

(deftest ends-at-horizon-test
  (testing "firing endsAt is now + 4 x max(resend interval, rule eval interval)"
    (let [now 1700000000000
          firing {:status "firing" :labels {} :fingerprint "" :started_at 1700000000000}
          ends-at (fn [resend-interval-ms eval-interval-ms]
                    (->ms (:endsAt (first (notify/build-payload
                                            (assoc rule-ctx :eval-interval-ms eval-interval-ms)
                                            [firing]
                                            {:now-ms now
                                             :resend-interval-ms resend-interval-ms})))))]
      (is (= (+ now (* 4 60000)) (ends-at 60000 60000)))
      (is (= (+ now (* 4 900000)) (ends-at 60000 900000))
          "a rule evaluated every 15 min needs a horizon longer than its eval interval")
      (is (= (+ now (* 4 300000)) (ends-at 300000 60000))
          "a resend interval longer than the eval interval wins")
      (is (= (+ now (* 4 60000)) (ends-at 60000 nil))
          "a rule with no eval interval falls back to the resend interval"))))

(deftest no-zero-timestamps-test
  (testing "endsAt and startsAt are never Alertmanager's zero time"
    (let [[firing resolved]
          (notify/build-payload
            rule-ctx
            [{:status "firing" :labels {} :fingerprint ""}
             {:status "resolved" :labels {} :fingerprint "" :resolved_at 1700000600000}])]
      (doseq [alert [firing resolved]]
        (is (not= "0001-01-01T00:00:00Z" (:endsAt alert)))
        (is (not= "0001-01-01T00:00:00Z" (:startsAt alert)))
        (is (pos? (->ms (:endsAt alert))))
        (is (pos? (->ms (:startsAt alert))))))))

(deftest missing-timestamps-fall-back-to-now-test
  (testing "an entry without started_at or resolved_at is stamped with now"
    (let [now 1700000000000
          alert (first (notify/build-payload
                         rule-ctx
                         [{:status "resolved" :labels {} :fingerprint ""}]
                         {:now-ms now}))]
      (is (= now (->ms (:startsAt alert))))
      (is (= now (->ms (:endsAt alert)))))))

(deftest rule-ctx-test
  (testing "rule context carries the deep link and the eval interval"
    (let [ctx (notify/rule-ctx {:id "12345" :name "Node down" :description "d"
                                :eval_interval_ms 300000})]
      (is (= "12345" (:id ctx)))
      (is (= "Node down" (:name ctx)))
      (is (= "/alert-rules/12345/edit" (:generator-url ctx)))
      (is (= 300000 (:eval-interval-ms ctx))))))

(deftest dismissal-reason-test
  (testing "reason annotation rides along on a resolved entry"
    (let [alert (first (notify/build-payload
                         rule-ctx
                         [{:status "resolved" :labels {:service "api"} :fingerprint "a"
                           :started_at 1000 :resolved_at 2000 :reason "dismissed"}]))]
      (is (= "dismissed" (get-in alert [:annotations "reason"]))))))

(deftest generator-url-test
  (testing "generatorURL is carried from the rule context"
    (let [alert (first (notify/build-payload
                         rule-ctx
                         [{:status "firing" :labels {} :fingerprint "" :started_at 1000}]))]
      (is (= "/alert-rules/rule-1/edit" (:generatorURL alert))))))
