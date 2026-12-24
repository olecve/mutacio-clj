(ns mutacio.progress-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [mutacio.progress :as progress]))

(deftest counts-text-names-each-outcome-that-happened
  (is (= "3/4 killed, 1 survived" (progress/counts-text [:failed :failed :passed :failed])))
  (is (= "0/3 killed, 3 no coverage" (progress/counts-text [:no-coverage :no-coverage :no-coverage])))
  (is (= "1/4 killed, 1 survived, 1 timed out, 1 did not compile"
         (progress/counts-text [:unviable :timeout :passed :failed]))
      "in a fixed order, whatever order the outcomes came in")
  (is (= "0/0 killed" (progress/counts-text []))))

(defn- run-output
  ([mutants results] (run-output mutants results []))
  ([mutants results reused]
   (with-out-str
     (let [state (progress/start mutants reused)]
       (doseq [result results]
         (progress/record! state result))
       (progress/finish! state)))))

(deftest a-line-for-each-definition-with-its-marks-and-counts
  (let [results [{:def "positive?"
                  :outcome :failed}
                 {:def "positive?"
                  :outcome :passed}
                 {:def "label"
                  :outcome :failed}
                 {:def "unused"
                  :outcome :no-coverage}
                 {:def "unused"
                  :outcome :timeout}
                 {:def "unused"
                  :outcome :unviable}]]
    (is (= (str "positive?  .S   1/2 killed, 1 survived  [2/6]\n"
                "label      .    1/1 killed  [3/6]\n"
                "unused     NTU  0/3 killed, 1 survived, 1 timed out, 1 did not compile  [6/6]\n"
                "\n"
                progress/legend "\n")
           (run-output results results)))))

(deftest a-definition-that-comes-back-starts-a-new-line
  (let [results [{:def "a"
                  :outcome :failed}
                 {:def "bb"
                  :outcome :failed}
                 {:def "a"
                  :outcome :timeout}]]
    (is (= ["a   .   1/1 killed  [1/3]"
            "bb  .   1/1 killed  [2/3]"
            "a   T   1/2 killed, 1 timed out  [3/3]"]
           (take 3 (str/split-lines (run-output results results)))))))

(deftest a-run-that-stops-early-ends-its-line-and-counts-what-ran
  (let [mutants [{:def "a"} {:def "a"} {:def "a"}]]
    (is (= ["a  .    1/1 killed  [1/3]" "" progress/legend]
           (str/split-lines (run-output mutants [{:def "a"
                                                  :outcome :failed}]))))))

(deftest a-long-definition-does-not-pad-the-others
  (let [long-def (repeat 61 {:def "big"
                             :outcome :failed})
        results (cons {:def "a"
                       :outcome :failed}
                      long-def)]
    (is (= "a    .  1/1 killed  [1/62]"
           (first (str/split-lines (run-output results results)))))))

(deftest a-definition-at-the-limit-still-pads-the-others
  (let [results (cons {:def "a"
                       :outcome :failed}
                      (repeat 60 {:def "big"
                                  :outcome :failed}))]
    (is (= (str "a    ." (str/join (repeat 59 " ")) "  1/1 killed  [1/61]")
           (first (str/split-lines (run-output results results)))))))

(deftest nothing-is-printed-when-no-mutant-runs
  (is (= "" (run-output [] [])))
  (is (= "" (run-output [{:def "a"}] []))
      "a run that stops before its first mutant"))

(deftest counts-follow-the-report-in-a-definition-the-tests-reach
  (let [first-line #(first (str/split-lines (apply run-output %&)))
        results (fn [& outcomes] (map #(assoc % :def "a") outcomes))]
    (is (= "a  N.  1/2 killed, 1 survived  [2/2]"
           (first-line (results {:outcome :no-coverage} {:outcome :failed})
                       (results {:outcome :no-coverage} {:outcome :failed})))
        "a kill after the mark")
    (is (= "a  NT  0/2 killed, 1 survived, 1 timed out  [2/2]"
           (first-line (results {:outcome :no-coverage} {:outcome :timeout})
                       (results {:outcome :no-coverage} {:outcome :timeout})))
        "a timeout reaches the definition too")
    (is (= "a  N.  1/2 killed, 1 no coverage  [2/2]"
           (first-line (results {:outcome :no-coverage}
                                {:outcome :failed
                                 :at-load? true})
                       (results {:outcome :no-coverage}
                                {:outcome :failed
                                 :at-load? true})))
        "a mutant that threw while it loaded shows nothing about the tests")
    (is (= ["a  N  0/1 killed, 1 survived  [1/2]"
            "b  N  0/1 killed, 1 no coverage  [2/2]"]
           (take 2 (str/split-lines (run-output [{:def "a"} {:def "b"}]
                                                [{:def "a"
                                                  :outcome :no-coverage}
                                                 {:def "b"
                                                  :outcome :no-coverage}]
                                                [{:def "a"
                                                  :outcome :failed}]))))
        "a result from the cache counts, for its own definition only")))

(deftest a-definition-that-comes-back-ends-with-the-counts-of-the-report
  (let [results [{:def "a"
                  :outcome :no-coverage}
                 {:def "b"
                  :outcome :passed}
                 {:def "a"
                  :outcome :timeout}]]
    (is (= ["a  N   0/1 killed, 1 no coverage  [1/3]"
            "b  S   0/1 killed, 1 survived  [2/3]"
            "a  T   0/2 killed, 1 survived, 1 timed out  [3/3]"]
           (take 3 (str/split-lines (run-output results results))))
        "the timeout shows the tests reach a, after its first line ended")))

(deftest coverage-only-results-stay-uncovered-after-a-cached-kill
  (let [results [{:def "a"
                  :outcome :no-coverage
                  :tests-run? false}
                 {:def "a"
                  :outcome :no-coverage
                  :tests-run? true}
                 {:def "a"
                  :outcome :no-coverage}]
        reused [{:def "a"
                 :outcome :failed}]]
    (is (= "a  NNN  0/3 killed, 2 survived, 1 no coverage  [3/3]"
           (first (str/split-lines (run-output results results reused)))))))
