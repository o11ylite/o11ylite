;; ---------------------------------------------------------
;; o11ylite.alert-rule.resend
;;
;; Re-send pass for Alertmanager notifications.
;;
;; Alertmanager resolves an alert it has not heard about within its
;; resolve_timeout (5 minutes by default), so notifying once on a
;; transition is not enough: an alert that stops being sent is resolved
;; while it is still firing. This pass runs on a fixed interval, and once
;; at startup, and re-sends
;;
;;   - every firing instance, with its labels and startsAt unchanged so
;;     Alertmanager treats it as the same alert, and
;;   - every resolve still inside its retention window, so one lost POST
;;     cannot leave a resolved alert firing.
;;
;; The pass is stateless: a POST that fails or never lands costs nothing,
;; the next pass sends again. Firing alerts come from alert_instances (the
;; truth for what is firing); resolves come from the resolved-notification
;; ledger written by the evaluation cycle.
;; ---------------------------------------------------------

(ns o11ylite.alert-rule.resend
  (:require
    [o11ylite.alert-rule.instance-store :as instance-store]
    [o11ylite.alert-rule.notify :as notify]
    [o11ylite.alert-rule.resolved-store :as resolved-store]
    [steffan-westcott.clj-otel.api.trace.span :as span]))

;; ---------------------------------------------------------
;; Constants

(def resolved-retention-ms
  "How long a resolved alert keeps being re-sent after its resolve time."
  900000)

;; ---------------------------------------------------------
;; Private Helpers

(defn- -now-ms
  []
  (System/currentTimeMillis))

(defn- -firing-notification
  "Notification for a firing instance row. Labels and started_at are read
   straight from the row, so every re-send carries the same alert identity."
  [row]
  {:status "firing"
   :labels (:labels row)
   :value (:last_value row)
   :fingerprint (:fingerprint row)
   :started_at (:started_at row)})

(defn- -resolved-notification
  "Notification for a pending resolved row. started_at and resolved_at are
   the ones recorded at resolve time, so every re-send is identical."
  [row]
  {:status "resolved"
   :labels (:labels row)
   :value (:value row)
   :fingerprint (:fingerprint row)
   :started_at (:started_at row)
   :resolved_at (:resolved_at row)})

(defn- -send-per-rule!
  "POST one batch per rule, as the evaluation cycle does."
  [webhook-url rows ->notification opts]
  (doseq [[rule-id rows] (group-by :rule_id rows)]
    (notify/send-batch! webhook-url
                        (notify/rule-ctx (assoc (first rows) :id rule-id))
                        (mapv ->notification rows)
                        opts)))

;; ---------------------------------------------------------
;; Public API

(defn run-resend-cycle!
  "Re-send every alert Alertmanager must keep hearing about: each firing
   instance and each resolve still inside its retention window, then drop
   the resolves whose window has passed. Sends nothing without a webhook
   URL.

   `opts` takes `:resend-interval-ms` (the endsAt horizon, forwarded to
   `notify/send-batch!`), `:retention-ms` and `:now-ms`."
  ([sqlite webhook-url]
   (run-resend-cycle! sqlite webhook-url {}))
  ([sqlite webhook-url {:keys [retention-ms now-ms] :as opts}]
   (let [cutoff (- (or now-ms (-now-ms)) (or retention-ms resolved-retention-ms))]
     (when webhook-url
       (let [firing (instance-store/list-firing sqlite)
             resolved (resolved-store/list-retained sqlite cutoff)]
         (span/with-span! [::resend-cycle {:o11ylite.alert_rule.firing_count (count firing)
                                           :o11ylite.alert_rule.resolved_count (count resolved)}]
           (-send-per-rule! webhook-url firing -firing-notification opts)
           (-send-per-rule! webhook-url resolved -resolved-notification opts))))
     (resolved-store/delete-expired! sqlite cutoff))))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (require '[integrant.repl.state :refer [system]])

  (def sqlite (:db/sqlite system))

  ;; Run a resend pass (no webhook)
  (run-resend-cycle! sqlite nil)

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
