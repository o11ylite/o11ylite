;; ---------------------------------------------------------
;; o11ylite.api.services
;;
;; Services metadata API endpoint.
;; Provides the list of registered services for frontend pickers.
;;
;; Endpoints:
;;   GET /api/services                          - List discoverable services
;;   GET /api/services/summary                  - Batch service summary
;;   GET /api/services/:service/overview        - Service overview
;; ---------------------------------------------------------

(ns o11ylite.api.services
  (:require
    [o11ylite.store.services :as services]
    [o11ylite.store.services.service-type :as service-type]
    [o11ylite.store.services.overview :as overview]
    [o11ylite.util.response :as response]))

;; ---------------------------------------------------------
;; Handlers

(defn- -list-handler
  "List discoverable services.
   Returns [{:name :first_seen_at :updated_at :last_seen_at :type :type_label
   :type_source :type_confidence} ...], excluding the OTel `unknown_service`
   placeholder. Type fields are read from the cached service catalog."
  [sqlite]
  (fn [_request]
    (response/json
      200
      (mapv (fn [row]
              (-> row
                  (dissoc :service_type :type_source :type_confidence)
                  (merge (service-type/type-info-from-row row))))
            (services/get-discoverable-services sqlite)))))

(defn- -parse-epoch-ms
  "Parse a non-negative epoch-millisecond query parameter."
  [value]
  (when (string? value)
    (try
      (let [parsed (Long/parseLong value)]
        (when (>= parsed 0) parsed))
      (catch NumberFormatException _
        nil))))

(defn- -parse-time-range
  "Validate start/end query params. Returns {:start :end} or {:error message}."
  [request]
  (let [start (-parse-epoch-ms (get-in request [:query-params "start"]))
        end (-parse-epoch-ms (get-in request [:query-params "end"]))]
    (cond
      (nil? start)
      {:error "start must be a non-negative epoch millisecond integer"}

      (nil? end)
      {:error "end must be a non-negative epoch millisecond integer"}

      (<= end start)
      {:error "end must be greater than start"}

      :else
      {:start start :end end})))

(defn- -parse-overview-params
  "Validate overview query params. Returns {:start :end :bucket-ms} or
   {:error message}."
  [request]
  (let [range (-parse-time-range request)]
    (if (:error range)
      range
      (let [bucket-raw (get-in request [:query-params "bucket_ms"])
            bucket-ms (when bucket-raw (-parse-epoch-ms bucket-raw))]
        (cond
          (and bucket-raw (or (nil? bucket-ms) (zero? bucket-ms)))
          {:error "bucket_ms must be a positive integer"}

          :else
          (assoc range :bucket-ms bucket-ms))))))

(defn- -summary-handler
  "Get a batch summary for all discoverable services over a time range."
  [duckdb sqlite]
  (fn [request]
    (let [params (-parse-time-range request)]
      (if-let [error (:error params)]
        (response/json 400 {:error error})
        (response/json 200 (overview/services-summary
                             duckdb
                             sqlite
                             (:start params)
                             (:end params)))))))

(defn- -overview-handler
  "Get service overview for a service and time range.
   Returns 404 when the service is unknown."
  [duckdb sqlite]
  (fn [request]
    (let [service (get-in request [:path-params :service])
          params (-parse-overview-params request)]
      (if-let [error (:error params)]
        (response/json 400 {:error error})
        (let [result (overview/overview duckdb
                                        sqlite
                                        service
                                        (:start params)
                                        (:end params)
                                        (:bucket-ms params))]
          (if result
            (response/json 200 result)
            (response/json 404 {:error "service_not_found"
                                :service service})))))))

;; ---------------------------------------------------------
;; Routes

(defn routes
  "Services API routes.

   Arguments:
     opts - Map with :sqlite and :duckdb components"
  [{:keys [sqlite duckdb]}]
  [["/services"
    ["" {:get {:handler (-list-handler sqlite)}}]
    ["/summary" {:get {:handler (-summary-handler duckdb sqlite)}}]
    ["/:service/overview" {:get {:handler (-overview-handler duckdb sqlite)}}]]])

;; ---------------------------------------------------------
;; Rich Comment
(comment

  ;; Example: List all services
  ;; GET /api/services
  ;; => [{:name "api-gateway" :first_seen_at 1702000000000 :updated_at 1702000000000}
  ;;     {:name "user-service" :first_seen_at 1702000000000 :updated_at 1702000000000}
  ;;     ...]

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
