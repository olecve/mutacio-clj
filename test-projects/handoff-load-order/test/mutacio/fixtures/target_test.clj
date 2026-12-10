(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(deftest waits
  (is (= :before (target/before)))
  (doseq [f [target/loop1 target/loop2 target/loop3 target/loop4 target/loop5 target/loop6 target/loop7]]
    (while (not (f)))
    (is (= :done (f))))
  (when (nil? (target/after))
    (println "Later mutant ran in JVM" (.pid (java.lang.ProcessHandle/current))))
  (is (= :after (target/after))))
