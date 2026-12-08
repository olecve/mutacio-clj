(ns mutacio.fixtures.slow-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest finish
  (swap! target/events conj :slow)
  (case (:scenario @target/settings)
    :cleanup (do (target/width) (reset! target/dirty false))
    :token (let [width (target/width)]
             (is (compare-and-set! target/token true false))
             (when (and (not= 80 width) (= 2 (swap! target/attempts inc)))
               (Thread/sleep 1000)))
    nil)
  (is true))
