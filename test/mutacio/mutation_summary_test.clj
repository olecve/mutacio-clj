(ns mutacio.mutation-summary-test
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [mutacio.fixtures :as fixtures]))

(defn- summary-output [report]
  (fixtures/with-temp-dir
    (fn [dir]
      (let [file (io/file dir "report.edn")
            script-ns (gensym "mutation-summary-")]
        (spit file (pr-str report))
        (try
          (binding [*ns* (the-ns (fixtures/sample-ns script-ns))
                    *command-line-args* [(str file)]]
            (with-out-str (load-file ".github/scripts/mutation_summary.clj")))
          (finally (remove-ns script-ns)))))))

(deftest timing-table-counts-every-jvm-and-baseline
  (let [output (summary-output {:target 'app.core
                                :duration-ms 20000
                                :exit 0
                                :totals {}
                                :baseline-ms 25
                                :baseline-reused? true
                                :jvms [{:ms 4000
                                        :baseline-ms 1000
                                        :baseline-reused? false
                                        :start :first}
                                       {:ms 4000
                                        :baseline-ms 2000
                                        :baseline-reused? false
                                        :start :stuck-mutant}
                                       {:ms 5000
                                        :baseline-ms 3000
                                        :baseline-reused? false
                                        :start :stuck-mutant}
                                       {:ms 5000
                                        :baseline-ms 4000
                                        :baseline-reused? false
                                        :start :stuck-mutant}
                                       {:ms 2000
                                        :baseline-ms 25
                                        :baseline-reused? true
                                        :start :stuck-mutant}]})]
    (is (str/includes? output "| Target | Total | JVMs | All baselines | Plan checks |"))
    (is (str/includes? output "| `app.core` | 20 s | 5 | 10 s | 0 s | 0 s | 20 s |  |  | 25 ms |  | yes |"))))

(deftest timing-table-reads-reports-without-jvm-entries
  (let [output (summary-output {:targets [{:target 'app.core
                                           :baseline-ms 40}
                                          {:target 'app.util}]
                                :totals {}
                                :exit 0})]
    (is (str/includes? output "| `app.core` |  |  | 40 ms |"))
    (is (str/includes? output "| `app.util` |  |  |  |"))))

(deftest timing-table-prints-baseline-stages
  (let [output (summary-output {:target 'app.core
                                :test-load-ms 13
                                :baseline-stages {:cache-key-ms 11
                                                  :guard-snapshot-ms 21
                                                  :git-ignored-ms 31
                                                  :capture-scan-ms 81
                                                  :recording-ms 910
                                                  :guard-start-ms 41
                                                  :cache-write-ms 51
                                                  :plain-ms 61
                                                  :other-ms 71}
                                :baseline-recording-stages {:wrap-ms 101
                                                            :tests-ms 601
                                                            :fixtures-and-test-overhead-ms 151
                                                            :unwrap-ms 51
                                                            :other-ms 6}})]
    (is (str/includes? output "| Test load | Baseline key | Snapshot | Git ignored | Capture scan | Recording | Wrap | Tests | Fixtures/overhead | Unwrap | Guard start | Cache write | Plain | Baseline other |"))
    (is (str/includes? output "| 13 ms | 11 ms | 21 ms | 31 ms | 81 ms | 910 ms | 101 ms | 601 ms | 151 ms | 51 ms | 41 ms | 51 ms | 61 ms | 71 ms |"))
    (is (str/includes? output "are parts of Recording, summed over retries"))))
