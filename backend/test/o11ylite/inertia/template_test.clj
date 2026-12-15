;; ---------------------------------------------------------
;; o11ylite.inertia.template-test
;;
;; Unit tests for the Inertia HTML template.
;; ---------------------------------------------------------

(ns o11ylite.inertia.template-test
  (:require
    [clojure.string :as str]
    [clojure.test :refer [deftest is testing]]
    [o11ylite.inertia.template :as template]))

(deftest page-data-script-escaping-test
  (testing "page data cannot break out of the application/json script tag"
    (let [template-fn (template/make-template-fn {:js "/frontend/main.js" :css [] :favicon "/favicon.svg"})
          payload "{\"props\":{\"name\":\"</script><script>alert(1)</script>\"}}"
          html (template-fn payload)]
      (is (not (str/includes? html "</script><script>alert(1)")))
      (is (str/includes? html "\\u003c/script\\u003e\\u003cscript\\u003ealert(1)"))
      (is (str/includes? html "data-page=\"app\"")))))
