(ns mutacio.report
  "Summarize a run, print its report to the console, and turn it into an exit code."
  (:require
   [clojure.pprint :as pprint]
   [clojure.string :as str])
  (:import
   (java.time Duration Instant)
   (java.util Locale)))

(def ^:dynamic *step-tests*
  "Collect test observations for the current trace step."
  nil)

(defn slowest-test
  "Return the slower observation, keeping the first on a tie."
  [a b]
  (cond
    (nil? a) b
    (nil? b) a
    :else (if (> (:ms b) (:ms a)) b a)))

(def ^:dynamic *test-observer*
  "Keep the current collector callable while its namespace is mutated."
  nil)

(defn- test-observer [tests]
  (let [slower slowest-test]
    (fn [{:keys [test-ms test-count]}]
      (swap! tests
             (fn [observed]
               {:test-count (+ (:test-count observed 0) (or test-count (count test-ms)))
                :slowest-test (->> test-ms
                                   (sort-by (comp str key))
                                   (map (fn [[test ms]] {:test test
                                                         :ms ms}))
                                   (reduce slower (:slowest-test observed)))})))))

(defn observe-tests!
  "Add a test run's observations to the current step."
  [run]
  (when *step-tests*
    ((test-observer *step-tests*) run)))

(def ^:private trace-detail-ms
  "Keep individual definition steps only above this time."
  1000)

(defn add-trace-step
  "Keep a slow step, or fold a short definition step into its JVM and kind."
  [trace {:keys [jvm kind def ms]
          :as step}]
  (if (or (nil? def) (> ms trace-detail-ms))
    (update trace :steps (fnil conj []) step)
    (update-in trace [:small-steps [jvm kind def]]
               (fn [small]
                 {:count (inc (:count small 0))
                  :ms (+ (:ms small 0) ms)
                  :test-count (+ (:test-count small 0) (:test-count step 0))
                  :slowest-test (slowest-test (:slowest-test small) (:slowest-test step))}))))

(defn trace-step!
  "Measure a step and retain its tests even when it throws."
  [trace origin entry f]
  (let [started (System/currentTimeMillis)
        clock (System/nanoTime)
        tests (atom {:test-count 0})
        observer (test-observer tests)
        record-step add-trace-step
        result (volatile! nil)]
    (binding [*step-tests* tests
              *test-observer* observer]
      (try (vreset! result (f))
           (finally
             (swap! trace record-step
                    (merge {:jvm 1
                            :start-ms (- started origin)
                            :ms (long (/ (- (System/nanoTime) clock) 1e6))}
                           entry @tests
                           (select-keys @result [:outcome :stuck? :retried? :timeout-ms])
                           (when (:kind @result) {:decision (:kind @result)}))))))))

(defn- merge-small-steps [p q]
  {:count (+ (:count p) (:count q))
   :ms (+ (:ms p) (:ms q))
   :test-count (+ (:test-count p) (:test-count q))
   :slowest-test (slowest-test (:slowest-test p) (:slowest-test q))})

(defn merge-traces
  "Join disjoint attempts in execution order."
  [a b]
  (cond-> {}
    (or (:steps a) (:steps b)) (assoc :steps (into (vec (:steps a)) (:steps b)))
    (or (:small-steps a) (:small-steps b)) (assoc :small-steps (merge-with merge-small-steps (:small-steps a) (:small-steps b)))))

(defn child-trace
  "Place a child's local trace on the command clock and number its JVM."
  [trace jvm offset startup-start startup-ms]
  (-> trace
      (update :steps (fn [steps]
                       (into [{:kind :jvm-start
                               :jvm jvm
                               :start-ms startup-start
                               :ms startup-ms
                               :test-count 0}]
                             (map #(-> % (update :jvm + (dec jvm)) (update :start-ms + offset))) steps)))
      (update :small-steps (fn [small]
                             (into {} (map (fn [[[number kind def-name] value]] [[(+ number (dec jvm)) kind def-name] value])) small)))))

(defn merge-run-times
  "Carry current-run times into the last attempt without changing its outcomes."
  [earlier latest]
  (let [times (into {} (keep (fn [m] (when (:ms m) [(:id m) (:ms m)]))) (:mutants earlier))]
    (cond-> latest
      (seq times) (update :mutants (fn [mutants]
                                     (mapv (fn [m]
                                             (if-let [ms (get times (:id m))]
                                               (update m :ms (fnil + 0) ms)
                                               m)) mutants)))
      (or (:plan-ms earlier) (:plan-ms latest)) (assoc :plan-ms (merge-with + (:plan-ms earlier) (:plan-ms latest)))
      (or (:plan-stages earlier) (:plan-stages latest)) (assoc :plan-stages (merge-with into (:plan-stages earlier) (:plan-stages latest)))
      (or (:unfinished-ms earlier) (:unfinished-ms latest)) (assoc :unfinished-ms (+ (:unfinished-ms earlier 0) (:unfinished-ms latest 0)))
      (or (:trace earlier) (:trace latest)) (assoc :trace (merge-traces (:trace earlier) (:trace latest))))))

(defn apply-command
  "Return the command that writes `mutant` of `target` into its file, as the reports show it, quoted for a shell."
  [target {:keys [row col from]}]
  (str "clojure -M:test:mutate " target " --apply '" row ":" col ":" from "'"))

(defn test-name
  "Name a test var as the reports do: namespace/name."
  [test-var]
  (str (symbol test-var)))

(def ^:private slow-test-share
  "The share of baseline time at which a test namespace is worth listing."
  0.2)

(defn- print-times
  "Print up to five test namespaces that each take at least 20% of the baseline time, slowest first."
  [namespace-ms baseline-ms label]
  (let [slow (filter (fn [[_ ms]] (>= ms (* slow-test-share baseline-ms))) namespace-ms)]
    (when (seq slow)
      (println (str "Slowest test namespaces (test time, share of " label "):"))
      (doseq [[ns-sym ms] (take 5 (sort-by (fn [[ns-sym ms]] [(- ms) (str ns-sym)]) slow))]
        (println (String/format Locale/ROOT "  %s: %.1f s (%.0f%%)"
                                (to-array [ns-sym (/ ms 1000.0) (* 100.0 (/ ms baseline-ms))])))))))

(defn print-test-times
  "Print the serial baseline's slowest test namespaces."
  [namespace-ms baseline-ms]
  (print-times namespace-ms (max 1 baseline-ms) "baseline"))

(defn print-test-work-times
  "Print worker test-work shares without treating overlapping observations as elapsed time."
  [namespace-ms accepted-ms]
  (print-times namespace-ms (reduce max (max 1 accepted-ms) (vals namespace-ms)) "baseline test work"))

(defn- outcome-key [outcome]
  (case outcome
    :passed :survived
    :failed :killed
    outcome))

(defn- outcome-counts [results]
  (merge {:killed 0
          :survived 0
          :no-coverage 0
          :unviable 0
          :timeout 0}
         (frequencies (map (comp outcome-key :outcome) results))))

(defn reached-defs
  "Return the definitions of `results` that the tests reach: a test killed one of their mutants, or timed out on one.

  A mutant that threw while it loaded shows nothing about the tests."
  [results]
  (set (keep #(when (and (contains? #{:failed :timeout} (:outcome %)) (not (:at-load? %))) (:def %))
             results)))

(defn reported-outcome
  "Count a passing mutant as survived when tests reached its definition."
  [reached {:keys [outcome def tests-run?]}]
  (if (and (= :no-coverage outcome) (not (false? tests-run?)) (contains? reached def))
    :passed
    outcome))

(defn summarize
  "Return the report of a run: each definition's counts, the definitions not mutated or with no coverage, and every outcome.

  A definition is reached by the tests when a test kills one of its mutants or times out on one,
  so its other passing mutants survived, even when the coverage pass saw no call. A mutant reported
  without running tests keeps no coverage. A mutant that threw
  while it loaded shows nothing about the tests. The score is killed over killed,
  survived and no-coverage mutants; the covered score leaves the mutants no test reaches out, so it
  shows how well the tests check the code they run. Each definition names the tests its mutants
  ran, from its plan in `plans`, or :every when they ran every test."
  [{:keys [defs-in-scope loaded-once const-defs other-forms unreached results ignored stopped note plans]}]
  (let [reached (reached-defs results)
        results (map #(assoc % :outcome (reported-outcome reached %)) results)
        by-def (group-by :def results)
        counts (outcome-counts results)
        covered (+ (:killed counts) (:survived counts))
        scored (+ covered (:no-coverage counts))
        unreached-counts (frequencies (map :def unreached))]
    {:definitions (vec (for [def-name (distinct defs-in-scope)
                             :let [def-results (get by-def def-name)]
                             :when (seq def-results)]
                         (assoc (outcome-counts def-results)
                                :def def-name
                                :mutants (count def-results)
                                :tests (let [{:keys [kind tests]} (get plans def-name)]
                                         (cond
                                           (= :subset kind) (->> tests (map test-name) sort vec)
                                           kind :every
                                           :else [])))))
     :not-mutated (->> defs-in-scope
                       (remove (set (map :def ignored)))
                       (remove #(or (contains? by-def %) (contains? unreached-counts %)))
                       distinct
                       vec)
     :loaded-once (vec (distinct loaded-once))
     :const-defs (vec (distinct const-defs))
     :other-forms (vec (distinct other-forms))
     :unreached (vec (for [def-name (distinct (map :def unreached))]
                       {:def def-name
                        :mutants (get unreached-counts def-name)}))
     :not-covered (vec (for [def-name (distinct defs-in-scope)
                             :when (some #(= :no-coverage (:outcome %)) (get by-def def-name))]
                         def-name))
     :note note
     :tests-run (update-vals (or plans {}) :kind)
     :totals (assoc counts :mutants (count results))
     :score (when (pos? scored) (double (/ (:killed counts) scored)))
     :covered-score (when (pos? covered) (double (/ (:killed counts) covered)))
     :mutants (mapv #(-> %
                         (select-keys [:id :def :row :col :end-row :end-col :from :swap :at-load? :own-tests-passed?
                                       :retried? :timeout-ms :ms :restore-error :tests-run?])
                         (assoc :to (pr-str (:to %))
                                :outcome (outcome-key (:outcome %)))
                         (cond->
                          (:killed-by %) (assoc :killed-by (test-name (:killed-by %)))
                          (:stuck? %) (assoc :stuck? true)))
                    results)
     :ignored (mapv #(-> %
                         (select-keys [:id :def :row :col :end-row :end-col :from :swap])
                         (assoc :to (pr-str (:to %))
                                :reason (:skip-reason %)))
                    ignored)
     :stopped stopped}))

(defn progress-sentence
  "Say how gaps changed or why the runs cannot be compared, without a closing period."
  [{:keys [closed new still-open not-run-before not-compared]}]
  (if not-compared
    "Not compared with the last run: it ran other tests"
    (str "Since the last run: " (count closed) (if (= 1 (count closed)) " gap" " gaps") " closed, " new " new, "
         still-open " still open" (when (pos? not-run-before) (str ", " not-run-before " open now "
                                                                   (if (= 1 not-run-before) "was" "were") " not run last time")))))

(defn- print-list [title names]
  (when (seq names)
    (println (str "\n" title ": " (str/join ", " names)))))

(defn format-percent
  "Return `ratio` as a whole percentage, or \"n/a\" when it is nil."
  [ratio]
  (if ratio (format "%.0f%%" (* 100.0 ratio)) "n/a"))

(def ^:private lines-with-text
  "How many source lines with survivors the console shows with their text before and after each swap."
  10)

(def ^:private line-width
  "How many characters of a line the console shows before and after a swap, so a long line is cut around it."
  100)

(def ^:private context-width
  "How many characters before a swap a cut line keeps, unless that leaves fewer than `line-width` up to the line end."
  40)

(defn- cut-line [line start]
  (let [end (+ start line-width)]
    (str (when (pos? start) "… ")
         (subs line start (min end (count line)))
         (when (< end (count line)) " …"))))

(def ^:private progress-tags
  "How the console tags a gap against the last run."
  {:new "(new)"
   :still-open "(still open)"})

(defn- print-head [{:keys [def row col from to since-last-run]}]
  (println (str (format "  %d:%d  %s -> %s  in %s" row col from to def)
                (some->> (progress-tags since-last-run) (str "  ")))))

(defn- swap-pair
  "Pair `line` before and after `from` at `col` turns into `to`, without its indent, with one start to cut both at.

  Return nil when `from` is not at its place."
  [line {:keys [col from to]}]
  (let [indent (- (count line) (count (str/triml line)))
        start (dec col)
        end (+ start (count from))]
    (when (and (<= end (count line)) (= from (subs line start end)))
      (let [before (subs line indent)
            after (str (subs line indent start) to (subs line end))]
        {:before before
         :after after
         :cut-start (max 0 (min (- start indent context-width)
                                (- (max (count before) (count after)) line-width)))}))))

(defn- print-swaps
  "Print the survivors on `line`, each with its header and the line after its swap, below the line before the swaps.

  The line before shows again when a swap needs another part of a long line. A survivor whose `from` is not at its
  place shows the line once instead."
  [line survivors]
  (reduce (fn [shown-start mutant]
            (print-head mutant)
            (if-let [{:keys [before after cut-start]} (swap-pair line mutant)]
              (do
                (when (not= shown-start cut-start)
                  (println (str "    - " (cut-line before cut-start))))
                (println (str "    + " (cut-line after cut-start)))
                cut-start)
              (do
                (println (str "      " (str/trim line)))
                shown-start)))
          nil
          survivors))

(defn- print-survivors [survivors source-lines {:keys [report html]}]
  (println "\nSurvived:")
  (let [line-groups (sort-by key (group-by :row survivors))]
    (doseq [[index [row group]] (map-indexed vector line-groups)]
      (if (< index lines-with-text)
        (print-swaps (nth source-lines (dec row) "") group)
        (run! print-head group)))
    (when (< lines-with-text (count line-groups))
      (println (str "  The first " lines-with-text " lines show their text; "
                    (cond
                      html (str "every survivor's line is in " html ".")
                      report (str "--html FILE shows every survivor's line, and " report " has them all as EDN.")
                      :else "--html FILE shows every survivor's line, and -r FILE writes them all as EDN."))))))

(defn totals-sentence
  "Return the counts of `totals` as a sentence.

  Such as \"3 mutants: 2 killed, 1 survived, 0 no coverage, 0 unviable, 0 timed out.\""
  [{:keys [mutants killed survived no-coverage unviable timeout]}]
  (format "%d mutants: %d killed, %d survived, %d no coverage, %d unviable, %d timed out."
          mutants killed survived no-coverage unviable timeout))

(defn test-run-note
  "Describe a mutant's stuck tests, timeout or second run, or return nil when none applies."
  [{:keys [outcome timeout-ms retried? stuck?]}]
  (if stuck?
    (str "Its tests kept running after the timeout. An endless loop in a mutant is expected and counts as caught."
         " Raise --timeout only if the tests are slow.")
    (when timeout-ms
      (cond
        (= :timeout outcome)
        (str (when retried? "Its tests ran again after the default timeout. ")
             "Its tests ran past " timeout-ms " ms. --timeout " (* 3 timeout-ms) " gives them more time.")

        retried?
        (str "Its tests ran again after the default timeout, with a limit of " timeout-ms " ms.")))))

(defn coverage-note
  "Describe how many mutants trusted coverage and ran no test."
  [mutants]
  (let [n (count (filter #(false? (:tests-run? %)) mutants))]
    (when (pos? n)
      (str n (if (= 1 n) " mutant" " mutants") " had no test that calls their function, so no test ran for them"
           " (--trust-coverage)."))))

(defn print-report
  "Print the console report of `summary`: the counts, what was not mutated, the survivors, far kills, and the score.

  The survivors on the first 10 lines show the line before and after each swap. `source-lines` are the target's lines,
  `since` is the ref of `-s` or nil, `target` names the namespace for the example --apply command and its test namespace, `report` and
  `html` are the files of `-r` and `--html`, or nil."
  [{:keys [definitions not-mutated not-covered loaded-once const-defs other-forms unreached totals score
           covered-score mutants ignored stopped note progress]}
   {:keys [source-lines since target defer-coverage-note?]
    :as options}]
  (let [survivors (filter #(= :survived (:outcome %)) mutants)
        def-tag (fn [def-name]
                  (let [tags (->> mutants
                                  (filter #(and (= def-name (:def %)) (= :no-coverage (:outcome %))))
                                  (keep :since-last-run)
                                  set)]
                    (some->> (some tags [:new :still-open]) progress-tags (str " "))))]
    (pprint/print-table [:def :mutants :killed :survived :no-coverage :unviable :timeout] definitions)
    (print-list "No coverage, no test calls them through their var" (map #(str % (def-tag %)) not-covered))
    (print-list (str "Not mutated, no operator " (if since "on the changed lines" "applies")) not-mutated)
    (print-list "Not mutated, loaded once" loaded-once)
    (print-list "Not mutated, ^:const, callers copy its value" const-defs)
    (print-list "Not mutated, not a definition" other-forms)
    (print-list "Not reached, the run stopped early" (map #(str (:def %) " (" (:mutants %) " mutants)") unreached))
    (when (seq survivors)
      (print-survivors survivors source-lines options))
    (doseq [[outcome title] [[:unviable "Unviable, could not be read or compiled"]
                             [:timeout "Timed out"]]
            :let [shown (filter #(= outcome (:outcome %)) mutants)]
            :when (seq shown)]
      (println (str "\n" title ":"))
      (doseq [{:keys [row]
               :as mutant} shown]
        (print-head mutant)
        (println (str "      " (str/trim (nth source-lines (dec row) ""))))
        (when-let [run-note (test-run-note mutant)]
          (println (str "      " run-note)))))
    (when-let [retried (seq (filter #(and (:retried? %) (not= :timeout (:outcome %))) mutants))]
      (println "\nRan again after the default timeout:")
      (doseq [mutant retried]
        (print-head mutant)
        (println (str "      " (name (:outcome mutant)) ". " (test-run-note mutant)))))
    (when-let [far (seq (filter #(and (= :killed (:outcome %)) (:own-tests-passed? %)) mutants))]
      (println (str "\nKilled only by the tests of other namespaces, not by " target "-test:"))
      (doseq [{:keys [def row col from to killed-by]} far]
        (println (format "  %d:%d  %s -> %s  in %s, by %s" row col from to def killed-by))))
    ; mutate: skip first: any survivor makes a fine example
    (when-let [mutant (first survivors)]
      (println (str "\nTo watch a new test fail on a survivor, apply it to the file, such as:\n"
                    "  " (apply-command target mutant))))
    (when (seq ignored)
      (println "\nIgnored, with a skip marker:")
      (doseq [{:keys [def row col from to reason]} ignored]
        (println (format "  %d:%d  %s -> %s  in %s: %s" row col from to def reason))))
    (println (str "\n" (totals-sentence totals)))
    (println (str "Score " (format-percent score) ", covered score " (format-percent covered-score) "."))
    (when-let [{:keys [closed]} progress]
      (println (str (progress-sentence progress) "."))
      (when (seq closed)
        (println (str "  Closed: " (str/join ", " closed)))))
    (when-not defer-coverage-note?
      (some-> (coverage-note mutants) println))
    (when note
      (println (str "\nNote: " note)))
    (when stopped
      (println (str "\nStopped early: " stopped)))))

(defn exit-code
  "Return 2 when the run stopped early, 1 when a mutant survived or had no coverage, and 0 otherwise."
  [{:keys [totals stopped]}]
  (cond
    stopped 2
    (pos? (+ (:survived totals 0) (:no-coverage totals 0))) 1
    :else 0))

(defn with-duration
  "Add the elapsed milliseconds since `started` to `summary`."
  [summary started]
  (assoc summary :duration-ms (.toMillis (Duration/between started (Instant/now)))))

(defn run-summary
  "Combine the ordered [target report] pairs in `summaries` into one report for the run.

  `:targets` is a vector in run order, since an EDN map of more than eight entries loses its order
  when it is read, and a target given twice runs twice."
  [summaries started]
  (with-duration {:targets (mapv (fn [[target summary]] (assoc summary :target target)) summaries)
                  :totals (apply merge-with + (map (comp :totals second) summaries))
                  :exit (apply max (map (comp exit-code second) summaries))}
    started))
