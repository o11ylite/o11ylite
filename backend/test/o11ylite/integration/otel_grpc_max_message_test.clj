(ns o11ylite.integration.otel-grpc-max-message-test
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [o11ylite.test-helpers :as h])
  (:import
    [io.opentelemetry.proto.metrics.v1 ExponentialHistogram Metric]))

(use-fixtures :each (h/with-partial-system [:server/otel-grpc]))

(deftest large-metric-export-over-grpc-default-limit-test
  (testing "requests larger than the gRPC 4 MiB default are accepted"
    (let [huge-description (apply str (repeat (* 5 1024 1024) "x"))
          metric (-> (Metric/newBuilder)
                     (.setName "large.unsupported")
                     (.setDescription huge-description)
                     (.setExponentialHistogram
                       ^ExponentialHistogram
                       (.build (ExponentialHistogram/newBuilder)))
                     (.build))
          request-map {:service-name "large-message-service"
                       :meter-name "large-meter"
                       :metrics [metric]}
          request (h/build-metrics-request request-map)
          response (h/export-metrics! request-map)]
      (is (> (.getSerializedSize request) (* 4 1024 1024)))
      (is (= 0 (-> response .getPartialSuccess .getRejectedDataPoints))))))
