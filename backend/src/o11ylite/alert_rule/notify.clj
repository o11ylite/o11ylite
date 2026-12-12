;; ---------------------------------------------------------
;; o11ylite.alert-rule.notify
;;
;; Alertmanager-compatible webhook notification dispatch.
;;
;; One POST per rule per send, carrying every instance of that rule to
;; notify in the Alertmanager `alerts` array. Each entry has its own
;; status/labels/annotations/startsAt/endsAt/generatorURL, so a grouped
;; rule reports per-group fire/resolve in a single request and an
;; ungrouped rule degenerates to an array-of-one.
;;
;; Alertmanager resolves an alert it has not heard about within its
;; resolve_timeout (5 minutes by default), so a zero endsAt is never sent.
;; A firing entry carries endsAt = now + 4 x max(resend interval, rule
;; eval interval), the same horizon Prometheus uses; a resolved entry
;; carries the time the instance resolved. Firing instances are re-sent on
;; the resend interval by o11ylite.alert-rule.resend, with the same labels
;; and startsAt every time so Alertmanager treats them as the same alert.
;; ---------------------------------------------------------

(ns o11ylite.alert-rule.notify
  (:require
    [babashka.http-client :as http]
    [clojure.string :as str]
    [jsonista.core :as json]
    [o11ylite.util.telemetry :as telemetry]
    [steffan-westcott.clj-otel.api.trace.span :as span])
  (:import
    [java.time Instant]
    [java.time.format DateTimeFormatter]))

;; ---------------------------------------------------------
;; Constants

(def default-resend-interval-ms
  "How often a firing alert is re-sent when no interval is configured.
   Must stay well under Alertmanager's default resolve_timeout (5 min)."
  60000)

(def ^:private ends-at-multiplier
  "endsAt horizon, in resend intervals. Prometheus uses 4x: a send can be
   lost or delayed several times before Alertmanager resolves a live alert."
  4)

;; ---------------------------------------------------------
;; Private Helpers

(defn- -now-ms
  []
  (System/currentTimeMillis))

(defn- -epoch-ms->rfc3339
  "Convert epoch milliseconds to RFC3339 string."
  [epoch-ms]
  (.format DateTimeFormatter/ISO_INSTANT (Instant/ofEpochMilli epoch-ms)))

(defn- -stringify-labels
  "Coerce a label map's keys and values to strings for the labels object."
  [labels]
  (reduce-kv (fn [acc k v] (assoc acc (name k) (str v))) {} (or labels {})))

(defn- -value->string
  "Render an instance's last_value for the value annotation. A single
   scalar renders bare; a map renders as comma-joined k=v pairs."
  [value]
  (cond
    (nil? value) nil
    (map? value) (->> value
                      (map (fn [[k v]] (str (name k) "=" v)))
                      sort
                      (str/join ", "))
    :else (str value)))

(defn- -ends-at-horizon-ms
  "How far into the future a firing entry's endsAt is pushed: four times
   the longest gap between two sends of the same alert."
  [resend-interval-ms eval-interval-ms]
  (* ends-at-multiplier (max (long resend-interval-ms) (long (or eval-interval-ms 0)))))

(defn- -notification->alert
  "Build one Alertmanager alert entry from an instance notification."
  [{:keys [name description rule-labels generator-url eval-interval-ms]}
   {:keys [status labels value fingerprint started_at resolved_at reason]}
   now-ms resend-interval-ms]
  (let [merged-labels (merge {"alertname" name "source" "o11ylite"}
                             (-stringify-labels rule-labels)
                             (-stringify-labels labels))
        value-str (-value->string value)
        annotations (cond-> {}
                      description (assoc "description" description)
                      value-str (assoc "value" value-str)
                      reason (assoc "reason" reason))
        ends-at (if (= status "resolved")
                  (or resolved_at now-ms)
                  (+ now-ms (-ends-at-horizon-ms resend-interval-ms eval-interval-ms)))]
    {:status status
     :labels merged-labels
     :annotations annotations
     :startsAt (-epoch-ms->rfc3339 (or started_at now-ms))
     :endsAt (-epoch-ms->rfc3339 ends-at)
     :generatorURL (or generator-url "")
     :fingerprint (str fingerprint)}))

(defn- -send-http-post!
  "Send an HTTP POST with JSON body. Fire-and-forget with timeout."
  [url body-str]
  (let [response (http/post url {:headers {"Content-Type" "application/json"}
                                 :body body-str
                                 :throw false
                                 :timeout 5000})
        status (:status response)]
    (span/add-span-data! {:attributes {:http.response.status_code status}})
    (when (>= status 400)
      (span/add-span-data! {:attributes {:o11ylite.alert_rule.webhook_response_body (:body response)}}))))

;; ---------------------------------------------------------
;; Public API

(defn rule-ctx
  "Rule-level context shared by every alert entry in a batch. Takes a rule
   row; `eval_interval_ms` sets the endsAt horizon for firing entries."
  [{:keys [id name description eval_interval_ms]}]
  {:id id
   :name name
   :description description
   :rule-labels {}
   :generator-url (str "/alert-rules/" id "/edit")
   :eval-interval-ms eval_interval_ms})

(defn build-payload
  "Build the Alertmanager array body for a rule's batch of instance
   notifications. `rule-ctx` carries rule-level fields (name, description,
   rule-labels, generator-url, eval-interval-ms); `notifications` is the
   per-instance batch.

   `opts` takes `:now-ms` and `:resend-interval-ms`, both defaulting to
   the current time and `default-resend-interval-ms`. A firing entry gets
   endsAt = now + 4 x max(resend interval, rule eval interval); a resolved
   entry gets endsAt = its resolve time. Neither is ever zero."
  ([rule-ctx notifications]
   (build-payload rule-ctx notifications {}))
  ([rule-ctx notifications {:keys [now-ms resend-interval-ms]}]
   (let [now-ms (or now-ms (-now-ms))
         resend-interval-ms (or resend-interval-ms default-resend-interval-ms)]
     (mapv #(-notification->alert rule-ctx % now-ms resend-interval-ms) notifications))))

(defn send-batch!
  "POST a rule's batch of instance notifications as a single Alertmanager
   array. No-op when there is no webhook URL or no notifications.
   Logs errors but does not throw. `opts` is passed to `build-payload`."
  ([webhook-url rule-ctx notifications]
   (send-batch! webhook-url rule-ctx notifications {}))
  ([webhook-url rule-ctx notifications opts]
   (when (and webhook-url (seq notifications))
     (span/with-span! [::send-webhook {:o11ylite.alert_rule.id (:id rule-ctx)
                                       :o11ylite.alert_rule.alert_count (count notifications)
                                       :url.full webhook-url}]
       (try
         (let [payload (build-payload rule-ctx notifications opts)
               body (json/write-value-as-string payload)]
           (-send-http-post! webhook-url body))
         (catch Exception e
           (telemetry/report-error! ::webhook-send-error e)))))))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (build-payload
    (rule-ctx {:id "12345" :name "High error rate" :description "errors spiked"
               :eval_interval_ms 60000})
    [{:status "firing" :labels {:service "api"} :value {:error_rate 0.12}
      :fingerprint "abc" :started_at 1702000000000}
     {:status "resolved" :labels {:service "web"} :fingerprint "def"
      :started_at 1702000000000 :resolved_at 1702000600000 :reason "dismissed"}]
    {:now-ms 1702000300000 :resend-interval-ms 60000})

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
