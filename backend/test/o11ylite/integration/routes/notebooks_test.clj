;; ---------------------------------------------------------
;; o11ylite.integration.routes.notebooks-test
;;
;; Integration tests for notebook and notebook-cell routes.
;; ---------------------------------------------------------

(ns o11ylite.integration.routes.notebooks-test
  (:require
    [clojure.test :refer [deftest is testing use-fixtures]]
    [o11ylite.test-helpers :as h]))

(use-fixtures :each
  (h/with-partial-system [:server/web]
    {:router/routes {:scheduler-registry nil
                     :scheduler-executor nil}}))

(defn- -notebooks
  []
  (get-in (h/body (h/inertia-json-request "/notebooks"))
          [:props :notebooks]))

(defn- -notebook
  [id]
  (get-in (h/body (h/inertia-json-request (str "/notebooks/" id)))
          [:props :notebook]))

(defn- -create-notebook!
  [session name]
  (is (= 303 (h/status (h/post-mutation "/notebooks" session {:name name}))))
  (->> (-notebooks) (filter #(= name (:name %))) first :id))

(defn- -cell-id
  [notebook-id]
  (get-in (-notebook notebook-id) [:cells 0 :id]))

(deftest notebook-cell-scoping-test
  (let [session (h/csrf-session "/notebooks")
        nb1 (-create-notebook! session "First")
        nb2 (-create-notebook! session "Second")
        cell-body {:title "Cell A"
                   :query_mode "events"
                   :query {:visualization {:type "table"}}}]
    (is (= 303 (h/status (h/post-mutation (str "/notebooks/" nb1 "/cells")
                                          session cell-body))))
    (let [cell-id (-cell-id nb1)]
      (testing "a cell cannot be updated through another notebook's URL"
        (is (= 404 (h/status (h/put-mutation
                               (str "/notebooks/" nb2 "/cells/" cell-id)
                               session
                               (assoc cell-body :title "Hijacked")))))
        (is (= "Cell A" (get-in (-notebook nb1) [:cells 0 :title]))))

      (testing "a cell cannot be moved or deleted through another notebook's URL"
        (is (= 404 (h/status (h/post-mutation
                               (str "/notebooks/" nb2 "/cells/" cell-id "/move")
                               session {:direction "down"}))))
        (is (= 404 (h/status (h/delete-mutation
                               (str "/notebooks/" nb2 "/cells/" cell-id)
                               session))))
        (is (= 1 (count (:cells (-notebook nb1))))))

      (testing "cells cannot be added to or notebook metadata updated for a missing notebook"
        (is (= 404 (h/status (h/post-mutation "/notebooks/missing/cells"
                                              session cell-body))))
        (is (= 404 (h/status (h/put-mutation "/notebooks/missing"
                                             session {:name "Nope"}))))
        (is (= 404 (h/status (h/delete-mutation "/notebooks/missing" session))))))))

(deftest notebook-cell-crud-test
  (let [session (h/csrf-session "/notebooks")
        nb-id (-create-notebook! session "CRUD notebook")
        cell-body {:title "Cell 1"
                   :query_mode "events"
                   :query {:visualization {:type "table"}}}]
    (is (= 303 (h/status (h/post-mutation (str "/notebooks/" nb-id "/cells")
                                          session cell-body))))
    (let [cell-id (-cell-id nb-id)]
      (is (= 303 (h/status (h/put-mutation
                             (str "/notebooks/" nb-id "/cells/" cell-id)
                             session
                             (assoc cell-body :title "Updated")))))
      (is (= "Updated" (get-in (-notebook nb-id) [:cells 0 :title])))
      (is (= 303 (h/status (h/post-mutation
                             (str "/notebooks/" nb-id "/cells/" cell-id "/move")
                             session {:direction "up"}))))
      (is (= 303 (h/status (h/delete-mutation
                             (str "/notebooks/" nb-id "/cells/" cell-id)
                             session))))
      (is (empty? (:cells (-notebook nb-id)))))))
