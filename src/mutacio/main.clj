(ns mutacio.main
  "Run mutation testing from the command line: plant one bug in a namespace at a time, and check its tests notice.

  docs/mutation-testing.md explains how it works, and docs/reference.md lists every option and outcome."
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.pprint :as pprint]
   [clojure.string :as str]
   [clojure.tools.cli :as cli]
   [mutacio.apply :as apply]
   [mutacio.cache :as cache]
   [mutacio.error :as error]
   [mutacio.forms :as forms]
   [mutacio.git :as git]
   [mutacio.guard :as guard]
   [mutacio.progress :as progress]
   [mutacio.report :as report]
   [mutacio.run :as run])
  (:import
   (java.io File IOException)
   (java.lang ProcessBuilder$Redirect)
   (java.lang.management ManagementFactory)
   (java.nio.file LinkOption)
   (java.time Instant)
   (java.util Locale)
   (java.util.concurrent TimeUnit))
  (:gen-class))

(defn- source-file [ns-sym]
  (let [path (-> (name ns-sym) (str/replace "-" "_") (str/replace "." "/"))]
    (or (some #(some-> (io/resource (str path %)) io/file) [".clj" ".cljc"])
        (throw (error/setup-error (str "No source for " ns-sym " on the classpath."))))))

(defn- counted
  "Return `n` and `noun`, with an s for any number but 1, such as \"3 mutants\"."
  [n noun]
  (str n " " noun (when (not= 1 n) "s")))

(defn mutants-of
  "Return the mutants of the text `source` that have the `ids`, in the order of `ids`, as [[cache/with-ids]] names them.

  Another JVM that reads the same source finds the same mutants by their ids, since an id holds
  the definition, the line, the column and the swap. An id that no mutant of `source` has stops
  the run with a setup error."
  [source ids]
  (let [by-id (into {} (map (juxt :id identity)) (cache/with-ids (:selected (forms/scope source {}))))]
    (mapv #(or (by-id %)
               (throw (error/setup-error (str "No mutant " % " in the source."))))
          ids)))

(defn- prepare-source
  "Read the scope and cache of `source`, and decide whether its target needs a baseline."
  [file source {:keys [defs since cache fresh iterate]}]
  (let [started (System/nanoTime)
        lines (when since (git/lines-since file since))
        {:keys [selected ignored unused-markers]
         top-forms :forms
         :as scope}
        (forms/scope source {:defs defs
                             :lines lines})
        selected (cache/with-ids selected)
        ignored (cache/with-ids ignored)
        _ (doseq [marker unused-markers]
            (println (str "Warning: the skip marker on " marker " matches no mutant; remove it or fix its operator.")))
        store (cache/open! (assoc (when (seq selected) cache)
                                  :current-places #(->> top-forms
                                                        forms/mutants
                                                        cache/with-ids
                                                        (into {} (map (juxt :place :id))))
                                  :fresh fresh
                                  :iterate iterate))
        plan (cache/plan-run store selected)
        to-run (:to-run plan)
        def-names (distinct (map :def selected))
        baseline? (and (seq selected) (or (seq to-run) (= :iterate (:mode store))))]
    (merge scope plan {:prepare-ms (Math/round (/ (- (System/nanoTime) started) 1e6))
                       :selected selected
                       :ignored ignored
                       :store store
                       :def-names def-names
                       :baseline? baseline?})))

(defn- baseline-tests [old inputs test-nss]
  (let [changed (set (keep (fn [[path hash]] (when (not= hash (get-in old [:files path])) (get-in inputs [:file-namespaces path]))) (:files inputs)))
        graph (:graph inputs)
        affected? (fn [n]
                    (loop [pending [n] seen #{}]
                      (when-let [n (peek pending)]
                        (if (changed n) true
                            (recur (into (pop pending) (remove seen (get graph n))) (conj seen n))))))
        affected (set (filter affected? test-nss))
        new-tests (set (keep #(when-not (contains? (get-in old [:covered :test-ms]) (symbol %)) (-> % meta :ns ns-name)) (run/test-vars-of test-nss)))
        rerun (into affected new-tests)
        selected (filterv rerun test-nss)]
    {:test-nss selected
     :tests (mapv symbol (run/test-vars-of selected))}))

(defn- merge-baselines [old partial tests test-nss targets]
  (let [current (set (map symbol (run/test-vars-of test-nss)))
        kept (apply disj current tests)
        previous (:covered old)
        fresh (:covered partial)
        calls (merge-with into (update-vals (:tests previous) #(set (filter kept %))) (:tests fresh))
        times (merge (select-keys (:test-ms previous) kept) (:test-ms fresh))]
    {:ms (max (:ms old) (:ms partial 0) (reduce + 0 (vals times)))
     :covered {:tests calls
               :recorded (or (:recorded fresh) (run/recordable-definitions targets))
               :reached-outside (into (:reached-outside previous) (:reached-outside fresh))
               :hooked? (boolean (some #(contains? (ns-interns %) 'test-ns-hook) test-nss))
               :test-count (count current)
               :test-ms times}}))

(defn- reusable-baseline [targets test-nss {:keys [cache-root root fresh]
                                            :as options}]
  (when cache-root
    (try
      (let [inputs (assoc-in (cache/baseline-inputs root test-nss options) [:key :targets] (vec (sort (keys targets))))
            file (cache/baseline-file cache-root (:key inputs))
            old (when-not fresh (cache/read-baseline file))
            changed (set (keep (fn [[path hash]] (when (not= hash (get-in old [:files path])) path)) (:files inputs)))
            unseen? (and (seq changed) (seq (into (:untracked-loads old) (:untracked-loads inputs))))
            reusable? (and old (not unseen?) (= (:key inputs) (:key old))
                           (every? (fn [[path n]] (= n (get-in inputs [:file-namespaces path]))) (:file-namespaces old)))
            selected (when reusable? (baseline-tests old inputs test-nss))
            runner-nss (set (map #(symbol (str "mutacio." (str/replace (.getName ^File %) #"\.clj$" ""))) (cache/runner-files)))
            sources (keys (:namespaces inputs))
            record-targets (merge (into {} (for [n sources
                                                 :when (and (find-ns n) (or (contains? targets n) (not (runner-nss n))))]
                                             [n (mapv str (keys (ns-interns n)))]))
                                  (into {} (for [[n defs] targets]
                                             [n (distinct (concat defs (map str (keys (ns-interns n)))))])))]
        {:inputs inputs
         :file file
         :old (when reusable? old)
         :targets record-targets
         :test-nss (:test-nss selected)
         :tests (:tests selected)})
      (catch Exception e
        (println (str "Warning: the baseline key could not be made, so the run uses a full baseline: " (ex-message e)))))))

(defn- shared-baseline
  "Run one baseline for `targets`, and keep its coverage and file guard for each target."
  [targets test-nss {:keys [timeout guard-root cache cache-dir]
                     :as options}]
  (let [cache-root (or cache-dir (some-> cache :file io/file .getParentFile))
        never-entered (when guard-root
                        (guard/skipped-dirs guard-root cache-root))
        before-baseline (when guard-root
                          (guard/snapshot guard-root (into never-entered (:folders guard/editor-files))))
        baseline-start (System/nanoTime)
        state (when (or cache-dir (:root cache))
                (reusable-baseline targets test-nss (assoc options :cache-root cache-root :root (or (:root cache) guard-root "."))))
        total (count (run/test-vars-of test-nss))
        incremental? (some? (:old state))
        rerun (if incremental? (count (:tests state)) total)
        _ (if incremental?
            (println (str "Baseline: " rerun " of " total " tests run again, " (- total rerun) " reused from the last run; " (counted (count (:test-nss state)) "test namespace") " run again …"))
            (println (str "Baseline: " (counted (count (run/test-vars-of test-nss)) "test") " in "
                          (counted (count test-nss) "namespace")
                          (when (< 1 (count targets))
                            (str ", for " (str/join ", " (keys targets))))
                          ", to record which tests call each function …")))
        _ (flush)
        discard-baseline! cache/discard-baseline!
        namespace-hashes (atom {})
        observe (fn [n f]
                  (if before-baseline
                    (let [skipped (into never-entered (:folders guard/editor-files))
                          before (guard/snapshot guard-root skipped)
                          result (f)
                          after (guard/snapshot guard-root skipped)]
                      (swap! namespace-hashes assoc n (:hashes (guard/start guard-root skipped before after nil)))
                      result)
                    (f)))
        partial (when (and incremental? (seq (:test-nss state)))
                  (try
                    (binding [run/*baseline-namespace* observe] (run/partial-baseline (:targets state) (:test-nss state) timeout))
                    (catch clojure.lang.ExceptionInfo e
                      (when (::run/partial-baseline-stuck (ex-data e))
                        (discard-baseline! (:file state)))
                      (throw (ex-info (ex-message e) (assoc (ex-data e) :baseline-ms (Math/round (/ (- (System/nanoTime) baseline-start) 1e6))) e)))))
        reuse? (and incremental? (or (empty? (:test-nss state)) partial))
        {:keys [ms retry-note]
         :as baseline} (if reuse?
                         (merge-baselines (:old state) partial (:tests state) test-nss (:targets state))
                         (do
                           (when incremental? (println "The partial baseline failed; running every test in a full baseline."))
                           (reset! namespace-hashes {})
                           (binding [run/*baseline-namespace* observe] (run/baseline (or (:targets state) targets) test-nss timeout))))
        reused-nss (remove (set (:test-nss state)) (filter #(or (seq (run/test-vars-of [%])) (contains? (ns-interns %) 'test-ns-hook)) test-nss))
        kept-hashes (when reuse? (select-keys (:namespace-write-hashes (:old state)) reused-nss))
        namespace-write-hashes (merge kept-hashes @namespace-hashes)
        git-ignored (when before-baseline (git/ignored-paths guard-root))
        _ (when (and before-baseline (nil? git-ignored)) (println guard/no-git-note))
        file-guard (when before-baseline
                     (let [skipped (guard/with-ignored never-entered git-ignored)
                           current (guard/start guard-root skipped before-baseline (guard/snapshot guard-root skipped)
                                                (some? git-ignored))]
                       (update current :hashes #(merge (apply merge (vals kept-hashes)) %))))
        baseline (assoc baseline :write-hashes (:hashes file-guard {}) :namespace-write-hashes namespace-write-hashes)
        _ (when state (cache/write-baseline! (:file state) (:inputs state) baseline))
        baseline-ms (/ (- (System/nanoTime) baseline-start) 1e6)
        _ (when retry-note (println retry-note))
        _ (when ms
            (println (String/format Locale/ROOT "Baseline passed in %.1f s."
                                    (to-array [(/ baseline-ms 1000.0)]))))
        _ (report/print-test-times (run/test-namespace-ms (get-in baseline [:covered :test-ms])) ms)]
    (assoc baseline :guard file-guard :baseline-ms (Math/round baseline-ms)
           :baseline-tests-run (if reuse? rerun total)
           :baseline-tests-reused (if reuse? (- total rerun) 0)
           :baseline-test-namespaces-run (if reuse? (count (:test-nss state)) (count test-nss)))))

(defn- write-target-report
  "Write the final EDN report and page of one target to the requested paths."
  [summary {:keys [report html in-child?]}]
  (when report
    (spit report (with-out-str (pprint/pprint (cond-> summary
                                                in-child? (assoc :page-context (:page-context (meta summary)))))))
    (println (str "Report written to " report)))
  (when html
    (spit html ((requiring-resolve 'mutacio.html/page) summary
                                                       (or (:page-context (meta summary))
                                                           {:target (:target summary)
                                                            :source ""
                                                            :test-nss (:tests summary)
                                                            :since (:since summary)})))
    (println (str "HTML report written to " html))))

(defn mutate-source
  "Mutate `target` from the text `source` against `test-nss`, print the report, and return it.

  `file` is where `source` lives: `-s` reads its changed lines from git, and the report names
  it. The tests must pass before any mutation, whether or not `timeout` is given. The report is
  also written to `report` when given. With `cache`, {:file … :make-key …}, the outcomes go
  to that file as the run goes, and the outcomes it already holds are reused as
  [[cache/open!]] decides, with `fresh` and `iterate`. A definition with no test plan from this
  run or the cache shows the tests the baseline saw call it. When a run with the same key
  reuses every mutant, no test runs, the baseline included. After the report, the cache
  records what the run reported as the last run. With `guard-root`, the run stops when a
  mutant that loaded, while it loads or in its tests, adds, changes or deletes a file or folder
  under that folder. Its `.git`, the cache folder, what git ignores, the folders of editors and
  IDEs, and the swap, lock and backup files of editors do not count.

  [[mutate]] supplies `prepared` scope and cache data and a `baseline-result` shared by the
  targets, and `more-mutants?` says whether a later target has mutants left to run. A direct
  call prepares its own scope and runs a baseline when needed."
  [target file source test-nss {:keys [defs since timeout report html all-tests cache fresh iterate prepared
                                       baseline-result more-mutants? defer-output? load-ms]
                                :as options}]
  (let [started (Instant/now)
        forget! (get-in options [::handoff-functions :forget!] cache/forget!)
        {:keys [defs-in-scope loaded-once const-defs other-forms selected ignored store def-names baseline?
                reused to-run message prepare-ms]}
        (or prepared (prepare-source file source {:defs defs
                                                  :since since
                                                  :cache cache
                                                  :fresh fresh
                                                  :iterate iterate}))
        _ (when-not prepared (some-> message println))
        {:keys [ms covered note]
         :as baseline}
        (when baseline?
          (or baseline-result
              (shared-baseline {target def-names} test-nss options)))
        covered (when covered (run/target-coverage covered target))
        file-guard (some-> (:guard baseline) guard/reference)
        timeout-ms (when ms (or timeout (run/default-timeout-ms ms)))
        _ (println (format "%s of %s in %s against %s%s%s%s"
                           (counted (count selected) "mutant") target (counted (count def-names) "definition")
                           (counted (count test-nss) "test namespace")
                           (if (seq ignored) (str ", " (count ignored) " ignored") "")
                           (if since (str ", lines changed since " since) "")
                           (cond
                             timeout (str ", timeout " timeout " ms")
                             timeout-ms (str ", timeout " timeout-ms " ms for every test, less for selected tests")
                             :else "")))
        plans (atom {})
        plan-ms (atom {})
        plan-stages (atom {})
        progress (progress/start to-run (keep #(some->> (get reused (:id %)) (merge %)) selected))
        context {:target target
                 :file (str file)
                 :test-nss test-nss
                 :timeout-ms timeout-ms
                 :fixed-timeout? (some? timeout)
                 :select? (not all-tests)
                 :covered covered
                 :plans plans
                 :plan-ms plan-ms
                 :plan-stages plan-stages
                 :guard file-guard
                 :more-mutants? more-mutants?
                 :on-result (fn [result]
                              (cache/record! store result @plans note)
                              (progress/record! progress result))
                 :on-forget #(forget! store %)}
        {:keys [results unreached stopped stop-reason stuck-mutant restore-error]} (run/run-all context to-run)
        _ (progress/finish! progress)
        fresh-results (into {} (map (juxt :id identity)) results)
        reported (keep #(or (get fresh-results (:id %))
                            (some->> (get reused (:id %)) (merge %)))
                       selected)
        places (into {} (map (juxt :id :place)) selected)
        report-plans (select-keys (merge (run/recorded-plans covered def-names (not all-tests))
                                         (cache/cached-plans store)
                                         @plans)
                                  def-names)
        summary (cache/with-progress
                  (report/summarize {:defs-in-scope defs-in-scope
                                     :loaded-once loaded-once
                                     :const-defs const-defs
                                     :other-forms other-forms
                                     :unreached unreached
                                     :results reported
                                     :ignored ignored
                                     :stopped (when stopped
                                                (str stopped (when @(:file store)
                                                               (cache/stop-note stop-reason @(:recorded? store)))))
                                     :note (cache/run-note store note def-names)
                                     :plans report-plans})
                  store
                  places)
        summary (-> (cond-> summary
                      stop-reason (assoc :stop-reason stop-reason :stuck-mutant stuck-mutant)
                      restore-error (assoc :restore-error restore-error)
                      (seq @plan-ms) (assoc :plan-ms @plan-ms :plan-stages @plan-stages)
                      (some? load-ms) (assoc :load-ms load-ms)
                      ; a target whose outcomes all come from the cache still ran beside the shared baseline
                      (or baseline baseline-result) (merge (select-keys (or baseline baseline-result) [:baseline-ms :baseline-tests-run :baseline-tests-reused :baseline-test-namespaces-run])))
                    (assoc :target target :tests test-nss :since since :exit (report/exit-code summary) :restarts []
                           :test-namespace-ms (run/test-namespace-ms (:test-ms covered))
                           :prepare-ms prepare-ms)
                    (report/with-duration started))
        summary (with-meta summary {:page-context {:target target
                                                   :file (apply/relative-path file)
                                                   :source source
                                                   :test-nss test-nss
                                                   :test-names (->> (run/test-vars-of test-nss)
                                                                    (map report/test-name)
                                                                    sort)
                                                   :since since}})]
    (report/print-report summary {:html html
                                  :report report
                                  :since since
                                  :source-lines (str/split-lines source)
                                  :target target})
    (cache/finish! store (into {} (map (juxt (comp places :id) :outcome)) (:mutants summary)) report-plans)
    (when-not defer-output?
      (write-target-report summary options))
    summary))

(defn load-namespaces
  "Load `targets`, then `test-nss`, and return each target's load time in whole milliseconds.

  A namespace that does not load stops the run with a setup error."
  [targets test-nss]
  (try
    ; a target given twice loads once, so its first load time is the one to keep
    (let [load-ms (into {} (map (fn [target]
                                  (let [started (System/nanoTime)]
                                    (require target)
                                    [target (Math/round (/ (- (System/nanoTime) started) 1e6))])))
                        (distinct targets))]
      (run! require test-nss)
      load-ms)
    (catch Exception e
      (throw (error/setup-error (str "Could not load the namespaces: " (ex-message e)))))))

(defn- output-file
  "Return where the report of `target` goes: `path` itself for a run of one target, or `<target><ext>` in the folder `path`."
  [path target ext one-target?]
  (some-> path
          (cond-> (not one-target?) (-> (io/file (str target ext)) (doto io/make-parents) str))))

(defn- print-totals
  "Print a line for the totals of each target in `summaries`, and the totals of all of them."
  [summaries]
  (println (str "\nTotals of " (counted (count summaries) "target") ":"))
  (doseq [[target {:keys [totals stopped]}] summaries]
    (println (str "  " target ": " (report/totals-sentence totals) (when stopped " Stopped early."))))
  (println (report/totals-sentence (apply merge-with + (map (comp :totals second) summaries)))))

(defn- combined-report-path
  "Return `path` when several targets share one EDN file.

  An earlier version wrote a folder there, so a folder at `path` stops the run before it starts,
  not after the targets ran."
  [path one-target?]
  (when (and path (not one-target?) (str/ends-with? path ".edn"))
    (when (.isDirectory (io/file path))
      (throw (error/setup-error (str path " is a folder, from a run of an earlier version. With several targets, a path"
                                     " that ends in .edn is one file now. Remove the folder or give another path."))))
    (io/make-parents path)
    path))

(defn- finish-run
  "Write the combined report when requested, print the totals, and return the run's exit code."
  [summaries report started one-target?]
  (let [summary (report/run-summary summaries started)]
    (when report
      (spit report (with-out-str (pprint/pprint summary)))
      (println (str "Report written to " report)))
    (doseq [[target {:keys [restarts]}] summaries
            :when (seq restarts)]
      (println (str target ": started " (counted (count restarts) "new JVM")
                    " after stuck mutants: " (str/join ", " restarts) ".")))
    (when-not one-target?
      (print-totals summaries))
    (:exit summary)))

(declare this-jvm resume-target mutate-in-child mutate-in-children run-child handoff-stop stuck-stop?)

(defn mutate
  "Mutate each of `targets`, found on the classpath, against `test-nss`, as [[mutate-source]] does, and return the exit code.

  The targets and the tests load once, and the targets run one after the other in this JVM, each
  cached in `cache-dir` under its own name. One baseline records the calls of all targets. A
  stuck target hands the remaining work to child JVMs, unless this JVM is itself a child. Other
  early stops end the run. With more than one target, a `report` path ending in `.edn` gets one
  file for the run. Other report paths and `html` name folders with a file for each target. The run ends
  with the totals.

  The cache key hashes the files of `cache/source-roots` and the classpath directories under the
  directory the command runs from, and the runner's own sources. The run stops
  when a test changes a file in the directory the command runs from. The spec instrument options
  are recorded from before the test namespaces load to the end of the run, as
  [[run/with-instrument-recording]] does."
  [targets test-nss {:keys [cache-dir report html]
                     :as options}]
  (let [started (Instant/now)
        ; A stuck test can leave with-redefs active in this JVM while the handoff runs.
        handoff-functions {:mutate-in-children mutate-in-children
                           :resume-target resume-target
                           :this-jvm this-jvm
                           :mutate-in-child mutate-in-child
                           :run-child run-child
                           :handoff-stop handoff-stop
                           :forget! cache/forget!
                           :write-whole apply/write-whole}
        resume-target (:resume-target handoff-functions)
        this-jvm (:this-jvm handoff-functions)
        mutate-in-children (:mutate-in-children handoff-functions)
        options (assoc options ::handoff-functions handoff-functions)
        files (mapv source-file targets)
        one-target? (= 1 (count targets))
        combined-report (combined-report-path report one-target?)
        guard-root (get options :guard-root ".")]
    (try
      (run/with-instrument-recording
        (fn []
          (let [load-ms (load-namespaces targets test-nss)
                jobs (mapv (fn [target file]
                             (let [read-start (System/nanoTime)
                                   source (slurp file)
                                   read-ms (Math/round (/ (- (System/nanoTime) read-start) 1e6))
                                   options (assoc options
                                                  :defs (concat (:defs options) (get (:defs-by-target options) target))
                                                  :load-ms (get load-ms target)
                                                  :report (when-not combined-report (output-file report target ".edn" one-target?))
                                                  :html (output-file html target ".html" one-target?)
                                                  :cache (cache/project-cache cache-dir "." target test-nss options)
                                                  :guard-root guard-root)
                                   prepared (update (prepare-source file source options) :prepare-ms (fnil + 0) read-ms)]
                               {:target target
                                :file file
                                :source source
                                :options options
                                :prepared prepared}))
                           targets files)
                _ (doseq [job jobs] (some-> job :prepared :message println))
                baseline-result (when (some (comp :baseline? :prepared) jobs)
                                  (shared-baseline (into (array-map) (map (fn [{:keys [target prepared]}]
                                                                            [target (:def-names prepared)])) jobs)
                                                   test-nss (assoc options :guard-root guard-root)))
                handoff-guard (atom (:guard baseline-result))
                summaries (loop [[{:keys [target file source prepared]
                                   job-options :options} & later] jobs
                                 done []
                                 handoff-mutant nil
                                 handoff-target nil]
                            (if-not target
                              done
                              (let [_ (when-not handoff-mutant
                                        (reset! handoff-guard (some-> (:guard baseline-result) guard/reference)))
                                    in-children? (some? handoff-mutant)
                                    child-options (assoc options
                                                         :defs (:defs job-options)
                                                         :report (:report job-options)
                                                         :html (:html job-options)
                                                         :handoff-guard @handoff-guard
                                                         :handoff-mutant handoff-mutant
                                                         :handoff-target handoff-target)
                                    summary (if in-children?
                                              (resume-target (this-jvm) target test-nss child-options true nil)
                                              (mutate-source target file source test-nss
                                                             (assoc job-options
                                                                    :prepared prepared
                                                                    :defer-output? true
                                                                    :baseline-result baseline-result
                                                                    :more-mutants? (some (comp seq :to-run :prepared) later))))
                                    handoff? (and (not in-children?) (not (:in-child? options)) (stuck-stop? summary))
                                    handoff-mutant (or handoff-mutant (when handoff? (:stuck-mutant summary)))
                                    handoff-target (or handoff-target (when handoff? target))
                                    summary (if handoff?
                                              (resume-target (this-jvm) target test-nss
                                                             (assoc child-options
                                                                    :handoff-mutant handoff-mutant
                                                                    :handoff-target handoff-target)
                                                             true summary)
                                              summary)
                                    summary (with-meta summary
                                              (assoc (meta summary)
                                                     :output-options job-options
                                                     :page-context (or (:page-context (meta summary))
                                                                       {:target target
                                                                        :file (apply/relative-path file)
                                                                        :source source
                                                                        :test-nss test-nss
                                                                        :test-names (map report/test-name
                                                                                         (run/test-vars-of test-nss))
                                                                        :since (:since options)})))
                                    done (conj done [target summary])]
                                (if (and (= 2 (report/exit-code summary))
                                         (or (not handoff-mutant) (= :files-changed (:stop-reason summary))))
                                  done
                                  (recur later done handoff-mutant handoff-target)))))]
          ;; Each file is written once the whole run ends, so no file the run writes changes the cache key or
          ;; the file guard of a later target that goes on in a new JVM.
            (doseq [[_ summary] summaries]
              (write-target-report summary (:output-options (meta summary))))
            (finish-run summaries combined-report started one-target?))))
      (catch clojure.lang.ExceptionInfo e
        (if (::run/partial-baseline-stuck (ex-data e))
          (do
            (println "The partial baseline got stuck; running a full baseline in a new JVM for each target.")
            (mutate-in-children (this-jvm) targets test-nss (assoc options :fresh true :baseline-retry-ms (:baseline-ms (ex-data e)) ::baseline-started started)))
          (throw e))))))

;; One JVM for each target

(defn jvm-options
  "Return the JVM options of `input-arguments` that a child JVM can take: all but those that start a debugger or JMX.

  Such an option, or the management config file it names, can hold a port that the parent JVM already holds."
  [input-arguments]
  (vec (remove #(re-find #"^-(agentlib:jdwp|agentpath:[^=]*jdwp|Xrunjdwp|Xdebug|Dcom\.sun\.management\.)" %) input-arguments)))

(defn absolute-classpath
  "Return `classpath` with each of its entries as an absolute path, so it works in any folder.

  An empty entry stands for the current folder, as java reads it."
  [classpath]
  (->> (str/split classpath (re-pattern File/pathSeparator) -1)
       (map #(.getAbsolutePath (io/file (if (empty? %) "." %))))
       (str/join File/pathSeparator)))

(defn- this-jvm
  "Return how to start a JVM like this one: its java command, JVM options and classpath, and the folder it runs in."
  []
  {:java (str (io/file (System/getProperty "java.home") "bin" "java"))
   :jvm-options (jvm-options (.getInputArguments (ManagementFactory/getRuntimeMXBean)))
   :classpath (absolute-classpath (System/getProperty "java.class.path"))
   :dir "."})

(defn child-args
  "Return the command-line arguments that run `target` alone against `test-nss`, as a run with `options` would, with its EDN report in `report`."
  [target test-nss {:keys [defs since timeout all-tests fresh iterate show-test-output]} report]
  (vec (concat [(str target)]
               (mapcat #(vector "-t" (str %)) test-nss)
               (mapcat #(vector "-d" %) defs)
               (when since ["-s" since])
               (when timeout ["--timeout" (str timeout)])
               ["-r" report]
               (when all-tests ["-a"])
               (when fresh ["--fresh"])
               (when iterate ["--iterate"])
               (when show-test-output ["--show-test-output"]))))

(def ^:private option-variables
  "The environment variables that add JVM options, which a child gets from [[jvm-options]] instead.

  So it does not get them twice, nor a debugger they start."
  ["JAVA_TOOL_OPTIONS" "JDK_JAVA_OPTIONS" "_JAVA_OPTIONS"])

(defn without-option-variables
  "Remove [[option-variables]] from the environment that `builder` gives a process, and return `builder`."
  ^ProcessBuilder [^ProcessBuilder builder]
  (let [environment (.environment builder)]
    (run! #(.remove environment %) option-variables))
  builder)

(def ^:private exit-wait-ms
  "How long a child JVM may run after it wrote its report, before the run ends it."
  30000)

(def ^:private encoding-options
  "The JVM options that make a child write its standard output and error in UTF-8, whatever options come before.

  The writers of Clojure follow `stdout.encoding` too, so [[copy-output]] reads it all as UTF-8."
  ["-Dstdout.encoding=UTF-8" "-Dstderr.encoding=UTF-8"])

(def ^:private child-options
  "Tell a child to leave restarts to its parent, which also chose the tests, so it need not warn about `-t`."
  ["-Dmutacio.tests-selected=true" "-Dmutacio.child=true"])

(defn- copy-output
  "Copy what `process` writes in UTF-8 to `*out*` as it comes, while `open?` holds true.

  Once `open?` is false, under the lock of `open?`, no more output comes through, though the read goes on until the
  output closes. The copy ends without an error when the output closes while it reads, as when the run ends the child."
  [^Process process open?]
  (try
    (with-open [output (io/reader (.getInputStream process) :encoding "UTF-8")]
      ; mutate: skip 4096: the buffer size changes only how many characters each read copies
      (let [buffer (char-array 4096)]
        (loop []
          (let [n (.read output buffer)]
            (when (pos? n)
              (locking open?
                (when @open?
                  (.write *out* buffer 0 n)
                  (flush)))
              (recur))))))
    (catch IOException _ nil)))

(defn- run-child
  "Run `args` in a new JVM started as `jvm` describes, copy its output as it comes, and return its exit code.

  It returns {:exit … :ended? true} when the child still ran [[exit-wait-ms]] after `report` appeared,
  and the run ended it. When a process that the child started still holds its output
  [[exit-wait-ms]] after the child ended, the run goes on without the rest of it. A JVM that
  cannot start stops the run with a setup error. When this JVM ends first, such as on Ctrl-C, the
  child ends with it."
  [{:keys [java jvm-options classpath dir cache-dir]} args ^File report]
  (let [command (concat [java] jvm-options encoding-options child-options
                        (when cache-dir [(str "-Dmutacio.cache-dir=" (.getCanonicalPath (io/file cache-dir)))])
                        ["-cp" classpath "clojure.main" "-m" "mutacio.main"]
                        args)
        process (try
                  (-> (ProcessBuilder. ^java.util.List command)
                      without-option-variables
                      (.directory (io/file dir))
                      (.redirectErrorStream true)
                      (.redirectInput ProcessBuilder$Redirect/INHERIT)
                      .start)
                  (catch IOException e
                    (throw (error/setup-error (str "Could not start a JVM with " java ": " (ex-message e))))))
        stop-child (Thread. #(.destroyForcibly process))]
    (.addShutdownHook (Runtime/getRuntime) stop-child)
    (try
      (let [open? (atom true)
            copying (future (copy-output process open?))
            ended? (loop [report-seen nil]
                     (cond
                       ; mutate: skip 100: how often it checks changes only how soon it sees the end
                       (.waitFor process 100 TimeUnit/MILLISECONDS) false
                       ; mutate: skip <: one millisecond more or less of a wait in seconds changes nothing
                       (and report-seen (< exit-wait-ms (- (System/currentTimeMillis) report-seen)))
                       (do (.destroyForcibly process)
                           (.waitFor process)
                           true)
                       :else (recur (or report-seen (when (.isFile report) (System/currentTimeMillis))))))]
        (when (= ::still-copying (deref copying exit-wait-ms ::still-copying))
          (locking open?
            (reset! open? false))
          (println "A process that the child JVM started still holds its output, so the run goes on without the rest of it."))
        {:exit (.exitValue process)
         :ended? ended?})
      (finally
        (.removeShutdownHook (Runtime/getRuntime) stop-child)))))

(defn- read-report
  "Return the summary in the EDN report `file`, or nil when there is none or it cannot be read."
  [^File file]
  (when (.isFile file)
    (try
      (edn/read-string (slurp file))
      (catch Exception _ nil))))

(def ^:private no-totals
  {:mutants 0
   :killed 0
   :survived 0
   :no-coverage 0
   :unviable 0
   :timeout 0})

(defn- child-stop
  "Say why the run of a child stopped, from its `exit` code, whether the run `ended?` it, and its `summary`, or nil when it did not."
  [exit ended? summary]
  (cond
    ended? (String/format Locale/ROOT "its JVM still ran %.1f s after it wrote its report, so the run ended it"
                          (to-array [(/ exit-wait-ms 1e3)]))
    (nil? summary) (str "its JVM ended with exit code " exit " and wrote no report")
    (not= exit (report/exit-code summary)) (str "its JVM ended with exit code " exit " after it wrote its report")))

(defn- mutate-in-child
  "Run `target` in a JVM of its own, as [[child-args]] and [[run-child]] do, and return the summary of its report.

  The EDN report goes to `reports/<target>.edn` in `cache-dir`, or the default cache folder.
  The report carries the source and test names for the parent's page.
  A child that writes no report, such as one that crashed or could not load the target, one whose
  exit code does not match its report, and one the run had to end get a summary that stopped early."
  [jvm target test-nss {:keys [cache-dir]
                        :as options} _one-target?]
  (let [started (Instant/now)
        run-child (get-in options [::handoff-functions :run-child] run-child)
        cache-dir (or cache-dir cache/default-dir)
        in-cache (io/file cache-dir "reports" (str target ".edn"))
        ; a cache folder that cannot be written only turns the cache off, so the report goes elsewhere then
        report-file (if (try (io/make-parents in-cache) (.canWrite (.getParentFile in-cache)) (catch Exception _ false))
                      in-cache
                      (doto (File/createTempFile "mutacio-" ".edn") .deleteOnExit))]
    ; a report left from an earlier run would hide a child that wrote none
    (when (and (.exists report-file) (not (.delete report-file)))
      (throw (error/setup-error (str "Could not delete the report of an earlier run, " report-file "."))))
    (let [{:keys [exit ended?]} (run-child (assoc jvm :cache-dir cache-dir)
                                           (child-args target test-nss options (.getAbsolutePath report-file))
                                           report-file)
          result (read-report report-file)
          summary (when result
                    (with-meta (dissoc result :page-context) {:page-context (:page-context result)}))]
      (if-let [stopped (child-stop exit ended? summary)]
        (do (println (str "The run of " target " stopped: " stopped "."))
            (-> (update (dissoc (or summary {:totals no-totals}) :stuck-mutant) :stopped #(or % stopped))
                (assoc :target target :tests test-nss :since (:since options) :exit 2)
                (report/with-duration started)))
        summary))))

(def ^:private max-target-restarts
  "The most new JVMs a target may start after stuck mutants."
  5)

(defn- stuck-stop?
  "Return whether `summary` stopped at a stuck mutant, which a new JVM can go on after.

  Not a stuck plan: its tests loop with no mutation, so they loop again in a new JVM."
  [summary]
  (and (:stuck-mutant summary) (= :stuck (:stop-reason summary)) (not (:restore-error summary))))

(defn- handoff-stop
  "Return a file-change stop against the command's own baseline, or nil when no file changed.

  The stuck mutant of the handoff, whose thread still runs, changed the files, so its cached
  outcome goes from the cache of its own target, as a stop in one JVM drops it, and the next run
  tries it again. The stop is marked in its metadata, so it is not checked a second time."
  [summary target {:keys [handoff-guard handoff-mutant handoff-target cache-dir]
                   :as options}]
  (when-let [changed (some-> handoff-guard guard/look)]
    (let [stop (run/files-changed-stop handoff-guard {:id handoff-mutant
                                                      :stuck? true} changed)]
      (when cache-dir
        (let [forget! (get-in options [::handoff-functions :forget!] cache/forget!)]
          (forget! {:entry (atom {})
                    :write-whole (get-in options [::handoff-functions :write-whole] apply/write-whole)
                    :file (atom (cache/cache-file cache-dir (or handoff-target target)))}
                   {:id handoff-mutant})))
      (println (str "\nStopped early: " (:stopped stop)))
      (vary-meta (merge summary stop {:exit 2}) assoc ::guard-stop true))))

(defn- resume-target
  "Run `target` in children until it finishes, stops for another reason, or reaches [[max-target-restarts]].

  Start from `summary` when this JVM already ran the target. Each replacement reuses the cache,
  also after --fresh. Only the last child's report supplies the final outcomes."
  [jvm target test-nss options one-target? summary]
  (let [mutate-in-child (get-in options [::handoff-functions :mutate-in-child] mutate-in-child)
        handoff-stop (get-in options [::handoff-functions :handoff-stop] handoff-stop)]
    (loop [summary (or summary
                       (some-> (handoff-stop {:totals no-totals
                                              :target target
                                              :tests test-nss
                                              :since (:since options)}
                                             target
                                             options)
                               (report/with-duration (Instant/now)))
                       (mutate-in-child jvm target test-nss options one-target?))
           restarts []]
      (let [summary (if (::guard-stop (meta summary))
                      summary
                      (or (handoff-stop summary target options) summary))
            no-progress? (and (stuck-stop? summary) (= (:stuck-mutant summary) (peek restarts)))]
        (if (and (stuck-stop? summary) (not no-progress?) (< (count restarts) max-target-restarts))
          (recur (mutate-in-child jvm target test-nss (dissoc options :fresh) one-target?)
                 (conj restarts (:stuck-mutant summary)))
          (let [summary (cond-> (assoc summary :restarts restarts)
                          no-progress? (assoc :exit 2
                                              :stopped (str "the run made no progress: two JVMs in a row stopped at stuck"
                                                            " mutant " (:stuck-mutant summary) ". The cache could not be"
                                                            " written, or its outcomes could not be reused.")))]
            (when no-progress? (println (str "\nStopped early: " (:stopped summary))))
            summary))))))

(defn mutate-in-children
  "Mutate each of `targets` against `test-nss` in a JVM of its own, one after the other, and return the exit code.

  Each child JVM starts as `jvm` describes, with the options of the run, and the run ends with the
  totals as [[mutate]] does. A stuck target resumes in a new child, up to [[max-target-restarts]]
  times. Other early stops end only that target, and the next target runs. A target that stops
  because a test changed a file stops the run, since every child works in the same folder."
  [jvm targets test-nss options]
  (let [started (or (::baseline-started options) (Instant/now))
        one-target? (= 1 (count targets))
        combined-report (combined-report-path (:report options) one-target?)
        options (cond-> options combined-report (dissoc :report))
        summaries (reduce (fn [done target]
                            (let [summary (resume-target jvm target test-nss
                                                         (assoc options :defs (concat (:defs options)
                                                                                      (get (:defs-by-target options) target)))
                                                         one-target? nil)
                                  summary (cond-> summary
                                            (:baseline-retry-ms options) (update :baseline-ms (fnil + 0) (:baseline-retry-ms options)))
                                  done (conj done [target summary])]
                              (if (= :files-changed (:stop-reason summary))
                                (reduced done)
                                done)))
                          []
                          targets)]
    ; as in [[mutate]], the files wait for the end of the run, so none changes a later child's cache key
    (doseq [[target summary] summaries]
      (write-target-report summary (assoc options
                                          :report (output-file (:report options) target ".edn" one-target?)
                                          :html (output-file (:html options) target ".html" one-target?))))
    (finish-run summaries combined-report started one-target?)))

(def ^:private default-test-dirs ["test"])

(def ^:private default-test-regex "-test$")

(defn- real-path
  "Return the path of `file` with every link resolved, on every system."
  [^File file]
  (.toRealPath (.toPath file) (make-array LinkOption 0)))

(defn- clojure-file-paths
  "Find the `.clj` and `.cljc` files under the folder `root`, each as the vector of its path parts below `root`.

  Hidden files and folders are skipped. A link to a folder is followed, but not one to a folder
  inside `root`, whose files have their own path there, nor one to a folder the walk is already
  in, so a loop of links ends. A folder that cannot be read or entered stops the run, so it does
  not run part of the tests."
  [root]
  (let [root-file (io/file root)]
    (if-not (.isDirectory root-file)
      []
      (let [root-real (real-path root-file)]
        (letfn [(walk [^File dir parts entered]
                  (let [dir-real (real-path dir)
                        files (or (when (and (.canRead dir) (.canExecute dir)) (.listFiles dir))
                                  (throw (error/setup-error (str "Could not read the folder " dir "."))))]
                    (->> (sort files)
                         (remove #(str/starts-with? (.getName ^File %) "."))
                         (mapcat (fn [^File file]
                                   (let [file-parts (conj parts (.getName file))]
                                     (cond
                                       (.isDirectory file)
                                       (let [real (real-path file)
                                             linked? (not= real (.resolve dir-real (.getName file)))]
                                         (if (or (contains? entered real) (and linked? (.startsWith real root-real)))
                                           []
                                           (walk file file-parts (conj entered real))))

                                       (and (.isFile file) (re-find #"\.cljc?$" (.getName file)))
                                       [file-parts]

                                       :else
                                       [])))))))]
          (vec (walk root-file [] #{root-real})))))))

(defn namespaces-in
  "Find the namespaces of the `.clj` and `.cljc` files under `dirs`, sorted.

  The name comes from the file's path, as `require` finds it: `test/my/app_test.clj` holds
  `my.app-test`. A folder that is not there gives none. A `data_readers` file at the root of a
  folder maps reader tags, so it is no namespace."
  [dirs]
  (->> dirs
       (mapcat clojure-file-paths)
       (remove #{["data_readers.clj"] ["data_readers.cljc"]})
       (map #(-> (str/join "." %)
                 (str/replace #"\.cljc?$" "")
                 (str/replace "_" "-")
                 symbol))
       distinct
       sort
       vec))

(defn test-namespaces
  "Find the namespaces under `dirs` whose names match `regex`, sorted, as [[namespaces-in]] finds them."
  [dirs regex]
  (let [pattern (re-pattern regex)]
    (filterv #(re-find pattern (str %)) (namespaces-in dirs))))

(defn- regex? [text]
  (try
    (some? (re-pattern text))
    (catch Exception _ false)))

(def ^:private cli-options
  [["-h" "--help" "Print the usage and options, and exit 0"]
   ["-t" "--test NS" "A test namespace to run, given once per namespace; by default every one --test-dir holds"
    :multi true
    :default []
    :update-fn conj
    :parse-fn symbol]
   [nil "--test-dir DIR" "With no -t, the folder that holds the test namespaces, given once per folder; test by default"
    :multi true
    :default []
    :update-fn conj]
   [nil "--test-regex REGEX" "With no -t, run only the test namespaces whose names match; -test$ by default"
    :validate [#(regex? %) "Must be a regular expression"]]
   [nil "--src-dir DIR" "With no target, a folder that holds the target namespaces, given once per folder; src by default"
    :multi true
    :default []
    :update-fn conj]
   ["-d" "--def NAME" "Mutate only this definition of the one target namespace; with several, use ns/name targets"
    :multi true
    :default []
    :update-fn conj]
   ["-s" "--since REF" "Mutate only lines the branch changed since it left this git ref, such as main"]
   [nil "--timeout MS" "Milliseconds one test run may take; by default 1.5 times the first run plus 2 s"
    :parse-fn parse-long
    :validate [pos-int? "Must be a positive whole number of milliseconds"]]
   ["-r" "--report PATH" "Write EDN; with several targets, one file for a path ending in .edn, else a folder"]
   [nil "--html FILE" "Write the report as an HTML page that leads with the test gaps and how to close them"]
   ["-a" "--all-tests" "Run every test for each mutant, as for a test that only reads state another test wrote"]
   [nil "--show-test-output" "Print what the tests write to the console as they run, not only when the baseline fails"]
   [nil "--jvm-per-target" "Run each target in a JVM of its own, one after the other, so one cannot change the next"]
   [nil "--fresh" "Run every mutant again, and replace the outcomes the last run cached"]
   [nil "--iterate" "Reuse the last run's caught mutants though the code changed, and run only the rest"]
   [nil "--apply 'ROW:COL:OPERATOR'" "Write the mutant at this place into the file, and run nothing; needs no -t"]
   [nil "--restore" "Put back the code that --apply replaced; needs no target"]])

(def ^:private usage
  (str "Usage: clojure -M:test:mutate [TARGET … | --src-dir DIR …] [-t TEST-NS … | --test-dir DIR … --test-regex REGEX]"
       " [-d DEF …]"
       " [-s REF] [--timeout MS]"
       " [-r PATH] [--html FILE] [-a] [--show-test-output] [--jvm-per-target] [--fresh | --iterate] [-h]\n"
       "       clojure -M:test:mutate TARGET-NS --apply 'ROW:COL:OPERATOR'\n"
       "       clojure -M:test:mutate --restore\n"
       "A TARGET is a namespace, or a qualified name such as my.app.core/parse-line for one definition."))

(defn- target-namespace
  "Return the namespace of a target that names a namespace or a definition."
  [target]
  (if-let [ns-name (namespace target)]
    (symbol ns-name)
    target))

(defn parse-targets
  "Group `targets` by namespace, in the order each namespace first appears.

  Return `:targets` as namespace symbols and `:defs-by-target` as their definition names.
  A plain namespace selects all its definitions, so its entry is nil."
  [targets]
  {:targets (vec (distinct (map target-namespace targets)))
   :defs-by-target (into {} (map (fn [[target names]]
                                   [target (when (every? namespace names) (mapv name names))]))
                         (group-by target-namespace targets))})

(defn usage-errors
  "Return what is wrong with the parsed command-line `options` and `targets`, each as a sentence; none means it can run."
  [options targets]
  (let [editing? (or (:apply options) (:restore options))
        target-count (count (distinct (map target-namespace targets)))
        test-search? (or (seq (:test-dir options)) (:test-regex options))
        run-option? (or (seq (:test options))
                        test-search?
                        (seq (:src-dir options))
                        (seq (:def options))
                        (some #(some? (get options %)) [:since :timeout :report :html :all-tests :jvm-per-target
                                                        :fresh :iterate :show-test-output]))]
    (cond-> []
      (and (:apply options) (:restore options))
      (conj "Give --apply or --restore, not both.")

      (and editing? run-option?)
      (conj (str "--apply and --restore run no tests, so they take no -t, --test-dir, --test-regex, --src-dir, -d, -s,"
                 " --timeout, -r, --html, -a, --show-test-output, --jvm-per-target, --fresh or --iterate."))

      (and (:fresh options) (:iterate options))
      (conj "Give --fresh or --iterate, not both.")

      (and (:apply options) (not (:restore options))
           ; mutate: skip some: only one target reaches some, so every? has the same truth value
           (or (not= 1 (count targets)) (some namespace targets)))
      (conj "--apply takes one target namespace.")

      (and (seq (:def options)) (not editing?) (not= 1 target-count))
      (conj "-d takes one target namespace. Use qualified names, such as my.a/f, with several namespaces.")

      (and (seq (:src-dir options)) (not editing?) (seq targets))
      (conj "Name the target namespaces, or give --src-dir to find them, not both.")

      (and (seq (:test options)) test-search?)
      (conj "Give -t, or --test-dir and --test-regex, not both."))))

(defn- run-test-namespaces
  "Return the run's test namespaces, and warn when -t leaves out tests the default search finds."
  [options]
  (let [dirs (or (not-empty (:test-dir options)) default-test-dirs)
        regex (or (:test-regex options) default-test-regex)]
    (if (seq (:test options))
      (let [named (:test options)
            ; the warning is only a hint, so a test folder that cannot be read does not stop a run that names its tests
            found (try (test-namespaces dirs regex) (catch Exception _ []))
            left-out (remove (set named) found)]
        (when (and (seq left-out) (not (::tests-selected? options)))
          (println (str "Warning: -t leaves out " (counted (count left-out) "test namespace")
                        "; a gap may be one that a left-out test closes.")))
        named)
      (or (not-empty (test-namespaces dirs regex))
          (throw (error/setup-error (str "No test namespace under " (str/join ", " dirs) " matches " regex
                                         ". Name one with -t, or use --test-dir and --test-regex.")))))))

(def ^:private default-src-dirs ["src"])

(defn- found-targets
  "Return the namespaces under `src-dirs`, or under `src`, less those whose `ns` form has `:mutate/skip`, each printed with its reason."
  [src-dirs]
  (let [dirs (or (not-empty src-dirs) default-src-dirs)
        found (namespaces-in dirs)
        skips (into {} (keep #(some->> (forms/namespace-skip (slurp (source-file %))) (vector %))) found)]
    (doseq [target found
            :let [reason (skips target)]
            :when reason]
      (println (str "Skipped " target ": " reason)))
    (or (not-empty (vec (remove skips found)))
        (throw (error/setup-error (str "No target namespace under " (str/join ", " dirs)
                                       (when (seq skips) " but those with :mutate/skip")
                                       ". Name one, or use --src-dir."))))))

(defn run-cli
  "Run the command line `args`, print what happened, and return the exit code.

  `kept` is where --apply keeps text, and `cache-dir` where a run keeps its outcomes.

  Exit 0 when no mutant survives or lacks coverage, 1 when one does, and 2 when the run cannot
  start or stops early. --apply writes one mutant into the file and --restore puts the code back;
  each returns 0, or 2 when it cannot. A run does not start while a mutant is applied, so no
  outcome of applied code is cached. -h and --help print the usage and options and return 0
  before any other argument is checked.

  `jvm` says what [[-main]] reads from the JVM's system properties: `in-child?` for a JVM that a run
  started, and `tests-selected?` when its parent chose the test namespaces. A test that calls this
  function in such a JVM does not take them on."
  ([args kept cache-dir] (run-cli args kept cache-dir {}))
  ([args kept cache-dir {:keys [in-child? tests-selected?]}]
   (let [{:keys [options arguments errors summary]} (cli/parse-opts args cli-options)
        ;; The raw arguments also count, so help wins over an option that takes "--help" as its value.
         help? (or (:help options) (some #{"-h" "--help"} args))
         targets (mapv symbol arguments)
         errors (when-not help? (into (vec errors) (usage-errors options targets)))]
     (if (or help? (seq errors))
       (do (println (str/join "\n" (concat errors [usage summary])))
           (if help? 0 2))
       (try
         (cond
           (:restore options) (do (println (apply/restore-mutant kept))
                                  0)
          ; mutate: skip first: --apply takes exactly one target
           (:apply options) (do (println (apply/apply-mutant (source-file (first targets)) (:apply options) kept))
                                0)
           (apply/applied-mutant kept) (throw (error/setup-error
                                               (str "A mutant is still applied to "
                                                    (-> kept apply/applied-mutant :file apply/relative-path)
                                                    ". Put the code back with --restore before a run. If --restore"
                                                    " cannot finish, delete " kept " once you have what you need"
                                                    " from it.")))
           :else (let [{:keys [targets defs-by-target]} (parse-targets targets)
                       targets (or (not-empty targets) (found-targets (:src-dir options)))
                       test-nss (run-test-namespaces (assoc options ::tests-selected? tests-selected?))
                       run-options {:defs (:def options)
                                    :src-dir (:src-dir options)
                                    :test-dir (:test-dir options)
                                    :defs-by-target defs-by-target
                                    :since (:since options)
                                    :timeout (:timeout options)
                                    :report (:report options)
                                    :html (:html options)
                                    :all-tests (:all-tests options)
                                    :show-test-output (:show-test-output options)
                                    :fresh (:fresh options)
                                    :iterate (:iterate options)
                                    :cache-dir cache-dir
                                    :in-child? (boolean in-child?)}]
                   (if (:jvm-per-target options)
                     (mutate-in-children (this-jvm) targets test-nss run-options)
                     (binding [run/*show-test-output* (:show-test-output options)]
                       (mutate targets test-nss run-options)))))
         (catch Throwable e
           (println (if (::error/setup (ex-data e)) (ex-message e) (str "The run failed: " e)))
           2))))))

(defn -main
  "Run the command line `args` as [[run-cli]] does, and exit with its code."
  {:mutate/skip "it exits the JVM, so no test calls it, and run-cli holds what it does"}
  [& args]
  (System/exit (run-cli args apply/applied-file (System/getProperty "mutacio.cache-dir" cache/default-dir)
                        {:in-child? (Boolean/getBoolean "mutacio.child")
                         :tests-selected? (Boolean/getBoolean "mutacio.tests-selected")})))
