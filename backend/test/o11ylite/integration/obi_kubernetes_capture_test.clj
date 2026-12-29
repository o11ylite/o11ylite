;; ---------------------------------------------------------
;; o11ylite.integration.obi-kubernetes-capture-test
;;
;; Ingestion regression test using a compact subset of a real OBI
;; Kubernetes capture (see test/o11ylite/fixtures/obi-kubernetes/README.md).
;; ---------------------------------------------------------

(ns o11ylite.integration.obi-kubernetes-capture-test
  (:require
    [clojure.java.io :as io]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [jsonista.core :as json]
    [next.jdbc :as jdbc]
    [o11ylite.test-helpers :as h]
    [o11ylite.test-helpers.http :as http]))

(use-fixtures :each (h/with-partial-system
                      [:server/web]
                      {:router/routes {:scheduler-registry nil
                                       :scheduler-executor nil}}))

;; ---------------------------------------------------------
;; Helpers

(defn- duckdb
  []
  (:db/duckdb-reader h/*system*))

(defn- sqlite
  []
  (:db/sqlite h/*system*))

(defn- fixture-file
  [name]
  (or (io/resource (str "o11ylite/fixtures/obi-kubernetes/" name))
      (io/file "test/o11ylite/fixtures/obi-kubernetes/" name)))

(defn- fixture-lines
  [name]
  (str/split-lines (slurp (fixture-file name))))

(defn- array->vec
  [value]
  (if (instance? org.duckdb.DuckDBArray value)
    (vec (.getArray ^org.duckdb.DuckDBArray value))
    (vec value)))

(defn- post-fixture-lines!
  [path lines]
  (doseq [line lines]
    (let [response (http/post path
                              {:headers {"Content-Type" "application/json"}
                               :body line})]
      (is (= 200 (:status response))))))

;; ---------------------------------------------------------
;; Test

(deftest obi-kubernetes-capture-ingestion-test
  (let [fixture-time-range {:start 1798532640000 :end 1798532700000}]

    (testing "metrics preserve histogram counts, boundaries, temporality, K8s attrs"
      (post-fixture-lines! "/v1/metrics" (fixture-lines "metrics.jsonl"))

      (let [metadata-rows (jdbc/execute! (sqlite)
                                         ["SELECT name, metric_type, original_temporality, hist_boundaries
                                           FROM metrics_metadata ORDER BY name"])
            metrics-by-name (into {} (map (juxt :metrics_metadata/name identity)) metadata-rows)
            duration-meta (get metrics-by-name "http.server.request.duration")
            expected-boundaries [0.0 0.005 0.01 0.025 0.05 0.075 0.1 0.25 0.5 0.75 1.0 2.5 5.0 7.5 10.0]]
        (is (= #{"http.server.request.duration"
                 "http.server.request.body.size"
                 "http.server.response.body.size"
                 "http.client.request.duration"
                 "http.client.request.body.size"
                 "http.client.response.body.size"
                 "target.info"}
               (set (keys metrics-by-name))))
        (is (= "histogram" (:metrics_metadata/metric_type duration-meta)))
        (is (= "cumulative" (:metrics_metadata/original_temporality duration-meta)))
        (is (= expected-boundaries
               (json/read-value (:metrics_metadata/hist_boundaries duration-meta))))

        (let [rows (jdbc/execute! (duckdb)
                                  ["SELECT * FROM o11ylite.metrics
                                    WHERE name = 'http.server.request.duration'"])
              edge-items-row (first (filter #(and (= "edge" (:service %))
                                                  (= "/api/items" (:attr.http.route %)))
                                            rows))
              services (set (map :service rows))]
          (is (= 5 (count rows)))
          (is (= #{"edge" "api"} services))
          (is (= 29 (:hist.count edge-items-row)))
          (is (= 16 (count (array->vec (:hist.counts edge-items-row)))))
          (is (= 29 (reduce + (array->vec (:hist.counts edge-items-row)))))
          (is (< (Math/abs (- (:hist.sum edge-items-row) 0.008686908000000002)) 1e-9))
          (is (= "GET" (:attr.http.request.method edge-items-row)))
          (is (= "200" (:attr.http.response.status_code edge-items-row)))
          (is (= "/api/items" (:attr.http.route edge-items-row)))
          (is (= "edge" (:attr.server.address edge-items-row)))
          (is (= "obi-demo" (:attr.service.namespace edge-items-row)))
          (is (= "obi-demo" (:attr.k8s.namespace.name edge-items-row)))
          (is (= "edge" (:attr.k8s.deployment.name edge-items-row)))
          (is (= "edge-66758b7586-qpd9l" (:attr.k8s.pod.name edge-items-row)))
          (is (= "edge-66758b7586" (:attr.k8s.replicaset.name edge-items-row)))
          (is (= "obi-demo-control-plane" (:attr.k8s.node.name edge-items-row)))
          (is (= "nginx" (:attr.k8s.container.name edge-items-row)))
          (is (= "" (:attr.k8s.cluster.name edge-items-row))))

        (testing "target.info is ingested with default service attribution"
          (let [target-rows (jdbc/execute! (duckdb)
                                           ["SELECT * FROM o11ylite.metrics
                                             WHERE name = 'target.info'"])]
            (is (= 3 (count target-rows)))
            (is (every? #(= "unknown_service" (:service %)) target-rows))
            (is (= "obi-demo" (:attr.k8s.namespace.name (first target-rows))))))))

    (testing "traces preserve span/trace counts, services, K8s attrs, and internal spans"
      (post-fixture-lines! "/v1/traces" (fixture-lines "traces.jsonl"))

      (let [rows (jdbc/execute! (duckdb)
                                ["SELECT * FROM o11ylite.events
                                  WHERE \"meta.signal_type\" = 'span'"])
            edge-row (first (filter #(and (= "edge" (:service %))
                                          (= "GET /api/items" (:name %)))
                                    rows))
            api-row (first (filter #(and (= "api" (:service %))
                                         (= "GET /items" (:name %)))
                                   rows))]
        (is (= 34 (count rows)))
        (is (= 6 (count (set (map :trace_id rows)))))
        (is (= {"edge" 22 "api" 12}
               (frequencies (map :service rows))))
        (is (= "obi-demo" (:attr.service.namespace edge-row)))
        (is (= "obi-demo" (:attr.k8s.namespace.name edge-row)))
        (is (= "edge" (:attr.k8s.deployment.name edge-row)))
        (is (= "edge-66758b7586-qpd9l" (:attr.k8s.pod.name edge-row)))
        (is (= "edge-66758b7586" (:attr.k8s.replicaset.name edge-row)))
        (is (= "obi-demo-control-plane" (:attr.k8s.node.name edge-row)))
        (is (= "nginx" (:attr.k8s.container.name edge-row)))
        (is (= "" (:attr.k8s.cluster.name edge-row)))
        (is (= "api" (:attr.k8s.deployment.name api-row)))
        (is (= "api-5b9794c56b-999xr" (:attr.k8s.pod.name api-row)))

        (testing "OBI internal spans are queryable via the events API"
          (let [response (h/post-json
                           "/api/query/events"
                           {:time_range fixture-time-range
                            :filter {:and [{:field "name" :op "=" :value "in queue"}
                                           {:field "span.kind" :op "=" :value "internal"}]}
                            :aggregations [{:id "A" :field "*" :function "count"}]
                            :visualization {:type "table"}})]
            (is (= 200 (:status response)))
            (is (= 10 (get-in response [:body :data :rows 0 (keyword "count(*)")])))))))))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (require '[kaocha.repl :as k])
  (k/run #'obi-kubernetes-capture-ingestion-test)

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
