;; ---------------------------------------------------------
;; o11ylite.routes.services
;;
;; Services Inertia page routes - service list and service detail.
;; Detail data is fetched via GET /api/services/:service/overview.
;; ---------------------------------------------------------

(ns o11ylite.routes.services
  (:require
    [o11ylite.util.response :as response]))

;; ---------------------------------------------------------
;; Handlers

(defn- -list-handler
  "GET /services - service list page."
  [_opts]
  (fn [_request]
    (response/inertia "Services" {})))

(defn- -detail-handler
  "GET /services/:service - service detail page."
  [_opts]
  (fn [request]
    (response/inertia "ServiceDetail"
                      {:service_name (get-in request [:path-params :service])})))

;; ---------------------------------------------------------
;; Routes

(defn routes
  "Services page routes."
  [opts]
  ["/services"
   ["" {:get {:handler (-list-handler opts)}}]
   ["/:service" {:get {:handler (-detail-handler opts)}}]])
