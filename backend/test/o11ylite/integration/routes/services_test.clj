;; ---------------------------------------------------------
;; o11ylite.integration.routes.services-test
;;
;; Integration tests for the Services page routes.
;; ---------------------------------------------------------

(ns o11ylite.integration.routes.services-test
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing use-fixtures]]
    [o11ylite.test-helpers :as h]))

(use-fixtures :each (h/with-partial-system [:server/web]))

(deftest services-pages-test
  (testing "GET /services renders the Services Inertia page"
    (let [response (h/get-request "/services")]
      (is (= 200 (h/status response)))
      (is (h/html-response? response))
      (is (str/includes? (h/body response) "Services"))))

  (testing "GET /services returns Inertia component Services"
    (let [response (h/inertia-json-request "/services")]
      (is (= 200 (h/status response)))
      (is (= "Services" (:component (h/body response))))))

  (testing "GET /services/:service renders ServiceDetail with service_name prop"
    (let [response (h/inertia-json-request "/services/edge")
          body (h/body response)]
      (is (= 200 (h/status response)))
      (is (= "ServiceDetail" (:component body)))
      (is (= "edge" (get-in body [:props :service_name]))))))

;; ---------------------------------------------------------
;; Rich Comment
(comment

  (require '[kaocha.repl :as k])
  (k/run #'services-pages-test)

  #_()) ; End of rich comment block
;; ---------------------------------------------------------
