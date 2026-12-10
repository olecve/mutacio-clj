(ns mutacio.fixtures.target-test
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is]]
   [mutacio.apply :as apply]
   [mutacio.cache :as cache]
   [mutacio.fixtures.other :as other]
   [mutacio.fixtures.target :as target]
   [mutacio.main :as mutate]))

(defn fake-summary [& _]
  {:stopped "plan"
   :stop-reason :plan-stuck
   :stuck-mutant "plan-id"})

(deftest waits-with-runner-stubs
  (when-not (target/done?)
    (with-redefs [mutate/resume-target fake-summary
                  mutate/mutate-in-child fake-summary
                  mutate/run-child fake-summary
                  mutate/this-jvm fake-summary
                  mutate/handoff-stop fake-summary
                  cache/forget! (fn [& _])
                  apply/write-whole (fn [& _]
                                      (throw (java.io.IOException. "disk full")))]
      (while true (Thread/yield))))
  (is (true? (target/done?)))
  (when (nil? (target/after))
    (println "Later mutant ran in JVM" (.pid (java.lang.ProcessHandle/current))))
  (is (= :after (target/after)))
  (is (= :other (other/other)))
  (when (and (.isFile (io/file "change-during-handoff"))
             (.isFile (cache/cache-file cache/default-dir 'mutacio.fixtures.target))
             (contains? (:results (edn/read-string (slurp (cache/cache-file cache/default-dir 'mutacio.fixtures.target)))) "done?/3:16/true->false"))
    (spit "changed.txt" "the child's baseline ran during the handoff")))
