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

(deftest survivors-show-how-many-mutants-ran-no-test-per-target-and-in-total
  (let [output (summary-output {:targets [{:target 'app.core
                                           :mutants [{:id "uncovered-1"
                                                      :outcome :no-coverage
                                                      :tests-run? false}
                                                     {:id "uncovered-2"
                                                      :outcome :no-coverage
                                                      :tests-run? false}
                                                     {:id "survivor"
                                                      :outcome :survived
                                                      :tests-run? true}]}
                                          {:target 'app.util
                                           :mutants [{:id "uncovered-3"
                                                      :outcome :no-coverage
                                                      :tests-run? false}]}
                                          {:target 'app.tested
                                           :mutants [{:id "tested"
                                                      :outcome :no-coverage
                                                      :tests-run? true}]}
                                          {:target 'app.legacy
                                           :mutants [{:id "legacy"
                                                      :outcome :no-coverage}]}]})
        survivors (second (str/split output #"### Survivors\n" 2))]
    (is (str/includes? survivors "Total: 3 mutants had no test that calls their function, so no test ran for them."))
    (is (str/includes? survivors "`app.core`: 2 mutants had no test that calls their function, so no test ran for them."))
    (is (str/includes? survivors "`app.util`: 1 mutant had no test that calls their function, so no test ran for them."))
    (is (= 3 (count (re-seq #"had no test that calls their function" output))))
    (is (str/includes? output "- `app.core` `survivor`: survived"))
    (is (str/includes? output "- `app.legacy` `legacy`: no-coverage"))))

(deftest single-target-survivors-show-the-count-of-mutants-that-ran-no-test
  (let [output (summary-output {:target 'app.core
                                :mutants [{:id "uncovered"
                                           :outcome :no-coverage
                                           :tests-run? false}]})]
    (is (str/includes? output "Total: 1 mutant had no test that calls their function, so no test ran for them."))
    (is (str/includes? output "`app.core`: 1 mutant had no test that calls their function, so no test ran for them."))))

(deftest survivors-omit-the-no-test-count-for-zero-and-older-reports
  (doseq [mutants [[]
                   [{:id "tested"
                     :outcome :no-coverage
                     :tests-run? true}]
                   [{:id "legacy"
                     :outcome :no-coverage}]]]
    (let [output (summary-output {:target 'app.core
                                  :mutants mutants})]
      (is (str/includes? output "### Survivors"))
      (is (not (str/includes? output "had no test")))
      (is (not (str/includes? output "no test ran for them"))))))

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

(deftest timing-table-keeps-job-work-separate-from-wall-phases
  (let [output (summary-output {:target 'app.core
                                :duration-ms 1000
                                :baseline-ms 50
                                :baseline-timing-hints? true
                                :baseline-stages {:timing-hint-ms 11
                                                  :inventory-ms 12
                                                  :grouping-ms 13
                                                  :manifest-ms 14
                                                  :jobs-ms 15
                                                  :merge-ms 16}
                                :baseline-job-times [{:id :one
                                                      :work-ms 500
                                                      :failed-work-ms 80
                                                      :accepted-ms 20
                                                      :stages {:recording-ms 400
                                                               :plain-ms 30}}]})]
    (is (str/includes? output "| Hint lookup | Hints | Inventory | Grouping | Manifest | Jobs wall | Merge |"))
    (is (str/includes? output "| 11 ms | yes | 12 ms | 13 ms | 14 ms | 15 ms | 16 ms |"))
    (is (str/includes? output "### Baseline jobs (work)"))
    (is (str/includes? output "| `app.core` | :one | 500 ms | 20 ms | 80 ms | 400 ms | 30 ms |"))
    (is (str/includes? output "do not subtract it from wall time"))))

(deftest timing-table-includes-the-baseline-coordinator-wall-phases
  (let [output (summary-output {:target 'app.core
                                :baseline-stages {:worker-start-ms 11
                                                  :worker-load-ms 12
                                                  :dispatch-ms 13
                                                  :state-ms 14
                                                  :worker-stop-ms 15}})]
    (is (str/includes? output "| Worker start | Worker load | Dispatch | State | Worker stop |"))
    (is (str/includes? output "| 11 ms | 12 ms | 13 ms | 14 ms | 15 ms |"))))

(deftest timing-table-keeps-socket-work-apart-from-startup-wall-time
  (let [output (summary-output {:target 'app.core
                                :baseline-stages {:worker-connect-ms 21
                                                  :worker-auth-ms 22
                                                  :worker-shutdown-ms 23
                                                  :worker-dump-ms 24}
                                :baseline-worker-times [{:worker 1
                                                         :generation 1
                                                         :lock-ms 40
                                                         :load-ms 41
                                                         :main-transport-times {:write-ms 31
                                                                                :parse-ms 32
                                                                                :write-bytes 100
                                                                                :read-bytes 200}
                                                         :transport-times {:write-ms 42
                                                                           :parse-ms 43
                                                                           :write-bytes 200
                                                                           :read-bytes 100}}
                                                        {:worker 2
                                                         :generation 3
                                                         :main-transport-times {:write-ms 51
                                                                                :parse-ms 52
                                                                                :write-bytes 300
                                                                                :read-bytes 400}
                                                         :transport-times {:write-ms 62
                                                                           :parse-ms 63
                                                                           :write-bytes 400
                                                                           :read-bytes 300}}]})]
    (is (str/includes? output "| Worker connect | Worker auth | Worker shutdown | Worker dump |"))
    (is (str/includes? output "| 21 ms | 22 ms | 23 ms | 24 ms |"))
    (is (str/includes? output "### Baseline sockets (work)"))
    (is (str/includes? output "| `app.core` | main/1 |  |  | 31 ms | 32 ms | 100 | 200 |"))
    (is (str/includes? output "| `app.core` | main/2 |  |  | 51 ms | 52 ms | 300 | 400 |"))
    (is (str/includes? output "| `app.core` | worker 1/1 | 40 ms | 41 ms | 42 ms | 43 ms | 200 | 100 |"))
    (is (str/includes? output "| `app.core` | worker 2/3 |  |  | 62 ms | 63 ms | 400 | 300 |"))
    (is (str/includes? output "Do not add these to baseline wall time"))))

(deftest timing-table-lists-each-worker-without-summing-overlapping-intervals
  (let [output (summary-output {:target 'app
                                :baseline-ms 50
                                :baseline-worker-times [{:worker 2
                                                         :duration-ms 120
                                                         :start-ms 10
                                                         :load-ms 20
                                                         :work-ms 60
                                                         :idle-ms 25
                                                         :stop-ms 5}]})]
    (is (str/includes? output "### Baseline workers (work)"))
    (is (str/includes? output "| Target | Slot | Total | Start | Load | Work | Idle | Stop |"))
    (is (str/includes? output "| `app` | 2 | 120 ms | 10 ms | 20 ms | 60 ms | 25 ms | 5 ms |"))
    (is (str/includes? output "Their sum is work, not baseline wall time"))))

(deftest timing-table-shows-resource-waits-and-discarded-baseline-work
  (let [output (summary-output {:target 'app.core
                                :lock-ms 1
                                :resource-locks {:core-wait-ms 2
                                                 :machine-wait-ms 3}
                                :baseline-resource-locks {:core-wait-ms 4
                                                          :machine-wait-ms 5}
                                :baseline-failed-work-ms 6
                                :baseline-stages {:worker-lock-ms 7}})
        rows (drop-while #(not (str/starts-with? % "| Target | Total |")) (str/split-lines output))
        columns #(count (filter #{\|} %))]
    (is (str/includes? output "| Folder lock | Core wait | Machine wait | Worker core wait | Worker machine wait | Failed baseline work | Worker locks wall |"))
    (is (str/includes? output "| 1 ms | 2 ms | 3 ms | 4 ms | 5 ms | 6 ms | 7 ms |"))
    (is (apply = (map columns (take 3 rows))))))

(deftest partial-summary-leads-with-missing-targets-and-shows-finished-ones
  (let [text (summary-output {:partial? true
                              :targets-pending '[b c]
                              :exit 2
                              :duration-ms 120
                              :report-write-ms 17
                              :report-prepare-ms 3
                              :totals {:mutants 1
                                       :survived 1}
                              :targets [{:target 'a
                                         :mutants [{:id "f"
                                                    :outcome :survived}]
                                         :totals {:mutants 1
                                                  :survived 1}}]})]
    (is (str/includes? text "This run is partial. Targets still missing: b, c."))
    (is (< (str/index-of text "This run is partial") (str/index-of text "Exit code")))
    (is (str/includes? text "| `a` | 1 | 0 | 1 |"))
    (is (str/includes? text "Report writes completed before this report: 17 ms. This excludes its own write."))
    (is (str/includes? text "| Report preparation | Completed report writes |\n| --- | --- |\n| 3 ms | 17 ms |"))
    (is (str/includes? text "- `a` `"))))

(deftest a-final-summary-has-no-partial-notice
  (let [text (summary-output {:exit 0
                              :totals {}
                              :targets [{:target 'a
                                         :totals {}}]})]
    (is (not (str/includes? text "This run is partial")))
    (is (not (str/includes? text "Targets still missing")))
    (is (not (str/includes? text "Report writes completed")))
    (is (not (str/includes? text "| Report preparation |")))
    (is (str/includes? text "| `a` |"))))

(deftest cancellation-keeps-the-summary-and-artifact-steps
  (doseq [path [".github/workflows/pr-mutation.yml" ".github/workflows/nightly.yml"]]
    (let [workflow (slurp path)]
      (is (re-find #"Write the job summary\s+if: always\(\)" workflow))
      (is (re-find #"uses: actions/upload-artifact@v7\s+if: always\(\)" workflow)))))

(deftest summary-prints-structured-baseline-worker-failures
  (let [details {:worker 2
                 :phase :job
                 :job-id 0
                 :last-test 'app-test/stuck
                 :waited-ms 51
                 :limit-ms 50
                 :exit-code 7
                 :log "cache/workers/2.log"}
        output (summary-output {:target 'app
                                :exit 2
                                :baseline-worker-failure details})]
    (is (str/includes? output "Baseline worker failure for `app`"))
    (is (str/includes? output (pr-str details)))))

(deftest timing-table-keeps-partial-worker-connect-auth-and-dump-times-visible
  (let [output (summary-output {:target 'app
                                :exit 2
                                :baseline-worker-times [{:worker 2
                                                         :worker-connect-ms 17
                                                         :worker-auth-ms 3
                                                         :worker-dump-ms 9}]})]
    (is (str/includes? output "### Baseline workers (work)"))
    (is (str/includes? output "| Connect | Auth | Dump |"))
    (is (str/includes? output "| `app` | 2 |  |  |  |  |  |  | 17 ms | 3 ms | 9 ms |"))))

(deftest summary-shows-plan-and-mutant-tests-and-unexplained-time
  (let [text (summary-output {:target 'app
                              :duration-ms 9000
                              :prepare-ms 100
                              :load-ms 200
                              :test-load-ms 300
                              :mutants [{:def "f"
                                         :ms 99000}]
                              :plan-ms {"f" 99000}
                              :trace {:steps [{:jvm 1
                                               :kind :jvm-start
                                               :ms 500}
                                              {:jvm 1
                                               :kind :baseline
                                               :ms 1000}
                                              {:jvm 1
                                               :kind :plan-check
                                               :def "f"
                                               :ms 2000
                                               :slowest-test {:test 'a/check
                                                              :ms 1500}}
                                              {:jvm 2
                                               :kind :mutant
                                               :def "f"
                                               :ms 3000
                                               :slowest-test {:test 'b/check
                                                              :ms 2500}}]
                                      :small-steps {[2 :mutant "f"] {:count 3
                                                                     :ms 900
                                                                     :slowest-test {:test 'c/check
                                                                                    :ms 300}}}}})]
    (is (str/includes? text "| Definition | Plan checks | Slowest plan test | Mutants | Slowest mutant test |"))
    (is (str/includes? text "| `app/f` | 2 s | `a/check` 2 s | 4 s | `b/check` 3 s |"))
    (is (str/includes? text "Time no step or named phase explains:"))
    (is (str/includes? text "- `app`: 1000 ms"))))

(deftest timing-table-adds-unfinished-mutant-time-and-subtracts-it-from-other
  (let [output (summary-output {:target 'app
                                :duration-ms 20000
                                :baseline-ms 1000
                                :plan-ms {"f" 2000}
                                :mutants [{:def "f"
                                           :ms 3000}]
                                :unfinished-ms 4000})]
    (is (str/includes? output "| `app` | 20 s |  | 1 s | 2 s | 7 s | 11 s |"))))

(deftest summary-ranks-only-ten-definitions-across-targets-with-stable-ties
  (let [text (summary-output {:targets [{:target 'a
                                         :duration-ms 1
                                         :trace {:small-steps {[1 :mutant "small"] {:count 1
                                                                                    :ms 10}}}}
                                        {:target 'b
                                         :trace {:steps (mapv (fn [i] {:kind :plan-check
                                                                       :def (str "f" i)
                                                                       :ms (* 1000 i)}) (range 1 12))}}]})
        rows (last (str/split text #"### Slowest definitions, plan checks and mutants"))]
    (is (= 10 (count (re-seq #"\| `b/f" rows))))
    (is (not (str/includes? rows "`b/f1`")))
    (is (not (str/includes? rows "`a/small`")))
    (is (< (str/index-of rows "`b/f11`") (str/index-of rows "`b/f10`")))
    (is (str/includes? text "- `a`: 0 ms"))))

(deftest summary-reads-old-definition-times-without-a-trace
  (let [text (summary-output {:target 'app
                              :duration-ms 100
                              :mutants [{:def "f"
                                         :ms 4}
                                        {:def "f"
                                         :ms 3}
                                        {:def "unused"}]
                              :plan-ms {"f" 5
                                        "g" 12}})]
    (is (str/includes? text "| `app/f` | 5 ms |  | 7 ms |  |"))
    (is (< (str/index-of text "`app/f`") (str/index-of text "`app/g`")))
    (is (not (str/includes? text "Time no step or named phase explains:")))))
