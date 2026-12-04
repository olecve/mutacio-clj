(ns mutacio.fixtures.target-test
  (:require
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures.target :as target]))

(def settings (atom {}))

(deftest labels
  (println "test *out*: café")
  (binding [*out* *err*] (println "test *err*: café"))
  (.println System/out "test System.out: café")
  (.println System/err "test System.err: café")
  (let [thread (Thread. ^Runnable (fn []
                                    (.println System/out "test thread System.out: café")
                                    (.println System/err "test thread System.err: café")))]
    (.start thread)
    (.join thread))
  (when (:long-output? @settings)
    (doseq [n (range 25)]
      (.println System/err (str "extra test line " n))))
  (when (:wide-char? @settings)
    (.write ^java.io.Writer *out* (int 0x10041)))
  (when-let [started (:started @settings)]
    (deliver started (Thread/currentThread))
    @(:finish @settings))
  (when-let [ms (:sleep-ms @settings)]
    (Thread/sleep ms))
  (is (not (:fail? @settings)))
  (when (:fail-recordings? @settings)
    (is (= target/stored-label target/label)))
  (is (= :up (target/label true))))
