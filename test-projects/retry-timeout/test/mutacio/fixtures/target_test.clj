(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(def settings (atom {}))
(def runs (atom 0))
(def page-runs (atom 0))

(deftest checks-width
  (let [{:keys [slow-runs always-slow? check? delay-ms]} @settings
        attempt (swap! runs inc)]
    (when (or always-slow? (contains? slow-runs attempt))
      (Thread/sleep 60000))
    (Thread/sleep (long (or delay-ms 0)))
    (let [width (target/width)]
      (when check?
        (is (= 80 width))))))
