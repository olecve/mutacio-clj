(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(def write? (atom false))
(def written? (atom false))
(def release (atom false))
(def thread (atom nil))

(deftest waits
  (when-not (target/done?)
    (reset! thread (Thread/currentThread))
    (while (not (or @write? @release)) (Thread/yield))
    (when @write?
      (spit "{{file}}" "changed during handoff")
      (reset! written? true))
    (while (not @release) (Thread/yield)))
  (is (= :after (target/after))))
