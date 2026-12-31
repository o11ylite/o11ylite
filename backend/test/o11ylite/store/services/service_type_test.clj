;; ---------------------------------------------------------
;; o11ylite.store.services.service-type-test
;;
;; Unit tests for bounded service type evidence, precedence and fallbacks.
;; ---------------------------------------------------------

(ns o11ylite.store.services.service-type-test
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [o11ylite.store.services.service-type :as service-type]))

;; ---------------------------------------------------------
;; Helpers

(defn- -type
  [evidence]
  (service-type/derive-type evidence))

;; ---------------------------------------------------------
;; Tests

(deftest evidence-extraction-test
  (testing "raw event attributes are reduced to normalized candidate type ids"
    (let [evidence (service-type/event-evidence
                     {:service "edge"
                      :name "GET /"
                      :attr.telemetry.sdk.language " Generic "
                      :attr.k8s.container.name "Nginx"
                      :attr.k8s.deployment.name "edge"
                      :attr.db.system "PostgreSQL"})]
      (is (= #{} (:sdk-language-types evidence))
          "telemetry.sdk.language=generic is not a runtime")
      (is (= #{"nginx"} (:k8s-container-types evidence)))
      (is (= #{} (:k8s-workload-types evidence))
          "non-type workload names are not retained")
      (is (= #{"postgresql"} (:db-attribute-types evidence)))
      (is (empty? (:db-metric-types evidence)))))

  (testing "metric data points include only recognized server metric clues"
    (let [evidence (service-type/data-point-evidence
                     {:service "db"
                      :name "postgresql.connections"
                      :attr.db.system "postgres"})]
      (is (= #{"postgresql"} (:db-attribute-types evidence)))
      (is (= #{"postgresql"} (:db-metric-types evidence))))

    (is (= #{"postgresql"}
           (:db-metric-types
             (service-type/data-point-evidence
               {:service "db" :name "pgsql.connections"}))))

    (is (empty? (:db-metric-types
                  (service-type/data-point-evidence
                    {:service "api" :name "http.server.request.duration"}))))

    (is (empty? (:db-metric-types
                  (service-type/data-point-evidence
                    {:service "db" :name "db.server.operation.duration"})))
        "DB server metric name without a DB type clue is not guessed")

    (testing "client-only metrics do not imply DB server types"
      (doseq [metric-name ["redis.client.requests"
                           "kafka.producer.records"
                           "kafka.consumer.lag"
                           "mysql.client.queries"
                           "postgresql.client.connections"]]
        (is (empty? (:db-metric-types
                      (service-type/data-point-evidence
                        {:service "app" :name metric-name})))
            metric-name))))

  (testing "client metrics fall back to Kubernetes evidence instead of DB type"
    (let [evidence (service-type/data-point-evidence
                     {:name "redis.client.requests"
                      :attr.k8s.container.name "nginx"})]
      (is (= {:type "nginx"
              :type_label "nginx"
              :type_source "k8s"
              :type_confidence "high"}
             (-type (assoc evidence :service-name "client-app"))))))

  (testing "string attribute keys are accepted"
    (let [evidence (service-type/event-evidence
                     {"service" "api"
                      "attr.k8s.container.name" "traefik"})]
      (is (= #{"traefik"} (:k8s-container-types evidence)))))

  (testing "image names resolve repository clues without retaining tags"
    (doseq [[image expected]
            [["docker.io/library/nginx:1.25" "nginx"]
             ["bitnami/postgresql@sha256:abc" "postgresql"]
             ["mcr.microsoft.com/dotnet/aspnet:8.0" "dotnet"]]]
      (let [evidence (service-type/event-evidence
                       {:attr.k8s.container.image.name image})]
        (is (= #{expected} (:k8s-container-types evidence)) image)
        (let [json (service-type/evidence->json evidence)]
          (is (not (str/includes? json "1.25")) image)
          (is (not (str/includes? json "sha256")) image)))))

  (testing "malformed image values are ignored safely"
    (doseq [bad-value [true 123 "@" " : " nil]]
      (is (= #{} (:k8s-container-types
                   (service-type/event-evidence
                     {:attr.k8s.container.image.name bad-value})))
          (pr-str bad-value))))

  (testing "repeated pod/image churn produces identical bounded evidence"
    (let [event-for (fn [pod image]
                      {:service "edge"
                       :attr.telemetry.sdk.language "generic"
                       :attr.k8s.container.name "nginx"
                       :attr.k8s.container.image.name image
                       :attr.k8s.pod.name pod})
          first-event (service-type/event-evidence (event-for "edge-abc123" "nginx:1.25"))
          churned (reduce (fn [evidence i]
                            (service-type/merge-evidence
                              evidence
                              (service-type/event-evidence
                                (event-for (str "edge-pod-" i) (str "nginx:1." i)))))
                          first-event
                          (range 100))
          json (service-type/evidence->json churned)]
      (is (= first-event churned)
          "changing pod names and image tags must not grow evidence")
      (is (= #{:sdk-language-types :runtime-name-types :db-attribute-types
               :k8s-container-types :k8s-workload-types :executable-types
               :db-metric-types}
             (set (keys churned))))
      (is (not (str/includes? json "edge-pod-")))
      (is (not (str/includes? json "nginx:1.")))
      (is (< (count json) 200)))))

(deftest evidence-merge-and-json-test
  (testing "merge unions normalized candidate sets key-by-key"
    (let [merged (service-type/merge-evidence
                   {:sdk-language-types #{"java"}
                    :db-attribute-types #{"postgresql"}}
                   {:sdk-language-types #{"python"}
                    :k8s-container-types #{"nginx"}})]
      (is (= #{"java" "python"} (:sdk-language-types merged)))
      (is (= #{"postgresql"} (:db-attribute-types merged)))
      (is (= #{"nginx"} (:k8s-container-types merged)))))

  (testing "evidence JSON round-trips and invalid data degrades safely"
    (let [evidence {:sdk-language-types #{"go"}
                    :k8s-container-types #{"nginx"}}]
      (is (= (service-type/merge-evidence evidence evidence)
             (service-type/json->evidence
               (service-type/evidence->json evidence)))))
    (is (= service-type/empty-evidence
           (service-type/json->evidence "not json")))
    (is (= service-type/empty-evidence
           (service-type/json->evidence nil)))
    (is (= {:sdk-language-types #{"java"}}
           (select-keys
             (service-type/json->evidence
               "{\"sdk-language-types\":[\"java\",\"bogus\",\"generic\"]}")
             [:sdk-language-types]))
        "unrecognized/raw values are filtered on load")))

(deftest otel-precedence-test
  (testing "explicit SDK language wins over DB, K8s and heuristic signals"
    (is (= {:type "go"
            :type_label "Go"
            :type_source "otel_sdk"
            :type_confidence "high"}
           (-type {:service-name "orders-api"
                   :sdk-language-types #{"go"}
                   :runtime-name-types #{"nodejs"}
                   :db-attribute-types #{"postgresql"}
                   :k8s-container-types #{"nginx"}
                   :executable-types #{"python"}}))))

  (testing "runtime name is used when no SDK language candidate exists"
    (is (= {:type "python"
            :type_label "Python"
            :type_source "process_runtime"
            :type_confidence "high"}
           (-type {:runtime-name-types #{"python"}
                   :db-attribute-types #{"mysql"}})))
    (is (= "java" (:type (-type {:runtime-name-types #{"java"}}))))
    (is (= #{"java"}
           (:runtime-name-types
             (service-type/event-evidence
               {:attr.process.runtime.name "OpenJDK 64-Bit Server VM"})))))

  (testing "telemetry.sdk.language=generic is not treated as a runtime"
    (is (= {:type "generic"
            :type_label "Service"
            :type_source "unknown"
            :type_confidence "low"}
           (-type {:service-name "edge" :sdk-language-types #{}}))))

  (testing "unsupported SDK language falls through to lower-precedence signals"
    (is (empty? (:sdk-language-types
                  (service-type/event-evidence
                    {:attr.telemetry.sdk.language "cobol"}))))
    (is (= "postgresql"
           (:type (-type {:db-attribute-types #{"postgresql"}})))))

  (testing "conflicting SDK languages are ambiguous and fall through"
    (is (= "mysql"
           (:type (-type {:sdk-language-types #{"java" "python"}
                          :db-attribute-types #{"mysql"}}))))
    (is (= "generic"
           (:type (-type {:sdk-language-types #{"java" "python"}}))))))

(deftest db-precedence-test
  (testing "db attributes are normalized and beat Kubernetes metadata"
    (is (= {:type "postgresql"
            :type_label "PostgreSQL"
            :type_source "db_attributes"
            :type_confidence "high"}
           (-type {:service-name "edge"
                   :db-attribute-types #{"postgresql"}
                   :k8s-container-types #{"nginx"}})))
    (is (= #{"mysql"} (:db-attribute-types
                        (service-type/event-evidence {:attr.db.system "MySQL"}))))
    (is (= #{"mongodb"} (:db-attribute-types
                          (service-type/event-evidence {:attr.db.system "mongo"}))))
    (is (= #{"redis"} (:db-attribute-types
                        (service-type/event-evidence {:attr.db.system "redis"})))))

  (testing "messaging.system=kafka resolves kafka"
    (is (= {:type "kafka"
            :type_label "Kafka"
            :type_source "db_attributes"
            :type_confidence "high"}
           (-type {:db-attribute-types #{"kafka"}}))))

  (testing "recognized DB server metric names resolve with medium confidence"
    (is (= {:type "postgresql"
            :type_label "PostgreSQL"
            :type_source "db_server_metrics"
            :type_confidence "medium"}
           (-type {:db-metric-types #{"postgresql"}
                   :k8s-container-types #{"nginx"}}))))

  (testing "db.system.name on db.server metrics resolves via attributes"
    (is (= {:type "postgresql"
            :type_label "PostgreSQL"
            :type_source "db_attributes"
            :type_confidence "high"}
           (-type {:db-attribute-types #{"postgresql"}
                   :db-metric-types #{"postgresql"}}))))

  (testing "conflicting DB systems are ambiguous and fall through"
    (is (= "nginx"
           (:type (-type {:db-attribute-types #{"mysql" "postgresql"}
                          :k8s-container-types #{"nginx"}}))))))

(deftest k8s-and-heuristic-test
  (testing "OBI-style container metadata identifies nginx despite generic SDK"
    (is (= {:type "nginx"
            :type_label "nginx"
            :type_source "k8s"
            :type_confidence "high"}
           (-type {:service-name "edge"
                   :sdk-language-types #{}
                   :k8s-container-types #{"nginx"}
                   :k8s-workload-types #{}}))))

  (testing "workload names are lower confidence than container names"
    (let [evidence (service-type/event-evidence
                     {:attr.k8s.container.name "app"
                      :attr.k8s.deployment.name "postgres"})]
      (is (= #{} (:k8s-container-types evidence)))
      (is (= #{"postgresql"} (:k8s-workload-types evidence)))
      (is (= {:type "postgresql"
              :type_label "PostgreSQL"
              :type_source "k8s"
              :type_confidence "medium"}
             (-type evidence)))))

  (testing "heuristic uses service/executable name only as a last resort"
    (is (= {:type "redis"
            :type_label "Redis"
            :type_source "heuristic"
            :type_confidence "low"}
           (-type {:service-name "redis-cache"})))
    (is (= "python"
           (:type (-type {:service-name "orders-api"
                          :executable-types #{"python"}}))))
    (is (= "nodejs"
           (:type (-type {:service-name "javascript-api"}))))
    (is (= "dotnet"
           (:type (-type {:service-name "my-.net-api"})))))

  (testing "unknown, blank and conflicting clues fall back to generic/unknown"
    (is (= service-type/generic-type-info
           (-type {})))
    (is (= service-type/generic-type-info
           (-type (service-type/event-evidence
                    {:attr.telemetry.sdk.language " "
                     :attr.db.system ""
                     :attr.k8s.container.name " "}))))
    (is (= service-type/generic-type-info
           (-type {:service-name "edge"
                   :k8s-container-types #{"nginx" "traefik"}})))))

(deftest cached-type-resolution-test
  (testing "cached rows convert to API type fields with safe fallbacks"
    (is (= {:type "go"
            :type_label "Go"
            :type_source "otel_sdk"
            :type_confidence "high"}
           (service-type/type-info-from-row
             {:service_type "go"
              :type_source "otel_sdk"
              :type_confidence "high"})))
    (is (= service-type/generic-type-info
           (service-type/type-info-from-row {})))
    (is (= service-type/generic-type-info
           (service-type/type-info-from-row
             {:service_type "not-a-type"
              :type_source "k8s"
              :type_confidence "high"}))))

  (testing "a weaker or generic resolution never overwrites a known type"
    (let [existing (service-type/type-info-from-row
                     {:service_type "nginx"
                      :type_source "k8s"
                      :type_confidence "high"})]
      (is (= existing
             (service-type/resolve-type-info
               "edge" {:sdk-language-types #{}} existing)))
      (is (= existing
             (service-type/resolve-type-info "edge" {} existing)))
      (is (= "go"
             (:type (service-type/resolve-type-info
                      "edge"
                      {:sdk-language-types #{"go"}
                       :k8s-container-types #{"nginx"}}
                      existing)))))

    (testing "a conflicting fallback does not downgrade a stronger explicit type"
      (let [existing (service-type/type-info-from-row
                       {:service_type "go"
                        :type_source "otel_sdk"
                        :type_confidence "high"})
            evidence {:sdk-language-types #{"java" "python"}
                      :db-attribute-types #{"mysql"}}]
        (is (= existing
               (service-type/resolve-type-info "api" evidence existing)))))))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (require '[kaocha.repl :as k])
  (k/run #'evidence-extraction-test)

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
