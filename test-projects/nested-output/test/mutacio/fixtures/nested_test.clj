(ns mutacio.fixtures.nested-test
  (:require
   [clojure.test :refer [deftest]]
   [mutacio.fixtures :as fixtures]
   [mutacio.fixtures.target-test :refer [settings]]
   [mutacio.run :as run]))

(deftest nested
  (let [invoke #(binding [run/*show-test-output* (:show? @settings)]
                  (run/run-tests '[mutacio.fixtures.target-test] 10000))
        run-inner #(if (:started @settings)
                     (let [thread (Thread. ^Runnable invoke)]
                       (.start thread)
                       (try
                         (.join thread)
                         (catch InterruptedException _
                           ;; Keep the inner capture open until the outer run has released its capture.
                           @(:outer-released @settings)
                           (.join thread))))
                     (invoke))]
    (if (:console? @settings)
      (fixtures/capture-console run-inner)
      (run-inner))
    (when-not (:outer-released @settings)
      (.println System/out "after nested System.out")
      (.println System/err "after nested System.err"))))
