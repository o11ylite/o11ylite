;; ---------------------------------------------------------
;; o11ylite.store.services.service-type-catalog
;;
;; Stateful service-type tracking used by the telemetry-catalog worker.
;; Owns the in-memory cached type state, accumulates normalized evidence from
;; catalog track messages, and persists changed types to service_metadata.
;; ---------------------------------------------------------

(ns o11ylite.store.services.service-type-catalog
  (:require
    [o11ylite.store.services :as services]
    [o11ylite.store.services.service-type :as service-type]))

;; ---------------------------------------------------------
;; Type State Hydration

(defn- -decode-type-state-row
  [row]
  (let [evidence (service-type/json->evidence (:type_evidence row))
        type-info (service-type/type-info-from-row row)
        stored? (every? some? [(:service_type row)
                               (:type_source row)
                               (:type_confidence row)
                               (:type_evidence row)])]
    [(:name row) {:evidence evidence
                  :type-info type-info
                  :stored? stored?}]))

(defn- -hydrate-type-state
  "Load cached service type evidence from SQLite."
  [sqlite]
  (into {}
        (map -decode-type-state-row)
        (services/get-service-type-states sqlite)))

;; ---------------------------------------------------------
;; Evidence Accumulation

(defn- -merge-service-evidence
  [pending service evidence]
  (update pending service
          (fn [existing]
            (service-type/merge-evidence
              (or existing service-type/empty-evidence)
              evidence))))

(defn- -track-events
  [pending events]
  (reduce (fn [acc event]
            (if-let [service (:service event)]
              (-merge-service-evidence
                acc service (service-type/event-evidence event))
              acc))
          pending
          events))

(defn- -track-data-points
  [pending data-points]
  (reduce (fn [acc dp]
            (let [service (:service dp)
                  metric-name (:name dp)]
              (if (and service metric-name)
                (-merge-service-evidence
                  acc service (service-type/data-point-evidence dp))
                acc)))
          pending
          data-points))

(defn- -track-message!
  [tracker msg]
  (vswap! (:pending-evidence tracker)
          (fn [pending]
            (case (:signal msg)
              :events (-track-events pending (:events msg))
              :metrics (-track-data-points pending (:data-points msg))
              pending))))

;; ---------------------------------------------------------
;; Type Sync

(defn- -sync-service-types!
  "Merge pending evidence into the type-state cache, resolve types with
   precedence, and persist changed rows to service_metadata."
  [sqlite type-state service-evidence services now-ms]
  (let [current-state @type-state
        entries (reduce
                  (fn [acc service]
                    (let [current (get current-state service)
                          current-evidence (or (:evidence current)
                                               service-type/empty-evidence)
                          current-type-info (or (:type-info current)
                                                service-type/generic-type-info)
                          observed (or (get service-evidence service)
                                       service-type/empty-evidence)
                          merged (service-type/merge-evidence
                                   current-evidence observed)
                          type-info (service-type/resolve-type-info
                                      service merged current-type-info)
                          changed? (or (nil? current)
                                       (not (:stored? current))
                                       (not= merged current-evidence)
                                       (not= type-info current-type-info))]
                      (if changed?
                        (conj acc {:service service
                                   :merged-evidence merged
                                   :type-info type-info})
                        acc)))
                  []
                  (sort services))]
    (when (seq entries)
      (services/update-service-types!
        sqlite
        (mapv (fn [{:keys [service merged-evidence type-info]}]
                (merge {:service service
                        :type_evidence (service-type/evidence->json merged-evidence)
                        :updated_at now-ms}
                       (service-type/type-info->columns type-info)))
              entries))
      (vswap! type-state
              (fn [state]
                (reduce (fn [s {:keys [service merged-evidence type-info]}]
                          (assoc s service {:evidence merged-evidence
                                            :type-info type-info
                                            :stored? true}))
                        state
                        entries))))))

(defn- -sync!
  [tracker services now-ms rehydrate?]
  (let [{:keys [sqlite pending-evidence type-state]} tracker]
    (when rehydrate?
      (vreset! type-state (-hydrate-type-state sqlite)))
    (let [pending @pending-evidence]
      (-sync-service-types! sqlite type-state pending services now-ms)
      (when rehydrate?
        (vreset! pending-evidence {})))))

;; ---------------------------------------------------------
;; Public API

(defn create-tracker
  "Create the service-type tracker for a catalog worker, hydrating cached type
   state from SQLite."
  [sqlite]
  {:sqlite sqlite
   :pending-evidence (volatile! {})
   :type-state (volatile! (-hydrate-type-state sqlite))})

(defn ingest-message!
  "Accumulate type evidence from one catalog track message and sync the
   observed services."
  [tracker msg services now-ms]
  (-track-message! tracker msg)
  (-sync! tracker services now-ms false))

(defn reconcile-and-sync!
  "Reload cached type state from SQLite (dropping GC-deleted rows), apply
   pending evidence for `services`, and clear pending evidence."
  [tracker services now-ms]
  (-sync! tracker services now-ms true))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (require '[integrant.repl.state :refer [system]])
  (def tracker (create-tracker (:db/sqlite system)))
  (ingest-message! tracker
                   {:signal :metrics
                    :data-points [{:service "db" :name "postgresql.connections"}]}
                   ["db"]
                   (System/currentTimeMillis))
  (reconcile-and-sync! tracker ["db"] (System/currentTimeMillis))

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
