;; ---------------------------------------------------------
;; o11ylite.store.services.service-type
;;
;; Derives a presentation service type (runtime language or infrastructure
;; component) from telemetry evidence and persists it with the service
;; catalog (service_metadata).
;;
;; Evidence is accumulated from ingested events and metric data points by
;; the telemetry-catalog buffer, merged with stored evidence, and resolved
;; with precedence (strongest first):
;;   1. Explicit OTel/SDK attributes: telemetry.sdk.language,
;;      process.runtime.name/description
;;   2. DB/protocol attributes: db.system, db.system.name,
;;      messaging.system, plus DB server metric names
;;   3. Kubernetes/workload metadata: container names/images, workload names
;;   4. Low-confidence heuristic from executable name and service name
;;   5. Generic fallback with source `unknown`
;;
;; Evidence stores only bounded, normalized candidate type ids per source
;; (never raw attribute values such as pod names, image tags, or commands).
;; This preserves ambiguity and precedence while keeping stored evidence
;; small and stable across pod/version churn.
;;
;; The type is presentation-only enrichment: it never affects service
;; identity or grouping. Values are normalized (trimmed, lower-cased) and
;; unknown or conflicting values are ignored rather than guessed. A weaker
;; or generic resolution never overwrites an existing more specific type.
;;
;; API handlers read only the cached columns from SQLite; rows without cached
;; type fields fall back to generic until the service is observed again.
;; ---------------------------------------------------------

(ns o11ylite.store.services.service-type
  (:require
    [clojure.string :as str]
    [jsonista.core :as json]))

;; ---------------------------------------------------------
;; Type Vocabulary

(def empty-evidence
  "Empty accumulated evidence: normalized candidate type ids per source."
  {:sdk-language-types #{}
   :runtime-name-types #{}
   :db-attribute-types #{}
   :k8s-container-types #{}
   :k8s-workload-types #{}
   :executable-types #{}
   :db-metric-types #{}})

(def generic-type-info
  "Type info returned when no reliable type signal is available."
  {:type "generic"
   :type_label "Service"
   :type_source "unknown"
   :type_confidence "low"})

(def ^:private type-labels
  "Stable type id -> human label shown in the UI."
  {"go" "Go"
   "java" "Java"
   "python" "Python"
   "nodejs" "Node.js"
   "dotnet" ".NET"
   "ruby" "Ruby"
   "php" "PHP"
   "rust" "Rust"
   "nginx" "nginx"
   "traefik" "Traefik"
   "envoy" "Envoy"
   "kafka" "Kafka"
   "mysql" "MySQL"
   "postgresql" "PostgreSQL"
   "mongodb" "MongoDB"
   "redis" "Redis"
   "generic" "Service"})

(def ^:private candidate-type-ids
  (disj (set (keys type-labels)) "generic"))

(def ^:private runtime-aliases
  "Normalized runtime/SDK language values mapped to stable type ids."
  {"go" "go"
   "golang" "go"
   "java" "java"
   "jvm" "java"
   "openjdk" "java"
   "graalvm" "java"
   "python" "python"
   "python3" "python"
   "py" "python"
   "nodejs" "nodejs"
   "node" "nodejs"
   "node.js" "nodejs"
   "javascript" "nodejs"
   "dotnet" "dotnet"
   ".net" "dotnet"
   "csharp" "dotnet"
   "c#" "dotnet"
   "ruby" "ruby"
   "php" "php"
   "rust" "rust"})

(def ^:private db-aliases
  "Normalized db.system / messaging.system values mapped to stable type ids."
  {"postgresql" "postgresql"
   "postgres" "postgresql"
   "pgsql" "postgresql"
   "mysql" "mysql"
   "mongodb" "mongodb"
   "mongo" "mongodb"
   "redis" "redis"
   "kafka" "kafka"
   "apache_kafka" "kafka"})

(def ^:private name-token-aliases
  "Tokens found in container/image/workload/executable/service names."
  {"nginx" "nginx"
   "traefik" "traefik"
   "envoy" "envoy"
   "envoyproxy" "envoy"
   "kafka" "kafka"
   "mysql" "mysql"
   "postgres" "postgresql"
   "postgresql" "postgresql"
   "pgsql" "postgresql"
   "mongodb" "mongodb"
   "mongo" "mongodb"
   "redis" "redis"
   "go" "go"
   "golang" "go"
   "java" "java"
   "jvm" "java"
   "openjdk" "java"
   "graalvm" "java"
   "python" "python"
   "python3" "python"
   "py" "python"
   "node" "nodejs"
   "nodejs" "nodejs"
   "javascript" "nodejs"
   "dotnet" "dotnet"
   "csharp" "dotnet"
   "ruby" "ruby"
   "php" "php"
   "rust" "rust"})

(def ^:private db-name-types
  #{"mysql" "postgresql" "mongodb" "redis" "kafka"})

(def ^:private source-ranks
  {"otel_sdk" 6
   "process_runtime" 5
   "db_attributes" 4
   "db_server_metrics" 3
   "k8s" 2
   "heuristic" 1
   "unknown" 0})

(def ^:private confidence-ranks
  {"high" 3
   "medium" 2
   "low" 1})

;; ---------------------------------------------------------
;; Value Normalization

(defn- -normalize-value
  "Trim and lower-case a telemetry value; blank values become nil."
  [v]
  (when (some? v)
    (let [s (-> (str v) str/trim str/lower-case)]
      (when-not (str/blank? s) s))))

(defn- -sdk-language-type
  [value]
  (get runtime-aliases (-normalize-value value)))

(defn- -runtime-name-type
  [value]
  (when-let [s (-normalize-value value)]
    (or (get runtime-aliases s)
        (cond
          (re-find #"^(?:openjdk|java|jvm|graalvm)(?:[^a-z]|$)" s) "java"
          (re-find #"^c?python" s) "python"
          (re-find #"^ruby" s) "ruby"
          (re-find #"^php" s) "php"
          (re-find #"^rust" s) "rust"
          (re-find #"^(?:microsoft )?(?:dotnet|\.net|clr)(?:[^a-z]|$)" s) "dotnet"
          (re-find #"^go(?:[0-9.]*)$" s) "go"
          :else nil))))

(defn- -db-system-type
  [value]
  (get db-aliases (-normalize-value value)))

(defn- -clue-tokens
  [value]
  (when-let [s (-normalize-value value)]
    (let [normalized (-> s
                         (str/replace #"(?i)(^|[^a-z0-9])(?:\.net|dot[-_.]?net|csharp)([^a-z0-9]|$)"
                                      " dotnet ")
                         (str/replace #"(?i)(^|[^a-z0-9])node[._-]?js([^a-z0-9]|$)"
                                      " nodejs ")
                         (str/replace #"(?i)(^|[^a-z0-9])c#([^a-z0-9]|$)" " dotnet "))]
      (->> (str/split normalized #"[^a-z0-9]+")
           (remove str/blank?)
           set))))

(defn- -clue-types
  [value]
  (into #{} (keep #(get name-token-aliases %)) (-clue-tokens value)))

(defn- -image-repo
  [image]
  (when (some? image)
    (let [s (-> (str image) str/trim)]
      (when-not (str/blank? s)
        (let [without-digest (first (str/split s #"@"))
              repo (some-> without-digest
                           (str/replace #":[^/]*$" "")
                           str/trim)]
          (when-not (str/blank? repo)
            repo))))))

(defn- -image-types
  [value]
  (-clue-types (-image-repo value)))

(def ^:private db-server-metric-patterns
  "Recognized server-side DB/broker metric name patterns. Client-side names
   such as redis.client.requests or kafka.producer.records do not qualify."
  [#"^db\.server\."
   #"^(?:mysql|postgresql|postgres|pgsql|mongodb|mongo|redis|kafka)\.(?:connections?|queries|query|operations?|operation|server|replication|brokers?|topics?|partitions?|groups?|messages?|memory|uptime|commands?|lag)(?:\.|$)"])

(defn- -recognized-db-server-metric?
  [metric-name]
  (when-let [s (-normalize-value metric-name)]
    (boolean (some #(re-find % s) db-server-metric-patterns))))

(defn- -metric-name-types
  [metric-name]
  (if (-recognized-db-server-metric? metric-name)
    (let [tokens (into #{} (keep #(get name-token-aliases %)) (-clue-tokens metric-name))]
      (into #{} (filter db-name-types) tokens))
    #{}))

;; ---------------------------------------------------------
;; Evidence Extraction (bounded candidate type ids)

(defn- -typed-set
  [type-id]
  (when type-id #{type-id}))

(defn- -attr-field
  "Precompute keyword and string attribute keys for hot-path lookups."
  [attr]
  (let [k (str "attr." attr)]
    [(keyword k) k]))

(def ^:private attr-specs
  "Attribute sources extracted from raw OTLP event/metric maps. Each attribute
   is stored as attr.<name> by ingestion and reduced to candidate type ids."
  (mapv (fn [spec]
          (assoc spec :fields (mapv -attr-field (:attrs spec))))
        [{:key :sdk-language-types
          :attrs ["telemetry.sdk.language"]
          :parse #(-typed-set (-sdk-language-type %))}
         {:key :runtime-name-types
          :attrs ["process.runtime.name" "process.runtime.description"]
          :parse #(-typed-set (-runtime-name-type %))}
         {:key :db-attribute-types
          :attrs ["db.system" "db.system.name" "messaging.system" "messaging.system.name"]
          :parse #(-typed-set (-db-system-type %))}
         {:key :k8s-container-types
          :attrs ["k8s.container.name"]
          :parse -clue-types}
         {:key :k8s-container-types
          :attrs ["k8s.container.image.name" "container.image.name"]
          :parse -image-types}
         {:key :k8s-workload-types
          :attrs ["k8s.deployment.name" "k8s.statefulset.name" "k8s.daemonset.name"
                  "k8s.job.name" "k8s.cronjob.name" "k8s.replicaset.name"
                  "k8s.owner.name" "k8s.pod.name"]
          :parse -clue-types}
         {:key :executable-types
          :attrs ["process.executable.name" "process.command"]
          :parse -clue-types}]))

(defn- -raw-attr
  "Read an attribute from a raw event/data-point map, accepting keyword or
   string attr keys."
  [raw [keyword-key string-key]]
  (or (get raw keyword-key)
      (get raw string-key)))

(defn- -raw-evidence
  "Extract bounded, normalized evidence from one raw event/data-point map."
  [raw include-metric-name?]
  (let [base (reduce
               (fn [ev {:keys [key fields parse]}]
                 (reduce
                   (fn [acc field]
                     (if-let [value (-raw-attr raw field)]
                       (if-let [types (not-empty (parse value))]
                         (update acc key into types)
                         acc)
                       acc))
                   ev
                   fields))
               empty-evidence
               attr-specs)]
    (if (and include-metric-name? (string? (:name raw)))
      (let [types (-metric-name-types (:name raw))]
        (if (seq types)
          (update base :db-metric-types into types)
          base))
      base)))

(defn event-evidence
  "Extract bounded candidate-type evidence from one ingested raw event map."
  [event]
  (-raw-evidence event false))

(defn data-point-evidence
  "Extract bounded candidate-type evidence from one ingested metric data point."
  [data-point]
  (-raw-evidence data-point true))

(defn merge-evidence
  "Union two normalized evidence maps key-by-key."
  ([] empty-evidence)
  ([a b]
   (reduce (fn [acc k]
             (assoc acc k (into (set (get a k #{}))
                                (get b k #{}))))
           empty-evidence
           (keys empty-evidence))))

(defn evidence->json
  "Serialize normalized evidence for storage in service_metadata.type_evidence."
  [evidence]
  (json/write-value-as-string
    (into {}
          (map (fn [k]
                 [(name k) (vec (sort (get evidence k #{})))]))
          (keys empty-evidence))))

(defn json->evidence
  "Parse stored type_evidence JSON back into a normalized evidence map.
   Invalid, missing, or unrecognized data becomes empty evidence."
  [json-str]
  (if (str/blank? json-str)
    empty-evidence
    (try
      (let [parsed (json/read-value json-str json/keyword-keys-object-mapper)]
        (if (map? parsed)
          (reduce-kv
            (fn [acc k v]
              (if (and (contains? empty-evidence k) (sequential? v))
                (assoc acc k
                       (->> v
                            (keep -normalize-value)
                            (filter #(contains? candidate-type-ids %))
                            (into #{})))
                acc))
            empty-evidence
            parsed)
          empty-evidence))
      (catch Exception _
        empty-evidence))))

;; ---------------------------------------------------------
;; Derivation

(defn- -result
  [type source confidence]
  {:type type
   :type_label (get type-labels type)
   :type_source source
   :type_confidence confidence})

(defn- -single-type
  "Return the sole type in a set, or nil when empty or conflicting."
  [types]
  (when (= 1 (count types))
    (first types)))

(defn- -resolve-otel
  [evidence]
  (let [sdk-types (:sdk-language-types evidence)]
    (if (seq sdk-types)
      (when-let [type-id (-single-type sdk-types)]
        (-result type-id "otel_sdk" "high"))
      (when-let [type-id (-single-type (:runtime-name-types evidence))]
        (-result type-id "process_runtime" "high")))))

(defn- -resolve-db
  [evidence]
  (let [db-types (:db-attribute-types evidence)]
    (if (seq db-types)
      (when-let [type-id (-single-type db-types)]
        (-result type-id "db_attributes" "high"))
      (when-let [type-id (-single-type (:db-metric-types evidence))]
        (-result type-id "db_server_metrics" "medium")))))

(defn- -resolve-k8s
  [evidence]
  (let [container-types (:k8s-container-types evidence)]
    (if (seq container-types)
      (when-let [type-id (-single-type container-types)]
        (-result type-id "k8s" "high"))
      (when-let [type-id (-single-type (:k8s-workload-types evidence))]
        (-result type-id "k8s" "medium")))))

(defn- -resolve-heuristic
  [evidence]
  (let [types (into (set (:executable-types evidence))
                    (-clue-types (:service-name evidence)))]
    (when-let [type-id (-single-type types)]
      (-result type-id "heuristic" "low"))))

(defn derive-type
  "Derive type info from normalized evidence.

   Returns {:type :type_label :type_source :type_confidence}. Falls back to
   the generic/unknown type when no supported signal resolves unambiguously."
  [evidence]
  (or (-resolve-otel evidence)
      (-resolve-db evidence)
      (-resolve-k8s evidence)
      (-resolve-heuristic evidence)
      generic-type-info))

(defn- -type-strength
  [{:keys [type_source type_confidence]}]
  (+ (* 10 (get source-ranks type_source 0))
     (get confidence-ranks type_confidence 1)))

(defn resolve-type-info
  "Resolve type info from cumulative evidence for `service`.

   `existing-type-info` is the previously cached type. A generic/unknown or
   weaker result never overwrites a more specific existing type."
  [service evidence existing-type-info]
  (let [fresh (derive-type (assoc evidence :service-name service))
        existing (or existing-type-info generic-type-info)
        fresh-generic? (= "generic" (:type fresh))
        existing-generic? (= "generic" (:type existing))]
    (cond
      (and fresh-generic? (not existing-generic?))
      existing

      (and (not fresh-generic?)
           (not existing-generic?)
           (< (-type-strength fresh) (-type-strength existing)))
      existing

      :else
      fresh)))

;; ---------------------------------------------------------
;; Cached Row Conversion

(defn type-info-from-row
  "Convert cached service_metadata columns into API type fields.

   Missing, blank or unrecognized cached values fall back to generic/unknown."
  [row]
  (let [type-id (some-> (:service_type row) -normalize-value)
        type-id (when (contains? type-labels type-id) type-id)]
    (if type-id
      (let [source (or (some-> (:type_source row) -normalize-value) "unknown")
            confidence (let [c (some-> (:type_confidence row) -normalize-value)]
                         (if (contains? confidence-ranks c) c "low"))]
        {:type type-id
         :type_label (get type-labels type-id)
         :type_source source
         :type_confidence confidence})
      generic-type-info)))

(defn type-info->columns
  "Convert API type info into service_metadata column values."
  [type-info]
  {:service_type (:type type-info)
   :type_source (:type_source type-info)
   :type_confidence (:type_confidence type-info)})

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (event-evidence
    {:service "edge"
     :attr.telemetry.sdk.language "generic"
     :attr.k8s.container.name "nginx"})
  (derive-type {:service-name "edge" :k8s-container-types #{"nginx"}})

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
