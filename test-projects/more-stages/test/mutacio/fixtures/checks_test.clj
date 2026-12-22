(ns mutacio.fixtures.checks-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(defn check-width [stage]
  (let [width (target/width)
        {:keys [kill-at fail-check-at delay-at delay-ms transient? dependent? loop-at]} @target/settings]
    (swap! target/events conj [stage width])
    (if (= stage :a)
      (reset! target/state width)
      (when dependent? (is (= width @target/state))))
    (when (= stage fail-check-at) (is @target/ready))
    (when (and (= stage loop-at) (= width 80))
      (while (not @target/release) (Thread/yield)))
    (when (and (= stage delay-at) (not= width 80)
               (or (not transient?) (= 1 (swap! target/attempts inc))))
      (Thread/sleep (long delay-ms)))
    (when (= stage kill-at) (is (= width 80)))
    (is (number? width))))

(deftest a (check-width :a))
(deftest b (check-width :b))
(deftest c (check-width :c))
(deftest d (check-width :d))
(deftest e (check-width :e))
