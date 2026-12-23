;; Print the EDN report of a mutation run as Markdown for the GitHub job summary.
;; Usage: clojure -M .github/scripts/mutation_summary.clj REPORT.edn... [TITLE]

(require '[clojure.edn :as edn]
         '[clojure.string :as str])

(defn- seconds [ms]
  (if ms (format "%.0f s" (/ ms 1000.0)) ""))

(defn- baseline-time [ms]
  (if (and ms (< ms 1000)) (str ms " ms") (seconds ms)))

(defn- percent [score]
  (if score (format "%.1f%%" (* 100.0 score)) ""))

(defn- row [cells]
  (str "| " (str/join " | " cells) " |"))

(defn- no-tests-note [mutants]
  (let [n (count (filter #(false? (:tests-run? %)) mutants))]
    (when (pos? n)
      (str n (if (= 1 n) " mutant" " mutants") " had no test that calls their function, so no test ran for them."))))

(defn- trace-steps [{:keys [trace]}]
  (concat (:steps trace)
          (map (fn [[[jvm kind def-name] value]] (assoc value :jvm jvm :kind kind :def def-name))
               (:small-steps trace))))

(defn- unexplained-ms [{:keys [duration-ms trace prepare-ms load-ms test-load-ms]
                        :as target}]
  (when (and duration-ms trace)
    (max 0 (- duration-ms (reduce + 0 (keep #(when-not (:work? %) (:ms %)) (trace-steps target)))
              (or prepare-ms 0) (or load-ms 0) (or test-load-ms 0)))))

(defn- slower [a b]
  (if (> (:ms b -1) (:ms a -1)) b a))

(defn- definition-times [{:keys [trace target mutants plan-ms]
                          :as result}]
  (if trace
    (for [{:keys [def kind ms slowest-test]} (trace-steps result) :when def]
      {:target target
       :def def
       :kind kind
       :ms ms
       :slowest-test slowest-test})
    (concat (map #(assoc % :target target :kind :mutant) (filter :ms mutants))
            (map (fn [[def-name ms]] {:target target
                                      :def def-name
                                      :kind :plan-check
                                      :ms ms}) plan-ms))))

(defn- slow-definitions [targets]
  (->> targets
       (mapcat definition-times)
       (reduce (fn [sums {:keys [target def kind ms slowest-test]}]
                 (-> sums
                     (update-in [[target def] kind] (fnil + 0) ms)
                     (update-in [[target def] :slowest-tests kind] slower slowest-test))) {})
       (sort-by (fn [[identity times]] [(- (+ (:plan-check times 0) (:mutant times 0))) (str identity)]))
       (take 10)))

(defn- report-targets [report]
  (or (:targets report) [report]))

(defn- merge-reports [reports]
  (if (= 1 (count reports))
    (first reports)
    {:targets (vec (mapcat report-targets reports))
     :totals (apply merge-with + (map :totals reports))
     :exit (reduce max 0 (keep :exit reports))
     :duration-ms (reduce max 0 (keep :duration-ms reports))
     :partial? (boolean (some :partial? reports))
     :targets-pending (vec (mapcat :targets-pending reports))
     :report-prepare-ms (reduce + 0 (keep :report-prepare-ms reports))
     :report-write-ms (reduce + 0 (keep :report-write-ms reports))}))

(let [report-files (filter #(str/ends-with? % ".edn") *command-line-args*)
      title (last (remove #(str/ends-with? % ".edn") *command-line-args*))
      report (merge-reports (mapv #(edn/read-string (slurp %)) report-files))
      targets (or (:targets report) [report])
      totals (:totals report)
      gaps #{:survived :no-coverage}]
  (println (str "## " (or title "Mutation check") "\n"))
  (when (:partial? report)
    (println (str "This run is partial. Targets still missing: "
                  (str/join ", " (map str (:targets-pending report))) ".\n")))
  (println (str "Exit code " (:exit report) ", in " (seconds (:duration-ms report)) ". "
                (:mutants totals 0) " mutants: " (:killed totals 0) " killed, " (:survived totals 0) " survived, "
                (:no-coverage totals 0) " no coverage, " (:timeout totals 0) " timed out, "
                (:unviable totals 0) " unviable.\n"))
  (when (> (count report-files) 1)
    (println (str (count report-files) " jobs ran in parallel; the time is the slowest job.\n")))
  (println (row ["Target" "Mutants" "Killed" "Survived" "No coverage" "Timed out" "Score" "Time" "Stopped"]))
  (println (row (repeat 9 "---")))
  (doseq [{:keys [target score duration-ms stopped]
           t :totals} targets]
    (println (row [(str "`" target "`") (:mutants t 0) (:killed t 0) (:survived t 0) (:no-coverage t 0)
                   (:timeout t 0) (percent score) (seconds duration-ms) (or stopped "")])))
  (doseq [{:keys [target baseline-worker-failure]} targets :when baseline-worker-failure]
    (println (str "\nBaseline worker failure for `" target "`:\n\n```edn\n" (pr-str baseline-worker-failure) "\n```")))
  (let [survivors (for [{:keys [target mutants]} targets
                        m mutants
                        :when (gaps (:outcome m))]
                    [target m])]
    (println "\n### Survivors\n")
    (when-let [note (no-tests-note (mapcat :mutants targets))]
      (println (str "Total: " note "\n"))
      (doseq [{:keys [target mutants]} targets]
        (when-let [note (no-tests-note mutants)]
          (println (str "- `" target "`: " note))))
      (println))
    (if (seq survivors)
      (doseq [[target {:keys [id outcome]}] survivors]
        (println (str "- `" target "` `" id "`: " (name outcome))))
      (println "None.")))
  (let [far (for [{:keys [target mutants]} targets
                  m mutants
                  :when (and (= :killed (:outcome m)) (:own-tests-passed? m))]
              [target m])]
    (when (seq far)
      (println "\n### Killed only by the tests of other namespaces\n")
      (println "Give each one a test in the namespace's own test file, or a reason.\n")
      (doseq [[target {:keys [id]}] far]
        (println (str "- `" target "` `" id "`")))))
  (println "\n### Where the time went\n")
  (when-let [ms (:report-write-ms report)]
    (println (row ["Report preparation" "Completed report writes"]))
    (println (row ["---" "---"]))
    (println (row [(baseline-time (:report-prepare-ms report)) (baseline-time ms)]))
    (println (str "\nReport writes completed before this report: " ms " ms. This excludes its own write.\n")))
  (println (row ["Target" "Total" "JVMs" "All baselines" "Plan checks" "Mutants" "Other" "Prepare" "Load" "Baseline" "Write check" "Reused" "Test load" "Baseline key" "Snapshot" "Git ignored" "Capture scan" "Recording" "Wrap" "Tests" "Fixtures/overhead" "Unwrap" "Guard start" "Cache write" "Plain" "Baseline other" "Hint lookup" "Hints" "Inventory" "Grouping" "Manifest" "Jobs wall" "Merge" "Worker start" "Worker load" "Dispatch" "State" "Worker stop" "Worker connect" "Worker auth" "Worker shutdown" "Worker dump" "Folder lock" "Core wait" "Machine wait" "Worker core wait" "Worker machine wait" "Failed baseline work" "Worker locks wall"]))
  (println (row (repeat 49 "---")))
  (doseq [{:keys [target duration-ms jvms plan-ms mutants unfinished-ms prepare-ms load-ms baseline-ms baseline-write-check-ms baseline-reused? test-load-ms baseline-stages baseline-recording-stages baseline-timing-hints? lock-ms resource-locks baseline-resource-locks baseline-failed-work-ms]} targets]
    (let [plans (reduce + 0 (vals plan-ms))
          mutant-ms (+ (reduce + 0 (keep :ms mutants)) (or unfinished-ms 0))
          baselines (if (some? jvms) (reduce + 0 (map :baseline-ms jvms)) baseline-ms)
          other (when duration-ms (max 0 (- duration-ms plans mutant-ms)))]
      (println (row [(str "`" target "`") (seconds duration-ms) (when (some? jvms) (count jvms)) (baseline-time baselines) (seconds plans) (seconds mutant-ms)
                     (seconds other) (seconds prepare-ms) (seconds load-ms)
                     (baseline-time baseline-ms)
                     (when baseline-write-check-ms (str baseline-write-check-ms " ms"))
                     (if (some? baseline-reused?) (if baseline-reused? "yes" "no") "")
                     (baseline-time test-load-ms)
                     (baseline-time (:cache-key-ms baseline-stages))
                     (baseline-time (:guard-snapshot-ms baseline-stages))
                     (baseline-time (:git-ignored-ms baseline-stages))
                     (baseline-time (:capture-scan-ms baseline-stages))
                     (baseline-time (:recording-ms baseline-stages))
                     (baseline-time (:wrap-ms baseline-recording-stages))
                     (baseline-time (:tests-ms baseline-recording-stages))
                     (baseline-time (:fixtures-and-test-overhead-ms baseline-recording-stages))
                     (baseline-time (:unwrap-ms baseline-recording-stages))
                     (baseline-time (:guard-start-ms baseline-stages))
                     (baseline-time (:cache-write-ms baseline-stages))
                     (baseline-time (:plain-ms baseline-stages))
                     (baseline-time (:other-ms baseline-stages))
                     (baseline-time (:timing-hint-ms baseline-stages))
                     (when (some? baseline-timing-hints?) (if baseline-timing-hints? "yes" "no"))
                     (baseline-time (:inventory-ms baseline-stages))
                     (baseline-time (:grouping-ms baseline-stages))
                     (baseline-time (:manifest-ms baseline-stages))
                     (baseline-time (:jobs-ms baseline-stages))
                     (baseline-time (:merge-ms baseline-stages))
                     (baseline-time (:worker-start-ms baseline-stages))
                     (baseline-time (:worker-load-ms baseline-stages))
                     (baseline-time (:dispatch-ms baseline-stages))
                     (baseline-time (:state-ms baseline-stages))
                     (baseline-time (:worker-stop-ms baseline-stages))
                     (baseline-time (:worker-connect-ms baseline-stages))
                     (baseline-time (:worker-auth-ms baseline-stages))
                     (baseline-time (:worker-shutdown-ms baseline-stages))
                     (baseline-time (:worker-dump-ms baseline-stages))
                     (baseline-time lock-ms)
                     (baseline-time (:core-wait-ms resource-locks))
                     (baseline-time (:machine-wait-ms resource-locks))
                     (baseline-time (:core-wait-ms baseline-resource-locks))
                     (baseline-time (:machine-wait-ms baseline-resource-locks))
                     (baseline-time baseline-failed-work-ms)
                     (baseline-time (:worker-lock-ms baseline-stages))]))))
  (println (str "\nTotal includes every JVM, including child startup and shutdown. All baselines sums their baseline and reuse steps."
                " Shared setup and a shared baseline count for each target that used them."
                " Prepare, Load, Baseline, Write check, Reused and baseline stages describe the last JVM. Plan checks and Mutants include every JVM. Mutants includes unfinished runs."
                " Wrap, Tests, Fixtures/overhead and Unwrap are parts of Recording, summed over retries."
                " Fixtures/overhead also includes test dispatch, output capture and thread work. Test load happens before Baseline."
                " Baseline includes reuse work and the write allowance check. Other is the total less Plan checks and Mutants; it includes baselines and JVM startup."))
  (when (some :trace targets)
    (println "\nTime no step or named phase explains:\n")
    (doseq [target targets :let [ms (unexplained-ms target)] :when (some? ms)]
      (println (str "- `" (:target target) "`: " ms " ms"))))
  (let [jobs (for [{:keys [target baseline-job-times]} targets
                   job baseline-job-times] [target job])]
    (when (seq jobs)
      (println "\n### Baseline jobs (work)\n")
      (println (row ["Target" "Job" "Work" "Accepted" "Failed work" "Recording" "Plain"]))
      (println (row (repeat 7 "---")))
      (doseq [[target {:keys [id work-ms accepted-ms failed-work-ms stages]}] jobs]
        (println (row [(str "`" target "`") (pr-str id) (baseline-time work-ms) (baseline-time accepted-ms) (baseline-time failed-work-ms)
                       (baseline-time (:recording-ms stages)) (baseline-time (:plain-ms stages))])))
      (println "\nWork includes failed attempts. Accepted work sets the serial timeout estimate. Job work can overlap in workers; do not subtract it from wall time.")))
  (let [workers (for [{:keys [target baseline-worker-times]} targets
                      worker baseline-worker-times] [target worker])]
    (when (seq workers)
      (println "\n### Baseline workers (work)\n")
      (println (row ["Target" "Slot" "Total" "Start" "Load" "Work" "Idle" "Stop" "Connect" "Auth" "Dump"]))
      (println (row (repeat 11 "---")))
      (doseq [[target {:keys [worker duration-ms start-ms load-ms work-ms idle-ms stop-ms worker-connect-ms worker-auth-ms worker-dump-ms]}] workers]
        (println (row [(str "`" target "`") worker (baseline-time duration-ms) (baseline-time start-ms)
                       (baseline-time load-ms) (baseline-time work-ms) (baseline-time idle-ms) (baseline-time stop-ms)
                       (baseline-time worker-connect-ms) (baseline-time worker-auth-ms) (baseline-time worker-dump-ms)])))
      (println "\nWorker intervals overlap. Their sum is work, not baseline wall time.")))
  (let [connections (for [{:keys [target baseline-worker-times]} targets
                          worker baseline-worker-times
                          connection [(assoc (:main-transport-times worker) :owner (str "main/" (:worker worker)))
                                      (merge (:transport-times worker) {:owner (str "worker " (:worker worker) "/" (:generation worker))
                                                                        :load-ms (:load-ms worker)
                                                                        :lock-ms (:lock-ms worker)})]]
                      [target connection])]
    (when (seq connections)
      (println "\n### Baseline sockets (work)\n")
      (println (row ["Target" "Owner" "Lock" "Load" "Write" "Parse" "Bytes sent" "Bytes read"]))
      (println (row (repeat 8 "---")))
      (doseq [[target {:keys [owner lock-ms load-ms write-ms parse-ms write-bytes read-bytes]}] connections]
        (println (row [(str "`" target "`") owner (baseline-time lock-ms) (baseline-time load-ms) (baseline-time write-ms) (baseline-time parse-ms) write-bytes read-bytes])))
      (println "\nSocket work overlaps wall phases. Worker load is work in another JVM. Do not add these to baseline wall time.")))
  (let [slowest (slow-definitions targets)
        test-time (fn [test] (when test (str "`" (:test test) "` " (baseline-time (:ms test)))))]
    (when (seq slowest)
      (println "\n### Slowest definitions, plan checks and mutants\n")
      (println (row ["Definition" "Plan checks" "Slowest plan test" "Mutants" "Slowest mutant test"]))
      (println (row (repeat 5 "---")))
      (doseq [[[target def-name] {:keys [plan-check mutant slowest-tests]}] slowest]
        (println (row [(str "`" target "/" def-name "`") (baseline-time (or plan-check 0))
                       (test-time (:plan-check slowest-tests)) (baseline-time (or mutant 0))
                       (test-time (:mutant slowest-tests))]))))))
