(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(def settings (atom {:fail-runs #{1}}))
(def runs (atom 0))
(def release (atom false))
(def finished (promise))

(deftest labels
  (let [attempt (swap! runs inc)
        recording? (not= target/label target/stored-label)
        {:keys [fail-runs slow-runs stuck-runs slow-plain? pause-first-ms]} @settings]
    (when (and (= 1 attempt) pause-first-ms)
      (Thread/sleep pause-first-ms))
    (when (or (and recording? (contains? slow-runs attempt))
              (and (not recording?) slow-plain?))
      (Thread/sleep 60000))
    (when (and recording? (contains? stuck-runs attempt))
      (try
        (while (not @release)
          (try (Thread/sleep 10) (catch InterruptedException _)))
        (finally (deliver finished true))))
    (is (not (and recording? (contains? fail-runs attempt))) "recording failure")
    (is (= :up (target/label true)))))

(deftest unrelated (is true))
