;; ---------------------------------------------------------
;; o11ylite.store.query-util-test
;;
;; Unit tests for the shared HoneySQL filter builder.
;; ---------------------------------------------------------

(ns o11ylite.store.query-util-test
  (:require
    [clojure.test :refer [deftest is testing]]
    [honey.sql :as sql]
    [o11ylite.store.query-util :as qu]))

(defn- format-where
  [filter-expr]
  (sql/format {:select [:*]
               :from [:events]
               :where (qu/build-filter-clause filter-expr)}))

(defn- where-sql
  [filter-expr]
  (let [[stmt & _] (format-where filter-expr)]
    (subs stmt (+ (.indexOf ^String stmt " WHERE ") (count " WHERE ")))))

(defn- normalize
  [field-metadata filter-expr]
  (-> {:filter filter-expr}
      (->> (qu/normalize-filter field-metadata))
      :filter))

(deftest exists-filter-test
  (testing "defaults to <> '' when metadata absent (safe fallback)"
    (is (= "trace_id <> ''"
           (where-sql {:field "trace_id" :op "exists" :value nil}))))

  (testing "string field uses <> ''"
    (is (= "trace_id <> ''"
           (where-sql (normalize {:trace_id {:type :string}}
                                 {:field "trace_id" :op "exists" :value nil})))))

  (testing "non-string fields use IS NOT NULL"
    (doseq [[field type expected]
            [["attr.http.status_code" :integer "\"attr.http.status_code\" IS NOT NULL"]
             ["span.duration_ms" :float "\"span.duration_ms\" IS NOT NULL"]
             ["error" :boolean "error IS NOT NULL"]]]
      (is (= expected
             (where-sql (normalize {(keyword field) {:type type}}
                                   {:field field :op "exists" :value nil}))))))

  (testing "normalize rewrites exists ops nested inside AND/OR"
    (let [normalized (normalize {:trace_id {:type :string}
                                 :error {:type :boolean}}
                                {:and [{:field "trace_id" :op "exists" :value nil}
                                       {:field "error" :op "exists" :value nil}]})
          [stmt & _] (format-where normalized)]
      (is (re-find #"trace_id <> ''" stmt))
      (is (re-find #"error IS NOT NULL" stmt)))))

(deftest not-in-filter-test
  (testing "string fields use null/empty-inclusive NOT IN"
    (let [sql (where-sql
                (normalize {:attr.messaging.operation.type {:type :string}}
                           {:field "attr.messaging.operation.type"
                            :op "not-in"
                            :value ["receive" "settle"]}))]
      (is (re-find #"IS NULL" sql))
      (is (re-find #"= ''" sql))
      (is (re-find #"NOT IN \(\?, \?\)" sql))))

  (testing "non-string fields coerce list values and keep NULL-inclusive semantics"
    (let [normalized (normalize {:status {:type :integer}}
                                {:field "status" :op "not-in" :value ["404" 500]})
          sql (where-sql normalized)]
      (is (= "_not-in" (:op normalized)))
      (is (= [404 500] (:value normalized)))
      (is (re-find #"IS NULL" sql))
      (is (re-find #"NOT IN \(\?, \?\)" sql)))))

(deftest normalize-filter-test
  (testing "value coercion still works for non-exists ops"
    (let [normalized (normalize {:error {:type :boolean}}
                                {:field "error" :op "=" :value "true"})]
      (is (= true (:value normalized)))
      (is (= "=" (:op normalized))))))

(deftest bucket-ms->interval-test
  (testing "keeps millisecond precision for sub-second and fractional buckets"
    (is (= [:raw "INTERVAL '500 milliseconds'"]
           (qu/bucket-ms->interval 500)))
    (is (= [:raw "INTERVAL '1500 milliseconds'"]
           (qu/bucket-ms->interval 1500)))
    (is (= [:raw "INTERVAL '60000 milliseconds'"]
           (qu/bucket-ms->interval 60000)))))

(deftest query-clause-builders-test
  (testing "add-filter appends a filter to WHERE when present"
    (let [query {:select [] :where [:and]}]
      (is (= {:select [] :where [:and [:= :service "api"]]}
             (qu/add-filter query {:field "service" :op "=" :value "api"})))
      (is (= query (qu/add-filter query nil)))))

  (testing "add-bucket/add-labels/add-values compose SELECT and GROUP BY"
    (is (= {:select [[:bucket-expr :bucket]
                     [:service :service]
                     [[:count :*] :count]
                     [[:avg :x] :avg]]
            :group-by [:bucket :service]}
           (-> {:select []}
               (qu/add-bucket [:bucket-expr :bucket])
               (qu/add-labels ["service"])
               (qu/add-values [[[:count :*] :count]
                               [[:avg :x] :avg]])))))

  (testing "add-value appends one select pair"
    (is (= {:select [[[:count :*] :count]
                     [[:avg :x] :avg]]}
           (-> {:select []}
               (qu/add-value [[:count :*] :count])
               (qu/add-value [[:avg :x] :avg])))))

  (testing "time-bucket-select wraps epoch-aligned time_bucket in epoch_ms"
    (is (= [[:epoch_ms
             [:time_bucket
              [:raw "INTERVAL '700 milliseconds'"]
              :timestamp
              [:raw "TIMESTAMP '1970-01-01 00:00:00'"]]]
            :bucket]
           (qu/time-bucket-select 700 :timestamp)))))

(deftest group-rows-by-labels-test
  (let [rows [{:bucket 1 :service "a" :value 10}
              {:bucket 1 :service "b" :value 20}
              {:bucket 2 :service "a" :value 30}]]
    (is (= {{:service "a"} [{:bucket 1 :service "a" :value 10}
                            {:bucket 2 :service "a" :value 30}]
            {:service "b"} [{:bucket 1 :service "b" :value 20}]}
           (qu/group-rows-by-labels rows ["service"])))))
