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
