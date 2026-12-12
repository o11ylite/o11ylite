;; ---------------------------------------------------------
;; o11ylite.alert-rule.resolved-store
;;
;; SQLite CRUD for the alert_resolved_notifications table.
;;
;; The table is a delivery ledger for resolved alerts: a row is written
;; when an instance resolves and re-sent on every resend pass until its
;; retention window passes (see o11ylite.alert-rule.resend). A row is
;; removed when the same instance fires again, which prevents a delayed
;; resolve from cancelling the new firing episode in Alertmanager.
;;
;; Labels and value are stored as JSON text. Timestamps are epoch
;; milliseconds. The empty fingerprint "" is the degenerate single-instance
;; case for rules without group-by.
;; ---------------------------------------------------------

(ns o11ylite.alert-rule.resolved-store
  (:require
    [jsonista.core :as json]
    [next.jdbc :as jdbc]
    [next.jdbc.result-set :as rs]))

;; ---------------------------------------------------------
;; Private Helpers

(defn- -parse-row
  "Thaw JSON columns on a raw resolved-notification row."
  [row]
  (when row
    (cond-> row
      (:labels row) (update :labels #(json/read-value % json/keyword-keys-object-mapper))
      (:value row) (update :value #(when % (json/read-value % json/keyword-keys-object-mapper))))))

;; ---------------------------------------------------------
;; Public API

(defn record!
  "Record a resolved notification for re-delivery. Replaces any row already
   pending for the same (rule_id, fingerprint)."
  [sqlite {:keys [rule_id fingerprint labels value started_at resolved_at]}]
  (jdbc/execute!
    sqlite
    ["INSERT INTO alert_resolved_notifications
      (rule_id, fingerprint, labels, value, started_at, resolved_at)
      VALUES (?, ?, ?, ?, ?, ?)
      ON CONFLICT (rule_id, fingerprint) DO UPDATE SET
        labels = excluded.labels,
        value = excluded.value,
        started_at = excluded.started_at,
        resolved_at = excluded.resolved_at"
     rule_id fingerprint
     (json/write-value-as-string (or labels {}))
     (when value (json/write-value-as-string value))
     started_at resolved_at]))

(defn delete!
  "Drop the pending resolved notification for a (rule_id, fingerprint).
   Called when the instance fires again."
  [sqlite rule-id fingerprint]
  (jdbc/execute!
    sqlite
    ["DELETE FROM alert_resolved_notifications WHERE rule_id = ? AND fingerprint = ?"
     rule-id fingerprint]))

(defn list-retained
  "Resolved notifications still inside their retention window (resolved
   after `cutoff`), with the rule fields the webhook payload needs. Rules
   that are no longer enabled are left out."
  [sqlite cutoff]
  (->> (jdbc/execute!
         sqlite
         ["SELECT n.*, r.name, r.description, r.eval_interval_ms
           FROM alert_resolved_notifications n
           JOIN alert_rules r ON r.id = n.rule_id
           WHERE n.resolved_at > ? AND r.enabled = 1
           ORDER BY n.rule_id, n.resolved_at" cutoff]
         {:builder-fn rs/as-unqualified-lower-maps})
       (mapv -parse-row)))

(defn delete-expired!
  "Drop resolved notifications whose retention window has passed
   (resolved at or before `cutoff`)."
  [sqlite cutoff]
  (jdbc/execute!
    sqlite
    ["DELETE FROM alert_resolved_notifications WHERE resolved_at <= ?" cutoff]))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (require '[integrant.repl.state :refer [system]])

  (def sqlite (:db/sqlite system))

  (record! sqlite {:rule_id "r1" :fingerprint "" :labels {} :started_at 1 :resolved_at 2})
  (list-retained sqlite (System/currentTimeMillis))
  (delete! sqlite "r1" "")

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
