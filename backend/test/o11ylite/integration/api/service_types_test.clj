;; ---------------------------------------------------------
;; o11ylite.integration.api.service-types-test
;;
;; Integration tests for cached service type enrichment:
;; - OBI fixture (edge/api -> nginx via k8s metadata despite generic SDK)
;; - synthetic OTel/runtime/DB/K8s/heuristic/unknown precedence
;; - background catalog accumulation and anti-downgrade behavior
;; - cached read path on summary/overview/list APIs (including catalog-only)
;; - GC removes the cached catalog row/type
;; ---------------------------------------------------------

(ns o11ylite.integration.api.service-types-test
  (:require
    [clojure.java.io :as io]
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [next.jdbc :as jdbc]
    [o11ylite.store.services :as services]
    [o11ylite.store.services.service-type :as service-type]
    [o11ylite.store.telemetry-catalog-gc :as catalog-gc]
    [o11ylite.test-helpers :as h]
    [o11ylite.test-helpers.http :as http]))

(use-fixtures :each (h/with-partial-system
                      [:server/web :server/otel-grpc]
                      {:router/routes {:scheduler-registry nil
                                       :scheduler-executor nil}}))

;; ---------------------------------------------------------
;; Helpers

(def ^:private fixture-start 1798532640000)
(def ^:private fixture-end (+ fixture-start 60000))

(defn- sqlite
  []
  (:db/sqlite h/*system*))

(defn- duckdb
  []
  (:db/duckdb-reader h/*system*))

(defn- -summary-url
  [params]
  (let [query (str/join "&"
                        (map (fn [[k v]]
                               (str (name k) "=" (java.net.URLEncoder/encode (str v) "UTF-8")))
                             params))]
    (str "/api/services/summary?" query)))

(defn- -summary
  []
  (h/get-json (-summary-url {:start fixture-start :end fixture-end})))

(defn- -overview-url
  [service]
  (str "/api/services/" (java.net.URLEncoder/encode service "UTF-8")
       "/overview?start=" fixture-start "&end=" fixture-end))

(defn- -find-service
  [services name]
  (first (filter #(= name (:name %)) services)))

(defn- -fixture-file
  [name]
  (or (io/resource (str "o11ylite/fixtures/obi-kubernetes/" name))
      (io/file "test/o11ylite/fixtures/obi-kubernetes/" name)))

(defn- -post-fixture-lines!
  [path lines]
  (doseq [line lines]
    (let [response (http/post path
                              {:headers {"Content-Type" "application/json"}
                               :body line})]
      (is (= 200 (:status response))))))

(defn- -export-gauge!
  ([service metric-name]
   (-export-gauge! service metric-name {} {}))
  ([service metric-name resource-attrs data-point-attrs]
   (h/export-metrics!
     {:service-name service
      :resource-attrs resource-attrs
      :meter-name "test-meter"
      :metrics [(h/build-gauge-metric
                  {:name metric-name
                   :unit "1"
                   :data-points [{:value 1.0
                                  :time-ns (* (+ fixture-start 1000) 1000000)
                                  :attributes data-point-attrs}]})]})))

(defn- -export-span!
  [service span-name resource-attrs span-attrs]
  (h/export-traces!
    {:service-name service
     :resource-attrs resource-attrs
     :tracer-name "test"
     :spans [{:trace-id "00000000000000000000000000000001"
              :span-id "0000000000000001"
              :name span-name
              :kind :server
              :start-time-ns (* (+ fixture-start 1000) 1000000)
              :end-time-ns (* (+ fixture-start 1100) 1000000)
              :attributes span-attrs
              :status :ok}]}))

(defn- -type-state
  [service]
  (first (filter #(= service (:name %))
                 (services/get-service-type-states (sqlite)))))

(defn- -wait-for-type
  [service expected-type]
  (h/wait-until
    (fn []
      (let [row (services/get-service (sqlite) service)]
        (when (= expected-type (:service_type row)) row)))
    {:label (str service " cached type " expected-type)}))

(defn- -type-fields
  [type label source confidence]
  {:type type
   :type_label label
   :type_source source
   :type_confidence confidence})

;; ---------------------------------------------------------
;; Test

(deftest service-types-test
  (testing "migration adds cached type columns to service_metadata"
    (let [columns (set (map :name
                            (jdbc/execute! (sqlite)
                                           ["PRAGMA table_info(service_metadata)"])))]
      (doseq [column ["service_type" "type_source" "type_confidence"
                      "type_evidence"]]
        (is (contains? columns column) column))))

  (testing "OBI fixture services resolve nginx from k8s container metadata"
    (-post-fixture-lines! "/v1/metrics"
                          (str/split-lines (slurp (-fixture-file "metrics.jsonl"))))
    (-post-fixture-lines! "/v1/traces"
                          (str/split-lines (slurp (-fixture-file "traces.jsonl"))))
    (doseq [service ["edge" "api"]]
      (let [row (-wait-for-type service "nginx")]
        (is (= "k8s" (:type_source row)))
        (is (= "high" (:type_confidence row))))))

  (testing "synthetic evidence resolves with precedence and anti-downgrade"
    ;; OTel SDK language beats DB + K8s; whitespace/case normalized.
    (-export-gauge! "go-checkout"
                    "go.checkout.requests"
                    {"telemetry.sdk.language" " Go "
                     "k8s.container.name" "nginx"}
                    {"db.system" "postgresql"})

    ;; process.runtime.name when telemetry.sdk.language is absent.
    (-export-span! "python-reports"
                   "GET /report"
                   {"process.runtime.name" "Python 3.12"}
                   {"http.request.method" "GET"})

    ;; DB attributes on server metric data points.
    (-export-gauge! "mysql-catalog"
                    "db.server.operation.duration"
                    {}
                    {"db.system" " MySQL "})

    ;; DB server metric name fallback when attributes are absent.
    (-export-gauge! "postgres-warehouse" "postgresql.connections")

    ;; Generic SDK language ignored; K8s container name wins.
    (-export-gauge! "k8s-traefik"
                    "traefik.requests"
                    {"telemetry.sdk.language" "generic"
                     "k8s.container.name" "traefik"}
                    {})

    ;; Client-side DB metric names must not imply a DB server type.
    (-export-gauge! "client-metrics-app"
                    "redis.client.requests"
                    {"telemetry.sdk.language" "generic"
                     "k8s.container.name" "nginx"}
                    {})

    ;; pgsql alias resolves through live ingestion.
    (-export-gauge! "pgsql-warehouse" "pgsql.connections")

    ;; Evidence stores bounded candidates, never raw pod names/image tags.
    (-export-gauge! "k8s-churn"
                    "churn.first"
                    {"telemetry.sdk.language" "generic"
                     "k8s.container.name" "nginx"
                     "k8s.container.image.name" "nginx:1.25"
                     "k8s.pod.name" "churn-pod-abc123"}
                    {})

    ;; DB attribute on a span.
    (-export-span! "mongodb-sessions"
                   "MongoDB find"
                   {}
                   {"db.system" "mongodb"})

    ;; Service-name heuristic only as last resort.
    (-export-gauge! "redis-cache" "cache.hits")

    ;; Unknown / blank values fall back to generic/unknown.
    (-export-gauge! "unknown-app" "custom.gauge")
    (-export-gauge! "blank-attrs"
                    "blank.gauge"
                    {"telemetry.sdk.language" " "
                     "db.system" "other_sql"}
                    {})

    ;; Conflicting later SDK language must not overwrite a known type.
    (-export-gauge! "conflict-otel"
                    "conflict.first"
                    {"telemetry.sdk.language" "java"}
                    {})
    (-wait-for-type "conflict-otel" "java")
    (-export-gauge! "conflict-otel"
                    "conflict.second"
                    {"telemetry.sdk.language" "python"}
                    {})
    (h/wait-until
      (fn []
        (str/includes? (:type_evidence (-type-state "conflict-otel")) "python"))
      {:label "conflict-otel accumulates python evidence"})
    (is (= "java" (:service_type (services/get-service (sqlite) "conflict-otel")))
        "a weaker/conflicting fallback must not replace a known specific type")

    (doseq [[service expected]
            [["go-checkout" (-type-fields "go" "Go" "otel_sdk" "high")]
             ["python-reports" (-type-fields "python" "Python" "process_runtime" "high")]
             ["mysql-catalog" (-type-fields "mysql" "MySQL" "db_attributes" "high")]
             ["postgres-warehouse" (-type-fields "postgresql" "PostgreSQL" "db_server_metrics" "medium")]
             ["k8s-traefik" (-type-fields "traefik" "Traefik" "k8s" "high")]
             ["client-metrics-app" (-type-fields "nginx" "nginx" "k8s" "high")]
             ["pgsql-warehouse" (-type-fields "postgresql" "PostgreSQL" "db_server_metrics" "medium")]
             ["k8s-churn" (-type-fields "nginx" "nginx" "k8s" "high")]
             ["mongodb-sessions" (-type-fields "mongodb" "MongoDB" "db_attributes" "high")]
             ["redis-cache" (-type-fields "redis" "Redis" "heuristic" "low")]
             ["unknown-app" (-type-fields "generic" "Service" "unknown" "low")]
             ["blank-attrs" (-type-fields "generic" "Service" "unknown" "low")]
             ["conflict-otel" (-type-fields "java" "Java" "otel_sdk" "high")]]]
      (-wait-for-type service (:type expected))
      (let [row (services/get-service (sqlite) service)]
        (is (= (:type expected) (:service_type row)) service)
        (is (= (:type_source expected) (:type_source row)) service)
        (is (= (:type_confidence expected) (:type_confidence row)) service))))

  (testing "pod/image churn does not retain raw telemetry values"
    (let [evidence (:type_evidence (-type-state "k8s-churn"))]
      (is (string? evidence))
      (is (not (str/includes? evidence "churn-pod-abc123")))
      (is (not (str/includes? evidence "nginx:1.25")))
      (is (< (count evidence) 300))))

  (testing "malformed image metadata does not stop catalog discovery"
    (-export-span! "malformed-image-bool"
                   "GET /bad-image"
                   {"k8s.container.image.name" true}
                   {})
    (-export-span! "malformed-image-at"
                   "GET /bad-image"
                   {"k8s.container.image.name" "@"}
                   {})
    (-export-gauge! "post-malformed-service"
                    "post.malformed.requests"
                    {"k8s.container.name" "nginx"}
                    {})
    (is (= "nginx"
           (:service_type (-wait-for-type "post-malformed-service" "nginx"))))
    (doseq [service ["malformed-image-bool" "malformed-image-at"]]
      (is (= "generic"
             (:service_type (-wait-for-type service "generic")))
          service))
    (let [names (set (map :name (:services (:body (-summary)))))]
      (is (contains? names "post-malformed-service"))
      (is (contains? names "malformed-image-bool"))
      (is (contains? names "malformed-image-at"))))

  (testing "summary and overview read cached catalog values"
    (let [response (-summary)
          entries (:services (:body response))]
      (is (= 200 (h/status response)))
      (doseq [[service expected]
              [["edge" (-type-fields "nginx" "nginx" "k8s" "high")]
               ["api" (-type-fields "nginx" "nginx" "k8s" "high")]
               ["go-checkout" (-type-fields "go" "Go" "otel_sdk" "high")]
               ["python-reports" (-type-fields "python" "Python" "process_runtime" "high")]
               ["mysql-catalog" (-type-fields "mysql" "MySQL" "db_attributes" "high")]
               ["postgres-warehouse" (-type-fields "postgresql" "PostgreSQL" "db_server_metrics" "medium")]
               ["k8s-traefik" (-type-fields "traefik" "Traefik" "k8s" "high")]
               ["client-metrics-app" (-type-fields "nginx" "nginx" "k8s" "high")]
               ["pgsql-warehouse" (-type-fields "postgresql" "PostgreSQL" "db_server_metrics" "medium")]
               ["k8s-churn" (-type-fields "nginx" "nginx" "k8s" "high")]
               ["mongodb-sessions" (-type-fields "mongodb" "MongoDB" "db_attributes" "high")]
               ["redis-cache" (-type-fields "redis" "Redis" "heuristic" "low")]
               ["unknown-app" (-type-fields "generic" "Service" "unknown" "low")]]]
        (let [entry (-find-service entries service)]
          (is (some? entry) service)
          (is (= expected
                 (select-keys entry [:type :type_label :type_source :type_confidence]))
              service))))

    (let [overview (:body (h/get-json (-overview-url "edge")))]
      (is (= 200 (h/status (h/get-json (-overview-url "edge")))))
      (is (= (-type-fields "nginx" "nginx" "k8s" "high")
             (select-keys overview [:type :type_label :type_source :type_confidence]))))

    (testing "catalog-only service uses cached type with no raw telemetry"
      (let [now (System/currentTimeMillis)]
        (services/upsert-services! (sqlite) ["cached-catalog-service"] now)
        (services/update-service-types!
          (sqlite)
          [{:service "cached-catalog-service"
            :service_type "rust"
            :type_source "heuristic"
            :type_confidence "low"
            :type_evidence (service-type/evidence->json service-type/empty-evidence)
            :updated_at now}]))
      (let [entry (-find-service (:services (:body (-summary))) "cached-catalog-service")
            overview (h/get-json (-overview-url "cached-catalog-service"))]
        (is (= (-type-fields "rust" "Rust" "heuristic" "low")
               (select-keys entry [:type :type_label :type_source :type_confidence])))
        (is (= 200 (h/status overview)))
        (is (= "no_data" (get-in overview [:body :coverage :status])))
        (is (= (-type-fields "rust" "Rust" "heuristic" "low")
               (select-keys (:body overview)
                            [:type :type_label :type_source :type_confidence])))))

    (testing "GET /api/services exposes additive type fields"
      (let [response (h/get-json "/api/services")
            edge (first (filter #(= "edge" (:name %)) (:body response)))
            cached (first (filter #(= "cached-catalog-service" (:name %)) (:body response)))]
        (is (= 200 (h/status response)))
        (is (= (-type-fields "nginx" "nginx" "k8s" "high")
               (select-keys edge [:type :type_label :type_source :type_confidence])))
        (is (= "rust" (:type cached)))
        (is (not (contains? edge :service_type)))))

    (testing "unknown service overview remains 404"
      (let [response (h/get-json (-overview-url "never-seen-service"))]
        (is (= 404 (h/status response)))
        (is (= "service_not_found" (get-in response [:body :error]))))))

  (testing "GC deletes the cached catalog type with the service row"
    (jdbc/execute!
      (sqlite)
      ["UPDATE service_metadata SET last_seen_at = ? WHERE service = ?"
       (- (System/currentTimeMillis) (* 60 24 60 60 1000))
       "redis-cache"])
    (let [result (catalog-gc/run-gc!
                   {:sqlite (sqlite)
                    :duckdb-writer-events (:db/duckdb-writer-events h/*system*)}
                   30)]
      (is (contains? (set (:services result)) "redis-cache")))
    (is (nil? (services/get-service (sqlite) "redis-cache")))
    (let [entry (-find-service (:services (:body (-summary))) "redis-cache")]
      (is (some? entry))
      (is (= "generic" (:type entry)))
      (is (= "unknown" (:type_source entry))))))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (require '[kaocha.repl :as k])
  (k/run #'service-types-test)

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
