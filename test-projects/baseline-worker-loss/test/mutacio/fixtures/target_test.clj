(ns mutacio.fixtures.target-test
  (:require [clojure.test :refer [deftest]]))

(defn started-by-test? []
  (boolean (and (System/getProperty "mutacio.worker")
                (System/getProperty "loss.marker")
                (System/getProperty "loss.parent-pid")
                (not= (str (.pid (java.lang.ProcessHandle/current))) (System/getProperty "loss.parent-pid")))))

(defn work []
  (when (started-by-test?)
    (let [slot (System/getProperty "mutacio.worker")
          marker (java.io.File. (System/getProperty "loss.marker"))]
      (if (= "1" slot)
        (do
          (loop [left 200]
            (when (and (pos? left) (not (.exists marker)))
              (Thread/sleep 10)
              (recur (dec left))))
          (.halt (Runtime/getRuntime) 7))
        (do (spit marker "working") (Thread/sleep 60000))))))

(deftest alpha (work))
(deftest beta (work))
