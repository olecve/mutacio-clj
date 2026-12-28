(ns mutacio.main-test
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is use-fixtures]]
   [clojure.tools.cli :as cli]
   [mutacio.apply :as apply]
   [mutacio.cache :as cache]
   [mutacio.fixtures :as fixtures]
   [mutacio.forms :as forms]
   [mutacio.git :as git]
   [mutacio.guard :as guard]
   [mutacio.lock :as lock]
   [mutacio.main :as mutate]
   [mutacio.output :as output]
   [mutacio.report :as report]
   [mutacio.run :as run]
   [mutacio.socket-worker :as socket-worker]
   [mutacio.temp-dir :as temp-dir]
   [mutacio.transport :as transport]
   [mutacio.worker :as worker])
  (:import
   (java.io File IOException StringWriter)
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)
   (java.util.concurrent CountDownLatch Semaphore TimeUnit)))

(defn- with-lock-directory [f]
  (temp-dir/with-dir "mutacio-main-locks-"
    (fn [dir]
      (let [previous (System/getProperty "mutacio.lock-dir")]
        (System/setProperty "mutacio.lock-dir" (str dir))
        (try (f)
             (finally
               (if previous
                 (System/setProperty "mutacio.lock-dir" previous)
                 (System/clearProperty "mutacio.lock-dir"))))))))

(use-fixtures :each with-lock-directory fixtures/with-short-baseline-waits)

(deftest worker-operation-calls-the-body-and-preserves-its-result-or-failure
  (let [calls (atom 0) failure (ex-info "operation failed" {})]
    (is (= :answer (mutate/worker-operation {} #(do (swap! calls inc) :answer))))
    (is (= 1 @calls))
    (is (identical? failure (try (mutate/worker-operation {} #(throw failure))
                                 (catch Exception e e))))))

(deftest diagnosed-receiver-restarts-the-phase-only-when-the-deadline-moves
  (doseq [[next-until expected-diagnostics]
          [[100 {:phase :load
                 :since-ns 7
                 :limit-ms 9
                 :job-id nil}]
           [200 {:phase :job
                 :since-ns 23
                 :limit-ms 50
                 :job-id 3}]]]
    (let [diagnostics (atom {:phase :load
                             :since-ns 7
                             :limit-ms 9
                             :job-id nil})
          w {:diagnostics diagnostics} calls (atom [])
          receive! (mutate/diagnosed-receiver (fn [& args] (swap! calls conj args) next-until))]
      (with-redefs-fn {#'socket-worker/nano-time (constantly 23)}
        #(is (= next-until (receive! w :jobs-ms 100 50 3 2))))
      (is (= [[w :jobs-ms 100 50 3 2]] @calls))
      (is (= expected-diagnostics @diagnostics)))))

(defn- run-target
  ([options] (run-target fixtures/target-source options))
  ([source options]
   (binding [*out* (StringWriter.)]
     (mutate/mutate-source 'mutacio.fixtures.target "target.clj" source
                           ['mutacio.fixtures.target-test] options))))

(def ^:private test-output-lines
  ["test *out*: café" "test *err*: café"
   "test System.out: café" "test System.err: café"
   "test thread System.out: café" "test thread System.err: café"])

(defn- with-output-project
  "Load the noisy test project, and call `f` with a function that captures a real command-line run."
  [settings f]
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-project "test-output"
        (fn []
          (reset! @(ns-resolve 'mutacio.fixtures.target-test 'settings) settings)
          (let [loader (clojure.lang.DynamicClassLoader. (clojure.lang.RT/baseLoader))
                current (Thread/currentThread)
                previous (.getContextClassLoader current)]
            (.addURL loader (-> (io/file "test-projects/test-output/src") .toURI .toURL))
            (try
              (.setContextClassLoader current loader)
              (f (fn [& args]
                   (fixtures/capture-console
                    #(fixtures/after-run (fn [] (mutate/run-cli (concat ["--src-dir" "test-projects/test-output/src"
                                                                         "--test-dir" "test-projects/test-output/test"] args)
                                                                (str (io/file dir "applied.edn"))
                                                                (str (io/file dir "cache"))))))))
              (finally (.setContextClassLoader current previous)))))))))

(deftest run-cli-keeps-test-output-out-of-the-console
  (with-output-project {}
    (fn [run]
      (let [{:keys [result out err]} (run)]
        (is (= 1 result) out)
        (is (not (str/includes? out "test *out*")) out)
        (doseq [line test-output-lines]
          (is (not (str/includes? (str out err) line)) line))
        (is (str/includes? out "Baseline passed"))
        (is (str/includes? out "[3/3]"))
        (is (str/includes? out "Survived:"))
        (is (str/includes? out "3 mutants: 2 killed, 1 survived"))
        (is (str/includes? out "after run System.out"))
        (is (= "after run System.err\n" err))))))

(deftest run-cli-does-not-read-a-blocked-file-check-message-again-after-interruption
  (let [entered (CountDownLatch. 1)
        release (Semaphore. 0)
        calls (atom 0)
        inspectors (atom [])
        result (promise)
        failure (proxy [RuntimeException] []
                  (getMessage []
                    (swap! inspectors conj (Thread/currentThread))
                    (swap! calls inc)
                    (.countDown entered)
                    (.acquireUninterruptibly release)
                    "blocked message"))
        thread (Thread. nil
                        ^Runnable #(let [exit (atom nil)
                                         out (with-out-str
                                               (reset! exit (mutate/run-cli ["app" "-t" "app-test"] "unused.edn" nil
                                                                            {::mutate/folder-lock :held})))]
                                     (deliver result {:exit @exit
                                                      :out out
                                                      :interrupted? (.isInterrupted (Thread/currentThread))}))
                        "mutacio-test-cli-file-check" 0 false)]
    (try
      (with-redefs [apply/applied-mutant (constantly nil)
                    mutate/run-test-namespaces (constantly [])
                    mutate/mutate (fn [& _]
                                    (run/run-batch {:guard ::guard
                                                    :file-check-timeout-ms 1000
                                                    :look (fn [_] (throw failure))}
                                                   [{:id "one"}]))
                    run/run-mutant (fn [_ mutant] (assoc mutant :outcome :passed))]
        (.setDaemon thread true)
        (.start thread)
        (is (.await entered 1000 TimeUnit/MILLISECONDS))
        (.interrupt thread)
        (let [{:keys [exit out interrupted?]} (deref result 1000 nil)]
          (is (= 2 exit))
          (is (= (str "The run failed: " (.getName (class failure)) "\n") out))
          (is (true? interrupted?))
          (is (= 1 @calls))))
      (finally
        (.release release 2)
        (.join thread 2000)
        (is (not (.isAlive thread)))
        (doseq [^Thread inspector @inspectors]
          (.join inspector 2000)
          (is (not (.isAlive inspector))))))))

(deftest run-cli-keeps-ordinary-and-setup-error-messages
  (doseq [[failure expected] [[(RuntimeException. "ordinary failure") "The run failed: java.lang.RuntimeException: ordinary failure"]
                              [(ex-info "setup failed" {:mutacio.error/setup true}) "setup failed"]]]
    (with-redefs [apply/applied-mutant (constantly nil)
                  mutate/run-test-namespaces (constantly [])
                  mutate/mutate (fn [& _] (throw failure))]
      (let [exit (atom nil)
            out (with-out-str (reset! exit (mutate/run-cli ["app" "-t" "app-test"] "unused.edn" nil
                                                           {::mutate/folder-lock :held})))]
        (is (= 2 @exit))
        (is (= (str expected "\n") out))))))

(deftest run-cli-shows-kept-output-when-the-baseline-fails
  (with-output-project {:fail? true}
    (fn [run]
      (let [{:keys [result out err]} (run)]
        (is (= 2 result) out)
        (is (str/includes? out "after run System.out"))
        (is (str/includes? out "The tests fail before any mutation; fix them first."))
        (doseq [line test-output-lines]
          (is (= 1 (->> out str/split-lines (filter #{line}) count)) line))
        (is (= "after run System.err\n" err))))))

(deftest run-cli-shows-the-start-of-kept-output-in-recording-failure-notes
  (with-output-project {:fail-recordings? true
                        :long-output? true}
    (fn [run]
      (let [{:keys [result out err]} (run)]
        (is (= 0 result) out)
        (is (str/includes? out "Recording which tests call each function failed twice."))
        (doseq [line test-output-lines]
          (is (= 2 (->> out str/split-lines (filter #{line}) count)) line))
        (is (str/includes? out "extra test line 0"))
        (is (not (str/includes? out "extra test line 24")))
        (is (str/includes? out "more lines of its output left out"))
        (is (str/includes? out "after run System.out"))
        (is (= "after run System.err\n" err))))))

(deftest run-cli-shows-test-output-on-request
  (with-output-project {}
    (fn [run]
      (let [{:keys [result out err]} (run "--show-test-output")]
        (is (= 1 result) out)
        (doseq [line test-output-lines]
          (is (str/includes? (str out err) line) line))
        (is (str/includes? out "after run System.out"))
        (is (str/includes? err "after run System.err"))
        (is (str/includes? out "3 mutants: 2 killed, 1 survived"))))))

(deftest show-test-output-is-refused-with-apply
  (let [{:keys [result out]} (fixtures/capture-console
                              #(mutate/run-cli ["app.core" "--apply" "2:3:if" "--show-test-output"] "unused.edn" nil))]
    (is (= 2 result))
    (is (str/includes? out "--apply and --restore run no tests"))
    (is (str/includes? out "[--show-test-output]"))
    (is (not (str/includes? out "Unknown option")))))

(deftest show-test-output-is-refused-with-restore
  (let [{:keys [result out]} (fixtures/capture-console
                              #(mutate/run-cli ["--restore" "--show-test-output"] "unused.edn" nil))]
    (is (= 2 result))
    (is (str/includes? out "--apply and --restore run no tests"))
    (is (not (str/includes? out "Unknown option")))))

(deftest child-args-pass-show-test-output
  (is (= ["app.core" "-t" "app.core-test" "-r" "report.edn" "--show-test-output"]
         (mutate/child-args 'app.core '[app.core-test] {:show-test-output true} "report.edn"))))

(deftest load-namespaces-loads-the-targets-first
  (let [loaded (atom [])]
    (with-redefs [require #(swap! loaded conj %)]
      (mutate/load-namespaces ['my.app 'my.util] ['my.app-test]))
    (is (= ['my.app 'my.util 'my.app-test] @loaded)))
  (let [e (try
            (mutate/load-namespaces ['clojure.set] ['mutacio.no-such-namespace])
            (catch clojure.lang.ExceptionInfo e e))]
    (is (str/starts-with? (ex-message e) "Could not load the namespaces: "))
    (is (:mutacio.error/setup (ex-data e)))))

(deftest fixture-instrumentation-survives-the-whole-run
  (fixtures/with-project "instrumented-in-fixture"
    (fn []
      (try
        (binding [*out* (StringWriter.)]
          (run/with-instrument-recording
            #(mutate/mutate-source 'mutacio.fixtures.target "target.clj" (fixtures/target-of "instrumented-in-fixture")
                                   ['mutacio.fixtures.target-test] {})))
        (let [f @(ns-resolve 'mutacio.fixtures.target 'f)]
          (is (= 0 (f -1))
              "the fixture's override")
          (is (thrown? clojure.lang.ExceptionInfo (f :bad))
              "still instrumented after the coverage pass and the mutants"))
        (finally ((requiring-resolve 'clojure.spec.test.alpha/unstrument) 'mutacio.fixtures.target/f))))))

(deftest baseline-shows-slow-test-namespaces-and-writes-all-their-times
  (fixtures/with-namespaces "fast-tests-first"
    '[mutacio.fixtures.target mutacio.fixtures.a-slow-test mutacio.fixtures.b-fast-test
      mutacio.fixtures.c-fast-test mutacio.fixtures.target-test]
    (fn []
      (fixtures/with-temp-dir
        (fn [dir]
          (let [baseline run/baseline
                summary (atom nil)
                report-file (str (io/file dir "report.edn"))
                output (with-out-str
                         (with-redefs [run/baseline (fn [targets nss timeout]
                                                      (-> (baseline targets nss timeout)
                                                          (assoc :ms 1000)
                                                          (assoc-in [:covered :test-ms]
                                                                    '{mutacio.fixtures.a-slow-test/a-slow 300
                                                                      mutacio.fixtures.a-slow-test/z-fast 100
                                                                      mutacio.fixtures.b-fast-test/a-slow 200
                                                                      mutacio.fixtures.c-fast-test/a-slow 50
                                                                      mutacio.fixtures.target-test/a-slow 10})))]
                           (reset! summary
                                   (mutate/mutate-source 'mutacio.fixtures.target "target.clj"
                                                         (fixtures/target-of "fast-tests-first")
                                                         '[mutacio.fixtures.a-slow-test mutacio.fixtures.b-fast-test
                                                           mutacio.fixtures.c-fast-test mutacio.fixtures.target-test]
                                                         {:defs ["width"]
                                                          :report report-file}))))
                expected '{mutacio.fixtures.a-slow-test 400
                           mutacio.fixtures.b-fast-test 200
                           mutacio.fixtures.c-fast-test 50
                           mutacio.fixtures.target-test 10}
                timing-lines (str "Slowest test namespaces (test time, share of baseline):\n"
                                  "  mutacio.fixtures.a-slow-test: 0.4 s (40%)\n"
                                  "  mutacio.fixtures.b-fast-test: 0.2 s (20%)\n")]
            (is (= expected (:test-namespace-ms @summary)))
            (is (= expected (:test-namespace-ms (edn/read-string (slurp report-file)))))
            (is (str/includes? output timing-lines))
            (is (re-find #"(?s)Baseline passed.*Slowest test namespaces.* mutants of " output))))))))

(deftest recovered-recording-shows-the-first-failure-and-counts-both-runs-time
  (fixtures/with-project "recording-baseline"
    (fn []
      (reset! @(ns-resolve 'mutacio.fixtures.target-test 'settings) {:fail-runs #{1}
                                                                     :pause-first-ms 1000})
      (let [summary (atom nil)
            output (with-out-str
                     (reset! summary (mutate/mutate-source 'mutacio.fixtures.target "target.clj"
                                                           (fixtures/target-of "recording-baseline")
                                                           ['mutacio.fixtures.target-test] {:defs ["label" "unused"]})))
            seconds (some->> output (re-find #"Baseline passed in ([\d.]+) s\.") second parse-double)]
        (is (<= 1.0 seconds)
            "the failed recording counts too")
        (is (<= 1000 (:baseline-ms @summary)))
        (is (< (abs (- (:baseline-ms @summary) (* 1000 seconds))) 100))
        (is (str/includes? output "The first recording run failed: test mutacio.fixtures.target-test/labels failed."))
        (is (str/includes? output "recording failure"))
        (is (str/includes? output "The second recording run passed; using its record."))
        (is (nil? (:note @summary)))
        (is (= {"label" :subset
                "unused" :uncovered}
               (:tests-run @summary)))
        (is (str/starts-with? output
                              "Baseline: 2 tests in 1 namespace, to record which tests call each function …\n"))))))

(deftest recovered-recording-shows-the-first-timeout-limit
  (fixtures/with-project "recording-baseline"
    (fn []
      (reset! @(ns-resolve 'mutacio.fixtures.target-test 'settings) {:slow-runs #{1}})
      (let [output (with-out-str
                     (mutate/mutate-source 'mutacio.fixtures.target "target.clj"
                                           (fixtures/target-of "recording-baseline")
                                           ['mutacio.fixtures.target-test]
                                           {:timeout 2000
                                            :defs ["label"]}))]
        (is (str/includes? output "The first recording run failed: the tests ran past 2000 ms."))
        (is (str/includes? output "The second recording run passed; using its record."))))))

(defn- with-captured-function-project [project f]
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-namespaces project '[mutacio.fixtures.target mutacio.fixtures.other mutacio.fixtures.target-test]
        (fn []
          (let [report-file (str (io/file dir "report.edn"))
                console (fixtures/capture-console
                         #(mutate/mutate-source 'mutacio.fixtures.target "target.clj" (fixtures/target-of project)
                                                '[mutacio.fixtures.target-test] {:defs ["handle-list"]
                                                                                 :report report-file}))]
            (f (:result console) (:out console) (edn/read-string (slurp report-file)))))))))

(deftest captured-function-identity-failure-prints-the-holder-and-fix
  (with-captured-function-project "captured-function-identity"
    (fn [summary output written]
      (is (str/includes? output "Recording which tests call each function failed twice."))
      (is (str/includes? output "Recording replaces each function of the target with a wrapper."))
      (is (str/includes? output "so code that compares the two finds them different:"))
      (is (str/includes? output "mutacio.fixtures.other/spade-handle-list holds mutacio.fixtures.target/handle-list"))
      (is (str/includes? output "Do not keep a copy: read the var each time the value is needed."))
      (is (str/includes? output "actual: (not (= 1 2))"))
      (is (str/includes? output "Every mutant now runs all 1 test"))
      (is (not (str/includes? output "Warning:")))
      (is (= {"handle-list" :every} (:tests-run summary)))
      (is (= '[[mutacio.fixtures.other/spade-handle-list mutacio.fixtures.target/handle-list]]
             (:captured-functions summary) (:captured-functions written)))
      (is (= (:note summary) (:note written))))))

(deftest captured-function-call-prints-a-warning-and-keeps-pairs-in-the-report
  (with-captured-function-project "captured-function-call"
    (fn [summary output written]
      (is (re-find #"Baseline passed in [\d.]+ s\.\nWarning: 1 captured function copy hides calls from test selection:" output))
      (is (str/includes? output "mutacio.fixtures.other/spade-handle-list holds mutacio.fixtures.target/handle-list"))
      (is (str/includes? output "See docs/mutation-testing.md."))
      (is (not (str/includes? output "Recording which tests call each function failed twice.")))
      (is (nil? (:note summary)))
      (is (= {"handle-list" :uncovered} (:tests-run summary)))
      (is (= '[[mutacio.fixtures.other/spade-handle-list mutacio.fixtures.target/handle-list]]
             (:captured-functions summary) (:captured-functions written)))
      (is (nat-int? (get-in written [:baseline-stages :capture-scan-ms])))
      (is (<= (get-in written [:baseline-stages :capture-scan-ms]) (:baseline-ms written)))
      (is (= (get-in summary [:baseline-stages :capture-scan-ms]) (get-in written [:baseline-stages :capture-scan-ms])))
      (is (not (contains? written :capture-scan-ms))))))

(deftest baseline-without-captured-functions-prints-neither-diagnostic
  (fixtures/with-project "labels"
    (fn []
      (let [{:keys [result out]} (fixtures/capture-console
                                  #(mutate/mutate-source 'mutacio.fixtures.target "target.clj" fixtures/target-source
                                                         '[mutacio.fixtures.target-test] {}))]
        (is (= [] (:captured-functions result)))
        (is (nat-int? (get-in result [:baseline-stages :capture-scan-ms])))
        (is (nil? (:note result)))
        (is (not (str/includes? out "Recording which tests call each function failed twice.")))
        (is (not (str/includes? out "Warning:")))))))

(deftest run-kills-and-keeps-mutants-and-restores-the-namespace
  (fixtures/with-target fixtures/target-tests
    (fn []
      (let [{:keys [totals not-covered mutants]} (run-target {})]
        (is (= ["unused"] not-covered))
        (is (= [["positive?" "0" "1" :killed] ["unused" "1" "0" :no-coverage]]
               (->> mutants
                    (filter #(re-matches #"\d+" (:from %)))
                    (map (juxt :def :from :to :outcome))))
            "number mutant runs with new number in its form")
        (is (= [["positive?" :killed] ["label" :killed] ["unused" :no-coverage]]
               (->> mutants
                    (filter #(= :body (:swap %)))
                    (map (juxt :def :outcome))))
            "body replaced by nil runs, and test that checks what function returns catches it")
        (is (= {:mutants 8
                :killed 4
                :survived 1
                :no-coverage 3
                :unviable 0
                :timeout 0}
               totals)
            "boundary at 0 is never tested, so > -> >= survives while 0 -> 1 is caught; no test calls unused"))
      (is (true? (:checked (meta (ns-resolve 'mutacio.fixtures.target 'positive?)))))
      (is (= :up ((ns-resolve 'mutacio.fixtures.target 'label) 1))
          "original code is back after the run"))))

(deftest failing-tests-stop-the-run-before-any-mutation
  (fixtures/with-project "failing-test"
    (fn []
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"The tests fail before any mutation"
                            (run-target {:timeout 5000}))
          "also with a timeout given"))))

(deftest mutants-run-only-the-tests-that-call-them
  (fixtures/with-project "unrelated-test-counted"
    (fn []
      (let [{:keys [tests-run]} (run-target {:defs ["positive?" "label"]})]
        (is (= {"positive?" :subset
                "label" :subset}
               tests-run)
            "plan is made on the unmutated namespace, so a killed first mutant keeps the selection"))
      (is (= 1 @@(ns-resolve 'mutacio.fixtures.target-test 'unrelated-runs))
          "test that calls nothing of the target runs only in the first run"))))

(def ^:private source-with-handlers (fixtures/target-of "stored-function"))

(deftest recording-that-breaks-the-tests-turns-selection-off
  (fixtures/with-project "stored-function"
    (fn []
      (let [{:keys [note totals]} (run-target source-with-handlers {})]
        (is (re-find #"Every mutant now runs all 2 tests" note))
        (is (str/includes? note "failed twice"))
        (is (str/includes? note "mutacio.fixtures.target-test/same-function"))
        (is (zero? (:no-coverage totals))
            "nothing is reported as not covered without the recording")))))

(deftest all-tests-option-turns-selection-off
  (fixtures/with-target fixtures/target-tests
    (fn []
      (is (= {"positive?" :every
              "label" :every}
             (:tests-run (run-target {:defs ["positive?" "label"]
                                      :all-tests true})))))))

(deftest all-tests-have-no-stages-for-cross-namespace-state
  (doseq [[scenario outcomes] [[:between-definitions [:killed :survived :survived :survived]]
                               [:cleanup [:killed :survived :survived :survived]]
                               [:confirmation-cache [:killed :killed :survived :survived]]]]
    (fixtures/with-namespaces "staged-state" '[mutacio.fixtures.target mutacio.fixtures.setup-test mutacio.fixtures.fast-test mutacio.fixtures.slow-test mutacio.fixtures.target-test]
      (fn []
        (reset! @(resolve 'mutacio.fixtures.target/settings) {:scenario scenario})
        (let [summary (binding [*out* (StringWriter.)]
                        (mutate/mutate-source 'mutacio.fixtures.target "target.clj" (fixtures/target-of "staged-state") '[mutacio.fixtures.setup-test mutacio.fixtures.fast-test mutacio.fixtures.slow-test mutacio.fixtures.target-test] {:defs ["width" "height"]
                                                                                                                                                                                                                                           :all-tests true}))]
          (is (= outcomes (mapv :outcome (:mutants summary))) (name scenario))
          (is (not (contains? summary :plan-stages)))
          (is (= {"width" :every
                  "height" :every}
                 (:tests-run summary))))))))

(deftest run-writes-the-html-report
  (fixtures/with-target fixtures/target-tests
    (fn []
      (let [file (File/createTempFile "mutate" ".html")]
        (try
          (run-target {:html (str file)})
          (is (re-find #"<h1>The tests caught 4 of 8 planted bugs \(50%\)</h1>" (slurp file)))
          (finally (.delete file)))))))

(deftest run-names-killing-test-and-tests-that-ran
  (fixtures/with-project "unrelated-test"
    (fn []
      (let [{:keys [mutants definitions]} (run-target {:defs ["label"]})]
        (is (= ["mutacio.fixtures.target-test/labels" "mutacio.fixtures.target-test/labels"]
               (keep :killed-by mutants)))
        (is (= [["label" ["mutacio.fixtures.target-test/labels"]]]
               (map (juxt :def :tests) definitions)))))))

(defn- with-far-tests
  "Load the test project `killed-elsewhere` with its second test namespace, `page-test`, call `f`, and remove them."
  [f]
  (fixtures/with-project "killed-elsewhere"
    (fn []
      (fixtures/sample-ns 'mutacio.fixtures.page-test)
      (try
        (run/load-text 'mutacio.fixtures.page-test
                       (fixtures/project-file "killed-elsewhere" "test/mutacio/fixtures/page_test.clj"))
        (f)
        (finally
          (remove-ns 'mutacio.fixtures.page-test))))))

(defn- run-far [test-nss options]
  (let [output (StringWriter.)
        summary (binding [*out* output]
                  (mutate/mutate-source 'mutacio.fixtures.target "target.clj" (fixtures/target-of "killed-elsewhere")
                                        test-nss options))]
    [summary (str output)]))

(deftest run-marks-mutants-that-only-another-namespace-kills
  (with-far-tests
    (fn []
      (doseq [test-nss [['mutacio.fixtures.target-test 'mutacio.fixtures.page-test]
                        ['mutacio.fixtures.page-test 'mutacio.fixtures.target-test]]
              all-tests [false true]
              :let [[{:keys [mutants totals]} output] (run-far test-nss {:all-tests all-tests})
                    case-name (str test-nss (when all-tests " with -a"))]]
        (is (= {:mutants 4
                :killed 4}
               (select-keys totals [:mutants :killed])) case-name)
        (is (= [["width" "80" "mutacio.fixtures.page-test/page-is-80-wide"]]
               (map (juxt :def :from :killed-by) (filter :own-tests-passed? mutants)))
            case-name)
        (is (str/includes? output (str "\nKilled only by the tests of other namespaces, not by mutacio.fixtures.target-test:\n"
                                       "  5:16  80 -> 81  in width, by mutacio.fixtures.page-test/page-is-80-wide\n"))
            case-name)))))

(deftest run-marks-no-far-kill-without-the-own-test-namespace
  (with-far-tests
    (fn []
      (let [[{:keys [mutants totals]} output] (run-far ['mutacio.fixtures.page-test] {})]
        (is (pos? (:killed totals)))
        (is (not-any? :own-tests-passed? mutants))
        (is (not (str/includes? output "Killed only by the tests of other namespaces")))))))

(deftest run-skips-marked-mutants
  (fixtures/with-target fixtures/target-tests
    (fn []
      (let [marked (str/replace fixtures/target-source
                                "(> x 0))\n"
                                "(> x 0)) ; mutate: skip >: the boundary is checked elsewhere\n")
            marked (str marked "; mutate: skip if: stale\n")
            summary (atom nil)
            output (with-out-str
                     (reset! summary (mutate/mutate-source 'mutacio.fixtures.target "target.clj" marked
                                                           ['mutacio.fixtures.target-test] {})))]
        (is (= 7 (:mutants (:totals @summary)))
            "marked mutant does not run")
        (is (= [["positive?" ">" "the boundary is checked elsewhere"]]
               (map (juxt :def :from :reason) (:ignored @summary))))
        (is (str/includes? output "Warning: the skip marker on line 5 (if) matches no mutant"))
        (is (str/includes? output (str "Baseline: 1 test in 1 namespace, to record which tests call each function …\n"
                                       "Baseline passed in ")))
        (is (str/includes? output "7 mutants of mutacio.fixtures.target in 3 definitions against 1 test namespace"))
        (is (str/includes? output "against 1 test namespace, 1 ignored, timeout"))
        (is (str/includes? output
                           "Ignored, with a skip marker:\n  2:32  > -> >=  in positive?: the boundary is checked elsewhere")
            "console names ignored mutant and its reason")))))

(deftest console-shows-how-to-apply-survivor
  (fixtures/with-target fixtures/target-tests
    (fn []
      (is (str/includes? (with-out-str
                           (mutate/mutate-source 'mutacio.fixtures.target "target.clj" fixtures/target-source
                                                 ['mutacio.fixtures.target-test] {:defs ["positive?"]}))
                         (str "To watch a new test fail on a survivor, apply it to the file, such as:\n"
                              "  clojure -M:test:mutate mutacio.fixtures.target --apply '2:32:>'"))))))

(def ^:private expected-usage
  (str "Usage: clojure -M:test:mutate [TARGET … | --src-dir DIR …] [-t TEST-NS … | --test-dir DIR … --test-regex REGEX]"
       " [-d DEF …]"
       " [-s REF] [--timeout MS] [--baseline-timeout MS] [--jobs N] [--trust-coverage]"
       " [-r PATH] [--html FILE] [-a] [--show-test-output] [--jvm-per-target] [--fresh | --iterate] [-h]\n"
       "       clojure -M:test:mutate TARGET-NS --apply 'ROW:COL:OPERATOR'\n"
       "       clojure -M:test:mutate --restore\n"
       "A TARGET is a namespace, or a qualified name such as my.app.core/parse-line for one definition."))

(defn- check-help [args]
  (let [calls (atom [])
        parse-opts cli/parse-opts
        summary (atom nil)
        unexpected (fn [& args] (swap! calls conj args) nil)
        {:keys [result out err]}
        (with-redefs [cli/parse-opts (fn [& args]
                                       (let [parsed (apply parse-opts args)]
                                         (reset! summary (:summary parsed))
                                         parsed))
                      mutate/usage-errors unexpected
                      mutate/test-namespaces unexpected
                      mutate/namespaces-in unexpected
                      mutate/load-namespaces unexpected
                      mutate/mutate unexpected
                      mutate/mutate-in-children unexpected
                      apply/applied-mutant unexpected
                      apply/apply-mutant unexpected
                      apply/restore-mutant unexpected]
          (fixtures/capture-console #(mutate/run-cli args "unused.edn" nil)))]
    (is (= 0 result) out)
    (is (= (str expected-usage "\n" @summary "\n") out))
    (is (str/starts-with? out "Usage: clojure -M:test:mutate"))
    (is (str/includes? out "-h, --help"))
    (is (= #{"--all-tests" "--apply" "--baseline-timeout" "--def" "--fresh" "--help" "--html" "--iterate" "--jobs"
             "--jvm-per-target" "--report" "--restore" "--show-test-output" "--since" "--src-dir" "--test"
             "--test-dir" "--test-regex" "--timeout" "--trust-coverage"}
           (set (map second (re-seq #"(?m)^\s*(?:-\w, )?(--[a-z-]+)" @summary))))
        "the option summary declares each long option once per line")
    (is (not (str/includes? out "Unknown option")))
    (is (= "" err))
    (is (= [] @calls))))

(deftest run-cli-prints-help
  (check-help ["--help"]))

(deftest run-cli-prints-short-help
  (check-help ["-h"]))

(deftest run-cli-help-skips-the-run
  (check-help ["app.core" "--fresh" "--test-dir" "test" "--jvm-per-target" "--help"]))

(deftest run-cli-help-wins-over-conflicting-options
  (check-help ["--fresh" "--help" "--iterate"]))

(deftest run-cli-help-wins-over-unknown-options
  (check-help ["--unknown" "--help"]))

(deftest run-cli-help-wins-over-a-missing-option-value
  (check-help ["--timeout" "--help"]))

(deftest run-cli-help-counts-in-grouped-short-options
  (check-help ["app.core" "-ah"]))

(deftest usage-errors-keep-apply-and-restore-apart-from-runs
  (is (= [] (mutate/usage-errors {:test ['a-test]} ['a])))
  (is (= [] (mutate/usage-errors {:apply "3:8:>"} ['a])))
  (is (= [] (mutate/usage-errors {:restore true} []))
      "restore needs no target")
  (is (= [] (mutate/usage-errors {:test ['a-test]} []))
      "no target finds them under src")
  (is (= [] (mutate/usage-errors {:test ['a-test]} '[a b])))
  (is (= [] (mutate/usage-errors {:src-dir ["lib"]} [])))
  (is (= ["Name the target namespaces, or give --src-dir to find them, not both."]
         (mutate/usage-errors {:src-dir ["lib"]} ['a])))
  (is (= ["--apply takes one target namespace."] (mutate/usage-errors {:apply "3:8:>"} [])))
  (is (= ["--apply takes one target namespace."] (mutate/usage-errors {:apply "3:8:>"} '[a b])))
  (is (= [] (mutate/usage-errors {:def ["f"]} ['a])))
  (is (= ["-d takes one target namespace. Use qualified names, such as my.a/f, with several namespaces."] (mutate/usage-errors {:def ["f"]} [])))
  (is (= ["-d takes one target namespace. Use qualified names, such as my.a/f, with several namespaces."] (mutate/usage-errors {:def ["f"]} '[a b])))
  (is (= [] (mutate/usage-errors {} ['a]))
      "no -t searches the test folder")
  (is (= [] (mutate/usage-errors {:test-dir ["spec"]
                                  :test-regex "-spec$"}
                                 ['a])))
  (is (= ["Give -t, or --test-dir and --test-regex, not both."]
         (mutate/usage-errors {:test ['a-test]
                               :test-dir ["spec"]}
                              ['a])))
  (is (= ["Give -t, or --test-dir and --test-regex, not both."]
         (mutate/usage-errors {:test ['a-test]
                               :test-regex "-spec$"}
                              ['a])))
  (is (= ["Give --apply or --restore, not both."] (mutate/usage-errors {:apply "3:8:>"
                                                                        :restore true}
                                                                       ['a])))
  (is (= ["Give --fresh or --iterate, not both."] (mutate/usage-errors {:test ['a-test]
                                                                        :fresh true
                                                                        :iterate true}
                                                                       ['a])))
  (doseq [[option value] [[:test ['a-test]] [:test-dir ["spec"]] [:test-regex "-spec$"] [:src-dir ["lib"]] [:def ["f"]] [:since "main"] [:timeout 10] [:baseline-timeout 10] [:report "r.edn"]
                          [:html "r.html"] [:all-tests true] [:show-test-output true] [:jvm-per-target true] [:fresh true] [:iterate true]]]
    (is (= [(str "--apply and --restore run no tests, so they take no -t, --test-dir, --test-regex, --src-dir, -d, -s,"
                 " --timeout, --baseline-timeout, --jobs, --trust-coverage, -r, --html, -a, --show-test-output, --jvm-per-target, --fresh or --iterate.")]
           (mutate/usage-errors {:apply "3:8:>"
                                 option value}
                                ['a]))
        (str option))
    (is (= [(str "--apply and --restore run no tests, so they take no -t, --test-dir, --test-regex, --src-dir, -d, -s,"
                 " --timeout, --baseline-timeout, --jobs, --trust-coverage, -r, --html, -a, --show-test-output, --jvm-per-target, --fresh or --iterate.")]
           (mutate/usage-errors {:restore true
                                 option value}
                                []))
        (str option))))

(deftest test-namespaces-names-matching-files-by-path
  (fixtures/with-temp-dir
    (fn [dir]
      (doseq [path ["a/b_test.clj" "a/c.clj" "a/d_test.cljc" "a/e_test.cljs" "a/f_test.txt" "a/h_test" "g_test.clj"]]
        (io/make-parents (io/file dir path))
        (spit (io/file dir path) ""))
      (.mkdirs (io/file dir "a/i_test.clj"))
      (is (= '[a.b-test a.d-test g-test] (mutate/test-namespaces [(str dir)] "-test$"))
          "only .clj and .cljc files")
      (is (= '[a.b-test] (mutate/test-namespaces [(str dir)] "^a\\.b"))
          "regex picks by name")
      (is (= '[a.b-test a.d-test g-test] (mutate/test-namespaces [(str dir) (str dir)] "-test$"))
          "folder given twice names each once")
      (is (= [] (mutate/test-namespaces [(str (io/file dir "missing"))] "-test$"))
          "missing folder"))))

(deftest mutants-of-finds-the-mutants-of-a-source-by-their-ids
  (let [source (fixtures/target-of "labels")
        all (cache/with-ids (:selected (forms/scope source {})))
        ids (reverse (map :id all))
        found (mutate/mutants-of source ids)]
    (is (< 1 (count all)))
    (is (= ids (map :id found))
        "in the order of the ids")
    (is (= (map #(select-keys % [:def :row :col :from :to :place]) (reverse all))
           (map #(select-keys % [:def :row :col :from :to :place]) found))
        "the same mutants, from a second read of the source")
    (is (= (forms/mutated-text (last all)) (forms/mutated-text (first found)))
        "each one changes the same text")
    (is (= "No mutant label/99:1/if->if-not in the source."
           (try
             (mutate/mutants-of source ["label/99:1/if->if-not"])
             nil
             (catch Exception e
               (is (:mutacio.error/setup (ex-data e)))
               (ex-message e)))))))

(deftest namespaces-in-leaves-out-data-readers
  (fixtures/with-temp-dir
    (fn [dir]
      (doseq [path ["data_readers.clj" "data_readers.cljc" "app/data_readers.clj" "app/core.clj"]]
        (fixtures/write! dir path ""))
      (is (= '[app.core app.data-readers] (mutate/namespaces-in [(str dir)]))
          "only a data_readers file at the root maps reader tags, as Clojure reads it"))))

(defn- link! [link target]
  (try
    (Files/createSymbolicLink (.toPath (io/file link))
                              (.toPath (io/file target))
                              (make-array FileAttribute 0))
    true
    (catch UnsupportedOperationException _ false)
    (catch IOException _ false)))

(deftest test-namespaces-skips-hidden-paths
  (fixtures/with-temp-dir
    (fn [dir]
      (doseq [path ["my/app_test.clj" ".backup/my/app_test.clj" "my/.old_test.clj"]]
        (io/make-parents (io/file dir path))
        (spit (io/file dir path) ""))
      (is (= '[my.app-test] (mutate/test-namespaces [(str dir)] "-test$"))))))

(deftest test-namespaces-follows-links-out-of-test-folder-once
  (fixtures/with-temp-dir
    (fn [base]
      (let [dir (io/file base "test")
            outside (io/file base "shared")]
        (doseq [path ["test/my/app_test.clj" "shared/lib_test.clj"]]
          (io/make-parents (io/file base path))
          (spit (io/file base path) ""))
        (is (every? true? [(link! (io/file dir "loop") dir)
                           (link! (io/file dir "alias") (io/file dir "my"))
                           (link! (io/file dir "ext") outside)
                           (link! (io/file outside "back") outside)])
            "file system makes links")
        (is (= '[ext.lib-test my.app-test] (mutate/test-namespaces [(str dir)] "-test$"))
            "loop and alias inside test folder skipped, link out followed until it loops")))))

(defn- setup-locked-folder
  "Make a test folder with `ok_test.clj` and `locked/hidden_test.clj`, and return the `locked` folder."
  [dir]
  (doseq [path ["ok_test.clj" "locked/hidden_test.clj"]]
    (io/make-parents (io/file dir path))
    (spit (io/file dir path) ""))
  (io/file dir "locked"))

(deftest test-namespaces-stops-on-folder-it-cannot-read
  (fixtures/with-temp-dir
    (fn [dir]
      (let [locked (setup-locked-folder dir)]
        (fixtures/with-unreadable locked
          #(is (thrown-with-msg? clojure.lang.ExceptionInfo
                                 (re-pattern (str "^Could not read the folder " locked "\\.$"))
                                 (mutate/test-namespaces [(str dir)] "-test$"))))))))

(deftest test-namespaces-stops-on-folder-it-cannot-enter
  (fixtures/with-temp-dir
    (fn [dir]
      (let [locked (setup-locked-folder dir)]
        (fixtures/with-unsearchable locked
          #(is (thrown-with-msg? clojure.lang.ExceptionInfo
                                 (re-pattern (str "^Could not read the folder " locked "\\.$"))
                                 (mutate/test-namespaces [(str dir)] "-test$"))))))))

(deftest run-cli-applies-restores-and-refuses-run-while-applied
  (fixtures/with-temp-dir
    (fn [dir]
      (let [kept (str (io/file dir "applied.edn"))
            run (fn [& args]
                  (let [code (atom nil)
                        output (with-out-str (reset! code (mutate/run-cli args kept (str (io/file dir "cache")))))]
                    [@code output]))]
        (is (= [2 "No mutant is applied, so there is nothing to restore.\n"] (run "--restore")))
        (let [[code output] (run "mutacio.html" "--apply" "999:1:if")]
          (is (= 2 code))
          (is (str/starts-with? output "No mutant at 999:1.")))
        (let [[code output] (run "app.core" "app.other" "-d" "f")]
          (is (= 2 code))
          (is (str/starts-with? output "-d takes one target namespace.")))
        (let [[code output] (run "app.core" "--test-dir" (str dir))]
          (is (= 2 code))
          (is (= (str "No test namespace under " dir " matches -test$. Name one with -t, or use --test-dir and"
                      " --test-regex.\n")
                 output)))
        (let [[code output] (run "app.core" "--test-dir" (str dir) "--test-regex" "-spec$")]
          (is (= 2 code))
          (is (str/starts-with? output (str "No test namespace under " dir " matches -spec$."))
              "valid regex passes the check"))
        (let [[code output] (run "app.core" "--test-regex" "(")]
          (is (= 2 code))
          (is (str/includes? output "Must be a regular expression")))
        (spit kept (pr-str {:file (str (io/file dir "core.clj"))
                            :original "a"
                            :applied "b"}))
        (let [[code output] (run "mutacio.fixtures.target" "-t" "mutacio.fixtures.target-test")]
          (is (= 2 code))
          (is (str/includes? output "A mutant is still applied to") output)
          (is (str/includes? output "Put the code back with --restore before a run. If --restore cannot finish, delete")))))))

(defn- run-cli-on-labels
  "Call `f` with a function that runs the command line on the `labels` target, kept in a file of its own under `dir`.

  It returns [exit-code output]."
  [dir f]
  (let [file (io/file dir "target.clj")]
    (spit file (fixtures/target-of "labels"))
    (fixtures/with-project "labels"
      (fn []
        (with-redefs [mutate/source-file (constantly file)]
          (f (fn [& args]
               (let [code (atom nil)
                     output (with-out-str (reset! code (mutate/run-cli args
                                                                       (str (io/file dir "applied.edn"))
                                                                       (str (io/file dir "cache")))))]
                 [@code output]))))))))

(defn- run-cli-options
  "Read options through the command line without loading targets or tests."
  [args]
  (let [options (atom nil)
        {:keys [result out]}
        (with-redefs [apply/applied-mutant (constantly nil)
                      mutate/run-test-namespaces (fn [parsed] (reset! options parsed) (:test parsed))
                      mutate/mutate (fn [& _] 0)]
          (fixtures/capture-console #(mutate/run-cli (into ["app"] args) "unused.edn" nil)))]
    {:options @options
     :errors (when (not= 0 result)
               (->> out str/split-lines (take-while #(not (str/starts-with? % "Usage:"))) vec))}))

(deftest options-repeat-tests-and-definitions
  (is (= {:test '[a.core-test a.other-test]
          :def ["f" "g"]}
         (select-keys (:options (run-cli-options ["-t" "a.core-test" "-t" "a.other-test" "-d" "f" "-d" "g"]))
                      [:test :def]))))

(defn- finding-only-in
  "Call `f` while the run may look for namespaces only in `dirs`.

  A mutant that makes the run look anywhere else, such as in `src` or `test` here, would mutate or
  run this project from inside its own tests, without end."
  [dirs f]
  (let [find-in mutate/namespaces-in]
    (with-redefs [mutate/namespaces-in (fn [asked]
                                         (if (every? (set dirs) asked)
                                           (find-in asked)
                                           (throw (ex-info (str "The run looked for namespaces in " asked) {}))))]
      (f))))

(deftest run-cli-runs-the-definitions-it-names
  (fixtures/with-temp-dir
    (fn [dir]
      (let [test-dir (str (io/file dir "test"))]
        (fixtures/write! test-dir "mutacio/fixtures/target_test.clj" (fixtures/tests-of "labels"))
        (finding-only-in [test-dir]
                         #(run-cli-on-labels dir
                                             (fn [run]
                                               (let [[code output] (run "mutacio.fixtures.target" "--test-dir" test-dir "-d" "label")]
                                                 (is (= 0 code) output)
                                                 (is (str/includes? output
                                                                    "of mutacio.fixtures.target in 1 definition against 1 test namespace")
                                                     output)))))))))

(deftest run-cli-since-head-mutates-only-uncommitted-lines
  (fixtures/with-temp-dir
    (fn [dir]
      (let [source-file (io/file dir (fixtures/project-path 'mutacio.fixtures.target))
            test-dir (str (io/file dir "test"))
            source (str/replace fixtures/target-source "(positive? x)" "(> x 0)")
            report-file (io/file dir "report.edn")
            git! (fn [& args]
                   (let [{:keys [exit err]} (apply git/git (str dir) args)]
                     (assert (zero? exit) err)))
            loader (clojure.lang.DynamicClassLoader. (clojure.lang.RT/baseLoader))
            current (Thread/currentThread)
            previous (.getContextClassLoader current)]
        (fixtures/git-repo! dir)
        (git! "config" "user.email" "t@example.com")
        (git! "config" "user.name" "t")
        (fixtures/write! dir (fixtures/project-path 'mutacio.fixtures.target) fixtures/target-source)
        (fixtures/write! dir (fixtures/project-path 'mutacio.fixtures.target-test) fixtures/target-tests)
        (git! "add" ".")
        (git! "commit" "-q" "-m" "base")
        (spit source-file source)
        (.addURL loader (-> (io/file dir "src") .toURI .toURL))
        (try
          (.setContextClassLoader current loader)
          (fixtures/with-target source fixtures/target-tests
            (fn []
              (let [{:keys [result out]}
                    (fixtures/capture-console
                     #(mutate/run-cli ["mutacio.fixtures.target" "--test-dir" test-dir "-s" "HEAD"
                                       "-r" (str report-file)]
                                      (str (io/file dir "applied.edn"))
                                      (str (io/file dir "cache"))))
                    {:keys [mutants]} (edn/read-string (slurp report-file))]
                (is (= 1 result) out)
                (is (= 4 (count mutants)))
                (is (= #{"label"} (set (map :def mutants))))
                (is (= #{3} (set (map :row mutants)))))))
          (finally (.setContextClassLoader current previous)))))))

(def ^:private two-targets
  '[mutacio.fixtures.target mutacio.fixtures.other mutacio.fixtures.target-test mutacio.fixtures.other-test])

(defn- run-cli-on-two-targets
  "Call `f` with `dir` and a function that runs the command line on the `two-targets` project, copied into `dir`.

  The function returns [exit-code output]. `edit` changes the text of each copied file, by its path."
  ([dir f] (run-cli-on-two-targets dir {} f))
  ([dir edit f]
   (doseq [n two-targets
           :let [path (fixtures/project-path n)]]
     (fixtures/write! dir path ((get edit path identity) (fixtures/project-file "two-targets" path))))
   (fixtures/with-namespaces "two-targets" two-targets
     (fn []
       (with-redefs [lock/project-folder #(.getCanonicalPath (io/file dir))
                     mutate/source-file #(io/file dir (fixtures/project-path %))]
         (finding-only-in [(str (io/file dir "src")) (str (io/file dir "test")) (str (io/file dir "empty"))]
                          #(f (fn [& args]
                                (let [code (atom nil)
                                      output (with-out-str (reset! code (mutate/run-cli (concat args ["--test-dir" (str (io/file dir "test"))])
                                                                                        (str (io/file dir "applied.edn"))
                                                                                        (str (io/file dir "cache")))))]
                                  [@code output])))))))))

(defn- with-qualified-targets
  "Call `f` with a command-line runner whose first target has several definitions."
  [dir f]
  (run-cli-on-two-targets dir
                          {"src/mutacio/fixtures/target.clj" (constantly fixtures/target-source)}
                          (fn [run]
                            (run/load-text 'mutacio.fixtures.target fixtures/target-source)
                            (f run))))

(deftest qualified-target-runs-only-its-definition
  (fixtures/with-temp-dir
    (fn [dir]
      (with-qualified-targets dir
        (fn [run]
          (let [file (io/file dir "one.edn")
                [code output] (run "mutacio.fixtures.target/label" "-r" (str file))]
            (is (= 0 code) output)
            (is (.isFile file))

            (let [summary (edn/read-string (slurp file))]
              (is (= 'mutacio.fixtures.target (:target summary)))
              (is (= #{"label"} (->> summary :mutants (map :def) set)))
              (is (= 2 (get-in summary [:totals :mutants]))))))))))

(deftest qualified-targets-group-definitions-by-namespace
  (fixtures/with-temp-dir
    (fn [dir]
      (with-qualified-targets dir
        (fn [run]
          (let [file (io/file dir "run.edn")
                pages (io/file dir "pages")
                [code output] (run "mutacio.fixtures.target/label" "mutacio.fixtures.other/width"
                                   "mutacio.fixtures.target/positive?" "-r" (str file) "--html" (str pages))]
            (is (= 1 code) output)
            (is (str/includes? output "Totals of 2 targets:"))
            (is (.isFile file))

            (let [targets (:targets (edn/read-string (slurp file)))]
              (is (= '[mutacio.fixtures.target mutacio.fixtures.other] (mapv :target targets)))
              (is (= [#{"label" "positive?"} #{"width"}] (mapv #(->> % :mutants (map :def) set) targets))))
            (doseq [target '[mutacio.fixtures.target mutacio.fixtures.other]]
              (is (.isFile (io/file dir "cache" (str target ".edn"))))
              (is (.isFile (io/file pages (str target ".html")))))))))))

(deftest qualified-targets-keep-their-definitions-in-child-jvms
  (fixtures/with-temp-dir
    (fn [dir]
      (with-qualified-targets dir
        (fn [run]
          (let [parent (mutate/this-jvm)
                file (io/file dir "run.edn")]
            (with-redefs [mutate/this-jvm (constantly
                                           (assoc parent
                                                  :classpath (str/join File/pathSeparator
                                                                       [(io/file dir "src") (io/file dir "test") (:classpath parent)])
                                                  :dir (str dir)))]
              (let [[code output] (run "mutacio.fixtures.target/label" "mutacio.fixtures.other/width"
                                       "mutacio.fixtures.target/positive?" "--jvm-per-target" "-r" (str file))]
                (is (= 1 code) output)
                (is (str/includes? output "Totals of 2 targets:"))
                (is (.isFile file))

                (let [targets (:targets (edn/read-string (slurp file)))]
                  (is (= '[mutacio.fixtures.target mutacio.fixtures.other] (mapv :target targets)))
                  (is (= [#{"label" "positive?"} #{"width"}] (mapv #(->> % :mutants (map :def) set) targets))))))))))))

(deftest plain-target-wins-over-qualified-target
  (fixtures/with-temp-dir
    (fn [dir]
      (with-qualified-targets dir
        (fn [run]
          (doseq [args [["mutacio.fixtures.target/label" "mutacio.fixtures.target"]
                        ["mutacio.fixtures.target" "mutacio.fixtures.target/label"]]]
            (let [file (io/file dir "one.edn")
                  [code output] (apply run (concat args ["-r" (str file) "--fresh"]))]
              (is (= 1 code) output)
              (is (not (str/includes? output "Totals of")))
              (is (not (str/includes? output "Warning:")))
              (is (.isFile file))

              (let [summary (edn/read-string (slurp file))]
                (is (= 'mutacio.fixtures.target (:target summary)))
                (is (= #{"label" "positive?" "unused"} (->> summary :mutants (map :def) set)))))))))))

(deftest def-option-adds-to-one-qualified-namespace
  (fixtures/with-temp-dir
    (fn [dir]
      (with-qualified-targets dir
        (fn [run]
          (let [file (io/file dir "one.edn")
                [code output] (run "mutacio.fixtures.target/label" "mutacio.fixtures.target/positive?"
                                   "-d" "unused" "-r" (str file))]
            (is (= 1 code) output)
            (is (.isFile file))

            (let [summary (edn/read-string (slurp file))]
              (is (= 'mutacio.fixtures.target (:target summary)))
              (is (= #{"label" "positive?" "unused"} (->> summary :mutants (map :def) set))))))))))

(deftest def-option-with-several-namespaces-asks-for-qualified-names
  (doseq [targets [["my.a" "my.b"] ["my.a/f" "my.b/h"]]]
    (let [{:keys [result out]} (fixtures/capture-console
                                #(mutate/run-cli (concat targets ["-d" "g"]) "unused.edn" nil))]
      (is (= 2 result))
      (is (str/starts-with? out "-d takes one target namespace."))
      (is (str/includes? out "Use qualified names, such as my.a/f, with several namespaces.")))))

(deftest apply-rejects-a-qualified-target
  (let [{:keys [result out]} (fixtures/capture-console
                              #(mutate/run-cli ["my.app.core/parse-line" "--apply" "3:8:if"] "unused.edn" nil))]
    (is (= 2 result))
    (is (str/starts-with? out "--apply takes one target namespace."))))

(deftest unknown-qualified-definition-is-a-setup-error
  (fixtures/with-temp-dir
    (fn [dir]
      (with-qualified-targets dir
        (fn [run]
          (is (= [2 "No top-level definition named missing.\n"]
                 (run "mutacio.fixtures.target/missing"))))))))

(deftest run-cli-runs-several-targets-one-after-the-other
  (fixtures/with-temp-dir
    (fn [dir]
      (run-cli-on-two-targets dir
                              (fn [run]
                                (let [reports (io/file dir "reports")
                                      pages (io/file dir "pages")
                                      [code output] (run "mutacio.fixtures.target" "mutacio.fixtures.other"
                                                         "-r" (str reports) "--html" (str pages))]
                                  (is (= 1 code)
                                      "the survivor of other gives 1, though target gives 0")
                                  (is (< (str/index-of output "of mutacio.fixtures.target in")
                                         (str/index-of output "of mutacio.fixtures.other in"))
                                      "in the order given")
                                  (is (str/ends-with? output (str "\nTotals of 2 targets:\n"
                                                                  "  mutacio.fixtures.target: 2 mutants: 2 killed, 0 survived, 0 no coverage, 0 unviable, 0 timed out.\n"
                                                                  "  mutacio.fixtures.other: 2 mutants: 1 killed, 1 survived, 0 no coverage, 0 unviable, 0 timed out.\n"
                                                                  "4 mutants: 3 killed, 1 survived, 0 no coverage, 0 unviable, 0 timed out.\n"))
                                      output)
                                  (doseq [file ["reports/mutacio.fixtures.target.edn" "reports/mutacio.fixtures.other.edn"
                                                "pages/mutacio.fixtures.target.html" "pages/mutacio.fixtures.other.html"]]
                                    (is (.isFile (io/file dir file)) file))))))))

(deftest several-targets-write-one-edn-file
  (fixtures/with-temp-dir
    (fn [dir]
      (run-cli-on-two-targets dir
                              (fn [run]
                                (let [file (io/file dir "run.edn")
                                      [code output] (run "mutacio.fixtures.other" "mutacio.fixtures.target" "-r" (str file))
                                      result (edn/read-string (slurp file))
                                      targets (:targets result)]
                                  (is (= 1 code) output)
                                  (is (= '[mutacio.fixtures.other mutacio.fixtures.target] (mapv :target targets)))
                                  (is (= (:totals result) (apply merge-with + (map :totals targets))))
                                  (is (= 4 (get-in result [:totals :mutants])))
                                  (is (= code (:exit result)))
                                  (is (nat-int? (:duration-ms result)))
                                  (doseq [summary targets]
                                    (is (= '[mutacio.fixtures.other-test mutacio.fixtures.target-test] (:tests summary)))
                                    (is (contains? summary :since))
                                    (is (= (report/exit-code summary) (:exit summary)))
                                    (is (nat-int? (:duration-ms summary))))))))))

(deftest an-edn-report-path-that-is-a-folder-stops-the-run-before-it-starts
  (fixtures/with-temp-dir
    (fn [dir]
      (run-cli-on-two-targets dir
                              (fn [run]
                                (let [folder (doto (io/file dir "run.edn") .mkdirs)
                                      [code output] (run "mutacio.fixtures.target" "mutacio.fixtures.other" "-r" (str folder))]
                                  (is (= 2 code) output)
                                  (is (str/includes? output (str folder " is a folder")) output)
                                  (is (not (str/includes? output "Baseline")) output)))))))

(deftest an-edn-report-in-a-new-folder-gets-its-folder
  (fixtures/with-temp-dir
    (fn [dir]
      (run-cli-on-two-targets dir
                              (fn [run]
                                (let [file (io/file dir "artifacts" "run.edn")
                                      [code output] (run "mutacio.fixtures.target" "mutacio.fixtures.other" "-r" (str file))]
                                  (is (= 1 code) output)
                                  (is (= 2 (count (:targets (edn/read-string (slurp file))))))))))))

(deftest a-report-folder-keeps-one-file-per-target
  (fixtures/with-temp-dir
    (fn [dir]
      (run-cli-on-two-targets dir
                              (fn [run]
                                (let [folder (io/file dir "reports")
                                      [code output] (run "mutacio.fixtures.target" "mutacio.fixtures.other" "-r" (str folder))]
                                  (is (= 1 code) output)
                                  (is (= #{"mutacio.fixtures.target.edn" "mutacio.fixtures.other.edn"}
                                         (set (.list folder))))
                                  (doseq [target '[mutacio.fixtures.target mutacio.fixtures.other]
                                          :let [summary (edn/read-string (slurp (io/file folder (str target ".edn"))))]]
                                    (is (= (report/exit-code summary) (:exit summary)))
                                    (is (nat-int? (:duration-ms summary))))))))))

(deftest one-target-keeps-its-edn-report-shape
  (fixtures/with-temp-dir
    (fn [dir]
      (run-cli-on-two-targets dir
                              (fn [run]
                                (let [file (io/file dir "one.edn")
                                      [code output] (run "mutacio.fixtures.target" "-r" (str file))
                                      summary (edn/read-string (slurp file))]
                                  (is (= 0 code) output)
                                  (is (nat-int? (:lock-ms summary)))
                                  (is (nat-int? (get-in summary [:resource-locks :core-wait-ms])))
                                  (is (nat-int? (get-in summary [:resource-locks :machine-wait-ms])))
                                  (is (= 1 (get-in summary [:resource-locks :core-count])))
                                  (is (= #{:trace :trace-origin-ms :report-write-ms :report-prepare-ms :definitions :not-mutated :loaded-once :const-defs :other-forms :unreached
                                           :not-covered :note :tests-run :totals :score :covered-score :mutants :ignored
                                           :stopped :target :tests :since :exit :duration-ms :lock-ms :resource-locks :baseline-ms :test-namespace-ms
                                           :restarts :jvms :prepare-ms :load-ms :test-load-ms :plan-ms :plan-stages :baseline-reused? :baseline-stages :baseline-recording-stages :captured-functions}
                                         (set (keys summary))))
                                  (is (= 'mutacio.fixtures.target (:target summary)))
                                  (is (= '[mutacio.fixtures.other-test mutacio.fixtures.target-test] (:tests summary)))
                                  (is (nil? (:since summary)))
                                  (is (vector? (:definitions summary)))
                                  (is (vector? (:mutants summary)))
                                  (is (= 2 (get-in summary [:totals :killed])))
                                  (is (= code (:exit summary)))
                                  (is (nat-int? (:duration-ms summary)))))))))

(deftest run-cli-finds-the-targets-under-the-source-folder
  (fixtures/with-temp-dir
    (fn [dir]
      (run-cli-on-two-targets dir
                              {"src/mutacio/fixtures/other.clj" #(str/replace % "(ns mutacio.fixtures.other)"
                                                                              "(ns mutacio.fixtures.other {:mutate/skip \"draws\"})")}
                              (fn [run]
                                (let [[code output] (run "--src-dir" (str (io/file dir "src")))]
                                  (is (= 0 code) output)
                                  (is (str/starts-with? output "Skipped mutacio.fixtures.other: draws\n") output)
                                  (is (str/includes? output "of mutacio.fixtures.target in") output)
                                  (is (not (str/includes? output "of mutacio.fixtures.other in")))
                                  (is (not (str/includes? output "Totals of"))
                                      "one target gets no totals")))))))

(deftest run-cli-stops-when-the-source-folder-has-no-target
  (fixtures/with-temp-dir
    (fn [dir]
      (let [skip #(str/replace % #"\(ns (\S+)\)" "(ns $1 {:mutate/skip \"draws\"})")]
        (run-cli-on-two-targets dir
                                {"src/mutacio/fixtures/target.clj" skip
                                 "src/mutacio/fixtures/other.clj" skip}
                                (fn [run]
                                  (let [src (io/file dir "src")
                                        [code output] (run "--src-dir" (str src))]
                                    (is (= 2 code))
                                    (is (str/ends-with? output (str "No target namespace under " src " but those with :mutate/skip. Name one,"
                                                                    " or use --src-dir.\n"))
                                        output))
                                  (let [empty-dir (io/file dir "empty")]
                                    (.mkdirs empty-dir)
                                    (let [[code output] (run "--src-dir" (str empty-dir))]
                                      (is (= 2 code))
                                      (is (= (str "No target namespace under " empty-dir ". Name one, or use --src-dir.\n") output))))))))))

(deftest mutate-stops-at-a-target-that-stops-early
  (fixtures/with-temp-dir
    (fn [dir]
      (let [ran (atom [])
            totals (fn [mutants killed survived]
                     {:mutants mutants
                      :killed killed
                      :survived survived
                      :no-coverage 0
                      :unviable 0
                      :timeout 0})
            summaries {'a {:totals (totals 2 1 1)}
                       'b {:totals (totals 1 0 0)
                           :stopped "stuck"}
                       'c {:totals (totals 1 1 0)}}]
        (spit (io/file dir "x.clj") "(ns x)")
        (with-redefs [mutate/source-file (constantly (io/file dir "x.clj"))
                      mutate/load-namespaces (fn [_ _])
                      mutate/mutate-source (fn [target & _]
                                             (swap! ran conj target)
                                             (summaries target))]
          (let [output (with-out-str
                         (is (= 2 (mutate/mutate '[a b c] [] {}))))]
            (is (= '[a b] @ran)
                "c does not run")
            (reset! ran [])
            (is (= 1 (mutate/mutate '[a c] [] {}))
                "the survivor of a gives 1, though c comes last with 0")
            (is (str/ends-with? output "  b: 1 mutants: 0 killed, 0 survived, 0 no coverage, 0 unviable, 0 timed out. Stopped early.\n3 mutants: 1 killed, 1 survived, 0 no coverage, 0 unviable, 0 timed out.\n")
                output)))))))

(deftest jvm-options-leave-out-debuggers
  (is (= ["-Dapp.env=test" "-Xmx1g" "-javaagent:agent.jar" "-Dnote=-agentlib:jdwp"
          "-agentpath:/opt/profiler/libprofiler.so=port=5005"]
         (mutate/jvm-options ["-Dapp.env=test" "-agentlib:jdwp=transport=dt_socket,server=y,address=5005" "-Xmx1g"
                              "-Xrunjdwp:transport=dt_socket" "-Xdebug" "-javaagent:agent.jar" "-Dnote=-agentlib:jdwp"
                              "-Dcom.sun.management.jmxremote.port=9010" "-Dcom.sun.management.jmxremote.rmi.port=9011"
                              "-Dcom.sun.management.jmxremote" "-Dcom.sun.management.config.file=management.properties"
                              "-agentpath:/jdk/lib/libjdwp.so=transport=dt_socket,address=5005"
                              "-agentpath:/opt/profiler/libprofiler.so=port=5005"]))))

(deftest jvm-options-leave-out-the-runner-properties
  (is (= ["-Dapp.env=test" "-Dmutacio-other=1" "-Xmx1g"]
         (mutate/jvm-options ["-Dapp.env=test" "-Dmutacio.child=true" "-Dmutacio.tests-selected=true"
                              "-Dmutacio.baseline-targets=[a b]" "-Dmutacio.baseline-command=command-id" "-Dmutacio-other=1" "-Xmx1g"]))))

(deftest absolute-classpath-works-from-any-folder
  (let [sep File/pathSeparator
        root (.getAbsolutePath (io/file "/lib.jar"))]
    (is (= (str/join sep [(.getAbsolutePath (io/file "src")) root (.getAbsolutePath (io/file "."))])
           (mutate/absolute-classpath (str "src" sep root sep))))
    (is (= (str/join sep [(.getAbsolutePath (io/file ".")) root])
           (mutate/absolute-classpath (str sep root)))
        "an empty entry is the current folder, as java reads it")
    (is (= (.getAbsolutePath (io/file " ")) (mutate/absolute-classpath " "))
        "a folder named by spaces stays")))

(deftest without-option-variables-leaves-the-options-to-the-command
  (let [builder (ProcessBuilder. ["java"])
        environment (.environment builder)]
    (doseq [name ["JAVA_TOOL_OPTIONS" "JDK_JAVA_OPTIONS" "_JAVA_OPTIONS" "JAVA_HOME"]]
      (.put environment name "-Dx=1"))
    (is (= {"JAVA_HOME" "-Dx=1"}
           (-> builder
               mutate/without-option-variables
               .environment
               (select-keys ["JAVA_TOOL_OPTIONS" "JDK_JAVA_OPTIONS" "_JAVA_OPTIONS" "JAVA_HOME"]))))))

(deftest this-jvm-starts-a-jvm-like-this-one
  (let [{:keys [java jvm-options classpath dir]} (mutate/this-jvm)]
    (is (.canExecute (io/file java)) java)
    (is (= (-> (java.lang.management.ManagementFactory/getRuntimeMXBean) .getInputArguments vec mutate/jvm-options)
           jvm-options))
    (is (= (mutate/absolute-classpath (System/getProperty "java.class.path")) classpath))
    (is (= "." dir))))

(deftest child-args-pass-the-options-of-the-run
  (is (= ["app.core" "-t" "app.core-test" "-r" "/r/app.core.edn"]
         (mutate/child-args 'app.core '[app.core-test] {} "/r/app.core.edn")))
  (is (= ["app.core" "-t" "app.core-test" "-t" "app.other-test" "-d" "f" "-d" "g" "-s" "main" "--timeout" "500"
          "-r" "/r/app.core.edn" "-a" "--fresh" "--iterate"]
         (mutate/child-args 'app.core '[app.core-test app.other-test]
                            {:defs ["f" "g"]
                             :since "main"
                             :timeout 500
                             :html "/p/app.core.html"
                             :all-tests true
                             :fresh true
                             :iterate true
                             :report "ignored.edn"
                             :cache-dir "ignored"}
                            "/r/app.core.edn"))))

(defn- totals-of [mutants killed survived]
  {:mutants mutants
   :killed killed
   :survived survived
   :no-coverage 0
   :unviable 0
   :timeout 0})

(defn- with-children
  "Call `f` while each child JVM prints `TARGET ran`, writes `(summaries TARGET)` as its EDN report, and exits with its exit code.

  A summary that is a string is written as it is, and exits 0. A target with no summary writes no report and exits 3.
  `exits` gives another exit code to a target. `f` gets an atom of the arguments of each child."
  ([summaries f] (with-children summaries {} f))
  ([summaries exits f]
   (let [ran (atom [])]
     (with-redefs [mutate/run-child (fn [_ args _]
                                      (swap! ran conj args)
                                      ; a broken restart loop must fail before it leaves a test thread running
                                      (when (< 20 (count @ran))
                                        (throw (ex-info "Too many child JVM starts in one test." {})))
                                      (println (str (first args) " ran"))
                                      (let [target (symbol (first args))
                                            report (second (drop-while #(not= "-r" %) args))
                                            summary (summaries target)]
                                        (when summary
                                          (spit report (if (string? summary)
                                                         summary
                                                         (pr-str (assoc summary :page-context
                                                                        {:target target
                                                                         :source (str "(ns " target ")")
                                                                         :test-names []})))))
                                        {:exit (get exits target (cond
                                                                   (map? summary) (report/exit-code summary)
                                                                   summary 0
                                                                   :else 3))
                                         :ended? false}))]
       (f ran)))))

(deftest a-child-file-check-failure-stops-later-targets-and-writes-reports
  (fixtures/with-temp-dir
    (fn [root]
      (let [path (str (io/file root "run.edn"))
            pages (str (io/file root "pages"))
            stopped "the file check failed after mutant one"
            summary {:totals (totals-of 0 0 0)
                     :mutants []
                     :unreached [{:def "f"
                                  :mutants 1}]
                     :stopped stopped
                     :stop-reason :file-check-failed
                     :stuck-mutant "one"}]
        (with-children {'a summary
                        'b {:totals (totals-of 1 1 0)}}
          (fn [ran]
            (let [out (with-out-str
                        (is (= 2 (mutate/mutate-in-children {} '[a b] [] {:cache-dir (str (io/file root "cache"))
                                                                          :report path
                                                                          :html pages}))))
                  report (edn/read-string (slurp path))]
              (is (= '[a] (mapv (comp symbol first) @ran)))
              (is (= 2 (:exit report)))
              (is (= '[a] (mapv :target (:targets report))))
              (is (= :file-check-failed (-> report :targets first :stop-reason)))
              (is (= stopped (-> report :targets first :stopped)))
              (is (str/includes? out (str "Stopped early: " stopped)))
              (is (not (str/includes? out "Going on in a new JVM")))
              (is (str/includes? (slurp (io/file pages "a.html")) (str "The run stopped early: " stopped)))
              (is (not (.exists (io/file pages "b.html")))))))))))

(deftest mutate-in-children-goes-on-after-a-stop-but-not-after-a-file-change
  (fixtures/with-temp-dir
    (fn [dir]
      (with-children {'a {:totals (totals-of 2 1 1)}
                      'b {:totals (totals-of 1 0 0)
                          :stopped "stuck"
                          :stop-reason :restore-error}
                      'd {:totals (totals-of 1 1 0)
                          :stopped "changed files"
                          :stop-reason :files-changed}
                      'e "{:totals"
                      'f {:totals (totals-of 1 1 0)}}
        (fn [ran]
          (let [output (with-out-str
                         (is (= 2 (mutate/mutate-in-children {} '[a b c e d f] '[a-test] {:cache-dir (str (io/file dir "cache"))}))))]
            (is (= '[a b c e d] (map (comp symbol first) @ran))
                "f does not run after the file change of d")
            (is (= (str "a ran\n"
                        "\n2 mutants: 1 killed, 1 survived, 0 no coverage, 0 unviable, 0 timed out.\n"
                        "Score n/a, covered score n/a.\n"
                        "b ran\n\n1 mutants: 0 killed, 0 survived, 0 no coverage, 0 unviable, 0 timed out.\n"
                        "Score n/a, covered score n/a.\n\nStopped early: stuck\n"
                        "c ran\nThe run of c stopped: its JVM ended with exit code 3 and wrote no report.\n"
                        "\n0 mutants: 0 killed, 0 survived, 0 no coverage, 0 unviable, 0 timed out.\n"
                        "Score n/a, covered score n/a.\n"
                        "\nStopped early: its JVM ended with exit code 3 and wrote no report\n"
                        "e ran\nThe run of e stopped: its JVM ended with exit code 0 and wrote no report.\n"
                        "\n0 mutants: 0 killed, 0 survived, 0 no coverage, 0 unviable, 0 timed out.\n"
                        "Score n/a, covered score n/a.\n"
                        "\nStopped early: its JVM ended with exit code 0 and wrote no report\n"
                        "d ran\n\n1 mutants: 1 killed, 0 survived, 0 no coverage, 0 unviable, 0 timed out.\n"
                        "Score n/a, covered score n/a.\n\nStopped early: changed files\n"
                        "\nTotals of 5 targets:\n"
                        "  a: 2 mutants: 1 killed, 1 survived, 0 no coverage, 0 unviable, 0 timed out.\n"
                        "  b: 1 mutants: 0 killed, 0 survived, 0 no coverage, 0 unviable, 0 timed out. Stopped early.\n"
                        "  c: 0 mutants: 0 killed, 0 survived, 0 no coverage, 0 unviable, 0 timed out. Stopped early.\n"
                        "  e: 0 mutants: 0 killed, 0 survived, 0 no coverage, 0 unviable, 0 timed out. Stopped early.\n"
                        "  d: 1 mutants: 1 killed, 0 survived, 0 no coverage, 0 unviable, 0 timed out. Stopped early.\n"
                        "4 mutants: 2 killed, 1 survived, 0 no coverage, 0 unviable, 0 timed out.\n")
                   output))
            (doseq [args @ran
                    :let [report (io/file (second (drop-while #(not= "-r" %) args)))]]
              (is (.isAbsolute report))
              (is (= "reports" (.getName (.getParentFile report)))))))))))

(deftest mutate-in-children-does-not-read-a-report-of-an-earlier-run
  (fixtures/with-temp-dir
    (fn [dir]
      (let [report (io/file dir "a.edn")
            page (str (io/file dir "page.html"))]
        (spit report (pr-str {:totals (totals-of 1 1 0)}))
        (with-children {}
          (fn [_]
            (let [output (with-out-str
                           (is (= 2 (mutate/mutate-in-children {} '[a] '[a-test] {:cache-dir (str (io/file dir "cache"))
                                                                                  :report (str report)
                                                                                  :html page}))))]
              (is (str/includes? output "The run of a stopped: its JVM ended with exit code 3 and wrote no report.")
                  output)
              (is (str/includes? (slurp (io/file dir "page.html")) "its JVM ended with exit code 3"))
              (let [summary (edn/read-string (slurp report))]
                (is (= 2 (:exit summary)))
                (is (nat-int? (:duration-ms summary)))
                (is (= "its JVM ended with exit code 3 and wrote no report" (:stopped summary)))))))))))

(deftest mutate-in-children-stops-a-child-whose-exit-code-does-not-match-its-report
  (fixtures/with-temp-dir
    (fn [dir]
      (with-children {'a {:totals (totals-of 1 1 0)}}
        {'a 2}
        (fn [_]
          (let [output (with-out-str
                         (is (= 2 (mutate/mutate-in-children {} '[a] '[a-test] {:cache-dir (str (io/file dir "cache"))}))))]
            (is (= (str "a ran\nThe run of a stopped: its JVM ended with exit code 2 after it wrote its report.\n"
                        "\n1 mutants: 1 killed, 0 survived, 0 no coverage, 0 unviable, 0 timed out.\n"
                        "Score n/a, covered score n/a.\n"
                        "\nStopped early: its JVM ended with exit code 2 after it wrote its report\n") output))))))))

(deftest mutate-in-children-stops-when-it-cannot-delete-an-earlier-report
  (fixtures/with-temp-dir
    (fn [dir]
      (let [report (io/file dir "cache/reports/a.edn")]
        (fixtures/write! report "kept.txt" "")
        (with-children {'a {:totals (totals-of 1 1 0)}}
          (fn [ran]
            (is (= (str "Could not delete the report of an earlier run, " report ".")
                   (try
                     (mutate/mutate-in-children {} '[a] '[a-test] {:cache-dir (str (io/file dir "cache"))})
                     nil
                     (catch Exception e
                       (ex-message e)))))
            (is (empty? @ran))))))))

(deftest mutate-in-children-keeps-the-reports-in-the-cache-folder
  (fixtures/with-temp-dir
    (fn [dir]
      (with-children {'a {:totals (totals-of 1 1 0)}}
        (fn [ran]
          (with-out-str (mutate/mutate-in-children {} '[a] '[a-test] {:cache-dir (str (io/file dir "cache"))}))
          (is (= ["-r" (str (io/file dir "cache" "reports" "a.edn"))] (take-last 2 (first @ran))))
          (is (.isFile (io/file dir "cache" "reports" "a.edn"))
              "the report that the child names is there after the run"))))))

(deftest mutate-in-children-gives-the-exit-code-of-the-worst-target
  (fixtures/with-temp-dir
    (fn [dir]
      (with-children {'a {:totals (totals-of 2 1 1)}
                      'b {:totals (totals-of 1 1 0)}}
        (fn [_]
          (with-out-str
            (is (= 1 (mutate/mutate-in-children {} '[a b] '[a-test] {:cache-dir (str (io/file dir "cache"))})))
            (is (= 0 (mutate/mutate-in-children {} '[b] '[a-test] {:cache-dir (str (io/file dir "cache"))})))))))))

(deftest mutate-in-children-writes-the-reports-it-is-asked-for
  (fixtures/with-temp-dir
    (fn [dir]
      (with-children {'a {:totals (totals-of 1 1 0)}
                      'b {:totals (totals-of 1 1 0)}}
        (fn [ran]
          (let [output (with-out-str
                         (mutate/mutate-in-children {} '[a] '[a-test] {:cache-dir (str (io/file dir "cache"))
                                                                       :report (str (io/file dir "one.edn"))
                                                                       :html (str (io/file dir "one.html"))}))]
            (with-out-str
              (mutate/mutate-in-children {} '[a b] '[a-test] {:cache-dir (str (io/file dir "cache"))
                                                              :report (str (io/file dir "reports"))
                                                              :html (str (io/file dir "pages"))}))
            (doseq [args @ran]
              (is (not-any? #{"--html"} args))
              (is (str/includes? (last args) "/reports/")))
            (is (str/includes? output "Report written to"))
            (is (str/includes? output "HTML report written to"))
            (is (not (str/includes? output "Totals of")))
            (doseq [file ["one.html" "pages/a.html" "pages/b.html"]]
              (is (.isFile (io/file dir file)) file))
            (doseq [file ["one.edn" "reports/a.edn" "reports/b.edn"]]
              (is (.isFile (io/file dir file)) file))))))))

(deftest mutate-in-children-goes-on-after-a-jvm-that-crashes
  (fixtures/with-temp-dir
    (fn [dir]
      (let [jvm (assoc (mutate/this-jvm) :jvm-options ["-Xmx1k"])
            output (with-out-str
                     (is (= 2 (mutate/mutate-in-children jvm '[a b] '[a-test] {:cache-dir (str (io/file dir "cache"))}))))]
        (is (str/starts-with? output "Error occurred during initialization of VM")
            "the parent copies what the child writes, from its first character")
        (is (str/includes? output "The run of a stopped: its JVM ended with exit code 1 and wrote no report.") output)
        (is (str/includes? output "The run of b stopped: its JVM ended with exit code 1 and wrote no report.") output)))))

(deftest mutate-in-children-copies-the-error-stream-of-the-child
  (fixtures/with-temp-dir
    (fn [dir]
      (let [output (with-out-str
                     (mutate/mutate-in-children (assoc (mutate/this-jvm) :jvm-options ["-version"]) '[a] '[a-test] {:cache-dir (str (io/file dir "cache"))}))]
        (is (re-find #"(?m)^\S+ version \"" output)
            output)))))

(defn- fake-child-jvm
  "Return a JVM like this one whose `mutacio.main`, written under `dir`, writes a report of one killed mutant and prints `wrote`.

  By the target name, it waits 1.5 s first (`slow`), waits 4 s after (`stays`), leaves a process that holds its output for
  up to 30 s until `release.txt` is in its folder and then prints `late` (`holds`), or prints words with accents to the output and the error, through Java and through Clojure (`accent`)."
  [dir]
  (fixtures/write! dir "mutacio/main.clj"
                   (str "(ns mutacio.main)\n"
                        "(defn -main [target & args]\n"
                        "  (when (= \"slow\" target) (Thread/sleep 1500))\n"
                        "  (when (= \"holds\" target) (.start (.inheritIO (ProcessBuilder. [\"sh\" \"-c\" \"for i in $(seq 300); do [ -f release.txt ] && break; sleep 0.1; done; echo late\"]))))\n"
                        "  (when (= \"accent\" target) (.println System/out \"caf\\u00e9\") (println \"na\\u00efve\") (.println System/err \"r\\u00e9sum\\u00e9\") (binding [*out* *err*] (println \"fa\\u00e7ade\")))\n"
                        "  (spit (second (drop-while #(not= \"-r\" %) args)) (pr-str {:totals " (pr-str (totals-of 1 1 0)) "}))\n"
                        "  (println \"wrote\")\n"
                        "  (when (= \"stays\" target) (Thread/sleep 4000)))\n"))
  (let [parent (mutate/this-jvm)]
    (assoc parent :classpath (str dir File/pathSeparator (:classpath parent)))))

(deftest mutate-in-children-ends-a-child-that-runs-on-after-its-report
  (fixtures/with-temp-dir
    (fn [dir]
      (let [output (with-redefs [mutate/exit-wait-ms 500]
                     (with-out-str
                       (is (= 2 (mutate/mutate-in-children (fake-child-jvm dir) '[slow stays] '[a-test] {:cache-dir (str (io/file dir "cache"))})))))]
        (is (= (str "wrote\n"
                    "\n1 mutants: 1 killed, 0 survived, 0 no coverage, 0 unviable, 0 timed out.\n"
                    "Score n/a, covered score n/a.\n"
                    "wrote\nThe run of stays stopped: its JVM still ran 0.5 s after it wrote its report, so the run ended it.\n"
                    "\n1 mutants: 1 killed, 0 survived, 0 no coverage, 0 unviable, 0 timed out.\n"
                    "Score n/a, covered score n/a.\n"
                    "\nStopped early: its JVM still ran 0.5 s after it wrote its report, so the run ended it\n"
                    "\nTotals of 2 targets:\n"
                    "  slow: 1 mutants: 1 killed, 0 survived, 0 no coverage, 0 unviable, 0 timed out.\n"
                    "  stays: 1 mutants: 1 killed, 0 survived, 0 no coverage, 0 unviable, 0 timed out. Stopped early.\n"
                    "2 mutants: 2 killed, 0 survived, 0 no coverage, 0 unviable, 0 timed out.\n")
               output)
            "the wait starts at the report, so a slow child is not ended, and one that would end after 4 s by itself is")))))

(deftest copy-output-ends-when-the-output-closes-while-it-reads
  (let [closed #(throw (IOException. "Stream closed"))
        process (proxy [Process] []
                  (getInputStream []
                    (proxy [java.io.InputStream] []
                      (read
                        ([] (closed))
                        ([_ _ _] (closed))))))]
    (is (nil? (mutate/copy-output process (atom true)))
        "as when the run ends a child that still prints")))

(deftest mutate-in-children-goes-on-when-a-process-holds-the-output
  (fixtures/with-temp-dir
    (fn [dir]
      (let [output (StringWriter.)
            copied (promise)
            copy-output mutate/copy-output
            jvm (assoc (fake-child-jvm dir) :dir (str dir))]
        (with-redefs [mutate/exit-wait-ms 500
                      mutate/copy-output (fn [& args]
                                           (try
                                             (apply copy-output args)
                                             (finally
                                               (deliver copied true))))]
          (binding [*out* output]
            (is (= 0 (mutate/mutate-in-children jvm '[holds] '[a-test] {:cache-dir (str (io/file dir "cache"))}))
                "the run goes on while the process still waits to print"))
          (spit (io/file dir "release.txt") "")
          (is (deref copied 30000 false)
              "the copy ends once the process ends")
          (is (= (str "wrote\nA process that the child JVM started still holds its output, so the run goes on without the"
                      " rest of it.\n"
                      "\n1 mutants: 1 killed, 0 survived, 0 no coverage, 0 unviable, 0 timed out.\n"
                      "Score n/a, covered score n/a.\n")
                 (str output))
              "what the process prints after the run went on does not come through"))))))

(deftest mutate-in-children-reads-the-output-in-the-encoding-the-child-writes
  (fixtures/with-temp-dir
    (fn [dir]
      (let [jvm (update (fake-child-jvm dir) :jvm-options conj "-Dfile.encoding=ISO-8859-1" "-Dstdout.encoding=ISO-8859-1"
                        "-Dstderr.encoding=ISO-8859-1")]
        (is (= #{"caf\u00e9" "na\u00efve" "r\u00e9sum\u00e9" "fa\u00e7ade" "wrote" ""
                 "1 mutants: 1 killed, 0 survived, 0 no coverage, 0 unviable, 0 timed out."
                 "Score n/a, covered score n/a."}
               (set (str/split-lines (with-out-str (mutate/mutate-in-children jvm '[accent] '[a-test] {:cache-dir (str (io/file dir "cache"))})))))
            "the output and the error, from Java and from Clojure, in any order")))))

(deftest mutate-in-children-stops-when-no-jvm-starts
  (fixtures/with-temp-dir
    (fn [dir]
      (let [java (str (io/file dir "no-java"))]
        (is (= (str "Could not start a JVM with " java ": ")
               (try
                 (with-out-str (mutate/mutate-in-children (assoc (mutate/this-jvm) :java java) '[a] '[a-test] {:cache-dir (str (io/file dir "cache"))}))
                 nil
                 (catch Exception e
                   (is (:mutacio.error/setup (ex-data e)))
                   (subs (ex-message e) 0 (count (str "Could not start a JVM with " java ": ")))))))))))

(deftest run-cli-runs-each-target-in-a-jvm-of-its-own
  (fixtures/with-temp-dir
    (fn [dir]
      (run-cli-on-two-targets dir
                              {"test/mutacio/fixtures/other_test.clj"
                               #(str % "\n(deftest gets-the-jvm-options (is (= \"42\" (System/getProperty \"mutacio.fixtures.answer\"))))\n")}
                              (fn [run]
                                (let [parent (mutate/this-jvm)]
                                  (with-redefs [mutate/this-jvm (constantly
                                                                 (assoc parent
                                                                        :jvm-options (conj (:jvm-options parent) "-Dmutacio.fixtures.answer=42")
                                                                        :classpath (str/join File/pathSeparator
                                                                                             [(io/file dir "src") (io/file dir "test") (:classpath parent)])
                                                                        :dir (str dir)))]
                                    (let [reports (io/file dir "reports")
                                          [code output] (run "mutacio.fixtures.target" "mutacio.fixtures.other" "--jvm-per-target"
                                                             "-r" (str reports))]
                                      (is (= 1 code) output)
                                      (is (< (str/index-of output "of mutacio.fixtures.target in")
                                             (str/index-of output "of mutacio.fixtures.other in"))
                                          "in the order given")
                                      (is (str/ends-with? output (str "\nTotals of 2 targets:\n"
                                                                      "  mutacio.fixtures.target: 2 mutants: 2 killed, 0 survived, 0 no coverage, 0 unviable, 0 timed out.\n"
                                                                      "  mutacio.fixtures.other: 2 mutants: 1 killed, 1 survived, 0 no coverage, 0 unviable, 0 timed out.\n"
                                                                      "4 mutants: 3 killed, 1 survived, 0 no coverage, 0 unviable, 0 timed out.\n"))
                                          output)
                                      (is (.isDirectory (io/file dir "cache"))
                                          "each child uses the requested cache folder")
                                      (doseq [file ["reports/mutacio.fixtures.target.edn" "reports/mutacio.fixtures.other.edn"]]
                                        (is (.isFile (io/file dir file)) file))))))))))

(deftest child-jvms-write-one-edn-file
  (fixtures/with-temp-dir
    (fn [dir]
      (run-cli-on-two-targets dir
                              (fn [run]
                                (let [parent (mutate/this-jvm)
                                      file (io/file dir "run.edn")]
                                  (with-redefs [mutate/this-jvm (constantly
                                                                 (assoc parent
                                                                        :classpath (str/join File/pathSeparator
                                                                                             [(io/file dir "src") (io/file dir "test") (:classpath parent)])
                                                                        :dir (str dir)))]
                                    (let [[code output] (run "mutacio.fixtures.other" "mutacio.fixtures.target"
                                                             "--jvm-per-target" "-r" (str file))
                                          result (edn/read-string (slurp file))
                                          targets (:targets result)]
                                      (is (= 1 code) output)
                                      (is (= '[mutacio.fixtures.other mutacio.fixtures.target] (mapv :target targets)))
                                      (is (= (:totals result) (apply merge-with + (map :totals targets))))
                                      (is (= 4 (get-in result [:totals :mutants])))
                                      (is (= code (:exit result)))
                                      (is (nat-int? (:duration-ms result)))
                                      (doseq [[summary reused?] (map vector targets [false true])]
                                        (is (= '[mutacio.fixtures.other-test mutacio.fixtures.target-test] (:tests summary)))
                                        (is (= (report/exit-code summary) (:exit summary)))
                                        (is (nat-int? (:duration-ms summary)))
                                        (is (= [{:ms (:duration-ms summary)
                                                 :baseline-ms (:baseline-ms summary)
                                                 :baseline-reused? reused?
                                                 :start :jvm-per-target}] (:jvms summary))))))))))))

(deftest a-child-with-no-report-is-in-the-combined-file
  (fixtures/with-temp-dir
    (fn [dir]
      (with-children {'a {:totals (totals-of 1 1 0)}}
        (fn [_]
          (let [file (io/file dir "run.edn")]
            (with-out-str
              (is (= 2 (mutate/mutate-in-children {} '[a b] '[a-test] {:cache-dir (str (io/file dir "cache"))
                                                                       :report (str file)}))))
            (let [result (edn/read-string (slurp file))
                  stopped (get-in result [:targets 1])]
              (is (= '[a b] (mapv :target (:targets result))))
              (is (= 2 (:exit result)))
              (is (= 2 (:exit stopped)))
              (is (nat-int? (:duration-ms stopped)))
              (is (= "its JVM ended with exit code 3 and wrote no report" (:stopped stopped))))))))))

(deftest run-cli-applies-and-restores-with-exit-0
  (fixtures/with-temp-dir
    (fn [dir]
      (run-cli-on-labels dir
                         (fn [run]
                           (let [[code output] (run "mutacio.fixtures.target" "--apply" "3:18:if")]
                             (is (= 0 code) output)
                             (is (str/starts-with? output "Applied 3:18  if -> if-not  in label")))
                           (is (str/includes? (slurp (io/file dir "target.clj")) "(if-not (positive? x)"))
                           (let [[code output] (run "--restore")]
                             (is (= 0 code) output))
                           (is (= (fixtures/target-of "labels") (slurp (io/file dir "target.clj")))))))))

(defn- run-cached
  "Run `source`, by default the fixture target, with a cache in `file` under a key made from `source` and `tests`.

  Return [summary output]."
  ([file tests] (run-cached file tests {}))
  ([file tests options] (run-cached fixtures/target-source file tests options))
  ([source file tests options]
   (let [summary (atom nil)
         output (with-out-str
                  (reset! summary
                          (mutate/mutate-source 'mutacio.fixtures.target "target.clj" source
                                                ['mutacio.fixtures.target-test]
                                                (merge {:cache {:file file
                                                                :make-key #(cache/run-key
                                                                            {:sources (cache/text-hash (str source tests))
                                                                             :runner "runner"})}}
                                                       options))))]
     [@summary output])))

(defn- without-times [summary]
  (-> summary
      (dissoc :trace :trace-origin-ms :duration-ms :lock-ms :jvms :baseline-ms :baseline-reused? :test-namespace-ms :plan-ms :plan-stages :prepare-ms :load-ms :test-load-ms :baseline-stages :baseline-recording-stages :captured-functions)
      (update :mutants (partial mapv #(dissoc % :ms)))))

(deftest a-partial-pass-with-a-failed-restore-is-not-cached
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-namespaces "more-stages"
        '[mutacio.fixtures.target mutacio.fixtures.setup-test mutacio.fixtures.checks-test mutacio.fixtures.target-test]
        (fn []
          (reset! @(resolve 'mutacio.fixtures.target/settings) {:kill-at :c})
          (let [target 'mutacio.fixtures.target
                source (fixtures/target-of "more-stages")
                tests '[mutacio.fixtures.setup-test mutacio.fixtures.checks-test mutacio.fixtures.target-test]
                baseline (-> (run/baseline {target ["width"]} tests 1000)
                             (assoc-in [:covered :test-ms]
                                       (zipmap '[mutacio.fixtures.checks-test/a mutacio.fixtures.checks-test/b
                                                 mutacio.fixtures.checks-test/c mutacio.fixtures.checks-test/d
                                                 mutacio.fixtures.checks-test/e mutacio.fixtures.target-test/own]
                                               [10 10 10 10 10 500])))
                file (io/file dir "target.edn")
                report-file (io/file dir "report.edn")
                options {:defs ["width"]
                         :timeout 1000
                         :baseline-result baseline
                         :report (str report-file)
                         :cache {:file file
                                 :make-key #(cache/run-key {:sources "same sources"
                                                            :test-nss tests
                                                            :runner "runner"})}}
                run #(binding [*out* (StringWriter.)]
                       (mutate/mutate-source target "target.clj" source tests options))
                mutant (->> (forms/scope source options) :selected cache/with-ids (filter #(= :number (:swap %))) first)
                restores (atom 0)
                load-text run/load-text
                stage run/run-mutant-stage*]
            (with-redefs [run/stage-budgets-ms [10 20 30 40]]
              (let [first-run (with-redefs [run/run-mutant-stage* #(assoc (stage %1 %2) :ms 7)
                                            run/load-text (fn [target text options]
                                                            (when (and (str/includes? text "80")
                                                                       (= 81 ((resolve 'mutacio.fixtures.target/width)))
                                                                       (= 2 (swap! restores inc)))
                                                              (throw (ex-info "restore failed" {})))
                                                            (load-text target text options))]
                                (run))]
                (is (= :restore-error (:stop-reason first-run)))
                (is (= 14 (:unfinished-ms first-run))
                    "the two stages it ran")
                (is (= (:unfinished-ms first-run)
                       (:unfinished-ms (edn/read-string (slurp report-file)))))
                (is (= "restore failed" (:restore-error first-run)
                       (:restore-error (edn/read-string (slurp report-file)))))
                (is (not-any? #(= (:id mutant) (:id %)) (:mutants first-run)))
                (is (zero? (get-in first-run [:totals :survived])))
                (is (not (contains? (:results (edn/read-string (slurp file))) (:id mutant))))
                (is (not-any? #(and (map? %) (contains? % :unfinished-ms))
                              (tree-seq coll? seq (edn/read-string (slurp file)))))
                (load-text target "(defn width [] 80)")
                (reset! @(resolve 'mutacio.fixtures.target/events) [])
                (let [second-run (run)
                      killed (->> second-run :mutants (filter #(= (:id mutant) (:id %))) first)]
                  (is (= :killed (:outcome killed)))
                  (is (= "mutacio.fixtures.checks-test/c" (:killed-by killed)))
                  (is (some #{[:c 81]} @@(resolve 'mutacio.fixtures.target/events)))
                  (is (= :failed (get-in (edn/read-string (slurp file)) [:results (:id mutant) :outcome])))
                  (is (nil? (:stop-reason second-run)))
                  (is (not (contains? second-run :unfinished-ms)))
                  (is (not (contains? (edn/read-string (slurp report-file)) :unfinished-ms))))
                (with-redefs [run/run-all (constantly {:results []
                                                       :unfinished-ms 0})]
                  (is (not (contains? (run) :unfinished-ms)))
                  (is (not (contains? (edn/read-string (slurp report-file)) :unfinished-ms))))))))))))

(defn- without-progress [summary]
  (-> (without-times summary)
      (dissoc :progress)
      (update :mutants (partial mapv #(dissoc % :since-last-run)))))

(deftest run-caches-the-kill-and-limit-found-by-the-second-run
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-project "retry-timeout"
        (fn []
          (reset! @(ns-resolve 'mutacio.fixtures.target-test 'settings) {:slow-runs #{2}
                                                                         :check? true})
          (let [file (io/file dir "target.edn")
                source (fixtures/target-of "retry-timeout")
                tests (fixtures/tests-of "retry-timeout")
                [summary output] (run-cached source file tests {})
                [mutant] (:mutants summary)
                runs @@(ns-resolve 'mutacio.fixtures.target-test 'runs)
                [cached cached-output] (run-cached source file tests {})]
            (is (every? #(= :killed (:outcome %)) (:mutants summary)))
            (is (true? (:retried? mutant)))
            (is (<= 6000 (:timeout-ms mutant)))
            (is (= "mutacio.fixtures.target-test/checks-width" (:killed-by mutant)))
            (is (str/includes? output "Ran again after the default timeout:"))
            (is (str/includes? cached-output "All 2 mutants come from the last run, so no test runs."))
            (is (= runs @@(ns-resolve 'mutacio.fixtures.target-test 'runs)))
            (is (= (without-times summary) (without-progress cached)))))))))

(def ^:private counted-tests (fixtures/tests-of "counted-test"))

(deftest run-caches-outcomes-and-next-run-reuses-them-without-tests
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-project "counted-test"
        (fn []
          (let [file (io/file dir "cache" "target.edn")
                runs @(ns-resolve 'mutacio.fixtures.target-test 'runs)
                [first-run] (run-cached file counted-tests)
                runs-after-first @runs
                [second-run output] (run-cached file counted-tests)]
            (is (= 8 (count (:results (edn/read-string (slurp file))))))
            (is (every? :id (:mutants first-run)))
            (is (= "positive?/2:32/>->>=" (->> first-run :mutants (filter #(= :survived (:outcome %))) first :id)))
            (is (str/starts-with? output "All 8 mutants come from the last run, so no test runs.\n"))
            (is (not (str/includes? output ", timeout "))
                "no baseline, so no timeout")
            (is (= runs-after-first @runs)
                "no test runs, baseline included")
            (is (= (without-times first-run) (without-progress second-run))
                "same report as run that ran every mutant")
            (is (= {:closed []
                    :new 0
                    :still-open 4
                    :not-run-before 0}
                   (:progress second-run)))))))))

(deftest run-goes-on-from-mutants-earlier-run-finished
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-target fixtures/target-tests
        (fn []
          (let [file (io/file dir "target.edn")
                _ (run-cached file fixtures/target-tests {:defs ["positive?"]})
                [summary output] (run-cached file fixtures/target-tests {})]
            (is (str/includes? output "Reused the last run's outcome for 3 of 8 mutants; running the rest."))
            (is (= {:mutants 8
                    :killed 4
                    :survived 1
                    :no-coverage 3
                    :unviable 0
                    :timeout 0}
                   (:totals summary))
                "same counts as run of every mutant")
            (is (= ["positive?" "label" "unused"] (->> summary :mutants (map :def) distinct))
                "mutants keep source order")))))))

(def ^:private looping-source (fixtures/target-of "loop-until-done"))

(def ^:private looping-tests (fixtures/tests-of "loop-until-done"))

(deftest run-reuses-a-stuck-timeout-and-runs-the-rest-next-time
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-project "loop-until-done"
        (fn []
          (let [release @(ns-resolve 'mutacio.fixtures.target-test 'release)
                file (io/file dir "target.edn")
                run (fn [] (run-cached looping-source file looping-tests {:timeout 300}))]
            (try
              (let [[first-run first-output] (run)
                    _ (reset! release true)
                    [second-run second-output] (run)]
                (is (= 2 (report/exit-code first-run)))
                (is (= :stuck (:stop-reason first-run)))
                (is (= [["done?/2:16/body->nil" :timeout true]]
                       (map (juxt :id :outcome :stuck?) (:mutants first-run))))
                (is (str/includes? first-output "An endless loop in a mutant is expected and counts as caught."))
                (is (str/includes? first-output "the next run runs the rest."))
                (is (str/includes? second-output "Reused the last run's outcome for 1 of 2 mutants"))
                (is (= [["done?/2:16/body->nil" :timeout true] ["done?/2:16/true->false" :survived nil]]
                       (map (juxt :id :outcome :stuck?) (:mutants second-run))))
                (is (nil? (:stopped second-run)))
                (is (= 1 (report/exit-code second-run))))
              (finally (reset! release true)))))))))

(defn- with-last-loop [f]
  (fixtures/with-namespaces "last-loop"
    '[mutacio.fixtures.target mutacio.fixtures.other mutacio.fixtures.target-test mutacio.fixtures.other-test]
    (fn []
      (let [release @(ns-resolve 'mutacio.fixtures.target-test 'release)
            threads @(ns-resolve 'mutacio.fixtures.target-test 'threads)
            loader (clojure.lang.DynamicClassLoader. (clojure.lang.RT/baseLoader))
            current (Thread/currentThread)
            previous (.getContextClassLoader current)]
        (doseq [dir ["src" "test"]]
          (.addURL loader (-> (io/file "test-projects/last-loop" dir) .toURI .toURL)))
        (try
          (.setContextClassLoader current loader)
          (f)
          (finally
            (.setContextClassLoader current previous)
            (reset! release true)
            (doseq [^Thread thread @threads]
              (.join thread 2000)
              (is (not (.isAlive thread))
                  "the looping test thread ended"))))))))

(defn- run-last-loop [options]
  (run-cached (fixtures/target-of "last-loop") (:file options) (fixtures/tests-of "last-loop")
              (merge {:timeout 300} (dissoc options :file))))

(deftest last-stuck-mutant-finishes-with-no-gaps
  (with-last-loop
    (fn []
      (let [[summary output] (run-last-loop {:defs ["done?"]})]
        (is (= 0 (report/exit-code summary)))
        (is (= 1 (get-in summary [:totals :timeout])))
        (is (true? (-> summary :mutants first :stuck?)))
        (is (nil? (:stopped summary)))
        (is (nil? (:stop-reason summary)))
        (is (empty? (:unreached summary)))
        (is (str/includes? output "Timed out:"))
        (is (str/includes? output "An endless loop in a mutant is expected and counts as caught."))
        (is (not (str/includes? output "Stopped early:")))))))

(deftest last-stuck-mutant-finishes-with-a-gap
  (with-last-loop
    (fn []
      (let [[summary] (run-last-loop {})]
        (is (= 1 (report/exit-code summary)))
        (is (= [1 1] ((juxt :no-coverage :timeout) (:totals summary))))
        (is (nil? (:stopped summary)))
        (is (nil? (:stop-reason summary)))))))

(deftest last-stuck-mutant-is-reused-without-running-tests
  (fixtures/with-temp-dir
    (fn [dir]
      (with-last-loop
        (fn []
          (let [options {:file (io/file dir "target.edn")
                         :defs ["done?"]}
                [first-run] (run-last-loop options)
                runs @(ns-resolve 'mutacio.fixtures.target-test 'runs)
                ran @runs
                [second-run output] (run-last-loop options)]
            (is (= 0 (report/exit-code second-run)))
            (is (= ran @runs))
            (is (= {} (:test-namespace-ms second-run)))
            (is (not (str/includes? output "Slowest test namespaces")))
            (is (= (without-times first-run) (without-progress second-run)))
            (is (str/includes? output "The 1 mutant comes from the last run"))
            (is (str/includes? output "so no test runs."))))))))

(deftest fresh-runs-a-cached-stuck-timeout-again
  (fixtures/with-temp-dir
    (fn [dir]
      (with-last-loop
        (fn []
          (let [options {:file (io/file dir "target.edn")
                         :defs ["done?"]}
                _ (run-last-loop options)
                runs @(ns-resolve 'mutacio.fixtures.target-test 'runs)
                ran @runs
                [summary output] (run-last-loop (assoc options :fresh true))]
            (is (= 0 (report/exit-code summary)))
            (is (< ran @runs))
            (is (str/includes? output "Running every mutant again, as --fresh asks."))
            (is (true? (-> summary :mutants first :stuck?)))))))))

(deftest iterate-keeps-a-stuck-timeout-after-sources-change
  (fixtures/with-temp-dir
    (fn [dir]
      (with-last-loop
        (fn []
          (let [file (io/file dir "target.edn")
                _ (run-last-loop {:file file
                                  :defs ["done?"]})
                runs @(ns-resolve 'mutacio.fixtures.target-test 'runs)
                ran @runs
                [summary output] (run-cached (str (fixtures/target-of "last-loop") "\n") file
                                             (fixtures/tests-of "last-loop")
                                             {:timeout 300
                                              :defs ["done?"]
                                              :iterate true})]
            (is (= 0 (report/exit-code summary)))
            (is (= (inc ran) @runs)
                "only the baseline runs")
            (is (true? (-> summary :mutants first :stuck?)))
            (is (str/includes? output "--iterate trusts the caught outcomes"))))))))

(defn- run-loop-targets [dir targets & [options]]
  (let [code (atom nil)
        output (with-out-str
                 (reset! code (mutate/mutate targets
                                             '[mutacio.fixtures.target-test mutacio.fixtures.other-test]
                                             (merge {:timeout 300
                                                     :guard-root nil
                                                     :report (str dir)}
                                                    options))))]
    [@code output]))

(deftest last-mutant-of-first-target-stops-a-child
  (fixtures/with-temp-dir
    (fn [dir]
      (with-last-loop
        (fn []
          (let [[code output] (run-loop-targets dir '[mutacio.fixtures.target mutacio.fixtures.other] {:in-child? true})
                summary (edn/read-string (slurp (io/file dir "mutacio.fixtures.target.edn")))]
            (is (= 2 code) output)
            (is (= :stuck (:stop-reason summary)))
            (is (string? (:stopped summary)))
            (is (not (str/includes? output "Stopped early:")))
            (is (not (.exists (io/file dir "mutacio.fixtures.other.edn"))))))))))

(deftest last-mutant-of-last-target-finishes-the-run
  (fixtures/with-temp-dir
    (fn [dir]
      (with-last-loop
        (fn []
          (let [[code output] (run-loop-targets dir '[mutacio.fixtures.other mutacio.fixtures.target])
                summary (edn/read-string (slurp (io/file dir "mutacio.fixtures.target.edn")))]
            (is (= 1 code) output)
            (is (nil? (:stopped summary)))
            (is (nil? (:stop-reason summary)))
            (is (= 1 (get-in summary [:totals :timeout])))
            (is (.exists (io/file dir "mutacio.fixtures.other.edn")))))))))

(deftest last-stuck-mutant-finishes-when-later-target-is-cached
  (fixtures/with-temp-dir
    (fn [dir]
      (with-last-loop
        (fn []
          (let [options {:timeout 300
                         :guard-root nil
                         :cache-dir (str (io/file dir "cache"))}
                _ (binding [*out* (StringWriter.)]
                    (mutate/mutate '[mutacio.fixtures.other]
                                   '[mutacio.fixtures.target-test mutacio.fixtures.other-test] options))
                [code output] (run-loop-targets dir '[mutacio.fixtures.target mutacio.fixtures.other] options)
                summary (edn/read-string (slurp (io/file dir "mutacio.fixtures.target.edn")))]
            (is (= 1 code) output)
            (is (nil? (:stopped summary)))
            (is (nil? (:stop-reason summary)))
            (is (= 1 (get-in summary [:totals :timeout])))
            (is (.exists (io/file dir "mutacio.fixtures.other.edn")))))))))

(deftest stopped-run-without-cache-promises-no-resume
  (fixtures/with-project "loop-until-done"
    (fn []
      (let [release @(ns-resolve 'mutacio.fixtures.target-test 'release)]
        (try
          (let [summary (atom nil)
                output (with-out-str
                         (reset! summary (mutate/mutate-source 'mutacio.fixtures.target "target.clj"
                                                               looping-source
                                                               ['mutacio.fixtures.target-test]
                                                               {:timeout 300})))]
            (is (str/ends-with? (:stopped @summary) "Raise --timeout only if the tests are slow."))
            (is (not (str/includes? output "The next run runs it again"))
                "no cache, no promise in timed-out list"))
          (finally (reset! release true)))))))

(deftest run-with-iterate-runs-only-gaps-and-shows-closed-ones
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-target fixtures/target-tests
        (fn []
          (let [file (io/file dir "target.edn")
                new-test "(deftest zero-is-not-positive (is (false? (target/positive? 0))))\n"
                _ (run-cached file fixtures/target-tests {})
                _ (run/load-text 'mutacio.fixtures.target-test new-test)
                [summary output] (run-cached file (str fixtures/target-tests new-test) {:iterate true})]
            (is (str/includes? output (str "Reused the last run's outcome for 4 of 8 mutants (4 caught, 0 did not compile),"
                                           " as --iterate asks; running the rest.")))
            (is (= {:closed ["positive?/2:32/>->>="]
                    :new 0
                    :still-open 3
                    :not-run-before 0}
                   (:progress summary)))
            (is (str/includes? output "Since the last run: 1 gap closed, 0 new, 3 still open.\n  Closed: positive?/2:32/>->>="))
            (is (= {:mutants 8
                    :killed 5
                    :survived 0
                    :no-coverage 3
                    :unviable 0
                    :timeout 0}
                   (:totals summary)))))))))

(deftest run-with-fresh-runs-every-mutant-again
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-target fixtures/target-tests
        (fn []
          (let [file (io/file dir "target.edn")
                _ (run-cached file fixtures/target-tests {})
                [summary output] (run-cached file fixtures/target-tests {:fresh true})]
            (is (str/starts-with? output "Running every mutant again, as --fresh asks.\nBaseline: "))
            (is (= 4 (:still-open (:progress summary)))
                "progress still compares with last run")))))))

(deftest run-from-cache-keeps-note-of-last-baseline
  (let [tests (fixtures/tests-of "stored-function")]
    (fixtures/with-temp-dir
      (fn [dir]
        (fixtures/with-project "stored-function"
          (fn []
            (let [file (io/file dir "target.edn")
                  [first-run] (run-cached source-with-handlers file tests {})
                  [cached-run output] (run-cached source-with-handlers file tests {})]
              (is (re-find #"Every mutant now runs all 2 tests" (:note first-run)))
              (is (str/includes? output "so no test runs"))
              (is (= (:note first-run) (:note cached-run))
                  "note of baseline that did not run comes from cache"))))))))

(deftest run-with-iterate-reruns-only-definitions-edit-touched
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-target fixtures/target-tests
        (fn []
          (let [file (io/file dir "target.edn")
                marked (str/replace fixtures/target-source
                                    "(defn unused [x] (when x 1))\n"
                                    "(defn unused [x]\n  ; mutate: skip when: never called\n  (when x 1))\n")
                _ (run-cached file fixtures/target-tests {})
                [summary output] (run-cached marked file fixtures/target-tests {:iterate true})
                [_ plain-output] (run-cached marked file fixtures/target-tests {})]
            (is (str/includes? output (str "Reused the last run's outcome for 4 of 7 mutants (4 caught, 0 did not compile),"
                                           " as --iterate asks; running the rest. --iterate trusts the caught outcomes")))
            (is (= {:mutants 7
                    :killed 4
                    :survived 1
                    :no-coverage 2
                    :unviable 0
                    :timeout 0}
                   (:totals summary)))
            (is (= {"positive?" :every
                    "label" :every}
                   (->> summary :definitions (take 2) (into {} (map (juxt :def :tests)))))
                "definition with every outcome reused gets plan from baseline: one test, every test calls it")
            (is (= {:closed []
                    :new 0
                    :still-open 1
                    :not-run-before 2}
                   (:progress summary))
                "untouched definition keeps its tag, edited one has none")
            (is (str/includes? plain-output "Reused the last run's outcome for 3 of 7 mutants; running the rest.")
                "run without --iterate runs again what --iterate trusted")))))))

(deftest failing-baseline-keeps-last-run-in-cache
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-target fixtures/target-tests
        (fn []
          (let [file (io/file dir "target.edn")
                _ (run-cached file fixtures/target-tests {})
                before (slurp file)]
            (run/load-text 'mutacio.fixtures.target-test "(deftest broken (is (= 1 2)))")
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"The tests fail before any mutation"
                                  (run-cached file "changed tests" {})))
            (is (= before (slurp file)))))))))

(deftest cache-that-cannot-be-written-leaves-run-alone
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-target fixtures/target-tests
        (fn []
          (spit (io/file dir "cache") "a file, not a directory")
          (let [file (io/file dir "cache" "target.edn")
                [summary output] (run-cached file fixtures/target-tests {})]
            (is (str/includes? output (str "Warning: the cache " file " could not be written, so the run goes on without it:")))
            (is (= 8 (:mutants (:totals summary))))
            (is (= 1 (report/exit-code summary)))))))))

(deftest run-with-iterate-that-reuses-every-outcome-names-tests-from-baseline
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-target fixtures/target-tests
        (fn []
          (let [file (io/file dir "target.edn")
                _ (run-cached file fixtures/target-tests {:defs ["label"]})
                [summary output] (run-cached file "changed tests" {:defs ["label"]
                                                                   :iterate true})]
            (is (str/includes? output "All 2 mutants come from the last run, as --iterate asks; the tests run once"))
            (is (str/includes? output ", timeout ")
                "baseline ran")
            (is (= [["label" :every]] (map (juxt :def :tests) (:definitions summary)))
                "only test calls it, so plan from baseline runs every test")
            (is (= (cache/run-key {:sources (cache/text-hash (str fixtures/target-source "changed tests"))
                                   :runner "runner"})
                   (:key (edn/read-string (slurp file))))
                "run that reused every outcome saves its key")
            (let [[plain plain-output] (run-cached file "changed tests" {:defs ["label"]})]
              (is (str/includes? plain-output "less for selected tests\nlabel  ..  2/2 killed  [2/2]\n")
                  "plain run checks trusted outcomes")
              (is (= {:closed []
                      :new 0
                      :still-open 0
                      :not-run-before 0}
                     (:progress plain))))))))))

(deftest second-iterate-run-on-same-sources-still-names-tests
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-target fixtures/target-tests
        (fn []
          (let [file (io/file dir "target.edn")
                _ (run-cached file fixtures/target-tests {:defs ["label"]})
                _ (run-cached file "changed tests" {:defs ["label"]
                                                    :iterate true})
                [summary output] (run-cached file "changed tests" {:defs ["label"]
                                                                   :iterate true})]
            (is (str/includes? output "All 2 mutants come from the last run, so no test runs."))
            (is (not (str/includes? output "Baseline"))
                "no baseline runs")
            (is (= [["label" :every]] (map (juxt :def :tests) (:definitions summary)))
                "only test calls it, so plan from baseline runs every test")))))))

(deftest failed-page-write-keeps-last-run-saved
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-target fixtures/target-tests
        (fn []
          (let [file (io/file dir "target.edn")]
            (is (thrown? IOException (run-cached file fixtures/target-tests {:html (str dir)})))
            (is (= 8 (count (:last-run (edn/read-string (slurp file))))))))))))

(deftest run-keeps-progress-tags-of-untouched-definitions-after-edit
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-target fixtures/target-tests
        (fn []
          (let [file (io/file dir "target.edn")
                edited (str/replace fixtures/target-source
                                    "(ns mutacio.fixtures.target)\n"
                                    "(ns mutacio.fixtures.target)\n\n(def added 1)\n")
                _ (run-cached file fixtures/target-tests {})
                [summary output] (run-cached edited file fixtures/target-tests {})]
            (is (str/includes? output "Running every mutant, since the sources changed"))
            (is (= [["positive?/4:32/>->>=" :still-open]]
                   (->> summary :mutants (filter #(= :survived (:outcome %))) (map (juxt :id :since-last-run)))))
            (is (= {:closed []
                    :new 0
                    :still-open 4
                    :not-run-before 0}
                   (:progress summary)))))))))

(deftest given-timeout-holds-for-selected-tests
  (fixtures/with-project "slow-test"
    (fn []
      (is (= [["false" :timeout]]
             (->> (run-target (fixtures/target-of "slow-test") {:timeout 400})
                  :mutants
                  (filter #(= "false" (:from %)))
                  (map (juxt :from :outcome))))
          "mutant slower than given timeout times out, though its own plan allows more"))))

(deftest run-of-one-definition-becomes-last-run
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-target fixtures/target-tests
        (fn []
          (let [file (io/file dir "target.edn")
                _ (run-cached file fixtures/target-tests {})
                _ (run-cached file fixtures/target-tests {:defs ["label"]})
                last-run (:last-run (edn/read-string (slurp file)))
                [summary] (run-cached file fixtures/target-tests {})]
            (is (= 2 (count last-run))
                "run of one definition from cache sets last run to what it reported")
            (is (= {:closed []
                    :new 0
                    :still-open 0
                    :not-run-before 4}
                   (:progress summary))
                "gaps outside definition last run reported get no tag")))))))

(deftest run-of-one-definition-reports-only-its-plans
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-target fixtures/target-tests
        (fn []
          (let [file (io/file dir "target.edn")
                _ (run-cached file fixtures/target-tests {})
                [summary] (run-cached file fixtures/target-tests {:defs ["label"]})]
            (is (= ["label"] (keys (:tests-run summary))))))))))

(deftest run-with-nothing-in-scope-makes-no-key
  (fixtures/with-temp-dir
    (fn [dir]
      (let [source (fixtures/target-of "no-functions")]
        (fixtures/with-project "no-functions"
          (fn []
            (let [file (io/file dir "target.edn")
                  key-calls (atom 0)]
              (spit file (pr-str {:key {:old true}
                                  :results {}}))
              (let [output (with-out-str
                             (mutate/mutate-source 'mutacio.fixtures.target "target.clj" source
                                                   ['mutacio.fixtures.target-test]
                                                   {:cache {:file file
                                                            :make-key #(do (swap! key-calls inc) {:new true})}}))]
                (is (zero? @key-calls))
                (is (not (str/includes? output "Running every mutant")))))))))))

(def ^:private folder-source
  "A target that picks the folder `temp`, or `root` when a mutant breaks it."
  (fixtures/target-of "writes-to-picked-folder"))

(defn- run-guarded
  "Run `source` against `tests` with the guard on `root` and a cache in `dir`, and return the summary."
  [source tests dir root]
  (first (run-cached source (io/file dir "cache.edn") tests {:guard-root (str root)})))

(deftest a-failed-file-check-writes-the-stop-without-caching-or-printing-an-outcome
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-target fixtures/target-tests
        (fn []
          (let [root (doto (io/file dir "root") .mkdirs)
                cache-file (io/file dir "cache.edn")
                report-file (str (io/file dir "report.edn"))
                html-file (str (io/file dir "report.html"))
                [previous] (run-cached cache-file fixtures/target-tests {:timeout 1000
                                                                         :baseline-timeout 3000})
                mutant-id (-> previous :mutants first :id)
                cached (:results (edn/read-string (slurp cache-file)))
                [summary out] (run-cached cache-file fixtures/target-tests
                                          {:guard-root (str root)
                                           :fresh true
                                           :timeout 1000
                                           :baseline-timeout 3000
                                           :report report-file
                                           :html html-file
                                           ::mutate/handoff-functions
                                           {:look (fn [_] (throw (AssertionError. "broken file check")))}})
                saved (edn/read-string (slurp report-file))]
            (is (= :file-check-failed (:stop-reason summary) (:stop-reason saved)))
            (is (= 2 (:exit summary) (:exit saved)))
            (is (empty? (:mutants summary)))
            (is (zero? (get-in summary [:totals :mutants])))
            (is (contains? cached mutant-id))
            (is (= (dissoc cached mutant-id) (:results (edn/read-string (slurp cache-file)))))
            (is (str/includes? out "Stopped early: the file check failed after mutant "))
            (is (str/includes? out "The cache has no outcome of this mutant, so the next run runs it again."))
            (is (not (str/includes? out ". killed  S survived")))
            (is (str/includes? (slurp html-file) "The run stopped early: the file check failed after mutant "))))))))

(defn- failed-forget-note [mutant file]
  (str "The runner could not drop the cached outcome of mutant " mutant ", so delete " file
       " or run with --fresh before trusting the next run."))

(defn- set-forget-file! [file state]
  (case state
    :unreadable (spit file "{:key")
    :missing (Files/delete (.toPath ^File file))
    :absent (spit file (pr-str {:key {}
                                :results {"other" {:outcome :failed
                                                   :place "other-place"}}}))
    (:write-failed :record-failed) nil))

(defn- with-file-stop-forget [state reason f]
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-target fixtures/target-tests
        (fn []
          (let [root (doto (io/file dir "root") .mkdirs)
                file (io/file dir "cache.edn")
                report-file (str (io/file dir "report.edn"))
                html-file (str (io/file dir "report.html"))
                options {:timeout 1000
                         :baseline-timeout 3000}
                _ (run-cached file fixtures/target-tests options)
                writes (atom [])
                looks (atom 0)
                write-whole apply/write-whole
                expected (atom nil)
                [summary out] (with-redefs [apply/write-whole
                                            (fn [path text]
                                              (swap! writes conj path)
                                              (if (#{:write-failed :record-failed} state)
                                                (throw (IOException. "disk full"))
                                                (write-whole path text)))]
                                (run-cached file fixtures/target-tests
                                            (merge options
                                                   {:guard-root (str root)
                                                    :fresh true
                                                    :report report-file
                                                    :html html-file
                                                    ::mutate/handoff-functions
                                                    {:look (fn [_]
                                                             (when-not (and (= :record-failed state)
                                                                            (= 1 (swap! looks inc)))
                                                               (set-forget-file! file state)
                                                               (reset! expected (when (.exists file) (slurp file)))
                                                               (if (= :file-check-failed reason)
                                                                 (throw (AssertionError. "broken file check"))
                                                                 [["note.txt" :created]])))}})))]
            (f {:summary summary
                :out out
                :file file
                :mutant (if (= :record-failed state) "positive?/2:32/>->>=" "positive?/2:31/body->nil")
                :stop-message (if (= :file-check-failed reason)
                                (str "the file check failed after mutant positive?/2:31/body->nil: "
                                     "java.lang.AssertionError: broken file check\n"
                                     "Files may have changed. Check the working directory before running again.")
                                (:stopped (run/files-changed-stop {:root root
                                                                   :hashes {}}
                                                                  {:id (if (= :record-failed state)
                                                                         "positive?/2:32/>->>="
                                                                         "positive?/2:31/body->nil")}
                                                                  [["note.txt" :created]])))
                :writes @writes
                :saved (edn/read-string (slurp report-file))
                :html (slurp html-file)
                :expected @expected
                :actual (when (.exists file) (slurp file))})))))))

(deftest a-failed-forget-replaces-the-rerun-promise-in-file-stops
  (doseq [[state expected-writes] [[:unreadable 0] [:write-failed 1]]
          reason [:files-changed :file-check-failed]]
    (with-file-stop-forget state reason
      (fn [{:keys [summary out file mutant stop-message writes saved html expected actual]}]
        (is (= reason (:stop-reason summary) (:stop-reason saved)))
        (is (= 2 (:exit summary) (:exit saved)))
        (is (empty? (:mutants summary)))
        (is (= (:stopped summary) (:stopped saved)))
        (let [warning (failed-forget-note mutant file)]
          (is (= (str stop-message "\n" warning) (:stopped summary)))
          (is (str/includes? out warning))
          (is (str/includes? html (str/escape warning {\< "&lt;"
                                                       \> "&gt;"}))))
        (is (not (str/includes? (:stopped summary) "the next run runs it again")))
        (is (= expected-writes (count writes)))
        (is (= expected actual))))))

(deftest a-file-stop-warns-when-recording-an-earlier-mutant-failed
  (with-file-stop-forget :record-failed :files-changed
    (fn [{:keys [summary out file mutant stop-message writes saved html expected actual]}]
      (let [warning (failed-forget-note mutant file)]
        (is (= :files-changed (:stop-reason summary) (:stop-reason saved)))
        (is (= 2 (:exit summary) (:exit saved)))
        (is (= ["positive?/2:31/body->nil"] (mapv :id (:mutants summary))))
        (is (= (str stop-message "\n" warning) (:stopped summary) (:stopped saved)))
        (is (str/includes? out warning))
        (is (str/includes? html (str/escape warning {\< "&lt;"
                                                     \> "&gt;"})))
        (is (= [file] writes))
        (is (= expected actual))))))

(deftest a-file-stop-keeps-the-rerun-promise-when-there-is-nothing-to-forget
  (doseq [state [:missing :absent]
          reason [:files-changed :file-check-failed]]
    (with-file-stop-forget state reason
      (fn [{:keys [summary out writes saved html expected actual]}]
        (let [note "The cache has no outcome of this mutant, so the next run runs it again."]
          (is (= reason (:stop-reason summary) (:stop-reason saved)))
          (is (= 2 (:exit summary) (:exit saved)))
          (is (= (:stopped summary) (:stopped saved)))
          (is (str/ends-with? (:stopped summary) note))
          (is (str/includes? out note))
          (is (str/includes? html note))
          (is (not (str/includes? (:stopped summary) "could not drop")))
          (is (empty? writes))
          (is (= expected actual)))))))

(deftest run-stops-at-mutant-whose-test-writes-into-working-directory
  (fixtures/with-temp-dir
    (fn [dir]
      (let [root (doto (io/file dir "root") .mkdirs)
            temp (doto (io/file dir "temp") .mkdirs)
            file-name "guard.txt"
            tests (fixtures/tests-of "writes-to-picked-folder" {:temp temp
                                                                :root root
                                                                :file-name file-name})]
        (fixtures/with-target folder-source tests
          (fn []
            (let [{:keys [stopped mutants unreached]
                   :as summary} (run-guarded folder-source tests dir root)]
              (is (str/starts-with? stopped (str "the tests of the mutant folder/2:27/if->if-not changed files in "
                                                 (guard/folder-name root)
                                                 ", and the runner did not undo them:\n  added " file-name "\n")))
              (is (= 2 (report/exit-code summary)))
              (is (= :files-changed (:stop-reason summary))
                  "the report names why, so a run of a JVM per target stops")
              (is (= ["folder/2:26/body->nil"] (map :id mutants))
                  "first mutant writes into OS temporary folder, as baseline did")
              (is (empty? unreached)
                  "mutant that stopped run is named in stop")
              (is (= ["folder/2:26/body->nil"]
                     (keys (:results (edn/read-string (slurp (io/file dir "cache.edn"))))))
                  "mutant that wrote file is not cached"))))))))

(deftest run-stops-at-mutant-whose-test-wrote-nothing-in-baseline
  (fixtures/with-temp-dir
    (fn [dir]
      (let [root (doto (io/file dir "root") .mkdirs)
            tests (fixtures/tests-of "writes-when-mutated" {:root root})]
        (fixtures/with-target folder-source tests
          (fn []
            (let [{:keys [stopped mutants]} (run-guarded folder-source tests dir root)]
              (is (str/starts-with? stopped "the tests of the mutant folder/2:26/body->nil changed files in "))
              (is (str/includes? stopped "  added note.txt\n"))
              (is (str/ends-with? stopped "The cache has no outcome of this mutant, so the next run runs it again."))
              (is (empty? mutants)))))))))

(deftest the-run-context-keeps-the-captured-file-guard-functions
  (fixtures/with-project "labels"
    (fn []
      (doseq [captured? [true false]]
        (let [look (if captured? (constantly nil) guard/look)
              checked-look (when captured? (run/checked-look))
              stop (if captured? (constantly nil) run/files-changed-stop)
              received (atom nil)]
          (with-redefs [run/run-all (fn [context _] (reset! received context) {:results []})]
            (run-target (cond-> {:timeout 1000
                                 :baseline-timeout 1000}
                          captured? (assoc ::mutate/handoff-functions {:look look
                                                                       :checked-look checked-look
                                                                       :files-changed-stop stop}))))
          (is (identical? look (:look @received)))
          (is (identical? checked-look (:checked-look @received)))
          (is (identical? stop (:files-changed-stop @received))))))))

(def ^:private logging-source (fixtures/target-of "logs-result"))

(deftest run-whose-baseline-writes-file-looks-after-every-mutant
  (fixtures/with-temp-dir
    (fn [dir]
      (let [root (doto (io/file dir "root") .mkdirs)
            logs (doto (io/file root "logs") .mkdirs)
            tests (fixtures/tests-of "logs-result" {:logs logs})]
        (fixtures/with-target logging-source tests
          (fn []
            (let [{:keys [stopped mutants]} (run-guarded logging-source tests dir root)]
              (is (str/starts-with? stopped "the tests of the mutant up?/2:20/0->1 changed files in ")
                  "mutant that logs other text stops run")
              (is (str/includes? stopped
                                 "  changed logs/log.txt (the baseline wrote it too, and its bytes are not the same now)\n"))
              (is (= [["up?/2:16/>->>=" :survived]] (map (juxt :id :outcome) mutants))
                  "mutant that writes same bytes again goes on"))))))))

(deftest run-stops-at-mutant-whose-test-deleted-file
  (fixtures/with-temp-dir
    (fn [dir]
      (let [root (doto (io/file dir "root") .mkdirs)
            tests (fixtures/tests-of "deletes-when-mutated" {:root root})]
        (spit (io/file root "kept.txt") "x")
        (fixtures/with-target folder-source tests
          (fn []
            (let [{:keys [stopped]} (run-guarded folder-source tests dir root)]
              (is (str/starts-with? stopped "the tests of the mutant folder/2:26/body->nil changed files in "))
              (is (str/includes? stopped "  deleted kept.txt\n")))))))))

(deftest guard-skips-cache-folder-and-git-folder-inside-root
  (fixtures/with-temp-dir
    (fn [root]
      (let [git-file (io/file root ".git" "index")
            tests (fixtures/tests-of "writes-git-index" {:git-file git-file})]
        (io/make-parents git-file)
        (fixtures/with-target tests
          (fn []
            (let [cache-file (io/file root "runs" "target.edn")
                  [{:keys [stopped totals]} output] (fixtures/outside-git root
                                                                          #(run-cached fixtures/target-source cache-file tests
                                                                                       {:guard-root (str root)}))]
              (is (nil? stopped)
                  "cache written after each mutant and git file written by tests do not stop run")
              (is (= 8 (:mutants totals)))
              (is (.exists cache-file))
              (is (str/includes? output (str guard/no-git-note "\n"))
                  "root is no git work tree"))))))))

(deftest guard-skips-folder-git-ignores-that-baseline-made
  (fixtures/with-temp-dir
    (fn [root]
      (fixtures/git-repo! root "target/")
      (let [build-file (io/file root "target" "classes" "out.txt")
            tests (fixtures/tests-of "writes-build-output" {:build-file build-file})]
        (fixtures/with-target tests
          (fn []
            (let [[{:keys [stopped totals]} output] (run-cached fixtures/target-source (io/file root "runs" "target.edn")
                                                                tests {:guard-root (str root)})]
              (is (nil? stopped)
                  "new bytes in ignored target/ each mutant do not stop run")
              (is (= 8 (:mutants totals)))
              (is (not (str/includes? output guard/no-git-note))))))))))

(deftest guard-skips-new-folder-git-ignores-that-mutant-made
  (fixtures/with-temp-dir
    (fn [root]
      (fixtures/git-repo! root "out/")
      (let [out (io/file root "out")
            tests (fixtures/tests-of "writes-ignored-folder" {:root root
                                                              :out out})]
        (fixtures/with-target folder-source tests
          (fn []
            (let [{:keys [stopped mutants]} (run-guarded folder-source tests (io/file root "runs") root)]
              (is (nil? stopped)
                  "out/ is new, and git ignores it")
              (is (seq mutants))
              (is (.exists (io/file out "note.txt"))))))))))

(defn- with-shared-project
  "Load `project` in `root`, and call `f` with a function that mutates its targets and returns [exit-code output]."
  [project root f]
  (doseq [n two-targets]
    (fixtures/write! root (fixtures/project-path n)
                     (fixtures/project-file project (fixtures/project-path n) {:logs (io/file root "logs")})))
  (fixtures/with-namespaces project two-targets
    (fn []
      (doseq [n two-targets]
        (run/load-text n (slurp (io/file root (fixtures/project-path n)))))
      (let [project-cache cache/project-cache]
        (with-redefs [lock/project-folder #(.getCanonicalPath (io/file root))
                      mutate/source-file #(io/file root (fixtures/project-path %))
                      cache/project-cache (fn [dir _ target tests options]
                                            (project-cache dir root target tests options))]
          (f (fn [targets options]
               (let [code (atom nil)
                     output (with-out-str
                              (reset! code ((if (:jvm-per-target options) #(mutate/mutate-in-children (mutate/this-jvm) %1 %2 %3) mutate/mutate) targets (or (:test-nss options) '[mutacio.fixtures.target-test mutacio.fixtures.other-test])
                                                                                                                                                 (merge {:guard-root root
                                                                                                                                                         :cache-dir (str (io/file root "cache"))
                                                                                                                                                         :report (str (io/file root "reports"))}
                                                                                                                                                        options))))]
                 [@code output]))))))))

(defn- with-baseline-project [f]
  (fixtures/with-temp-dir
    (fn [root]
      (with-shared-project "two-targets" root
        (fn [run-project]
          (f root
             (fn [options]
               (let [baselines (atom [])
                     run-tests run/run-tests
                     [code output] (with-redefs [run/run-tests (fn [& args]
                                                                 (when (and (= 5 (count args)) (nil? (nth args 3)))
                                                                   (swap! baselines conj (set (or (nth args 2) (->> args first run/test-vars-of (map symbol))))))
                                                                 (apply run-tests args))]
                                     (run-project '[mutacio.fixtures.target mutacio.fixtures.other] options))]
                 {:code code
                  :output output
                  :baselines @baselines
                  :reports (mapv #(edn/read-string (slurp (io/file root "reports" (str % ".edn"))))
                                 '[mutacio.fixtures.target mutacio.fixtures.other])}))))))))

(defn- forget-baseline-outcomes! [root]
  (doseq [target '[mutacio.fixtures.target mutacio.fixtures.other]]
    (.delete (cache/cache-file (io/file root "cache") target))))

(defn- edit-baseline-file! [root n edit]
  (let [file (io/file root (fixtures/project-path n))
        text (edit (slurp file))]
    (spit file text)
    (run/load-text n text {:file (str file)})))

(defn- baseline-outcomes [run]
  (mapv #(mapv (juxt :id :outcome) (:mutants %)) (:reports run)))

(defn- baseline-record-file [root]
  (->> (io/file root "cache") .listFiles (filter #(str/starts-with? (.getName ^File %) ".baseline")) first))

(deftest reused-baseline-skips-the-capture-scan-and-omits-its-report-keys
  (with-baseline-project
    (fn [root run]
      (intern 'mutacio.fixtures.target-test 'saved-label @(ns-resolve 'mutacio.fixtures.target 'label))
      (let [first-run (run {})
            stored (edn/read-string (slurp (baseline-record-file root)))]
        (is (str/includes? (:output first-run) "1 captured function copy hides calls from test selection"))
        (doseq [report (:reports first-run)]
          (is (= '[[mutacio.fixtures.target-test/saved-label mutacio.fixtures.target/label]]
                 (:captured-functions report)))
          (is (nat-int? (get-in report [:baseline-stages :capture-scan-ms]))))
        (is (not-any? #(contains? stored %) [:captured-functions :capture-scan-ms]))
        (forget-baseline-outcomes! root)
        (let [{:keys [reports output baselines]}
              (with-redefs-fn {(ns-resolve 'mutacio.run 'captured-functions)
                               (fn [& _] (throw (ex-info "A reused baseline must not scan." {})))}
                #(run {}))]
          (is (empty? baselines))
          (is (every? :baseline-reused? reports))
          (is (not-any? #(or (contains? % :captured-functions) (contains? (:baseline-stages %) :capture-scan-ms) (contains? % :capture-scan-ms)) reports))
          (is (not (str/includes? output "captured function"))))))))

(deftest baseline-keeps-identical-file-write-allowances
  (with-baseline-project
    (fn [root run]
      (edit-baseline-file! root 'mutacio.fixtures.target-test
                           #(str/replace % "(is (= :up" (str "(spit " (pr-str (str (io/file root "note.txt"))) " \"same bytes\") (is (= :up")))
      (run {})
      (forget-baseline-outcomes! root)
      (let [{:keys [code reports baselines output]} (run {})]
        (is (empty? baselines))
        (is (= 1 code) output)
        (is (every? #(nil? (:stop-reason %)) reports))
        (is (every? nat-int? (map :baseline-write-check-ms reports)))
        (is (every? :baseline-reused? reports))))))

(deftest deleted-allowed-file-runs-a-full-baseline
  (with-baseline-project
    (fn [root run]
      (edit-baseline-file! root 'mutacio.fixtures.target-test
                           #(str/replace % "(is (= :up" (str "(spit " (pr-str (str (io/file root "note.txt"))) " \"same bytes\") (is (= :up")))
      (let [first-run (run {})]
        (is (.delete (io/file root "note.txt")))
        (forget-baseline-outcomes! root)
        (let [{:keys [code reports baselines output]
               :as second-run} (run {})]
          (is (= 1 (count baselines)))
          (is (= 1 code) output)
          (is (every? #(nil? (:stop-reason %)) reports))
          (is (every? nat-int? (map :baseline-write-check-ms reports)))
          (is (every? false? (map :baseline-reused? reports)))
          (is (= (baseline-outcomes first-run) (baseline-outcomes second-run))))))))

(deftest deleted-empty-baseline-folder-runs-a-full-baseline
  (with-baseline-project
    (fn [root run]
      (let [folder (io/file root "resources/generated")]
        (edit-baseline-file! root 'mutacio.fixtures.target-test
                             #(str/replace % "(is (= :up" (str "(.mkdirs (java.io.File. " (pr-str (str folder)) ")) (is (= :up")))
        (let [first-run (run {})]
          (is (.delete folder))
          (forget-baseline-outcomes! root)
          (let [{:keys [code reports baselines output]
                 :as second-run} (run {})]
            (is (= 1 code) output)
            (is (= 1 (count baselines)))
            (is (every? false? (map :baseline-reused? reports)))
            (is (every? nat-int? (map :baseline-write-check-ms reports)))
            (is (every? #(nil? (:stop-reason %)) reports))
            (is (.isDirectory folder))
            (is (= (baseline-outcomes first-run) (baseline-outcomes second-run)))))))))

(deftest a-fresh-baseline-keeps-previously-created-folder-requirements
  (with-baseline-project
    (fn [root run]
      (let [folder (io/file root "resources/generated")]
        (edit-baseline-file! root 'mutacio.fixtures.target-test
                             #(str/replace % "(is (= :up" (str "(.mkdirs (java.io.File. " (pr-str (str folder)) ")) (is (= :up")))
        (run {})
        (let [fresh-run (run {:fresh true})]
          (is (every? false? (map :baseline-reused? (:reports fresh-run))))
          (is (contains? (:created-folders (edn/read-string (slurp (baseline-record-file root)))) "resources/generated/"))
          (is (.delete folder))
          (forget-baseline-outcomes! root)
          (let [{:keys [code reports baselines output]
                 :as next-run} (run {})]
            (is (= 1 code) output)
            (is (= 1 (count baselines)))
            (is (every? false? (map :baseline-reused? reports)))
            (is (every? #(nil? (:stop-reason %)) reports))
            (is (.isDirectory folder))
            (is (= (baseline-outcomes fresh-run) (baseline-outcomes next-run)))))))))

(deftest an-unguarded-baseline-is-not-reused-by-a-guarded-run
  (fixtures/with-temp-dir
    (fn [root]
      (let [note (io/file root "note.txt")]
        (fixtures/with-target (str/replace fixtures/target-tests "(is (= :up" (str "(spit " (pr-str (str note)) " \"same bytes\") (is (= :up"))
          (fn []
            (let [target 'mutacio.fixtures.target
                  tests '[mutacio.fixtures.target-test]
                  dir (io/file root "cache")
                  options {:cache (cache/project-cache dir root target tests {})}
                  run-project (fn [options]
                                (:result (fixtures/capture-console
                                          #(mutate/mutate-source target "target.clj" fixtures/target-source tests options))))]
              (is (false? (:baseline-reused? (run-project options))))
              (.delete (cache/cache-file dir target))
              (is (true? (:baseline-reused? (run-project options))))
              (.delete (cache/cache-file dir target))
              (let [summary (run-project (assoc options :guard-root root))]
                (is (false? (:baseline-reused? summary)))
                (is (nil? (:stop-reason summary)))
                (is (seq (:mutants summary)))))))))))

(deftest baseline-key-keeps-target-load-order
  (fixtures/with-temp-dir
    (fn [root]
      (with-shared-project "two-targets" root
        (fn [run]
          (let [targets '[mutacio.fixtures.target mutacio.fixtures.other]]
            (run targets {})
            (is (= targets (get-in (edn/read-string (slurp (baseline-record-file root))) [:key :targets])))
            (forget-baseline-outcomes! root)
            (let [[_ output] (run (reverse targets) {})]
              (is (str/includes? output "to record which tests call each function"))
              (is (not (str/includes? output "reused the record"))))))))))

(defn- check-direct-baseline-options [changed-options]
  (fixtures/with-temp-dir
    (fn [root]
      (fixtures/with-project "labels"
        (fn []
          (let [target 'mutacio.fixtures.target
                tests '[mutacio.fixtures.target-test]
                dir (io/file root "cache")
                run (fn [options]
                      (run-target (assoc options :cache (cache/project-cache dir root target tests options))))]
            (is (false? (:baseline-reused? (run {}))))
            (.delete (cache/cache-file dir target))
            (is (false? (:baseline-reused? (run changed-options))))))))))

(deftest direct-mutate-source-forwards-fresh-to-the-baseline
  (check-direct-baseline-options {:fresh true}))

(deftest direct-mutate-source-forwards-all-tests-to-the-baseline-key
  (check-direct-baseline-options {:all-tests true}))

(defn- check-direct-outcome-command [descriptor-command saved-command expected-defs]
  (fixtures/with-temp-dir
    (fn [root]
      (let [source "(ns a)\n(defn f [] :f)\n"
            selected (cache/with-ids (:selected (forms/scope source {})))
            descriptor {:file (cache/cache-file root 'a)
                        :make-key (constantly (cache/run-key {:sources "same"
                                                              :runner "same"}))
                        :baseline-command descriptor-command}
            store (cache/open! (assoc descriptor :fresh true :baseline-command saved-command))
            attempted (atom [])]
        (doseq [mutant selected]
          (cache/record! store (assoc mutant :outcome :failed) {} nil))
        (with-redefs [run/run-all (fn [{:keys [on-result]} mutants]
                                    (reset! attempted (mapv :def mutants))
                                    (let [results (mapv #(assoc % :outcome :failed :ms 1) mutants)]
                                      (run! on-result results)
                                      {:results results}))]
          (with-out-str
            (mutate/mutate-source 'a "a.clj" source [] {:cache descriptor
                                                        :fresh true
                                                        :baseline-command "this-command"
                                                        :baseline-result {:ms 1}})))
        (is (= expected-defs @attempted))
        (is (= "this-command" (:baseline-command (edn/read-string (slurp (:file descriptor))))))))))

(deftest direct-mutate-source-uses-its-command-instead-of-the-cache-descriptors-command
  (check-direct-outcome-command "older-command" "older-command" ["f"]))

(deftest direct-mutate-source-resumes-its-command-without-an-id-in-the-cache-descriptor
  (check-direct-outcome-command nil "this-command" []))

(deftest plain-baseline-fallback-is-reused-with-times-and-write-allowances
  (fixtures/with-temp-dir
    (fn [root]
      (with-shared-project "stored-function" root
        (fn [run-project]
          (edit-baseline-file! root 'mutacio.fixtures.target-test
                               #(str/replace % "(deftest same-function" (str "(clojure.test/use-fixtures :each (fn [f] (spit " (pr-str (str (io/file root "note.txt"))) " \"same bytes\") (f)))\n(deftest same-function")))
          (run-project '[mutacio.fixtures.target mutacio.fixtures.other] {})
          (let [file (baseline-record-file root)
                saved (when file (edn/read-string (slurp file)))
                recordings (atom 0)
                coverage run/coverage]
            (is (some? saved))
            (is (= 3 (get-in saved [:covered :test-count])))
            (is (seq (:write-hashes saved)))
            (is (seq (get-in saved [:covered :test-ms])))
            (forget-baseline-outcomes! root)
            (doseq [n two-targets]
              (run/load-text n (slurp (io/file root (fixtures/project-path n)))))
            (with-redefs [run/coverage (fn [& args] (swap! recordings inc) (apply coverage args))]
              (let [[code output] (run-project '[mutacio.fixtures.target mutacio.fixtures.other] {})]
                (is (= 1 code) output)
                (is (zero? @recordings))
                (is (str/includes? output "reused the record of 3 tests"))
                (doseq [target '[mutacio.fixtures.target mutacio.fixtures.other]
                        :let [report (edn/read-string (slurp (io/file root "reports" (str target ".edn"))))]]
                  (is (true? (:baseline-reused? report)))
                  (is (= (:note saved) (:note report)))
                  (is (= (run/test-namespace-ms (get-in saved [:covered :test-ms])) (:test-namespace-ms report)))
                  (is (every? #{:every} (vals (:tests-run report))))
                  (is (zero? (get-in report [:totals :no-coverage])))
                  (is (nil? (:stop-reason report))))))))))))

(deftest shared-baseline-key-uses-explicit-targets-or-the-current-targets
  (let [targets (array-map 'mutacio.main [] 'clojure.test [])]
    (doseq [baseline-targets [nil '[clojure.test mutacio.main]]]
      (let [key-targets (atom nil)]
        (with-redefs [mutate/reusable-baseline (fn [targets & _] (reset! key-targets (vec targets)) nil)
                      run/baseline (fn [& _] {:ms 0})]
          (with-out-str
            (mutate/shared-baseline targets [] {:cache-dir "unused"
                                                :baseline-targets baseline-targets})))
        (is (= (or baseline-targets (vec (keys targets))) @key-targets))))))

(deftest shared-baseline-writes-only-a-new-cache-record
  (doseq [[state expected-writes] [[nil []]
                                   [{:file :file
                                     :inputs :inputs} [[:file :inputs]]]
                                   [{:file :file
                                     :inputs :inputs
                                     :old {:ms 0}} []]]]
    (let [writes (atom [])]
      (with-redefs [mutate/reusable-baseline (fn [& _] state)
                    guard/write-hashes-match? (constantly true)
                    run/baseline (fn [& _] {:ms 0})
                    cache/write-baseline! (fn [file inputs _] (swap! writes conj [file inputs]))]
        (with-out-str
          (mutate/shared-baseline {} [] {:cache-dir "unused"})))
      (is (= expected-writes @writes)))))

(deftest shared-baseline-saves-the-successful-record
  (with-baseline-project
    (fn [_ run]
      (let [saved (atom [])
            write-baseline! cache/write-baseline!]
        (with-redefs [cache/write-baseline! (fn [& args] (swap! saved conj args) (apply write-baseline! args))]
          (run {})
          (is (= 1 (count @saved)))
          (is (= 2 (-> @saved first (nth 2) (get-in [:covered :test-count])))))))))

(deftest baseline-reuses-every-test-when-only-outcomes-are-missing
  (with-baseline-project
    (fn [root run]
      (let [first-run (run {})]
        (forget-baseline-outcomes! root)
        (let [{:keys [baselines reports output]
               :as second-run} (run {})]
          (is (empty? baselines)
              "no baseline test runs though mutants still need to run")
          (is (every? :baseline-reused? reports))
          (is (= (baseline-outcomes first-run) (baseline-outcomes second-run)))
          (is (str/includes? output "Baseline: reused the record of 2 tests."))
          (is (every? #(not (contains? % :covered)) reports))
          (is (every? nat-int? (map :baseline-ms reports))))))))

(deftest baseline-fresh-runs-every-test
  (with-baseline-project
    (fn [_ run]
      (run {})
      (let [{:keys [baselines reports]} (run {:fresh true})]
        (is (= [#{'mutacio.fixtures.target-test/labels 'mutacio.fixtures.other-test/has-a-width}] baselines))
        (is (every? false? (map :baseline-reused? reports)))))))

(deftest baseline-changed-all-tests-option-runs-every-test
  (with-baseline-project
    (fn [_ run]
      (run {})
      (let [{:keys [baselines reports]} (run {:all-tests true})]
        (is (= [#{'mutacio.fixtures.target-test/labels 'mutacio.fixtures.other-test/has-a-width}] baselines))
        (is (every? false? (map :baseline-reused? reports)))))))

(deftest baseline-changed-test-namespaces-runs-every-selected-test
  (with-baseline-project
    (fn [_ run]
      (run {})
      (let [{:keys [baselines reports]} (run {:test-nss '[mutacio.fixtures.target-test]})]
        (is (= [#{'mutacio.fixtures.target-test/labels}] baselines))
        (is (every? false? (map :baseline-reused? reports)))))))

(deftest baseline-broken-record-warns-and-runs-every-test
  (with-baseline-project
    (fn [root run]
      (run {})
      (spit (baseline-record-file root) "{:broken")
      (forget-baseline-outcomes! root)
      (let [{:keys [baselines output]} (run {})]
        (is (= [#{'mutacio.fixtures.target-test/labels 'mutacio.fixtures.other-test/has-a-width}] baselines))
        (is (re-find #"Warning: the baseline record .* could not be read" output))))))

(deftest baseline-invalid-record-warns-and-runs-every-test
  (with-baseline-project
    (fn [root run]
      (run {})
      (let [file (baseline-record-file root)]
        (spit file (pr-str (assoc-in (edn/read-string (slurp file)) [:covered :test-ms] {:bad "time"}))))
      (forget-baseline-outcomes! root)
      (let [{:keys [baselines output]} (run {})]
        (is (= 1 (count baselines)))
        (is (str/includes? output "it holds no baseline record"))))))

(deftest baseline-key-failure-warns-and-runs-every-test
  (with-baseline-project
    (fn [root run]
      (run {})
      (forget-baseline-outcomes! root)
      (let [{:keys [baselines output]} (with-redefs [cache/runner-version #(throw (java.io.IOException. "cannot read runner"))]
                                         (run {}))]
        (is (= [#{'mutacio.fixtures.target-test/labels 'mutacio.fixtures.other-test/has-a-width}] baselines))
        (is (str/includes? output "Warning: the baseline key could not be made, so the run uses a full baseline: cannot read runner"))))))

(defn- check-baseline-file-edit [path]
  (with-baseline-project
    (fn [root run]
      (when (= path "resources/input.edn") (fixtures/write! root path "{:value 1}"))
      (run {})
      (spit (io/file root path) " " :append true)
      (let [{:keys [baselines reports]
             :as changed} (run {})
            fresh (run {:fresh true})]
        (is (= [#{'mutacio.fixtures.target-test/labels 'mutacio.fixtures.other-test/has-a-width}] baselines))
        (is (every? false? (map :baseline-reused? reports)))
        (is (= (baseline-outcomes fresh) (baseline-outcomes changed)))))))

(deftest source-byte-edit-runs-the-full-baseline
  (check-baseline-file-edit "src/mutacio/fixtures/target.clj"))

(deftest test-byte-edit-runs-the-full-baseline
  (check-baseline-file-edit "test/mutacio/fixtures/other_test.clj"))

(deftest resource-byte-edit-runs-the-full-baseline
  (check-baseline-file-edit "resources/input.edn"))

(deftest changed-timeout-runs-the-full-baseline
  (with-baseline-project
    (fn [_ run]
      (run {})
      (let [{:keys [baselines reports]} (run {:timeout 10000})]
        (is (= 1 (count baselines)))
        (is (every? false? (map :baseline-reused? reports)))))))

(deftest missing-baseline-record-runs-every-test
  (with-baseline-project
    (fn [root run]
      (run {})
      (.delete ^File (baseline-record-file root))
      (forget-baseline-outcomes! root)
      (let [{:keys [baselines reports]} (run {})]
        (is (= 1 (count baselines)))
        (is (every? false? (map :baseline-reused? reports)))))))

(deftest baseline-record-with-another-key-runs-every-test
  (with-baseline-project
    (fn [root run]
      (run {})
      (let [file (baseline-record-file root)]
        (spit file (pr-str (assoc-in (edn/read-string (slurp file)) [:key :sources] "other bytes"))))
      (forget-baseline-outcomes! root)
      (let [{:keys [baselines reports]} (run {})]
        (is (= 1 (count baselines)))
        (is (every? false? (map :baseline-reused? reports)))))))

(deftest reuse-keeps-the-whole-record-and-its-test-times
  (with-baseline-project
    (fn [root run]
      (run {})
      (let [file (baseline-record-file root)
            record (slurp file)]
        (forget-baseline-outcomes! root)
        (let [{:keys [reports baselines]} (run {})
              times (run/test-namespace-ms (get-in (edn/read-string record) [:covered :test-ms]))]
          (is (empty? baselines))
          (is (= record (slurp file)))
          (is (every? #(= times (:test-namespace-ms %)) reports))
          (is (every? :baseline-reused? reports)))))))

(deftest child-jvms-reuse-with-every-key-option
  (with-baseline-project
    (fn [root run]
      (let [this-jvm mutate/this-jvm
            options {:jvm-per-target true
                     :all-tests true
                     :timeout 10000
                     :test-nss '[mutacio.fixtures.other-test mutacio.fixtures.target-test]}]
        (with-redefs [mutate/this-jvm #(update (assoc (this-jvm) :dir (str root)) :classpath
                                               (fn [cp] (str (io/file root "src") File/pathSeparator (io/file root "test") File/pathSeparator cp)))]
          (let [first-run (run options)]
            (forget-baseline-outcomes! root)
            (let [{:keys [reports output]
                   :as reused} (run options)]
              (is (= (baseline-outcomes first-run) (baseline-outcomes reused)))
              (is (every? :baseline-reused? reports) output)
              (is (= 2 (count (re-seq #"Baseline: reused the record of 2 tests" output)))))))))))

(deftest fresh-per-target-jvms-refresh-the-baseline-once-and-run-every-mutant
  (with-baseline-project
    (fn [root run]
      (let [this-jvm mutate/this-jvm
            options {:jvm-per-target true
                     :fresh true}]
        (with-redefs [mutate/this-jvm #(update (assoc (this-jvm) :dir (str root)) :classpath
                                               (fn [cp] (str (io/file root "src") File/pathSeparator (io/file root "test") File/pathSeparator cp)))]
          (run options)
          (let [{:keys [reports output code]} (run options)]
            (is (= 1 code) output)
            (is (= [false true] (mapv :baseline-reused? reports)))
            (is (= 1 (count (re-seq #"to record which tests call each function" output))) output)
            (is (= 1 (count (re-seq #"Baseline: reused" output))) output)
            (is (every? #(nat-int? (:ms %)) (mapcat :mutants reports)))
            (is (every? #(nil? (:stopped %)) reports))))))))

(deftest fresh-per-target-jvms-do-not-reuse-a-pre-command-record-after-a-key-change
  (with-baseline-project
    (fn [root run]
      (let [generated (io/file root "resources/generated.edn")
            this-jvm mutate/this-jvm]
        (fixtures/write! root "resources/generated.edn" "same bytes")
        (edit-baseline-file! root 'mutacio.fixtures.target-test
                             #(str/replace % "(is (= :up" (str "(spit " (pr-str (str generated)) " \"same bytes\") (is (= :up")))
        (with-redefs [mutate/this-jvm #(update (assoc (this-jvm) :dir (str root)) :classpath
                                               (fn [cp] (str (io/file root "src") File/pathSeparator (io/file root "test") File/pathSeparator cp)))]
          (let [seed (run {:jvm-per-target true})]
            (is (= [false true] (mapv :baseline-reused? (:reports seed))))
            (is (.delete generated))
            (let [{:keys [code reports output]
                   :as fresh-run} (run {:jvm-per-target true
                                        :fresh true})]
              (is (= 1 code) output)
              (is (= [false false] (mapv :baseline-reused? reports)))
              (is (= 2 (count (re-seq #"to record which tests call each function" output))) output)
              (is (every? #(nil? (:stop-reason %)) reports))
              (is (= (baseline-outcomes seed) (baseline-outcomes fresh-run))))))))))

(deftest several-targets-share-one-baseline-and-skip-it-when-all-outcomes-are-cached
  (fixtures/with-temp-dir
    (fn [root]
      (with-shared-project "two-targets" root
        (fn [run]
          (let [targets '[mutacio.fixtures.target mutacio.fixtures.other]
                [code output] (run targets {})]
            (is (= 1 code) output)
            (is (= 1 (count (re-seq #"Baseline:" output))))
            (is (= 1 (count (re-seq #"Baseline passed" output))))
            (is (str/starts-with? output
                                  "Baseline: 2 tests in 2 namespaces, for mutacio.fixtures.target, mutacio.fixtures.other, to record which tests call each function …\n"))
            (doseq [[target test-sym] [['mutacio.fixtures.target 'mutacio.fixtures.target-test/labels]
                                       ['mutacio.fixtures.other 'mutacio.fixtures.other-test/has-a-width]]
                    :let [summary (edn/read-string (slurp (io/file root "reports" (str target ".edn"))))]]
              (is (= [[(str test-sym)]] (map :tests (:definitions summary))))
              (is (= [:subset] (vals (:tests-run summary)))))
            (let [[code cached] (run targets {})]
              (is (= 1 code))
              (is (not (str/includes? cached "Baseline")))
              (is (not (str/includes? cached ", timeout "))))
            (.delete (cache/cache-file (io/file root "cache") 'mutacio.fixtures.other))
            (let [[code mixed] (run targets {})]
              (is (= 1 code) mixed)
              (is (= 1 (count (re-seq #"Baseline:" mixed))))
              (is (str/includes? mixed "Baseline: reused the record of 2 tests."))
              (is (str/includes? mixed "All 2 mutants come from the last run, so no test runs."))
              (is (str/includes? mixed "of mutacio.fixtures.other in 1 definition against 2 test namespaces, timeout")))
            (let [[code fresh] (run targets {:fresh true})]
              (is (= 1 code) fresh)
              (is (= 1 (count (re-seq #"Baseline:" fresh)))))))))))

(deftest several-targets-keep-the-baseline-after-source-edits-with-iterate
  (fixtures/with-temp-dir
    (fn [root]
      (with-shared-project "two-targets" root
        (fn [run]
          (let [targets '[mutacio.fixtures.target mutacio.fixtures.other]]
            (let [strict-tests (fixtures/project-file "logs-result" (fixtures/project-path 'mutacio.fixtures.other-test))]
              (spit (io/file root (fixtures/project-path 'mutacio.fixtures.other-test)) strict-tests)
              (run/load-text 'mutacio.fixtures.other-test strict-tests))
            (run targets {})
            (let [source (io/file root (fixtures/project-path 'mutacio.fixtures.target))]
              (spit source (str (slurp source) "\n; a source edit\n")))
            (doseq [[asked expected] [[targets 1] [targets 0]]]
              (let [[code output] (run asked {:iterate true})
                    summary (edn/read-string (slurp (io/file root "reports/mutacio.fixtures.target.edn")))]
                (is (= 0 code) output)
                (is (= expected (count (re-seq #"Baseline:" output))))
                (is (str/includes? output "--iterate trusts the caught outcomes"))
                (is (not (str/includes? output "; running the rest.")))
                (is (= [["mutacio.fixtures.target-test/labels"]] (map :tests (:definitions summary))))
                (is (= [:subset] (vals (:tests-run summary))))))))))))

(deftest shared-baseline-keeps-the-file-guard-for-the-second-target
  (fixtures/with-temp-dir
    (fn [root]
      (.mkdirs (io/file root "logs"))
      (with-shared-project "logs-result" root
        (fn [run]
          (let [[code output] (run '[mutacio.fixtures.other mutacio.fixtures.target] {:all-tests true})
                first-report (edn/read-string (slurp (io/file root "reports/mutacio.fixtures.other.edn")))
                second-report (edn/read-string (slurp (io/file root "reports/mutacio.fixtures.target.edn")))]
            (is (= 2 code) output)
            (is (= 2 (get-in first-report [:totals :killed]))
                "the first target writes the same log bytes and finishes")
            (is (nil? (:stopped first-report)))
            (is (= [["up?/2:16/>->>=" :survived]] (map (juxt :id :outcome) (:mutants second-report)))
                "the second target may rewrite the same bytes after the first report")
            (is (= :files-changed (:stop-reason second-report)))
            (is (str/includes? (:stopped second-report)
                               "log.txt (the baseline wrote it too, and its bytes are not the same now)"))
            (is (= 1 (count (re-seq #"Baseline:" output))))))))))

(deftest a-stopped-run-writes-the-finished-and-stopped-targets
  (fixtures/with-temp-dir
    (fn [root]
      (.mkdirs (io/file root "logs"))
      (with-shared-project "logs-result" root
        (fn [run]
          (let [file (io/file root "run.edn")
                [code output] (run '[mutacio.fixtures.other mutacio.fixtures.target mutacio.fixtures.other]
                                   {:all-tests true
                                    :report (str file)})
                result (edn/read-string (slurp file))
                [finished stopped] (:targets result)]
            (is (= 2 code) output)
            (is (= '[mutacio.fixtures.other mutacio.fixtures.target] (mapv :target (:targets result))))
            (is (= 0 (:exit finished)))
            (is (nil? (:stopped finished)))
            (is (= 2 (:exit stopped)))
            (is (= :files-changed (:stop-reason stopped)))
            (is (str/includes? (:stopped stopped) "log.txt"))
            (is (= (:totals result) (merge-with + (:totals finished) (:totals stopped))))
            (is (= code (:exit result)))
            (is (nat-int? (:duration-ms result)))))))))

(deftest shared-recording-failure-makes-every-target-run-every-test
  (fixtures/with-temp-dir
    (fn [root]
      (with-shared-project "stored-function" root
        (fn [run]
          (let [[code output] (run '[mutacio.fixtures.target mutacio.fixtures.other]
                                   {:html (str (io/file root "pages"))})]
            (is (= 1 code) output)
            (is (= 1 (count (re-seq #"Baseline:" output))))
            (doseq [target '[mutacio.fixtures.target mutacio.fixtures.other]
                    :let [summary (edn/read-string (slurp (io/file root "reports" (str target ".edn"))))]]
              (is (str/includes? (:note summary) "Every mutant now runs all 3 tests"))
              (is (str/includes? (:note summary) "failed twice"))
              (is (str/includes? (:note summary) "test mutacio.fixtures.target-test/same-function failed."))
              (is (str/includes? output (:note summary)))
              (is (str/includes? (slurp (io/file root "pages" (str target ".html")))
                                 "Every mutant now runs all 3 tests, and none is reported as having no coverage."))
              (is (str/includes? (slurp (io/file root "pages" (str target ".html")))
                                 "test mutacio.fixtures.target-test/same-function failed."))
              (is (every? #{:every} (vals (:tests-run summary))))
              (is (zero? (get-in summary [:totals :no-coverage]))))))))))

(deftest narrow-run-does-not-mark-gaps-as-new-after-full-run
  (fixtures/with-temp-dir
    (fn [dir]
      (let [test-dir (io/file dir "test")
            report (str (io/file dir "report.edn"))
            html (str (io/file dir "report.html"))]
        (doseq [n '[mutacio.fixtures.target-test mutacio.fixtures.other-test]]
          (fixtures/write! dir (fixtures/project-path n) (fixtures/project-file "labels" (fixtures/project-path n))))
        (run-cli-on-labels dir
                           (fn [run]
                             (fixtures/with-namespaces "labels" '[mutacio.fixtures.other-test]
                               (fn []
                                 (let [[full-code full-output] (run "mutacio.fixtures.target" "--test-dir" (str test-dir) "-r" report)
                                       full (edn/read-string (slurp report))
                                       [code output] (run "mutacio.fixtures.target" "-t" "mutacio.fixtures.target-test"
                                                          "-r" report "--html" html)
                                       narrow (edn/read-string (slurp report))
                                       boundary #(some (fn [m] (when (= "positive?/2:32/>->>=" (:id m)) m)) (:mutants %))]
                                   (is (= 1 full-code) full-output)
                                   (is (= :killed (:outcome (boundary full))))
                                   (is (= 1 code) output)
                                   (is (= :survived (:outcome (boundary narrow))))
                                   (is (= {:not-compared :other-tests} (:progress narrow)))
                                   (is (every? #(nil? (:since-last-run %)) (:mutants narrow)))
                                   (is (= 1 (count (re-seq #"Not compared with the last run: it ran other tests\." output))))
                                   (is (str/includes? (slurp html) "Not compared with the last run: it ran other tests"))
                                   (is (not (str/includes? output "Since the last run:")))
                                   (is (not (str/includes? output "Closed:"))))))))))))

(deftest explicit-tests-warn-how-many-default-tests-they-leave-out
  (fixtures/with-temp-dir
    (fn [dir]
      (finding-only-in ["test"]
                       (fn []
                         (let [found (mutate/test-namespaces ["test"] "-test$")
                               output (with-out-str
                                        (is (= 2 (mutate/run-cli ["mutacio.no-such-target" "-t" (str (first found))]
                                                                 (str (io/file dir "applied.edn")) nil))))]
                           (is (= 1 (count (re-seq #"Warning: -t leaves out" output))))
                           (is (str/includes? output
                                              (str "Warning: -t leaves out " (dec (count found))
                                                   " test namespaces; a gap may be one that a left-out test closes.")))))))))

(deftest explicit-tests-do-not-warn-when-they-include-the-default-tests
  (fixtures/with-temp-dir
    (fn [dir]
      (finding-only-in ["test"]
                       (fn []
                         (let [found (mutate/test-namespaces ["test"] "-test$")
                               args (concat ["mutacio.no-such-target"] (mapcat #(vector "-t" (str %)) found))
                               output (with-out-str
                                        (is (= 2 (mutate/run-cli args (str (io/file dir "applied.edn")) nil))))]
                           (is (not (str/includes? output "Warning: -t leaves out")))))))))

(deftest default-test-search-does-not-warn-about-left-out-tests
  (fixtures/with-temp-dir
    (fn [dir]
      (finding-only-in ["test"]
                       (fn []
                         (let [output (with-out-str
                                        (is (= 2 (mutate/run-cli ["mutacio.no-such-target" "--test-dir" "test" "--test-regex" "main-test$"]
                                                                 (str (io/file dir "applied.edn")) nil))))]
                           (is (not (str/includes? output "Warning: -t leaves out")))))))))

(deftest several-targets-compare-with-their-own-last-tests
  (fixtures/with-temp-dir
    (fn [root]
      (with-shared-project "two-targets" root
        (fn [run]
          (run '[mutacio.fixtures.target] {:report (str (io/file root "first.edn"))})
          (run '[mutacio.fixtures.other] {:test-nss '[mutacio.fixtures.target-test]
                                          :report (str (io/file root "second.edn"))})
          (let [[code output] (run '[mutacio.fixtures.target mutacio.fixtures.other]
                                   {:test-nss '[mutacio.fixtures.target-test]})
                read-report #(edn/read-string (slurp (io/file root "reports" (str % ".edn"))))
                target (read-report 'mutacio.fixtures.target)
                other (read-report 'mutacio.fixtures.other)]
            (is (= 1 code) output)
            (is (= {:not-compared :other-tests} (:progress target)))
            (is (every? #(nil? (:since-last-run %)) (:mutants target)))
            (is (= 2 (get-in other [:progress :still-open])))
            (is (every? #(= :still-open (:since-last-run %)) (:mutants other)))
            (is (= 1 (count (re-seq #"Not compared with the last run:" output))))))))))

(deftest child-tests-do-not-repeat-the-left-out-tests-warning
  (fixtures/with-temp-dir
    (fn [dir]
      (finding-only-in ["test"]
                       (fn []
                         (let [output (with-out-str
                                        (is (= 2 (mutate/run-cli ["mutacio.no-such-target" "-t" "mutacio.main-test"]
                                                                 (str (io/file dir "applied.edn")) nil
                                                                 {:tests-selected? true}))))]
                           (is (not (str/includes? output "Warning: -t leaves out")))))))))

;; A new JVM of a run has these properties, and the runner's own tests call run-cli in it.
(deftest run-cli-ignores-the-child-properties-of-its-jvm
  (fixtures/with-temp-dir
    (fn [dir]
      (let [before (into {} (map (juxt identity #(System/getProperty %))) ["mutacio.child" "mutacio.tests-selected" "mutacio.baseline-targets" "mutacio.baseline-command"])
            seen (atom nil)]
        (try
          (System/setProperty "mutacio.baseline-command" "true")
          (System/setProperty "mutacio.child" "true")
          (System/setProperty "mutacio.tests-selected" "true")
          (System/setProperty "mutacio.baseline-targets" "[mutacio.fake-target]")
          (with-redefs [mutate/mutate (fn [_ _ options] (reset! seen options) 0)
                        mutate/found-targets (constantly ['a])]
            (let [output (with-out-str
                           (mutate/run-cli ["-t" "mutacio.main-test"] (str (io/file dir "applied.edn"))
                                           (str (io/file dir "cache"))))]
              (is (false? (:in-child? @seen)))
              (is (nil? (:baseline-targets @seen)))
              (is (nil? (:baseline-command @seen)))
              (is (str/includes? output "Warning: -t leaves out"))))
          (finally
            (doseq [[k v] before]
              (if v (System/setProperty k v) (System/clearProperty k)))))))))

(deftest generated-child-test-arguments-do-not-warn-about-left-out-tests
  (fixtures/with-temp-dir
    (fn [dir]
      (doseq [n two-targets]
        (fixtures/write! dir (fixtures/project-path n) (fixtures/project-file "two-targets" (fixtures/project-path n))))
      (let [jvm {:java (str (io/file (System/getProperty "java.home") "bin" "java"))
                 :classpath (str/join File/pathSeparator
                                      [(io/file dir "src") (io/file dir "test")
                                       (mutate/absolute-classpath (System/getProperty "java.class.path"))])
                 :dir (str dir)}
            output (with-out-str
                     (is (= 1 (mutate/mutate-in-children jvm '[mutacio.fixtures.target mutacio.fixtures.other]
                                                         '[mutacio.fixtures.target-test] {:cache-dir (str (io/file dir "cache"))}))))]
        (is (not (str/includes? output "Warning: -t leaves out")))))))

(deftest each-child-finishes-on-its-own-stuck-last-mutant
  (fixtures/with-temp-dir
    (fn [dir]
      (let [jvm {:java (str (io/file (System/getProperty "java.home") "bin" "java"))
                 :jvm-options []
                 :classpath (str/join File/pathSeparator
                                      [(-> (io/file "test-projects/last-loop/src") .getAbsolutePath)
                                       (-> (io/file "test-projects/last-loop/test") .getAbsolutePath)
                                       (mutate/absolute-classpath (System/getProperty "java.class.path"))])
                 :dir (str dir)}
            reports (io/file dir "reports")
            code (atom nil)
            output (with-out-str
                     (reset! code (mutate/mutate-in-children jvm
                                                             '[mutacio.fixtures.target mutacio.fixtures.other]
                                                             '[mutacio.fixtures.target-test mutacio.fixtures.other-test]
                                                             {:cache-dir (str (io/file dir "cache"))
                                                              :timeout 1000
                                                              :report (str reports)})))
            first-run (edn/read-string (slurp (io/file reports "mutacio.fixtures.target.edn")))
            last-run (edn/read-string (slurp (io/file reports "mutacio.fixtures.other.edn")))]
        (is (= 1 @code) output)
        (is (= 1 (get-in first-run [:totals :timeout])))
        (is (true? (-> first-run :mutants last :stuck?)))
        (is (nil? (:stopped first-run)))
        (is (nil? (:stop-reason first-run)))
        (is (= 0 (report/exit-code last-run)))))))

(deftest mutants-that-run-have-times-and-cached-mutants-have-none
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-project "labels"
        (fn []
          (let [file (io/file dir "cache.edn")
                [ran] (run-cached file fixtures/target-tests)
                [cached] (run-cached file fixtures/target-tests)]
            (is (seq (:mutants ran)))
            (is (every? #(nat-int? (:ms %)) (:mutants ran)))
            (is (= (count (:mutants ran)) (count (:mutants cached))))
            (is (not-any? #(contains? % :ms) (:mutants cached)))))))))

(deftest baseline-time-is-present-only-when-the-baseline-ran
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-project "labels"
        (fn []
          (let [file (io/file dir "cache.edn")
                report-file (str (io/file dir "report.edn"))
                [ran] (run-cached file fixtures/target-tests {:report report-file})
                written (edn/read-string (slurp report-file))
                [cached] (run-cached file fixtures/target-tests {:report report-file})]
            (is (nat-int? (:baseline-ms ran)))
            (is (= (:baseline-ms ran) (:baseline-ms written)))
            (is (= [{:ms (:duration-ms ran)
                     :baseline-ms (:baseline-ms ran)
                     :baseline-reused? false
                     :start :first}] (:jvms written)))
            (is (not (contains? cached :baseline-ms)))
            (is (= [{:ms (:duration-ms cached)
                     :baseline-ms 0
                     :baseline-reused? false
                     :start :first}] (:jvms cached)))
            (is (not (contains? (edn/read-string (slurp report-file)) :baseline-ms)))))))))

(deftest plan-check-times-are-recorded-per-definition
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-project "plan-timing"
        (fn []
          (let [report-file (str (io/file dir "report.edn"))
                [ran] (run-cached (fixtures/target-of "plan-timing") (io/file dir "cache.edn")
                                  (fixtures/tests-of "plan-timing") {:report report-file})
                written (edn/read-string (slurp report-file))]
            (is (= {"positive?" :subset
                    "negative?" :subset}
                   (:tests-run ran)))
            (is (= #{"positive?" "negative?"} (-> written :plan-ms keys set)))
            (is (every? nat-int? (vals (:plan-ms written))))
            (is (= (:plan-ms ran) (:plan-ms written)))
            (is (= (:plan-stages ran) (:plan-stages written)))
            (doseq [[def-name stages] (:plan-stages written)]
              (is (= (vec (range 1 (inc (count stages)))) (mapv :stage stages)))
              (is (= (get-in written [:plan-ms def-name]) (reduce + (map :ms stages)))))
            (is (= #{"positive?" "negative?"} (-> written :plan-stages keys set)))))))))

(deftest reused-outcomes-have-no-plan-check-times
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-project "plan-timing"
        (fn []
          (let [source (fixtures/target-of "plan-timing")
                tests (fixtures/tests-of "plan-timing")
                file (io/file dir "cache.edn")
                report-file (str (io/file dir "report.edn"))
                [ran] (run-cached source file tests {:report report-file})
                [cached output] (run-cached source file tests {:report report-file})
                entries (filter map? (tree-seq coll? seq (edn/read-string (slurp file))))]
            (is (= #{"positive?" "negative?"} (-> ran :plan-ms keys set)))
            (is (seq (:mutants cached)))
            (is (= (count (:mutants ran)) (count (:mutants cached))))
            (is (str/includes? output "so no test runs."))
            (is (not (contains? cached :plan-ms)))
            (is (not (contains? (edn/read-string (slurp report-file)) :plan-ms)))
            (is (not-any? #(some (partial contains? %) [:plan-ms :prepare-ms :load-ms]) entries))))))))

(deftest target-report-records-preparation-and-loading-times
  (fixtures/with-temp-dir
    (fn [dir]
      (run-cli-on-labels dir
                         (fn [run]
                           (let [file (str (io/file dir "report.edn"))]
                             (dotimes [_ 2]
                               (let [[code output] (run "mutacio.fixtures.target" "-t" "mutacio.fixtures.target-test" "-r" file)
                                     written (edn/read-string (slurp file))]
                                 (is (= 1 code) output)
                                 (is (nat-int? (:prepare-ms written)))
                                 (is (nat-int? (:load-ms written)))
                                 (is (nat-int? (:test-load-ms written)))
                                 (is (not (contains? written :plan-ms)))))))))))

(deftest preparation-time-includes-reading-the-source
  (fixtures/with-temp-dir
    (fn [dir]
      (run-cli-on-labels dir
                         (fn [run]
                           (let [file (str (io/file dir "report.edn"))
                                 read-file slurp]
                             (with-redefs [slurp (fn [f & opts]
                                                   (when (str/ends-with? (str f) "target.clj")
                                                     (Thread/sleep 150))
                                                   (apply read-file f opts))]
                               (run "mutacio.fixtures.target" "-t" "mutacio.fixtures.target-test" "-r" file))
                             (is (<= 150 (:prepare-ms (edn/read-string (slurp file)))))))))))

(deftest a-target-without-a-handoff-counts-setup-in-its-only-jvm
  (fixtures/with-temp-dir
    (fn [dir]
      (run-cli-on-two-targets dir
                              (fn [run]
                                (let [file (io/file dir "run.edn")
                                      load-namespaces mutate/load-namespaces]
                                  (with-redefs [mutate/load-namespaces (fn [& args]
                                                                         (Thread/sleep 150)
                                                                         (apply load-namespaces args))]
                                    (let [[code output] (run "mutacio.fixtures.target" "-r" (str file))
                                          written (edn/read-string (slurp file))
                                          [jvm] (:jvms written)]
                                      (is (= 0 code) output)
                                      (is (= [{:ms (:duration-ms written)
                                               :baseline-ms (:baseline-ms written)
                                               :baseline-reused? false
                                               :start :first}] (:jvms written)))
                                      (is (<= (+ 150 (:baseline-ms jvm)) (:ms jvm)))))))))))

(deftest a-target-given-twice-keeps-its-first-load-time
  (let [loads (atom 0)
        load-ms (with-redefs [require (fn [_] (when (= 1 (swap! loads inc)) (Thread/sleep 60)))]
                  (mutate/load-namespaces '[my.app my.app] []))]
    (is (<= 60 (get load-ms 'my.app)))))

(deftest cache-keeps-outcomes-without-this-runs-times
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-project "labels"
        (fn []
          (let [file (io/file dir "cache.edn")
                [ran] (run-cached file fixtures/target-tests)
                entries (filter map? (tree-seq coll? seq (edn/read-string (slurp file))))]
            (is (every? #(contains? % :ms) (:mutants ran)))
            (is (seq (:results (edn/read-string (slurp file)))))
            (is (not-any? #(some (partial contains? %) [:ms :baseline-ms :plan-ms :prepare-ms :load-ms]) entries))))))))

(deftest every-target-report-keeps-the-shared-baseline-time
  (fixtures/with-temp-dir
    (fn [root]
      (with-shared-project "two-targets" root
        (fn [run]
          (let [targets '[mutacio.fixtures.target mutacio.fixtures.other]
                read-reports #(mapv (fn [target] (edn/read-string (slurp (io/file root "reports" (str target ".edn"))))) targets)]
            (run targets {})
            (let [[first-report second-report] (read-reports)]
              (is (nat-int? (:baseline-ms first-report)))
              (is (= (:baseline-ms first-report) (:baseline-ms second-report))))
            (run targets {})
            (is (not-any? #(contains? % :baseline-ms) (read-reports)))
            (.delete (cache/cache-file (io/file root "cache") 'mutacio.fixtures.other))
            (run targets {})
            (let [[cached ran] (read-reports)]
              (is (nat-int? (:baseline-ms cached)))
              (is (= (:baseline-ms cached) (:baseline-ms ran)))
              (is (not-any? #(contains? % :ms) (:mutants cached)))
              (is (every? #(nat-int? (:ms %)) (:mutants ran))))))))))

(defn- run-restart-project
  ([dir args] (run-restart-project dir args "run.edn"))
  ([dir args report-path]
   (run-restart-project dir args report-path "middle-loop"))
  ([dir args report-path project]
   (doseq [n two-targets]
     (fixtures/write! dir (fixtures/project-path n)
                      (fixtures/project-file project (fixtures/project-path n))))
   (let [jvm (assoc (mutate/this-jvm)
                    :classpath (str/join File/pathSeparator
                                         [(io/file dir "src") (io/file dir "test")
                                          (mutate/absolute-classpath (System/getProperty "java.class.path"))])
                    :dir (str dir))
         report-file (io/file dir report-path)
         command (concat [(:java jvm) (str "-Dmutacio.lock-dir=" (System/getProperty "mutacio.lock-dir")) "-cp" (:classpath jvm) "clojure.main" "-m" "mutacio.main"]
                         args ["--timeout" "300" "--show-test-output" "-r" (str report-file)])
         process (-> (ProcessBuilder. ^java.util.List command)
                     mutate/without-option-variables
                     (.directory dir)
                     (.redirectErrorStream true)
                     .start)
         output (future (slurp (.getInputStream process)))
         pid (.pid process)]
     (try
       (is (.waitFor process 120 java.util.concurrent.TimeUnit/SECONDS)
           "the run ended")
       {:exit (.exitValue process)
        :out @output
        :pid pid
        :report (when (.isFile report-file) (edn/read-string (slurp report-file)))}
       (finally (.destroyForcibly process))))))

(deftest a-stuck-test-keeps-its-runner-stubs-out-of-the-handoff-and-cache
  (fixtures/with-temp-dir
    (fn [dir]
      (let [{:keys [exit out pid report]} (run-restart-project dir ["mutacio.fixtures.target" "mutacio.fixtures.other" "--fresh"] "run.edn" "handoff-redefs")
            [target other] (:targets report)
            file (io/file dir ".mutate-cache/mutacio.fixtures.target.edn")
            cached (when (.isFile file) (edn/read-string (slurp file)))]
        (is (= 0 exit) out)
        (is (every? #(nil? (:stopped %)) [target other]))
        (is (= '[mutacio.fixtures.target mutacio.fixtures.other] (mapv :target (:targets report))))
        (is (= ["done?/3:16/body->nil" "done?/3:16/true->false"] (:restarts target)))
        (is (= [3 1] (mapv #(get-in % [:totals :mutants]) [target other])))
        (is (= [:timeout :timeout :killed] (mapv :outcome (:mutants target))))
        (is (some? cached))
        (is (= (->> target :mutants (map :id) set) (-> cached :results keys set)))
        (is (str/includes? out "Reused the last run's outcome for 2 of 3 mutants"))
        (is (not (str/includes? out "disk full")))
        (is (re-find #"Later mutant ran in JVM \d+" out))
        (is (not (str/includes? out (str "Later mutant ran in JVM " pid))))))))

(deftest a-handoff-file-change-keeps-test-stubs-out-of-cache-removal
  (fixtures/with-temp-dir
    (fn [dir]
      (spit (io/file dir "change-during-handoff") "change a file in the child's baseline")
      (let [{:keys [exit out report]} (run-restart-project dir ["mutacio.fixtures.target" "mutacio.fixtures.other"] "run.edn" "handoff-redefs")
            [target] (:targets report)
            file (io/file dir ".mutate-cache/mutacio.fixtures.target.edn")
            cached (when (.isFile file) (edn/read-string (slurp file)))]
        (is (= 2 exit) out)
        (is (= :files-changed (:stop-reason target)))
        (is (str/includes? (str (:stopped target)) "changed.txt"))
        (is (= 1 (count (:targets report))))
        (is (some? cached))
        (is (not (contains? (:results cached) "done?/3:16/body->nil")))
        (is (contains? (:results cached) "done?/3:16/true->false"))
        (is (not (str/includes? out "disk full")))))))

(def ^:private middle-loop-targets
  ["mutacio.fixtures.target/before" "mutacio.fixtures.target/loop1" "mutacio.fixtures.target/after"])

(deftest fresh-handoff-reuses-the-new-baseline-in-the-replacement-and-later-target
  (fixtures/with-temp-dir
    (fn [dir]
      (let [args (conj middle-loop-targets "mutacio.fixtures.other" "--fresh")]
        (run-restart-project dir args)
        (doseq [target '[mutacio.fixtures.target mutacio.fixtures.other]
                :let [file (cache/cache-file (io/file dir ".mutate-cache") target)]]
          (spit file (pr-str (update (edn/read-string (slurp file)) :results
                                     #(update-vals % (fn [result] (assoc result :outcome :passed)))))))
        (let [{:keys [exit out report]} (run-restart-project dir args)
              [target other] (:targets report)]
          (is (= 0 exit) out)
          (is (not (str/includes? out "it holds no cache")) out)
          (is (= 1 (count (re-seq #"to record which tests call each function" out))) out)
          (is (= 2 (count (re-seq #"Baseline: reused" out))) out)
          (is (every? true? (map :baseline-reused? [target other])))
          (is (= [false true] (mapv :baseline-reused? (:jvms target))))
          (is (= ["loop1/4:16/body->nil"] (:restarts target)))
          (is (= [:killed :timeout :killed] (mapv :outcome (:mutants target))))
          (is (= [:killed] (mapv :outcome (:mutants other))))
          (is (nat-int? (-> other :mutants first :ms)))
          (is (every? #(nil? (:stopped %)) [target other])))))))

(deftest handoff-loads-baseline-targets-in-the-original-order
  (fixtures/with-temp-dir
    (fn [dir]
      (let [{:keys [exit out report]} (run-restart-project dir (conj middle-loop-targets "mutacio.fixtures.other") "run.edn" "handoff-load-order")
            [target other] (:targets report)]
        (is (= 1 exit) out)
        (is (= 1 (count (re-seq #"to record which tests call each function" out))) out)
        (is (true? (:baseline-reused? target)))
        (is (true? (:baseline-reused? other)))
        (is (= [:killed :survived] (mapv :outcome (:mutants other))))
        (is (nil? (:stopped other)))
        (is (= :timeout (-> target :mutants second :outcome)))))))

(deftest child-resumes-after-a-stuck-middle-mutant
  (fixtures/with-temp-dir
    (fn [dir]
      (let [{:keys [exit out report]} (run-restart-project dir (conj middle-loop-targets "--jvm-per-target" "--fresh"))]
        (is (= 1 (count (re-seq #"to record which tests call each function" out))) out)
        (is (true? (:baseline-reused? report)))
        (is (= 0 exit) out)
        (is (= {:mutants 3
                :killed 2
                :survived 0
                :no-coverage 0
                :unviable 0
                :timeout 1}
               (:totals report)))
        (is (= ["loop1/4:16/body->nil"] (:restarts report)))
        (is (= [:jvm-per-target :stuck-mutant] (mapv :start (:jvms report))))
        (is (= [false true] (mapv :baseline-reused? (:jvms report))))
        (is (= (:duration-ms report) (->> report :jvms (map :ms) (reduce +))))
        (doseq [jvm (:jvms report)]
          (is (nat-int? (:baseline-ms jvm)))
          (is (<= (:baseline-ms jvm) (:ms jvm))))
        (is (< (get-in report [:jvms 1 :ms]) (:duration-ms report)))
        (is (= [[:killed nil] [:timeout true] [:killed nil]] (map (juxt :outcome :stuck?) (:mutants report))))
        (is (empty? (:unreached report)))
        (is (nil? (:stopped report)))
        (is (= 0 (:exit report)))
        (is (= 2 (count (re-seq #"Baseline:" out))))
        (is (str/includes? out "Reused the last run's outcome for 2 of 3 mutants"))
        (is (str/includes? out "started 1 new JVM after stuck mutants: loop1/4:16/body->nil."))))))

(deftest plain-run-hands-the-rest-to-children-after-a-stuck-middle-mutant
  (fixtures/with-temp-dir
    (fn [dir]
      (let [{:keys [exit out pid report]} (run-restart-project dir (conj middle-loop-targets "mutacio.fixtures.other"))
            [target other] (:targets report)]
        (is (= 1 (count (re-seq #"to record which tests call each function" out))) out)
        (is (true? (:baseline-reused? target)))
        (is (= 0 exit) out)
        (is (= {:mutants 4
                :killed 3
                :survived 0
                :no-coverage 0
                :unviable 0
                :timeout 1}
               (:totals report)))
        (is (= '[mutacio.fixtures.target mutacio.fixtures.other] (mapv :target (:targets report))))
        (is (= ["loop1/4:16/body->nil"] (:restarts target)))
        (is (= [] (:restarts other)))
        (is (= [:first :stuck-mutant] (mapv :start (:jvms target))))
        (is (= [:first :stuck-mutant] (mapv :start (:jvms other))))
        (is (= [false true] (mapv :baseline-reused? (:jvms target))))
        (is (<= 300 (get-in target [:jvms 0 :ms])))
        (is (<= (get-in target [:jvms 0 :baseline-ms]) (get-in target [:jvms 0 :ms])))
        (is (= (get-in target [:jvms 0 :baseline-ms]) (get-in other [:jvms 0 :baseline-ms])))
        (doseq [summary [target other]]
          (is (= (:duration-ms summary) (->> summary :jvms (map :ms) (reduce +))))
          (is (< (get-in summary [:jvms 1 :ms]) (:duration-ms summary))))
        (is (= [3 1] (mapv #(get-in % [:totals :mutants]) (:targets report))))
        (is (every? #(nil? (:stopped %)) (:targets report)))
        (is (= 0 (:exit report)))
        (is (= 3 (count (re-seq #"Baseline:" out))))
        (is (re-find #"Later mutant ran in JVM \d+" out))
        (is (not (str/includes? out (str "Later mutant ran in JVM " pid))))
        (is (str/includes? out "started 1 new JVM after stuck mutants: loop1/4:16/body->nil."))))))

(deftest stuck-mutants-stop-a-target-after-five-new-jvms
  (fixtures/with-temp-dir
    (fn [dir]
      (let [{:keys [exit out report]} (run-restart-project dir ["mutacio.fixtures.target" "--jvm-per-target"])]
        (is (= 2 exit) out)
        (is (= 5 (count (:restarts report))))
        (is (= (mapv #(str "loop" % "/" (+ 3 %) ":16/body->nil") (range 1 6)) (:restarts report)))
        (is (= 6 (get-in report [:totals :timeout])))
        (is (= 7 (get-in report [:totals :mutants])))
        (is (= [{:def "loop7"
                 :mutants 1}
                {:def "after"
                 :mutants 1}] (:unreached report)))
        (is (= :stuck (:stop-reason report)))
        (is (= 2 (:exit report)))
        (is (= 6 (count (re-seq #"Baseline:" out))))
        (is (str/includes? out "started 5 new JVMs after stuck mutants:"))))))

(deftest a-file-change-starts-no-new-jvm
  (fixtures/with-temp-dir
    (fn [dir]
      (let [run-project run-restart-project]
        (with-redefs [fixtures/project-file (let [project-file fixtures/project-file]
                                              (fn [project path]
                                                (if (= path "test/mutacio/fixtures/target_test.clj")
                                                  (str/replace (project-file project path {})
                                                               "(is (= :before (target/before)))"
                                                               "(when (nil? (target/before)) (spit \"changed.txt\" \"changed\"))")
                                                  (project-file project path {}))))]
          (let [{:keys [exit out report]} (run-project dir (conj middle-loop-targets "mutacio.fixtures.other" "--jvm-per-target"))
                [target] (:targets report)]
            (is (= 2 exit) out)
            (is (= :files-changed (:stop-reason target)))
            (is (= [] (:restarts target)))
            (is (= 1 (count (:targets report))))
            (is (= 1 (count (re-seq #"Baseline:" out))))
            (is (not (str/includes? out "new JVM")))))))))

(deftest a-stopping-handoff-counts-the-guard-and-cache-rewrite-in-the-command-jvm
  (let [jvm {:ms 120
             :baseline-ms 70
             :baseline-reused? false
             :start :first}
        stuck {:totals (totals-of 1 0 0)
               :stop-reason :stuck
               :stuck-mutant "a"
               :duration-ms 120
               :jvms [jvm]}
        forgotten (atom [])
        children (atom 0)
        options {:handoff-guard {:root "."}
                 :handoff-mutant "a"
                 :cache-dir "unused-cache"
                 ::mutate/handoff-functions
                 {:look (fn [_]
                          (Thread/sleep 150)
                          [["changed.txt" :added]])
                  :forget! (fn [_ mutant]
                             (Thread/sleep 100)
                             (swap! forgotten conj mutant))
                  :mutate-in-child (fn [& _] (swap! children inc))}}
        summary (binding [*out* (StringWriter.)]
                  (mutate/resume-target :jvm 'a '[a-test] options true stuck))
        [entry] (:jvms summary)]
    (is (= :files-changed (:stop-reason summary)))
    (is (= [{:id "a"}] @forgotten))
    (is (zero? @children))
    (is (= [] (:restarts summary)))
    (is (= 1 (count (:jvms summary))))
    (is (= jvm (assoc entry :ms 120)))
    (is (<= 370 (:ms entry)))
    (is (= (:ms entry) (:duration-ms summary)))))

(deftest a-handoff-counts-parent-checks-without-counting-the-child-wait-again
  (let [parent {:ms 120
                :baseline-ms 70
                :baseline-reused? false
                :start :first}
        child {:ms 400
               :baseline-ms 5
               :baseline-reused? true
               :start :stuck-mutant}
        stuck {:totals (totals-of 1 0 0)
               :stop-reason :stuck
               :stuck-mutant "a"
               :duration-ms 120
               :jvms [parent]}
        checks (atom 0)
        children (atom 0)
        options {::mutate/handoff-functions
                 {:handoff-stop (fn [& _] (swap! checks inc) nil)
                  :mutate-in-child (fn [& _]
                                     (swap! children inc)
                                     {:totals (totals-of 1 1 0)
                                      :jvms [child]})}}]
    (with-redefs [report/with-duration (fn [summary _] (assoc summary :duration-ms 25))]
      (let [summary (mutate/resume-target :jvm 'a '[a-test] options true stuck)]
        (is (= 2 @checks))
        (is (= 1 @children))
        (is (= ["a"] (:restarts summary)))
        (is (= [(update parent :ms + 50) child] (:jvms summary)))
        (is (= 570 (:duration-ms summary)))))))

(deftest resumed-target-keeps-only-the-last-report-and-records-each-replacement
  (fixtures/with-temp-dir
    (fn [dir]
      (let [stuck {:totals (totals-of 1 1 0)
                   :stopped "stuck"
                   :stop-reason :stuck
                   :stuck-mutant "a"
                   :duration-ms 120
                   :jvms [{:ms 120
                           :baseline-ms 70
                           :baseline-reused? false
                           :start :jvm-per-target}]}
            stuck-again (assoc stuck :stuck-mutant "b")
            finished {:totals (totals-of 3 2 1)
                      :exit 1
                      :mutants [:last-jvm]
                      :duration-ms 30
                      :jvms [{:ms 30
                              :baseline-ms 5
                              :baseline-reused? true
                              :start :jvm-per-target}]}
            reports (atom [stuck stuck-again finished])
            calls (atom [])
            options {:cache-dir (str (io/file dir "cache"))
                     :fresh true
                     :baseline-command "given-command"
                     :iterate true
                     :timeout 42
                     :defs ["f"]
                     :report (str (io/file dir "report.edn"))
                     ::mutate/handoff-functions
                     {:mutate-in-child (fn [& args]
                                         (swap! calls conj args)
                                         (when (empty? @reports)
                                           (throw (ex-info "No child report left in this test." {})))
                                         (let [summary (first @reports)]
                                           (swap! reports rest)
                                           summary))}}]
        (let [summary (mutate/resume-target :jvm 'a '[a-test] options true nil)]
          (is (= (assoc finished :restarts ["a" "b"] :duration-ms 270 :jvms [(first (:jvms stuck)) (-> stuck-again :jvms first (assoc :start :stuck-mutant)) (-> finished :jvms first (assoc :start :stuck-mutant))]) summary))
          (is (not (.exists (io/file (:report options))))
              "resuming returns a result; the caller writes it")
          (is (= 1 (report/exit-code summary)))
          (is (= [[:jvm 'a '[a-test] options true]
                  [:jvm 'a '[a-test] options true]
                  [:jvm 'a '[a-test] options true]] @calls)))
        (reset! calls [])
        (reset! reports (conj (mapv #(assoc stuck :stuck-mutant (str %)) (range 6)) finished))
        (let [summary (mutate/resume-target :jvm 'a '[a-test] options true nil)]
          (is (= 6 (count @calls)))
          (is (= ["0" "1" "2" "3" "4"] (:restarts summary)))
          (is (= "5" (:stuck-mutant summary)))
          (is (= 2 (report/exit-code summary))))))))

(deftest fresh-resume-target-gives-each-child-the-same-new-command-id
  (let [commands (atom [])
        properties ["mutacio.child" "mutacio.folder-lock" "mutacio.baseline-command"]
        previous (into {} (map (fn [k] [k (System/getProperty k)])) properties)
        stuck {:totals (totals-of 1 1 0)
               :stop-reason :stuck
               :stuck-mutant "a"}
        done {:totals (totals-of 2 2 0)}
        options {:fresh true
                 ::mutate/handoff-functions
                 {:mutate-in-child (fn [_ _ _ options _]
                                     (System/setProperty "mutacio.baseline-command" (:baseline-command options))
                                     (swap! commands conj (:baseline-command (mutate/command-jvm)))
                                     (case (count @commands)
                                       (1 3) stuck
                                       (2 4) done
                                       (throw (AssertionError. "Unexpected child invocation."))))}}]
    (try
      (System/setProperty "mutacio.child" "true")
      (System/clearProperty "mutacio.folder-lock")
      (dotimes [_ 2]
        (with-out-str
          (is (= 0 (report/exit-code (mutate/resume-target {} 'a [] options true nil))))))
      (is (= 4 (count @commands)))
      (doseq [children (partition 2 @commands)]
        (is (every? some? children))
        (is (apply = children)))
      (is (not= (first @commands) (nth @commands 2)))
      (finally
        (doseq [[k v] previous]
          (if v (System/setProperty k v) (System/clearProperty k)))))))

(defn- with-replacement-cache
  "Run real cache planning and recording with a fake stuck mutant and fake child JVMs."
  [{:keys [fresh write-mode in-parent? final-loop? finish? replace-entry?]} expected-exit f]
  (fixtures/with-temp-dir
    (fn [root]
      (let [source (str "(ns a)\n(defn f [] :f)\n(defn g [] :g)\n"
                        (when-not fresh "(defn h [] :h)\n"))
            file (doto (io/file root "source.clj") (spit source))
            cache-dir (str (io/file root "cache"))
            path #(cache/cache-file cache-dir %)
            selected (:selected (mutate/prepare-source file source {}))
            ids (mapv :id selected)
            attempts (atom {})
            children (atom [])
            failed-writes (atom 0)
            entry-before-replacement (atom nil)
            replaced-entry (atom nil)
            key (cache/run-key {:sources "same"
                                :runner "same"
                                :test-nss []})
            record! cache/record!
            options {:cache-dir cache-dir
                     :fresh fresh
                     :timeout 25
                     :machine-wait-ms 0
                     :core-wait-ms 0
                     :report (str (io/file root "run.edn"))
                     :defs-by-target (when final-loop? {'a ["f"]})}]
        (with-redefs [cache/project-key (fn [& _] key)
                      mutate/source-file (constantly file)
                      mutate/load-namespaces (constantly {})
                      mutate/shared-baseline (fn [& _] {:ms 1})
                      cache/record! (fn [store & args]
                                      (apply record! (cond-> store
                                                       (and (= :failed write-mode)
                                                            (= (path 'a) (:path store))
                                                            (= 1 (count (get @attempts 'a))))
                                                       (assoc :write-whole (fn [& _]
                                                                             (swap! failed-writes inc)
                                                                             (throw (IOException. "disk full")))))
                                             args))
                      run/run-all (fn [{:keys [target on-result more-mutants?]} mutants]
                                    (swap! attempts update target (fnil conj []) (mapv :id mutants))
                                    (let [looped? (and (not finish?) (= 'a target) (= 1 (count (get @attempts target))))
                                          stuck? (and looped? (or (next mutants) more-mutants?))
                                          results (if looped?
                                                    (when (not= :none write-mode)
                                                      [(assoc (first mutants) :outcome :timeout :stuck? true :ms 1)])
                                                    (mapv #(assoc % :outcome :failed :ms 1) mutants))]
                                      (run! on-result results)
                                      (cond-> {:results results}
                                        stuck? (assoc :stopped "stuck"
                                                      :stop-reason :stuck
                                                      :stuck-mutant (first ids)
                                                      :unreached [{:def "g"
                                                                   :mutants (dec (count mutants))}]))))
                      mutate/run-child (fn [jvm args report-file]
                                         (when (>= (count @children) (cond finish? 0 in-parent? 2 :else 3))
                                           (throw (AssertionError. "Unexpected child invocation.")))
                                         (let [target (symbol (first args))
                                               defs (keep (fn [[flag value]] (when (= "-d" flag) value)) (partition 2 1 args))
                                               fresh (boolean (some #{"--fresh"} args))
                                               command (:baseline-command jvm)
                                               child-options {:fresh fresh
                                                              :timeout 25
                                                              :machine-wait-ms 0
                                                              :core-wait-ms 0
                                                              :defs defs
                                                              :baseline-command command
                                                              :cache (cache/project-cache cache-dir root target [] {:baseline-command command})
                                                              :baseline-result {:ms 1}
                                                              :in-child? true}
                                               _ (swap! children conj {:target target
                                                                       :fresh fresh
                                                                       :command command})
                                               _ (when (and (= 'a target) (= 2 (count @children)))
                                                   (reset! entry-before-replacement (edn/read-string (slurp (path target)))))
                                               _ (when (and replace-entry? (= 2 (count @children)))
                                                   (let [entry (edn/read-string (slurp (path target)))
                                                         foreign-command (str (java.util.UUID/randomUUID))]
                                                     (reset! replaced-entry entry)
                                                     (spit (path target)
                                                           (pr-str (-> entry
                                                                       (assoc :baseline-command foreign-command)
                                                                       (update :results update-vals #(assoc % :outcome :passed)))))))
                                               summary (mutate/mutate-source target file source [] child-options)]
                                           (spit report-file (pr-str summary))
                                           {:exit (report/exit-code summary)}))]
          (doseq [target '[a b]]
            (let [store (cache/open! (assoc (cache/project-cache cache-dir root target [] {:baseline-command "older-command"}) :fresh true))]
              (doseq [mutant (if fresh selected (take-last 1 selected))]
                (record! store (assoc mutant :outcome :passed) {} nil))))
          (let [seeded-entry (edn/read-string (slurp (path 'a)))
                {:keys [result out]} (fixtures/capture-console
                                      #(if in-parent?
                                         (mutate/mutate '[a b] [] options)
                                         (mutate/mutate-in-children {} '[a b] [] options)))
                report (edn/read-string (slurp (:report options)))
                caches (mapv #(edn/read-string (slurp (path %))) '[a b])]
            (is (= expected-exit result) out)
            (f {:ids ids
                :attempts @attempts
                :children @children
                :failed-writes @failed-writes
                :seeded-entry seeded-entry
                :entry-before-replacement @entry-before-replacement
                :replaced-entry @replaced-entry
                :report report
                :caches caches})))))))

(deftest fresh-replacement-runs-mutants-when-the-stuck-jvm-wrote-no-cache
  (with-replacement-cache {:fresh true
                           :write-mode :none}
    0
    (fn [{:keys [ids attempts children report]}]
      (is (= [ids ids] (get attempts 'a)))
      (is (= [ids] (get attempts 'b)))
      (is (= [true true true] (mapv :fresh children)))
      (is (= [:killed :killed] (mapv :outcome (-> report :targets first :mutants)))))))

(deftest fresh-replacement-runs-mutants-when-every-cache-write-failed
  (with-replacement-cache {:fresh true
                           :write-mode :failed}
    0
    (fn [{:keys [ids attempts children report failed-writes seeded-entry entry-before-replacement]}]
      (is (= 1 failed-writes))
      (is (= seeded-entry entry-before-replacement))
      (is (= [ids ids] (get attempts 'a)))
      (is (= [true true true] (mapv :fresh children)))
      (is (= [:killed :killed] (mapv :outcome (-> report :targets first :mutants)))))))

(deftest fresh-replacement-reuses-only-outcomes-this-command-wrote
  (with-replacement-cache {:fresh true
                           :write-mode :success}
    0
    (fn [{:keys [ids attempts children report caches]}]
      (is (= [ids (subvec ids 1)] (get attempts 'a)))
      (is (= [ids] (get attempts 'b)))
      (is (= [true true true] (mapv :fresh children)))
      (is (= [:timeout :killed] (mapv :outcome (-> report :targets first :mutants))))
      (let [commands (mapv :command children)]
        (is (string? (first commands)))
        (is (not= "older-command" (first commands)))
        (is (apply = (concat commands (map :baseline-command caches))))))))

(deftest fresh-replacement-runs-mutants-after-another-command-replaces-the-entry
  (with-replacement-cache {:fresh true
                           :write-mode :success
                           :replace-entry? true}
    0
    (fn [{:keys [ids attempts children report replaced-entry]}]
      (is (= (:command (first children)) (:baseline-command replaced-entry)))
      (is (= :timeout (get-in replaced-entry [:results (first ids) :outcome])))
      (is (= [ids ids] (get attempts 'a)))
      (is (= [ids] (get attempts 'b)))
      (is (= [true true true] (mapv :fresh children)))
      (is (= [:killed :killed] (mapv :outcome (-> report :targets first :mutants)))))))

(deftest plain-replacement-still-reuses-earlier-commands-outcomes
  (with-replacement-cache {:write-mode :failed} 1
    (fn [{:keys [ids attempts children report failed-writes]}]
      (is (= 3 (count ids)))
      (is (= 1 failed-writes))
      (is (= [(subvec ids 0 2) (subvec ids 0 2)] (get attempts 'a)))
      (is (= [false false false] (mapv :fresh children)))
      (is (= [:killed :killed :survived] (mapv :outcome (-> report :targets first :mutants)))))))

(deftest fresh-parent-handoff-keeps-fresh-after-a-missing-cache-write
  (with-replacement-cache {:fresh true
                           :write-mode :none
                           :in-parent? true}
    0
    (fn [{:keys [ids attempts children]}]
      (is (= [ids ids] (get attempts 'a)))
      (is (= [ids] (get attempts 'b)))
      (is (= [true true] (mapv :fresh children))))))

(deftest fresh-in-process-run-runs-earlier-commands-outcomes-again
  (with-replacement-cache {:fresh true
                           :write-mode :success
                           :in-parent? true
                           :finish? true}
    0
    (fn [{:keys [ids attempts children]}]
      (is (= [ids] (get attempts 'a)))
      (is (= [ids] (get attempts 'b)))
      (is (empty? children)))))

(deftest fresh-parent-handoff-after-a-final-loop-reuses-only-that-target
  (with-replacement-cache {:fresh true
                           :write-mode :success
                           :in-parent? true
                           :final-loop? true}
    0
    (fn [{:keys [ids attempts children caches report]}]
      (is (= [[(first ids)] []] (get attempts 'a)))
      (is (= [ids] (get attempts 'b)))
      (is (= [true true] (mapv :fresh children)))
      (is (= [:timeout] (mapv :outcome (-> report :targets first :mutants))))
      (is (string? (:command (first children))))
      (is (apply = (concat (map :command children) (map :baseline-command caches)))))))

;; Tests that loop with no mutation loop again in a new JVM, so a new JVM would only repeat the stop.
(deftest a-stuck-plan-starts-no-new-jvm
  (fixtures/with-temp-dir
    (fn [dir]
      (let [stuck {:totals (totals-of 0 0 0)
                   :stopped "plan"
                   :stop-reason :plan-stuck
                   :stuck-mutant "plan-id"}
            calls (atom 0)
            summary (mutate/resume-target {} 'a [] {:cache-dir (str dir)
                                                    ::mutate/handoff-functions
                                                    {:mutate-in-child (fn [& _] (swap! calls inc) stuck)}}
                                          false stuck)]
        (is (= 0 @calls))
        (is (= [] (:restarts summary)))
        (is (= 2 (report/exit-code summary)))))))

(deftest a-crashed-child-with-a-stuck-report-is-not-restarted
  (fixtures/with-temp-dir
    (fn [dir]
      (with-children {'a {:totals (totals-of 1 1 0)
                          :stopped "stuck"
                          :stop-reason :stuck
                          :stuck-mutant "a"}}
        {'a 137}
        (fn [ran]
          (with-out-str
            (is (= 2 (mutate/mutate-in-children {} '[a] [] {:cache-dir (str (io/file dir "cache"))}))))
          (is (= 1 (count @ran))))))))

(deftest plain-handoff-never-runs-another-target-in-the-parent
  (fixtures/with-temp-dir
    (fn [dir]
      (let [file (io/file dir "source.clj")
            stuck {:totals (totals-of 1 0 0)
                   :stopped "stuck"
                   :stop-reason :stuck
                   :stuck-mutant "id"}
            caught {:totals (totals-of 1 1 0)}
            later-stop (atom stuck)
            parent-calls (atom [])
            child-calls (atom [])
            options {:cache-dir (str (io/file dir "cache"))
                     :fresh true
                     :timeout 42
                     :report (str (io/file dir "run.edn"))
                     :html (str (io/file dir "pages"))
                     :defs-by-target {'a ["one"]
                                      'b ["two"]}}]
        (spit file "(ns source)")
        (with-redefs [mutate/source-file (constantly file)
                      mutate/load-namespaces (fn [& _])
                      mutate/prepare-source (fn [& _] {:to-run [:mutant]})
                      mutate/mutate-source (fn [target & _] (swap! parent-calls conj target) stuck)
                      mutate/this-jvm (constantly :jvm)
                      mutate/resume-target (fn [& args]
                                             (swap! child-calls conj args)
                                             (if (= 'b (second args)) @later-stop caught))]
          (with-out-str (is (= 2 (mutate/mutate '[a b c] [] options))))
          (is (= '[a] @parent-calls))
          (is (= '[a b c] (mapv second @child-calls)))
          (is (= [stuck nil nil] (mapv last @child-calls)))
          (is (every? #(= :jvm (first %)) @child-calls))
          (is (every? #(true? (nth % 4)) @child-calls))
          (let [child-options (mapv #(nth % 3) @child-calls)]
            (is (= [["one"] ["two"] []] (mapv (comp vec :defs) child-options)))
            (is (= [nil nil nil] (mapv :report child-options)))
            (is (every? :fresh child-options))
            (is (every? #(= 42 (:timeout %)) child-options))
            (is (= (str (io/file dir "pages/a.html")) (:html (first child-options)))))
          (reset! parent-calls [])
          (reset! child-calls [])
          (reset! later-stop (assoc stuck :stop-reason :files-changed))
          (with-out-str (is (= 2 (mutate/mutate '[a b c] [] options))))
          (is (= '[a] @parent-calls))
          (is (= '[a b] (mapv second @child-calls)))
          (reset! parent-calls [])
          (reset! child-calls [])
          (with-out-str (is (= 2 (mutate/mutate '[a b] [] (assoc options :in-child? true)))))
          (is (= '[a] @parent-calls))
          (is (empty? @child-calls)))))))

(deftest a-crashed-child-that-changed-files-still-stops-the-run
  (fixtures/with-temp-dir
    (fn [dir]
      (with-children {'a {:totals (totals-of 0 0 0)
                          :stopped "changed"
                          :stop-reason :files-changed}}
        {'a 137}
        (fn [ran]
          (with-out-str
            (is (= 2 (mutate/mutate-in-children {} '[a b] [] {:cache-dir (str (io/file dir "cache"))}))))
          (is (= 1 (count @ran))))))))

(deftest plain-run-hands-later-targets-to-children-after-a-final-loop
  (fixtures/with-temp-dir
    (fn [dir]
      (let [{:keys [exit out report]} (run-restart-project dir ["mutacio.fixtures.target/loop1" "mutacio.fixtures.other"])
            [target other] (:targets report)]
        (is (= 0 exit) out)
        (is (= ["loop1/4:16/body->nil"] (:restarts target)))
        (is (= [] (:restarts other)))
        (is (= [1 1] (mapv #(get-in % [:totals :mutants]) (:targets report))))
        (is (= 1 (get-in target [:totals :timeout])))
        (is (= 1 (get-in other [:totals :killed])))
        (is (every? #(nil? (:stopped %)) (:targets report)))
        (is (= 2 (count (re-seq #"Baseline:" out))))
        (is (str/includes? out "The 1 mutant comes from the last run, so no test runs."))))))

(deftest a-stuck-test-that-writes-during-handoff-stops-the-run
  (doseq [[when-write expected-children]
          [[:before []] [:during '[mutacio.fixtures.target]]
           [:after '[mutacio.fixtures.target]] [:later '[mutacio.fixtures.target]]]]
    (fixtures/with-temp-dir
      (fn [dir]
        (fixtures/with-namespaces "handoff-loop"
          '[mutacio.fixtures.target mutacio.fixtures.other mutacio.fixtures.target-test]
          (fn []
            (run/load-text 'mutacio.fixtures.target-test (fixtures/tests-of "handoff-loop" {:file (io/file dir "changed.txt")}))
            (fixtures/write! dir "target.clj" (fixtures/target-of "handoff-loop"))
            (fixtures/write! dir "other.clj" (fixtures/project-file "handoff-loop" "src/mutacio/fixtures/other.clj"))
            (let [source (io/file dir "target.clj")
                  test-var #(deref (ns-resolve 'mutacio.fixtures.target-test %))
                  write! (fn []
                           (reset! (test-var 'write?) true)
                           (let [deadline (+ (System/nanoTime) 5000000000)]
                             (while (and (not @(test-var 'written?)) (< (System/nanoTime) deadline))
                               (Thread/yield)))
                           (is @(test-var 'written?)
                               "the stuck test wrote the file"))
                  run-all run/run-all
                  child-calls (atom [])
                  jvm-calls (atom 0)
                  report-file (io/file dir "run.edn")]
              (try
                (with-redefs [mutate/source-file #(if (= 'mutacio.fixtures.target %) source (io/file dir "other.clj"))
                              run/run-all (fn [& args]
                                            (let [result (apply run-all args)]
                                              (when (= :before when-write) (write!))
                                              result))
                              mutate/this-jvm (fn []
                                                (when (and (= :later when-write) (= 2 (swap! jvm-calls inc)))
                                                  (write!))
                                                :jvm)
                              mutate/mutate-in-child (fn [_ target & _]
                                                       (swap! child-calls conj target)
                                                       (when (#{:during :after} when-write) (write!))
                                                       (if (= :during when-write)
                                                         {:totals (totals-of 1 1 0)
                                                          :stopped "stuck again"
                                                          :stop-reason :stuck
                                                          :stuck-mutant "child"}
                                                         {:totals (totals-of 1 1 0)}))]
                  (let [output (with-out-str
                                 (is (= 2 (mutate/mutate '[mutacio.fixtures.target mutacio.fixtures.other] '[mutacio.fixtures.target-test]
                                                         {:defs-by-target {'mutacio.fixtures.target ["done?" "after"]}
                                                          :timeout 300
                                                          :cache-dir (str (io/file dir "cache"))
                                                          :guard-root dir
                                                          :report (str report-file)}))))
                        summary (edn/read-string (slurp report-file))
                        target (last (:targets summary))]
                    (is (= :files-changed (:stop-reason target)) (str when-write " " output))
                    (is (= 2 (:exit summary)))
                    (is (= 2 (:exit target)))
                    (is (str/includes? output "changed files in"))
                    (is (str/includes? output "added changed.txt"))
                    (is (str/includes? output "did not undo them"))
                    (is (str/includes? output "Its tests also still run after the timeout"))
                    (is (str/includes? output "the tests of the mutant done?/"))
                    (is (= expected-children @child-calls))))
                (finally
                  (reset! (test-var 'release) true)
                  (when-let [thread @(test-var 'thread)] (.join ^Thread thread 5000)))))))))))

(deftest a-stuck-mutant-with-a-failed-restore-starts-no-new-jvm
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-project "stuck-restore"
        (fn []
          (fixtures/write! dir "target.clj" (fixtures/target-of "stuck-restore"))
          (let [source (io/file dir "target.clj")
                child-calls (atom 0)
                report-file (io/file dir "run.edn")]
            (try
              (with-redefs [mutate/source-file (constantly source)
                            mutate/mutate-in-child (fn [& _]
                                                     (swap! child-calls inc)
                                                     {:totals (totals-of 1 1 0)})]
                (let [output (with-out-str
                               (is (= 2 (mutate/mutate '[mutacio.fixtures.target] '[mutacio.fixtures.target-test]
                                                       {:defs ["done?" "after"]
                                                        :timeout 300
                                                        :guard-root dir
                                                        :report (str report-file)}))))
                      summary (edn/read-string (slurp report-file))
                      stuck (last (:mutants summary))]
                  (is (= 0 @child-calls) output)
                  (is (= 2 (:exit summary)))
                  (is (= :stuck (:stop-reason summary)))
                  (is (true? (:stuck? stuck)))
                  (is (string? (:restore-error stuck)))
                  (is (= (:restore-error stuck) (:restore-error summary)))
                  (is (str/includes? output "restoring done? failed"))
                  (is (= [] (:restarts summary)))))
              (finally
                (reset! @(ns-resolve 'mutacio.fixtures.target-test 'release) true)
                (when-let [thread @@(ns-resolve 'mutacio.fixtures.target-test 'thread)]
                  (.join ^Thread thread 5000))))))))))

(deftest an-unwritable-cache-stops-after-two-jvms-stuck-on-the-same-mutant
  (doseq [mode [[] ["--jvm-per-target"]]]
    (fixtures/with-temp-dir
      (fn [dir]
        (.mkdirs (io/file dir ".mutate-cache" "mutacio.fixtures.target.edn"))
        (let [{:keys [exit out report]} (run-restart-project dir (into middle-loop-targets mode))]
          (is (= 2 exit) out)
          (is (= ["loop1/4:16/body->nil"] (:restarts report)))
          (is (= :stuck (:stop-reason report)))
          (is (= 2 (:exit report)))
          (is (= 2 (count (re-seq #"Baseline:" out))))
          (is (str/includes? out "loop1/4:16/body->nil"))
          (is (str/includes? out "made no progress"))
          (is (str/includes? out "cache could not be written"))))))
  (fixtures/with-temp-dir
    (fn [dir]
      (let [calls (atom [])
            stuck {:totals (totals-of 1 1 0)
                   :exit 2
                   :stopped "stuck"
                   :stop-reason :stuck
                   :stuck-mutant "same-id"}
            report-file (io/file dir "run.edn")]
        (with-redefs [mutate/mutate-in-child (fn [_ target & _]
                                               (swap! calls conj target)
                                               (when (< 8 (count @calls))
                                                 (throw (ex-info "Too many child starts in this test." {})))
                                               (if (= 'a target) stuck {:totals (totals-of 1 1 0)}))]
          (let [output (with-out-str
                         (is (= 2 (mutate/mutate-in-children {} '[a b] [] {:cache-dir (str (io/file dir "cache"))
                                                                           :report (str report-file)}))))
                summary (edn/read-string (slurp report-file))
                [target other] (:targets summary)]
            (is (= '[a a b] @calls))
            (is (= ["same-id"] (:restarts target)))
            (is (= 2 (:exit target)))
            (is (= :stuck (:stop-reason target)))
            (is (str/includes? (:stopped target) "same-id"))
            (is (str/includes? (:stopped target) "made no progress"))
            (is (str/includes? output "made no progress"))
            (is (= [] (:restarts other)))))))))

(defn- with-report-handoff [options child f]
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-namespaces "handoff-loop"
        '[mutacio.fixtures.target mutacio.fixtures.other mutacio.fixtures.target-test]
        (fn []
          (run/load-text 'mutacio.fixtures.target-test
                         (fixtures/tests-of "handoff-loop"
                                            {:file (io/file dir (get (options dir) :changed-file "changed.txt"))}))
          (let [source (io/file dir "target.clj")
                _ (fixtures/write! dir "target.clj" (fixtures/target-of "handoff-loop"))
                other (io/file dir "other.clj")
                _ (fixtures/write! dir "other.clj" (fixtures/project-file "handoff-loop"
                                                                          "src/mutacio/fixtures/other.clj"))
                report-file (io/file dir "reports/target.edn")
                page-file (io/file dir "page.html")
                calls (atom 0)]
            (.mkdirs (io/file dir "reports"))
            (try
              (with-redefs [mutate/source-file #(if (= 'mutacio.fixtures.target %) source other)
                            mutate/mutate-in-child (fn [& _]
                                                     (is (= 1 (swap! calls inc)))
                                                     (child dir report-file page-file)
                                                     (let [write-during? (boolean (:write-during-child? (options dir)))
                                                           test-var #(deref (ns-resolve 'mutacio.fixtures.target-test %))]
                                                       (when write-during?
                                                         (let [deadline (+ (System/nanoTime) 5000000000)]
                                                           (reset! (test-var 'write?) true)
                                                           (while (and (not @(test-var 'written?))
                                                                       (< (System/nanoTime) deadline))
                                                             (Thread/yield))))
                                                       (is (= write-during? @(test-var 'written?))
                                                           "the stuck test writes the file when requested"))
                                                     {:target 'mutacio.fixtures.target
                                                      :totals (totals-of 0 0 0)
                                                      :mutants []
                                                      :exit 0})]
                (let [output (with-out-str
                               (mutate/mutate (cond
                                                (:targets (options dir)) (:targets (options dir))
                                                (:two-targets? (options dir)) '[mutacio.fixtures.target mutacio.fixtures.other]
                                                :else '[mutacio.fixtures.target])
                                              '[mutacio.fixtures.target-test]
                                              (merge {:defs-by-target {'mutacio.fixtures.target ["done?" "after"]}
                                                      :timeout 300
                                                      :guard-root dir
                                                      :cache-dir (str (io/file dir "cache"))
                                                      :report (str report-file)
                                                      :html (str page-file)}
                                                     (options dir))))]
                  (f dir report-file page-file output)
                  (is (= 1 @calls))))
              (finally
                (reset! @(ns-resolve 'mutacio.fixtures.target-test 'release) true)
                (when-let [thread @@(ns-resolve 'mutacio.fixtures.target-test 'thread)]
                  (.join ^Thread thread 5000))))))))))

(deftest an-earlier-target-keeps-its-reports-during-a-later-handoff
  (with-report-handoff
    (fn [dir]
      {:targets '[mutacio.fixtures.other mutacio.fixtures.target]
       :report (str (io/file dir "reports"))
       :html (str (io/file dir "pages"))})
    (fn [dir _ _]
      (is (.isFile (io/file dir "pages" "mutacio.fixtures.other.html")))
      (is (.isFile (io/file dir "reports" "mutacio.fixtures.other.edn"))))
    (fn [dir _ _ output]
      (is (.isFile (io/file dir "pages" "mutacio.fixtures.other.html")) output)
      (is (.isFile (io/file dir "reports" "mutacio.fixtures.other.edn")) output))))

(deftest a-target-stopped-before-its-new-jvm-keeps-its-report-fields
  (fixtures/with-temp-dir
    (fn [dir]
      (let [summary (binding [*out* (java.io.StringWriter.)]
                      (mutate/resume-target {} 'a '[a-test]
                                            {:cache-dir (str (io/file dir "cache"))
                                             :since "main"
                                             :handoff-guard :guard
                                             :handoff-mutant "a/1:1/if->if-not"
                                             ::mutate/handoff-functions
                                             {:look (constantly ["changed.txt"])
                                              :files-changed-stop (fn [_ _ changed] {:stopped (str "changed " changed)
                                                                                     :stop-reason :files-changed})
                                              :mutate-in-child (fn [& _] (throw (ex-info "No new JVM should start." {})))}}
                                            false nil))]
        (is (= :files-changed (:stop-reason summary)))
        (is (= 2 (:exit summary)))
        (is (= 'a (:target summary)))
        (is (= '[a-test] (:tests summary)))
        (is (= "main" (:since summary)))
        (is (nat-int? (:duration-ms summary)))))))

(deftest a-guard-stop-after-a-handoff-drops-the-cached-stuck-mutant
  (fixtures/with-temp-dir
    (fn [dir]
      (let [forgotten (atom [])]
        (binding [*out* (java.io.StringWriter.)]
          (mutate/resume-target {} 'a '[a-test] {:cache-dir (str (io/file dir "cache"))
                                                 :handoff-guard :guard
                                                 :handoff-mutant "a/1:1/if->if-not"
                                                 ::mutate/handoff-functions
                                                 {:look (constantly ["changed.txt"])
                                                  :files-changed-stop (fn [_ _ changed] {:stopped (str "changed " changed)
                                                                                         :stop-reason :files-changed})
                                                  :forget! (fn [store mutant] (swap! forgotten conj [@(:file store) mutant]))
                                                  :mutate-in-child (fn [& _] (throw (ex-info "No new JVM should start." {})))}}
                                false nil))
        (is (= [[(io/file dir "cache" "a.edn") {:id "a/1:1/if->if-not"}]] @forgotten))))))

(deftest a-guard-stop-drops-the-stuck-mutant-from-its-own-target
  (fixtures/with-temp-dir
    (fn [dir]
      (let [forgotten (atom [])]
        (binding [*out* (java.io.StringWriter.)]
          (mutate/resume-target {} 'b '[a-test] {:cache-dir (str (io/file dir "cache"))
                                                 :handoff-guard :guard
                                                 :handoff-mutant "f/1:1/if->if-not"
                                                 :handoff-target 'a
                                                 ::mutate/handoff-functions
                                                 {:look (constantly ["changed.txt"])
                                                  :files-changed-stop (fn [_ _ changed] {:stopped (str "changed " changed)
                                                                                         :stop-reason :files-changed})
                                                  :forget! (fn [store mutant] (swap! forgotten conj [@(:file store) mutant]))
                                                  :mutate-in-child (fn [& _] (throw (ex-info "No new JVM should start." {})))}}
                                false nil))
        (is (= [[(io/file dir "cache" "a.edn") {:id "f/1:1/if->if-not"}]] @forgotten))))))

(defn- with-handoff-forget [state child-reason parent-check f]
  (fixtures/with-temp-dir
    (fn [dir]
      (let [file (cache/cache-file dir 'a)
            writes (atom [])
            summary {:stopped (str "a child stopped" (cache/stop-note child-reason false))
                     :stop-reason child-reason}
            options {:cache-dir (str dir)
                     :file-check-timeout-ms 200
                     :handoff-guard {:root (str dir)
                                     :hashes {}}
                     :handoff-mutant "stuck"
                     :handoff-target 'a
                     ::mutate/handoff-functions
                     {:look (fn [_]
                              (if (= :failed parent-check)
                                (throw (AssertionError. "broken parent check"))
                                [["note.txt" :created]]))
                      :write-whole (fn [path _]
                                     (swap! writes conj path)
                                     (throw (IOException. "disk full")))}}]
        (spit file (pr-str {:key {}
                            :results {"stuck" {:outcome :timeout
                                               :place "p"}}}))
        (set-forget-file! file state)
        (let [before (when (.exists file) (slurp file))
              stopped (binding [*out* (StringWriter.)]
                        (mutate/handoff-stop summary 'b options))
              parent-message (if (= :failed parent-check)
                               (str "The command's file check failed after the handoff of mutant stuck: "
                                    "java.lang.AssertionError: broken parent check\n"
                                    "Files may have changed. Check the working directory before running again.")
                               (if (= :stuck child-reason)
                                 (:stopped (run/files-changed-stop (:handoff-guard options)
                                                                   {:id "stuck"
                                                                    :stuck? true}
                                                                   [["note.txt" :created]]))
                                 (str "The command's own file check then found changed files in "
                                      (guard/folder-name dir)
                                      ", and the runner did not undo them:\n  created note.txt")))]
          (f {:stopped stopped
              :file file
              :expected-stop (if (= :stuck child-reason)
                               parent-message
                               (str (:stopped summary) "\n" parent-message))
              :writes @writes
              :before before
              :after (when (.exists file) (slurp file))}))))))

(deftest a-handoff-reports-a-failed-forget-and-keeps-the-childs-message
  (doseq [[state expected-writes] [[:unreadable 0] [:write-failed 1]]
          [child-reason parent-check expected-reason] [[:stuck :changed :files-changed]
                                                       [:stuck :failed :file-check-failed]
                                                       [:files-changed :changed :files-changed]
                                                       [:files-changed :failed :files-changed]
                                                       [:file-check-failed :changed :file-check-failed]
                                                       [:file-check-failed :failed :file-check-failed]]]
    (with-handoff-forget state child-reason parent-check
      (fn [{:keys [stopped file expected-stop writes before after]}]
        (is (= 2 (:exit stopped)))
        (is (= expected-reason (:stop-reason stopped)))
        (is (= (str expected-stop "\n" (failed-forget-note "stuck" file)) (:stopped stopped)))
        (is (= expected-writes (count writes)))
        (is (= before after))))))

(deftest a-handoff-keeps-its-stop-message-when-there-is-nothing-to-forget
  (doseq [state [:missing :absent]]
    (with-handoff-forget state :stuck :changed
      (fn [{:keys [stopped expected-stop writes before after]}]
        (is (= :files-changed (:stop-reason stopped)))
        (is (= expected-stop (:stopped stopped)))
        (is (empty? writes))
        (is (= before after))))))

;; The child's guard can see a file that the stuck thread of the command's JVM wrote.
(deftest a-child-file-change-stop-still-checks-the-command-guard
  (doseq [reason [:files-changed :file-check-failed]]
    (fixtures/with-temp-dir
      (fn [dir]
        (let [forgotten (atom [])
              looks (atom 0)
              child {:target 'a
                     :totals (totals-of 0 0 0)
                     :stopped (str "a child stopped with " reason "; the check of its next stage got stuck")
                     :stop-reason reason
                     :unfinished-ms 17
                     :unreached [{:def "later"
                                  :mutants 1}]
                     :exit 2}
              summary (binding [*out* (java.io.StringWriter.)]
                        (mutate/resume-target {} 'a '[a-test] {:cache-dir (str (io/file dir "cache"))
                                                               :handoff-guard :guard
                                                               :handoff-mutant "f/1:1/if->if-not"
                                                               :handoff-target 'a
                                                               ::mutate/handoff-functions
                                                               {:look (fn [_] (when (< 1 (swap! looks inc)) ["changed.txt"]))
                                                                :files-changed-stop (fn [_ _ changed] {:stopped (str "changed " changed)
                                                                                                       :stop-reason :files-changed})
                                                                :guard-findings (fn [_ changed] (str "found " changed))
                                                                :forget! (fn [store mutant] (swap! forgotten conj [@(:file store) mutant]))
                                                                :mutate-in-child (fn [& _] child)}}
                                              false nil))]
          (is (= (dissoc child :stopped) (select-keys summary (keys (dissoc child :stopped)))))
          (is (= (str (:stopped child) "\nfound [\"changed.txt\"]")
                 (:stopped summary)))
          (is (= [[(io/file dir "cache" "a.edn") {:id "f/1:1/if->if-not"}]] @forgotten)))))))

(deftest a-command-file-check-failure-after-a-child-forgets-and-writes-the-report
  (fixtures/with-temp-dir
    (fn [dir]
      (let [cache-dir (str (io/file dir "cache"))
            cache-file (cache/cache-file cache-dir 'a)
            path (str (io/file dir "run.edn"))
            mutant "f/1:1/if->if-not"
            kept {:outcome :failed
                  :place "other-place"}
            looks (atom 0)
            children (atom [])
            child {:target 'a
                   :totals (totals-of 0 0 0)
                   :mutants []
                   :unfinished-ms 17
                   :restore-error "child restore failed"
                   :unreached [{:def "later"
                                :mutants 1}]
                   :exit 0}]
        (fixtures/write! dir "cache/a.edn"
                         (pr-str {:key {:sources "source"}
                                  :results {mutant {:outcome :timeout
                                                    :place "handoff-place"}
                                            "other" kept}}))
        (with-out-str
          (is (= 2 (mutate/mutate-in-children {} '[a b] '[a-test]
                                              {:cache-dir cache-dir
                                               :report path
                                               :handoff-guard :guard
                                               :handoff-mutant mutant
                                               :file-check-timeout-ms 200
                                               ::mutate/handoff-functions
                                               {:checked-look (run/checked-look)
                                                :look (fn [g]
                                                        (is (= :guard g))
                                                        (when (= 2 (swap! looks inc))
                                                          (throw (AssertionError. "git check broke"))))
                                                :mutate-in-child (fn [_ target & _]
                                                                   (swap! children conj target)
                                                                   child)}}))))
        (let [summary (-> path slurp edn/read-string :targets first)]
          (is (= :file-check-failed (:stop-reason summary)))
          (is (= 2 (:exit summary)))
          (is (= (dissoc child :exit) (select-keys summary (keys (dissoc child :exit)))))
          (is (= (str "The command's file check failed after the handoff of mutant " mutant
                      ": java.lang.AssertionError: git check broke"
                      "\nFiles may have changed. Check the working directory before running again.")
                 (:stopped summary))))
        (is (= 2 (:exit (edn/read-string (slurp path)))))
        (is (= {"other" kept} (:results (edn/read-string (slurp cache-file)))))
        (is (= '[a] @children))
        (is (= 2 @looks))))))

(deftest a-command-file-check-failure-keeps-the-child-file-stop
  (doseq [reason [:files-changed :file-check-failed]]
    (let [child {:stopped "child's file check stopped at its own mutant"
                 :stop-reason reason
                 :stuck-mutant "child-mutant"
                 :restore-error "restore failed"
                 :unfinished-ms 17
                 :unreached [{:def "later"
                              :mutants 1}]
                 :exit 2}
          summary (mutate/handoff-stop child 'a
                                       {:handoff-guard :guard
                                        :handoff-mutant "parent-mutant"
                                        :file-check-timeout-ms 200
                                        ::mutate/handoff-functions
                                        {:look (fn [_] (throw (Exception. "check broke")))}})]
      (is (= (dissoc child :stopped) (dissoc summary :stopped)))
      (is (= (str (:stopped child)
                  "\nThe command's file check failed after the handoff of mutant parent-mutant: "
                  "java.lang.Exception: check broke"
                  "\nFiles may have changed. Check the working directory before running again.")
             (:stopped summary)))
      (is (true? (::mutate/guard-stop (meta summary)))))))

(deftest a-command-file-check-interrupt-or-cancellation-propagates-without-forgetting
  (doseq [[failure interrupted?] [[(InterruptedException. "interrupted") true]
                                  [(ex-info "wrapped" {} (InterruptedException.)) true]
                                  [(java.util.concurrent.CancellationException.) false]]]
    (let [forgotten (atom [])
          incoming-interrupt? (Thread/interrupted)]
      (try
        (let [thrown (try
                       (mutate/handoff-stop {} 'a
                                            {:cache-dir "unused-cache"
                                             :handoff-guard :guard
                                             :handoff-mutant "parent-mutant"
                                             :file-check-timeout-ms 200
                                             ::mutate/handoff-functions
                                             {:look (fn [_] (throw failure))
                                              :forget! #(swap! forgotten conj [%1 %2])}})
                       (catch Throwable e e))
              observed-interrupt? (Thread/interrupted)]
          (is (identical? failure thrown))
          (is (= interrupted? observed-interrupt?)))
        (is (empty? @forgotten))
        (finally
          (Thread/interrupted)
          (when incoming-interrupt? (.interrupt (Thread/currentThread))))))))

(deftest a-handoff-check-bounds-failure-inspection
  (let [inspectors (atom [])
        make-thread (var-get #'run/file-check-thread)
        checked-look (partial run/checked-look
                              (fn [work]
                                (let [thread (make-thread work)]
                                  (swap! inspectors conj thread)
                                  thread))
                              (var-get #'run/await-file-check!))]
    (try
      (let [summary (mutate/handoff-stop {} 'a
                                         {:handoff-guard :guard
                                          :handoff-mutant "parent-mutant"
                                          :file-check-timeout-ms 0
                                          ::mutate/handoff-functions
                                          {:look (fn [_] (throw (RuntimeException. "outside the inspection allowance")))
                                           :checked-look checked-look}})]
        (is (= :file-check-failed (:stop-reason summary)))
        (is (= (str "The command's file check failed after the handoff of mutant parent-mutant: java.lang.RuntimeException"
                    "\nFiles may have changed. Check the working directory before running again.")
               (:stopped summary)))
        (is (= 1 (count @inspectors))))
      (finally
        (doseq [^Thread thread @inspectors]
          (.join thread 1000)
          (is (not (.isAlive thread))))))))

(deftest a-handoff-uses-the-captured-protected-check
  (let [checked-look (run/checked-look)
        calls (atom [])]
    (with-redefs [run/checked-look (fn [& _] (throw (AssertionError. "redefined protected check")))]
      (let [summary (mutate/handoff-stop {} 'a
                                         {:handoff-guard :guard
                                          :handoff-mutant "parent-mutant"
                                          :file-check-timeout-ms 200
                                          ::mutate/handoff-functions
                                          {:checked-look checked-look
                                           :look (fn [g]
                                                   (swap! calls conj g)
                                                   (throw (Exception. "check broke")))}})]
        (is (= :file-check-failed (:stop-reason summary)))
        (is (= [:guard] @calls))))))

(deftest the-command-guard-findings-name-the-files-but-no-mutant
  (fixtures/with-temp-dir
    (fn [dir]
      (let [findings (mutate/guard-findings {:root (str dir)
                                             :hashes {}}
                                            [["changed.txt" :created]])]
        (is (= (str "The command's own file check then found changed files in " (guard/folder-name (str dir))
                    ", and the runner did not undo them:\n  created changed.txt")
               findings))))))

(deftest a-handoff-checks-the-guard-of-its-options-not-the-var
  (with-redefs [guard/look (constantly ["changed.txt"])
                run/files-changed-stop (fn [& _] (throw (ex-info "The var's stop should not run." {})))]
    (is (nil? (mutate/handoff-stop {} 'a {:handoff-guard :guard
                                          ::mutate/handoff-functions {:look (constantly nil)}}))
        "a fake left on the var by a stuck test does not stop the run")
    (is (= {:stopped "from the options"
            :stop-reason :files-changed
            :stuck-mutant "child"
            :exit 2}
           (mutate/handoff-stop {:stopped "a child got stuck"
                                 :stop-reason :plan-stuck
                                 :stuck-mutant "child"}
                                'a {:handoff-guard :guard
                                    ::mutate/handoff-functions
                                    {:look (constantly ["real.txt"])
                                     :files-changed-stop (fn [& _] {:stopped "from the options"
                                                                    :stop-reason :files-changed})}})))))

(deftest a-child-reports-when-the-cache-folder-cannot-be-written
  (fixtures/with-temp-dir
    (fn [dir]
      (let [not-a-folder (doto (io/file dir "cache") (spit "a file"))]
        (with-children {'a {:totals (totals-of 1 1 0)
                            :mutants []}}
          (fn [_]
            (with-out-str
              (is (= 0 (mutate/mutate-in-children {} '[a] '[a-test] {:cache-dir (str not-a-folder)}))))))))))

(deftest per-target-jvms-write-pages-after-each-target
  (fixtures/with-temp-dir
    (fn [dir]
      (let [pages (io/file dir "pages")
            seen (atom nil)]
        (with-children {'a {:totals (totals-of 1 1 0)
                            :mutants []}
                        'b {:totals (totals-of 1 1 0)
                            :mutants []}}
          (fn [_]
            (let [run-child mutate/run-child]
              (with-redefs [mutate/run-child (fn [jvm args report]
                                               (when (= "b" (first args))
                                                 (reset! seen (.exists (io/file pages "a.html"))))
                                               (run-child jvm args report))]
                (with-out-str
                  (mutate/mutate-in-children {} '[a b] '[a-test] {:cache-dir (str (io/file dir "cache"))
                                                                  :html (str pages)}))))))
        (is (true? @seen))
        (is (.isFile (io/file pages "a.html")))))))

(deftest root-report-folders-do-not-stop-a-handoff
  (fixtures/with-temp-dir
    (fn [dir]
      (let [{:keys [exit out]} (run-restart-project dir
                                                    (into middle-loop-targets
                                                          ["mutacio.fixtures.other" "--html" "."])
                                                    ".")]
        (is (= 0 exit) out)
        (doseq [target '[mutacio.fixtures.target mutacio.fixtures.other]
                :let [file (io/file dir (str target ".edn"))]]
          (is (.isFile file))
          (when (.isFile file)
            (is (nil? (:stopped (edn/read-string (slurp file))))))
          (is (.isFile (io/file dir (str target ".html")))))
        (is (str/includes? out "Reused the last run's outcome for 2 of 3 mutants"))))))

(deftest a-page-under-docs-does-not-invalidate-the-handoff-cache
  (fixtures/with-temp-dir
    (fn [dir]
      (.mkdirs (io/file dir "docs"))
      (let [{:keys [exit out report]} (run-restart-project dir
                                                           (into middle-loop-targets ["--html" "docs/report.html"]))]
        (is (= 0 exit) out)
        (is (nil? (:stopped report)))
        (is (= ["loop1/4:16/body->nil"] (:restarts report)))
        (is (= 3 (count (:mutants report))))
        (is (str/includes? out "Reused the last run's outcome for 2 of 3 mutants"))
        (is (.isFile (io/file dir "docs/report.html")))))))

(deftest a-test-write-in-the-report-folder-stops-a-handoff
  (with-report-handoff
    (fn [dir] {:report (str (io/file dir "reports"))
               :two-targets? true
               :write-during-child? true
               :changed-file "reports/changed.txt"})
    (fn [& _])
    (fn [dir _ _ output]
      (let [summary (edn/read-string (slurp (io/file dir "reports/mutacio.fixtures.target.edn")))]
        (is (= :files-changed (:stop-reason summary)) output)
        (is (= 2 (:exit summary)))
        (is (str/includes? (str (:stopped summary)) "reports/changed.txt"))))))

(deftest the-page-shows-a-handoff-stop-after-a-successful-child
  (with-report-handoff
    (constantly {:write-during-child? true})
    (fn [& _])
    (fn [_ report-file page-file output]
      (let [summary (edn/read-string (slurp report-file))
            page (slurp page-file)]
        (is (= :files-changed (:stop-reason summary)) output)
        (is (str/includes? page "The run stopped early"))
        (is (str/includes? page "added changed.txt"))
        (is (str/includes? page "Its tests also still run after the timeout"))))))

(deftest a-handoff-writes-no-user-files-before-the-final-result
  (with-report-handoff
    (constantly {})
    (fn [_ report-file page-file]
      (is (not (.exists report-file)))
      (is (not (.exists page-file))))
    (fn [_ report-file page-file output]
      (let [summary (edn/read-string (slurp report-file))]
        (is (= 0 (:exit summary)) output)
        (is (= 1 (count (:restarts summary)))))
      (is (.isFile page-file)))))

(deftest a-child-with-no-cache-option-writes-under-the-default-cache
  (fixtures/with-temp-dir
    (fn [dir]
      (let [cache-dir (str (io/file dir "default-cache"))
            child-report (io/file cache-dir "reports" "a.edn")
            make-parents io/make-parents]
        (with-redefs [cache/default-dir cache-dir
                      io/make-parents (fn [file]
                                        ; A mutant must not create reports/ in the project folder.
                                        (if (= child-report file)
                                          (make-parents file)
                                          (throw (ex-info "Report outside the temporary cache." {}))))]
          (with-children {'a {:totals (totals-of 1 1 0)}}
            (fn [ran]
              (with-out-str
                (is (= (totals-of 1 1 0) (:totals (mutate/mutate-in-child {} 'a '[a-test] {} true)))))
              (is (= ["-r" (.getAbsolutePath child-report)] (take-last 2 (first @ran))))
              (is (.isFile child-report)))))))))

(defn- child-cache-property [dir cache-dir]
  (let [jvm (assoc (mutate/this-jvm) :jvm-options ["-XshowSettings:properties"] :cache-dir cache-dir)
        output (with-out-str
                 (is (= {:exit 0
                         :ended? false}
                        (mutate/run-child jvm ["--help"] (io/file dir "unused.edn")))))]
    (second (re-find #"(?m)^\s*mutacio\.cache-dir = (.+)$" output))))

(deftest run-child-passes-the-cache-folder-as-a-property
  (fixtures/with-temp-dir
    (fn [dir]
      (let [cache-dir (io/file dir "cache")]
        (is (= (.getCanonicalPath cache-dir) (child-cache-property dir cache-dir)))))))

(deftest run-child-omits-the-cache-property-with-no-folder
  (fixtures/with-temp-dir
    (fn [dir]
      (is (nil? (child-cache-property dir nil))))))

(deftest mutate-keeps-explicit-baseline-targets-or-the-distinct-target-order
  (fixtures/with-temp-dir
    (fn [dir]
      (let [file (io/file dir "source.clj")]
        (spit file "(ns source)")
        (doseq [baseline-targets [nil '[c b a]]]
          (let [seen (atom [])]
            (with-redefs [mutate/source-file (constantly file)
                          mutate/load-namespaces (fn [targets _] (swap! seen conj (vec targets)))
                          mutate/prepare-source (fn [& _] {})
                          mutate/mutate-source (fn [_ _ _ _ options]
                                                 (swap! seen conj (:baseline-targets options))
                                                 {:totals (totals-of 0 0 0)})]
              (with-out-str
                (is (= 0 (mutate/mutate '[b a b] [] {:baseline-targets baseline-targets})))))
            (is (= (repeat 4 (or baseline-targets '[b a])) @seen))))))))

(deftest run-child-passes-baseline-targets-only-when-present
  (doseq [[targets expected-properties]
          [[nil nil] ['[b a] ["-Dmutacio.baseline-targets=[b a]"]]]]
    (let [command (atom nil)]
      (with-redefs [mutate/without-option-variables (fn [builder]
                                                      (reset! command (vec (.command ^ProcessBuilder builder)))
                                                      (throw (ex-info "Command captured" {})))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Command captured"
                              (mutate/run-child (assoc (mutate/this-jvm) :baseline-targets targets)
                                                ["--help"] (io/file "unused.edn")))))
      (is (= expected-properties
             (seq (filter #(str/starts-with? % "-Dmutacio.baseline-targets=") @command)))))))

(deftest mutate-keeps-the-given-baseline-command-or-makes-one-for-fresh
  (fixtures/with-temp-dir
    (fn [dir]
      (let [file (io/file dir "source.clj")]
        (spit file "(ns source)")
        (doseq [[options check] [[{:baseline-command "given"} #(= "given" %)]
                                 [{:baseline-command "given"
                                   :fresh true} #(= "given" %)]
                                 [{:fresh true} #(and (string? %) (not= "given" %))]
                                 [{} nil?]]]
          (let [seen (atom [])]
            (with-redefs [mutate/source-file (constantly file)
                          mutate/load-namespaces (fn [& _])
                          mutate/prepare-source (fn [& _] {})
                          mutate/mutate-source (fn [_ _ _ _ options]
                                                 (swap! seen conj (:baseline-command options))
                                                 {:totals (totals-of 0 0 0)})]
              (with-out-str
                (is (= 0 (mutate/mutate '[a] [] options)))))
            (is (= 1 (count @seen)))
            (is (check (first @seen)) (str "options " options))))))))

(deftest run-child-passes-the-baseline-command-property-only-when-present
  (doseq [[command-id expected-properties]
          [[nil nil] ["command-id" ["-Dmutacio.baseline-command=command-id"]]]]
    (let [command (atom nil)]
      (with-redefs [mutate/without-option-variables (fn [builder]
                                                      (reset! command (vec (.command ^ProcessBuilder builder)))
                                                      (throw (ex-info "Command captured" {})))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Command captured"
                              (mutate/run-child (assoc (mutate/this-jvm) :baseline-command command-id)
                                                ["--help"] (io/file "unused.edn")))))
      (is (= expected-properties
             (seq (filter #(str/starts-with? % "-Dmutacio.baseline-command=") @command)))))))

(deftest preparation-with-no-time-starts-at-the-source-read-time
  (fixtures/with-temp-dir
    (fn [dir]
      (let [file (io/file dir "source.clj")
            prepared {}
            read-ms (atom nil)
            actual-ms (atom nil)
            update-map update]
        (spit file "(ns source)")
        (with-redefs [mutate/source-file (constantly file)
                      mutate/load-namespaces (fn [& _])
                      mutate/prepare-source (fn [& _] prepared)
                      update (fn [m k f & args]
                               (when (and (identical? prepared m) (= :prepare-ms k))
                                 (reset! read-ms (first args)))
                               (apply update-map m k f args))
                      mutate/mutate-source (fn [_ _ _ _ options]
                                             (reset! actual-ms (get-in options [:prepared :prepare-ms]))
                                             {:totals (totals-of 0 0 0)})]
          (with-out-str
            (is (= 0 (mutate/mutate '[a] [] {:cache-dir (str (io/file dir "cache"))})))))
        (is (nat-int? @read-ms))
        (is (= @read-ms @actual-ms))))))

(defn- with-stuck-second-target [f]
  (fixtures/with-temp-dir
    (fn [dir]
      (let [file (io/file dir "source.clj")
            baseline-guard (guard/start dir #{} {} {} false)
            references (atom [])
            children (atom [])
            reference guard/reference
            caught {:totals (totals-of 1 1 0)}]
        (spit file "(ns source)")
        (with-redefs [mutate/source-file (constantly file)
                      mutate/load-namespaces (fn [& _])
                      mutate/prepare-source (fn [& _] {:baseline? true
                                                       :to-run [:mutant]})
                      mutate/shared-baseline (fn [& _] {:guard baseline-guard})
                      guard/reference (fn [file-guard]
                                        (let [ref (reference file-guard)]
                                          (swap! references conj ref)
                                          ref))
                      mutate/mutate-source (fn [target & _]
                                             (if (= 'b target)
                                               (assoc caught :stopped "stuck" :stop-reason :stuck :stuck-mutant "b-mutant")
                                               caught))
                      mutate/resume-target (fn [_ target _ options & _]
                                             (swap! children conj [target options])
                                             caught)]
          (with-out-str
            (is (= 0 (mutate/mutate '[a b c d] [] {:cache-dir (str (io/file dir "cache"))})))))
        (f baseline-guard @references @children)))))

(deftest the-handoff-guard-refreshes-before-each-parent-target-and-stays-after-handoff
  (with-stuck-second-target
    (fn [baseline references children]
      (is (= 2 (count references)))
      (is (not (identical? (:files baseline) (:files (first references)))))
      (is (not (identical? (:files (first references)) (:files (second references)))))
      (is (= '[b c d] (mapv first children)))
      (doseq [[_ options] children]
        (is (identical? (second references) (:handoff-guard options)))))))

(deftest every-handoff-gets-the-real-guard-functions-from-the-command
  (with-stuck-second-target
    (fn [_ _ children]
      (is (= '[b c d] (mapv first children)))
      (doseq [[_ options] children]
        (is (identical? guard/look (get-in options [::mutate/handoff-functions :look])))
        (let [checked-look (get-in options [::mutate/handoff-functions :checked-look])]
          (is (fn? checked-look))
          (with-redefs [run/checked-look (fn [& _] (throw (AssertionError. "redefined protected check")))]
            (is (= {:changed [:changed]} (checked-look (constantly [:changed]) :guard {})))))
        (is (identical? run/files-changed-stop (get-in options [::mutate/handoff-functions :files-changed-stop])))
        (is (identical? mutate/guard-findings (get-in options [::mutate/handoff-functions :guard-findings])))))))

(deftest later-targets-keep-the-target-that-handed-off
  (with-stuck-second-target
    (fn [_ _ children]
      (is (= '[b c d] (mapv first children)))
      (is (= '[b b b] (mapv (comp :handoff-target second) children)))
      (is (= ["b-mutant" "b-mutant" "b-mutant"] (mapv (comp :handoff-mutant second) children))))))

(defn- with-target-page-context [summary f]
  (fixtures/with-temp-dir
    (fn [dir]
      (run-cli-on-two-targets dir
                              (fn [run]
                                (let [seen (atom nil)]
                                  (with-redefs [mutate/mutate-source (fn [& _] summary)
                                                mutate/write-target-report (fn [summary _]
                                                                             (reset! seen (:page-context (meta summary))))]
                                    (let [[code output] (run "mutacio.fixtures.target")]
                                      (is (= 0 code) output)))
                                  (f dir @seen)))))))

(deftest a-target-page-keeps-the-summary-context
  (let [context {:target 'child-target
                 :source "child source"
                 :test-names ["child-test"]}]
    (with-target-page-context (with-meta {:totals (totals-of 0 0 0)} {:page-context context})
      (fn [_ actual]
        (is (= context actual))))))

(deftest a-target-page-builds-a-context-when-the-summary-has-none
  (with-target-page-context {:totals (totals-of 0 0 0)}
    (fn [dir actual]
      (is (= {:target 'mutacio.fixtures.target
              :file (apply/relative-path (io/file dir (fixtures/project-path 'mutacio.fixtures.target)))
              :source (fixtures/target-of "two-targets")
              :test-nss '[mutacio.fixtures.other-test mutacio.fixtures.target-test]
              :test-names (map report/test-name (run/test-vars-of '[mutacio.fixtures.other-test mutacio.fixtures.target-test]))
              :since nil}
             actual)))))

(deftest a-child-uses-a-temporary-report-when-creating-the-cache-folder-throws
  (fixtures/with-temp-dir
    (fn [dir]
      (let [cache-dir (str (io/file dir "cache"))]
        (with-redefs [io/make-parents (fn [file]
                                        (is (= (io/file cache-dir "reports" "a.edn") file))
                                        (throw (IOException. "Cannot create cache folder.")))]
          (with-children {'a {:totals (totals-of 1 1 0)}}
            (fn [ran]
              (with-out-str
                (is (= 0 (mutate/mutate-in-children {} '[a] '[a-test] {:cache-dir cache-dir}))))
              (let [report (io/file (last (first @ran)))]
                (is (.isFile report))
                (is (not= (io/file cache-dir "reports" "a.edn") report))
                (.delete report)))))))))

(deftest baseline-stages-account-for-a-real-run
  (with-baseline-project
    (fn [root run]
      (let [{:keys [reports]} (run {})]
        (doseq [{:keys [baseline-ms baseline-stages baseline-recording-stages]} reports]
          (is (= #{:cache-key-ms :guard-snapshot-ms :record-targets-ms :var-snapshot-ms :capture-scan-ms :recording-ms :git-ignored-ms :guard-start-ms :cache-write-ms :other-ms} (set (keys baseline-stages))))
          (is (every? nat-int? (vals baseline-stages)))
          (is (= baseline-ms (reduce + (vals baseline-stages))))
          (is (= #{:wrap-ms :tests-ms :fixtures-and-test-overhead-ms :unwrap-ms :other-ms} (set (keys baseline-recording-stages))))
          (is (every? nat-int? (vals baseline-recording-stages)))
          (is (= (:recording-ms baseline-stages) (reduce + (vals baseline-recording-stages)))))
        (doseq [file (file-seq (io/file root "cache"))
                :when (and (.isFile file) (str/ends-with? (.getName file) ".edn"))
                entry (filter map? (tree-seq coll? seq (edn/read-string (slurp file))))]
          (is (not-any? #(contains? entry %) [:baseline-stages :baseline-recording-stages :recording-stages :test-load-ms :captured-functions :capture-scan-ms])))))))

(deftest reused-baseline-stages-account-only-for-reuse
  (with-baseline-project
    (fn [root run]
      (run {})
      (forget-baseline-outcomes! root)
      (let [{:keys [reports]} (run {})]
        (doseq [{:keys [baseline-ms baseline-reused? baseline-stages baseline-recording-stages]} reports]
          (is (true? baseline-reused?))
          (is (= #{:cache-key-ms :write-check-ms :guard-snapshot-ms :git-ignored-ms :guard-start-ms :other-ms} (set (keys baseline-stages))))
          (is (every? nat-int? (vals baseline-stages)))
          (is (= baseline-ms (reduce + (vals baseline-stages))))
          (is (nil? baseline-recording-stages)))))))

(deftest test-namespace-loading-has-its-own-time
  (let [loaded (with-redefs [require (fn [ns-sym] (when (= 'my.app-test ns-sym) (Thread/sleep 60)))]
                 (mutate/load-namespaces '[my.app] '[my.app-test]))]
    (is (<= 60 (:test-load-ms loaded)))
    (is (< (get loaded 'my.app) (:test-load-ms loaded)))))

(deftest baseline-stages-attribute-the-guard-git-and-cache-work
  (with-baseline-project
    (fn [_ run]
      (let [snapshot guard/snapshot
            start guard/start
            ignored-paths git/ignored-paths
            captured-functions run/captured-functions
            write-baseline! cache/write-baseline!
            {:keys [reports]} (with-redefs [run/captured-functions (fn [targets] (Thread/sleep 20) (captured-functions targets))
                                            guard/snapshot (fn [& args] (Thread/sleep 20) (apply snapshot args))
                                            guard/start (fn [& args] (Thread/sleep 20) (apply start args))
                                            git/ignored-paths (fn [& args] (Thread/sleep 20) (apply ignored-paths args))
                                            cache/write-baseline! (fn [& args] (Thread/sleep 20) (apply write-baseline! args))]
                                (run {}))]
        (doseq [{:keys [baseline-stages]} reports]
          (is (<= 20 (:capture-scan-ms baseline-stages)))
          (is (<= 20 (:guard-snapshot-ms baseline-stages)))
          (is (<= 20 (:git-ignored-ms baseline-stages)))
          (is (<= 40 (:guard-start-ms baseline-stages)))
          (is (<= 20 (:cache-write-ms baseline-stages))))))))

(deftest a-supplied-job-baseline-keeps-work-times-and-provenance-in-the-edn-report
  (fixtures/with-project "labels"
    (fn []
      (fixtures/with-temp-dir
        (fn [root]
          (let [nss '[mutacio.fixtures.target-test]
                baseline (assoc (run/baseline {'mutacio.fixtures.target ["label"]} (run/plan-jobs nss 2 {}) nil)
                                :baseline-failed-work-ms 7
                                :baseline-resource-locks {:machine-wait-ms 3}
                                :baseline-worker-count 2
                                :baseline-transport-times {:write-ms 2})
                file (io/file root "report.edn")
                summary (run-target {:defs ["label"]
                                     :baseline-result baseline
                                     :report (str file)})
                written (edn/read-string (slurp file))]
            (is (every? nat-int? (vals (:baseline-stages written))))
            (doseq [key [:baseline-job-times :baseline-timing-hints? :capture-provenance
                         :baseline-failed-work-ms :baseline-resource-locks :baseline-transport-times :baseline-worker-count]]
              (is (contains? baseline key))
              (is (= (get baseline key) (get summary key) (get written key))))))))))

(def ^:private loop-test-nss '[mutacio.fixtures.target-test mutacio.fixtures.job-once-test mutacio.fixtures.job-hook-test])
(def ^:private loop-targets {'mutacio.fixtures.target ["label" "fixture" "unused"]})

(defn- with-loop-project [f]
  (require 'clojure.spec.test.alpha)
  (fixtures/with-namespaces "baseline-jobs" (cons 'mutacio.fixtures.target loop-test-nss)
    #(let [socket-baseline mutate/socket-baseline]
       (with-redefs [clojure.core/require (fn [n] (assert (find-ns n)))
                     mutate/socket-baseline (fn [targets tests options snapshot! hints]
                                              (socket-baseline targets tests
                                                               (merge {::mutate/load-wait-ms 1000
                                                                       ::mutate/job-wait-ms 1000
                                                                       ::mutate/stop-wait-ms 200
                                                                       ::mutate/command-wait-ms 1000
                                                                       ::mutate/dump-wait-ms 50}
                                                                      options)
                                                               snapshot! hints))]
         (f)))))

(defn- loop-baseline [] (mutate/in-jvm-baseline loop-targets loop-test-nss {::mutate/transport-wait-ms 25} 3 (fn []) {}))

(deftest queue-baseline-equals-the-serial-record
  (with-loop-project
    (fn []
      (let [serial (run/baseline loop-targets loop-test-nss nil) result (loop-baseline)]
        (is (= (dissoc (:covered serial) :test-ms) (dissoc (:covered result) :test-ms)))
        (is (= (:captured-functions serial) (:captured-functions result)))
        (is (= 6 (get-in result [:covered :test-count])))
        (is (= 3 (count (:baseline-job-times result))))
        (is (every? nat-int? (vals (:baseline-stages result))))
        (doseq [key [:state-ms :dispatch-ms :merge-ms :worker-load-ms :jobs-ms :worker-stop-ms]] (is (contains? (:baseline-stages result) key)))
        (doseq [job (:baseline-job-times result)]
          (is (every? #(contains? job %) [:run-id :worker :generation :job-id :input-fingerprint :accepted-ms :work-ms :stages :recording-stages]))
          (is (= :baseline (get-in job [:baseline-trace :trace :steps 0 :kind])))
          (is (pos-int? (get-in job [:baseline-trace :trace :steps 0 :test-count])))
          (is (map? (get-in job [:baseline-trace :trace :steps 0 :slowest-test])))
          (is (<= (:accepted-ms job) (:work-ms job))))))))

(deftest every-load-and-main-snapshot-precede-job-work
  (with-loop-project
    (fn []
      (let [events (atom []) step worker/step loop-baseline run/baseline loads (atom [])]
        (with-redefs [clojure.core/require #(swap! loads conj %)
                      worker/step (fn [state connection command] (let [next (step state connection command)] (swap! events conj [(:type command) (:worker command)]) next))
                      run/baseline (fn [& args] (is (= [[:init 1] [:init 2] [:init 3] [:snapshot-main] [:snapshot 1] [:snapshot 2] [:snapshot 3]] (take 7 @events))) (apply loop-baseline args))]
          (mutate/in-jvm-baseline loop-targets loop-test-nss {} 3 #(swap! events conj [:snapshot-main]) {}))
        (is (= (vec (apply concat (repeat 3 (cons 'mutacio.fixtures.target loop-test-nss)))) (vec (remove #{'clojure.spec.test.alpha} @loads))))))))

(deftest one-job-plain-fallback-disables-all-selection
  (with-loop-project
    (fn []
      (let [coverage run/coverage result (with-redefs [run/coverage (fn [loop-targets job limit] (cond-> (coverage loop-targets job limit) (= 1 (:id job)) (assoc :outcome :failed)))] (loop-baseline))]
        (is (string? (:note result)))
        (is (empty? (get-in result [:covered :recorded])))
        (is (empty? (get-in result [:covered :tests])))
        (is (= 6 (get-in result [:covered :test-count])))))))

(defn- with-loop-replies [transform f]
  (let [pair transport/queue-pair
        wrap (fn [connection] (reify transport/Transport (send! [_ message] (doseq [reply (transform message)] (transport/send! connection reply))) (receive! [_ timeout-ms] (transport/receive! connection timeout-ms))))]
    (with-redefs [transport/queue-pair (fn [] (mapv wrap (pair)))] (f))))

(deftest missing-job-stops-setup
  (with-loop-project #(with-loop-replies (fn [m] (if (and (= :job-completed (:type m)) (= 1 (:job-id m))) [] [m])) (fn [] (is (thrown-with-msg? clojure.lang.ExceptionInfo #"missing" (loop-baseline)))))))

(deftest failed-job-stops-setup
  (with-loop-project #(with-redefs [run/baseline (fn [& _] (throw (ex-info "plain failed" {})))] (is (thrown-with-msg? clojure.lang.ExceptionInfo #"job 0 failed: plain failed" (loop-baseline))))))

(deftest old-generation-cannot-fill-a-missing-job
  (with-loop-project #(with-loop-replies (fn [m] [(cond-> m (= :job-completed (:type m)) (update :generation inc))]) (fn [] (is (thrown-with-msg? clojure.lang.ExceptionInfo #"missing" (loop-baseline)))))))

(deftest wrong-input-fingerprint-stops-setup
  (with-loop-project #(with-loop-replies (fn [m] [(cond-> m (= :job-completed (:type m)) (assoc :input-fingerprint "wrong"))]) (fn [] (is (thrown-with-msg? clojure.lang.ExceptionInfo #"fingerprint" (loop-baseline)))))))

(deftest duplicate-cannot-fill-a-missing-job
  (with-loop-project
    (fn []
      (let [first-reply (atom nil) plan-jobs run/plan-jobs]
        (with-redefs [run/plan-jobs (fn [nss _ hints] (plan-jobs nss 2 hints))]
          (with-loop-replies (fn [m] (if (= :job-completed (:type m)) (if-let [old @first-reply] [old old] (do (reset! first-reply m) [m m])) [m]))
            #(is (thrown-with-msg? clojure.lang.ExceptionInfo #"missing" (mutate/in-jvm-baseline loop-targets loop-test-nss {::mutate/transport-wait-ms 25} 1 (fn []) {})))))))))

(deftest duplicate-replies-are-accepted-once
  (with-loop-project #(with-loop-replies (fn [m] (if (contains? #{:loaded :job-started :job-completed} (:type m)) [m m] [m])) (fn [] (is (= 3 (count (:baseline-job-times (loop-baseline)))))))))

(deftest main-writes-one-merged-record-and-the-report
  (with-loop-project
    #(fixtures/with-temp-dir
       (fn [root]
         (let [writes (atom []) write! cache/write-baseline! report (io/file root "report.edn")]
           (with-redefs [cache/write-baseline! (fn [& args] (swap! writes conj args) (apply write! args))]
             (let [result (atom nil)]
               (with-out-str (reset! result (mutate/mutate-source 'mutacio.fixtures.target "target.clj" (fixtures/target-of "baseline-jobs") loop-test-nss {:defs ["label"]
                                                                                                                                                            ::mutate/baseline-workers 3
                                                                                                                                                            :cache-dir (str (io/file root "cache"))
                                                                                                                                                            :guard-root (str root)
                                                                                                                                                            :report (str report)})))
               (is (= 1 (count @writes)))
               (is (= 6 (-> @writes first (nth 2) (get-in [:covered :test-count]))))
               (is (= (:baseline-job-times @result) (:baseline-job-times (edn/read-string (slurp report))))))))))))

(deftest setup-failure-writes-only-a-failure-report-and-runs-no-mutant
  (with-loop-project
    #(fixtures/with-temp-dir
       (fn [root]
         (let [writes (atom []) report (io/file root "report.edn")]
           (with-redefs [run/baseline (fn [& _] (throw (ex-info "failed job" {}))) cache/write-baseline! (fn [& args] (swap! writes conj args)) run/run-all (fn [& _] (throw (AssertionError. "mutants must not run")))]
             (is (thrown-with-msg? clojure.lang.ExceptionInfo #"failed job" (with-out-str (mutate/mutate-source 'mutacio.fixtures.target "target.clj" (fixtures/target-of "baseline-jobs") loop-test-nss {:defs ["label"]
                                                                                                                                                                                                          ::mutate/baseline-workers 3
                                                                                                                                                                                                          :cache-dir (str (io/file root "cache"))
                                                                                                                                                                                                          :guard-root (str root)
                                                                                                                                                                                                          :report (str report)})))))
           (is (empty? @writes))
           (let [summary (edn/read-string (slurp report))]
             (is (= :baseline-failed (:stop-reason summary)))
             (is (= 2 (:exit summary)))
             (is (= [] (:mutants summary)))
             (is (map? (:baseline-stages summary)))))))))

(deftest explicit-timeout-and-all-tests-keep-the-serial-path
  (with-loop-project
    #(doseq [options [{:timeout 10000} {:all-tests true}]]
       (with-redefs [mutate/in-jvm-baseline (fn [& _] (throw (AssertionError. "worker must not start")))]
         (let [result (atom nil)]
           (with-out-str (reset! result (mutate/shared-baseline loop-targets loop-test-nss (assoc options ::mutate/baseline-workers 3))))
           (is (nil? (:baseline-job-times @result))))))))

(deftest a-single-worker-also-checks-the-accepted-work-limit
  (with-loop-project
    #(let [record {:ms 600000
                   :covered {:tests {}
                             :recorded #{}
                             :reached-outside #{}
                             :hooked? false
                             :test-count 6
                             :test-ms {}}}]
       (with-redefs [run/baseline (fn [& _] record)]
         (is (thrown-with-msg? clojure.lang.ExceptionInfo #"past 600000" (mutate/in-jvm-baseline loop-targets loop-test-nss {} 1 (fn []) {})))))))

(deftest a-baseline-file-write-stops-before-publication
  (with-loop-project
    #(fixtures/with-temp-dir
       (fn [root]
         (let [loop-baseline run/baseline writes (atom [])]
           (with-redefs [run/baseline (fn [& args] (let [result (apply loop-baseline args)] (spit (io/file root "test-write.txt") "changed") result)) cache/write-baseline! (fn [& args] (swap! writes conj args))]
             (is (thrown-with-msg? clojure.lang.ExceptionInfo #"(?s)baseline changed files.*If an editor or another program did, keep the changes and run again" (with-out-str (mutate/shared-baseline loop-targets loop-test-nss {::mutate/baseline-workers 3
                                                                                                                                                                                                                                   :guard-root (str root)
                                                                                                                                                                                                                                   :cache-dir (str (io/file root "cache"))})))))
           (is (empty? @writes)))))))

(deftest exact-reuse-starts-no-worker-and-is-independent-of-worker-count
  (with-loop-project
    #(fixtures/with-temp-dir
       (fn [root]
         (let [result (atom nil) options {::mutate/baseline-workers 2
                                          :guard-root (str root)
                                          :cache-dir (str (io/file root "cache"))}]
           (with-out-str (mutate/shared-baseline loop-targets loop-test-nss options))
           (with-redefs [mutate/in-jvm-baseline (fn [& _] (throw (AssertionError. "reused baseline starts no worker")))]
             (with-out-str (reset! result (mutate/shared-baseline loop-targets loop-test-nss (assoc options ::mutate/baseline-workers 5)))))
           (is (:baseline-reused? @result)))))))

(deftest failed-baseline-job-exits-two
  (with-loop-project
    #(fixtures/with-temp-dir
       (fn [root]
         (let [exit (atom nil)]
           (with-redefs [mutate/mutate (fn [& _] (loop-baseline)) run/baseline (fn [& _] (throw (ex-info "failed job" {})))]
             (with-out-str (reset! exit (mutate/run-cli ["app.core" "-t" "app.core-test"] (str (io/file root "applied.edn")) nil {::mutate/folder-lock :held}))))
           (is (= 2 @exit)))))))

(deftest a-replaced-generations-late-result-cannot-complete-the-manifest
  (let [identity {:run-id "run"
                  :worker 1
                  :generation 2
                  :input-fingerprint "input"}
        job {:id 0}
        state {:phase :running
               :run-id "run"
               :workers {1 identity}
               :assignments {0 identity}
               :dispatched #{0}
               :jobs [job]
               :started #{0}
               :records {}}
        reply (transport/message (assoc identity :generation 1) :job-completed {:job-id 0
                                                                                :work-ms 1
                                                                                :record {:ms 1
                                                                                         :covered {:tests {}
                                                                                                   :recorded #{}
                                                                                                   :reached-outside #{}
                                                                                                   :hooked? false
                                                                                                   :test-count 0
                                                                                                   :test-ms {}}}})]
    (is (= state (mutate/baseline-state state reply)))
    (is (= :running (:phase (mutate/baseline-state state reply))))))

(deftest guard-approval-follows-merge-and-worker-stop
  (with-loop-project
    (fn []
      (let [events (atom []) step worker/step merge-baselines run/merge-baselines]
        (with-redefs [worker/step (fn [state connection command] (let [next (step state connection command)] (when (= :stop (:type command)) (swap! events conj :stop)) next)) run/merge-baselines (fn [& args] (swap! events conj :merge) (apply merge-baselines args))]
          (mutate/in-jvm-baseline loop-targets loop-test-nss {::mutate/baseline-guard-check! #(swap! events conj :guard-approved)} 3 (fn []) {}))
        (is (= [:merge :stop :stop :stop :guard-approved] @events))))))

(deftest job-retry-keeps-only-the-accepted-record
  (require 'clojure.spec.test.alpha)
  (fixtures/with-project "baseline-job-retries"
    #(with-redefs [clojure.core/require (fn [n] (assert (find-ns n)))]
       (let [nss '[mutacio.fixtures.target-test] result (mutate/in-jvm-baseline {'mutacio.fixtures.target ["label" "first-attempt" "accepted-attempt"]} nss {} 2 (fn []) {})]
         (is (string? (:retry-note result)))
         (is (not (contains? (get-in result [:covered :tests]) '[mutacio.fixtures.target first-attempt])))
         (is (= '#{mutacio.fixtures.target-test/labels} (get-in result [:covered :tests '[mutacio.fixtures.target accepted-attempt]])))
         (is (= 1 @@(ns-resolve 'mutacio.fixtures.target-test 'unrelated-runs)))))))

(deftest a-loaded-reply-cannot-name-another-transports-slot
  (with-loop-project
    #(with-loop-replies (fn [message] (if (and (= :loaded (:type message)) (= 1 (:worker message))) [(assoc message :worker 2) message] [message]))
       (fn [] (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Wrong baseline worker slot" (loop-baseline)))))))

(defn- empty-loop-record []
  {:ms 0
   :covered {:tests {}
             :recorded #{}
             :reached-outside #{}
             :hooked? false
             :test-count 0
             :test-ms {}}})

(defn- scripted-baseline [options replies]
  (let [identity {:run-id "run"
                  :worker 1
                  :generation 1
                  :input-fingerprint "hash"}
        clock (atom 0)
        calls (atom 0)
        pending (atom [])
        waits (atom [])
        connection (reify transport/Transport
                     (send! [_ message] (swap! pending into (if (fn? replies) (replies message) (get replies (:type message)))))
                     (receive! [_ timeout-ms]
                       (when (> (swap! calls inc) 32)
                         (throw (AssertionError. "scripted baseline receive budget exhausted")))
                       (swap! waits conj timeout-ms)
                       (let [[elapsed type payload] (first @pending)]
                         (swap! pending #(vec (rest %)))
                         (swap! clock + (* (if (and type (<= elapsed timeout-ms)) elapsed timeout-ms) 1000000))
                         (when (and type (<= elapsed timeout-ms))
                           (transport/message identity type payload)))))]
    {:result (mutate/baseline-loop [] [] (assoc options ::mutate/nano-time #(deref clock))
                                   [(cond-> {:identity identity
                                             :connection connection}
                                      (::process options) (assoc :process :fake))] (fn []) {})
     :waits @waits}))

(defn- successful-loop-replies []
  {:init [[0 :loaded {}]]
   :baseline-job [[0 :job-started {:job-id 0}] [0 :job-completed {:job-id 0
                                                                  :work-ms 0
                                                                  :record (empty-loop-record)}]]
   :stop [[0 :stopped {}]]})

(deftest transport-phases-have-separate-adr-deadlines
  (is (= [300000 610000 610000 10000] (:waits (scripted-baseline {} (successful-loop-replies))))))

(deftest process-stop-times-include-the-confirmation-wait-with-the-worker-slot
  (let [result (:result (scripted-baseline {::process true
                                            ::mutate/stop-wait-ms 19}
                                           (assoc (successful-loop-replies) :stop [[7 :stopped {:transport-times {}}]])))]
    (is (= 1 (get-in result [:baseline-worker-times 0 :worker])))
    (is (= 7 (get-in result [:baseline-worker-times 0 :stop-ms])))))

(deftest explicit-job-limit-keeps-the-supervisor-margin
  (is (= [300000 10042 10042 10000] (:waits (scripted-baseline {:timeout 42} (successful-loop-replies))))))

(deftest each-permitted-attempt-restarts-its-own-deadline
  (let [replies (assoc (successful-loop-replies) :baseline-job
                       [[0 :job-started {:job-id 0}]
                        [90 :job-retrying {:job-id 0
                                           :attempt 2}]
                        [90 :job-retrying {:job-id 0
                                           :attempt 3}]
                        [90 :job-completed {:job-id 0
                                            :work-ms 270
                                            :record (empty-loop-record)}]])]
    (is (= [17 100 100 100 100 19]
           (:waits (scripted-baseline {::mutate/load-wait-ms 17
                                       ::mutate/job-wait-ms 100
                                       ::mutate/stop-wait-ms 19}
                                      replies))))))

(deftest ordinary-and-duplicate-attempt-messages-cannot-extend-a-deadline
  (doseq [noise [[40 :job-started {:job-id 0}] [40 :job-retrying {:job-id 0
                                                                  :attempt 2}]]]
    (let [replies (assoc (successful-loop-replies) :baseline-job
                         [[0 :job-started {:job-id 0}]
                          [90 :job-retrying {:job-id 0
                                             :attempt 2}]
                          noise
                          [70 :job-completed {:job-id 0
                                              :work-ms 200
                                              :record (empty-loop-record)}]])]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"missing.*jobs-ms"
                            (scripted-baseline {::mutate/job-wait-ms 100} replies))))))

(deftest load-and-stop-have-independent-short-wait-hooks
  (doseq [[options replies stage]
          [[{::mutate/load-wait-ms 10} (assoc (successful-loop-replies) :init [[11 :loaded {}]]) "worker-load-ms"]
           [{::mutate/stop-wait-ms 10} (assoc (successful-loop-replies) :stop [[11 :stopped {}]]) "worker-stop-ms"]]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo (re-pattern (str "missing.*" stage)) (scripted-baseline options replies)))))

(defn- with-async-baseline [delays options f]
  (let [[main connection] (transport/queue-pair)
        result-options {:timeout nil
                        :all-tests false
                        :show-test-output false}
        identity {:run-id "async"
                  :worker 1
                  :generation 1
                  :input-fingerprint (worker/input-fingerprint [] [] result-options)}
        baseline run/baseline
        stopped (atom false)
        failure (atom nil)
        thread (Thread. (bound-fn []
                          (try
                            (loop [state {:phase :new
                                          :identity identity}]
                              (when-not (= :stopped (:phase state))
                                (let [command (transport/receive! connection 2000)]
                                  (-> delays (dissoc :baseline-job) (get (:type command) 0) long Thread/sleep)
                                  (when (= :stop (:type command)) (reset! stopped true))
                                  (recur (worker/step state connection command)))))
                            (catch InterruptedException _)
                            (catch Throwable e (reset! failure e)))))]
    (.start thread)
    (try
      (with-redefs [run/baseline (fn [& args] (-> delays (get :baseline-job 0) long Thread/sleep) (apply baseline args))]
        ;; a mutant that breaks the worker must fail the test in seconds, not after the default limits of a real run
        (f #(mutate/baseline-loop [] [] (merge {::mutate/load-wait-ms 2000
                                                ::mutate/job-wait-ms 2500
                                                ::mutate/stop-wait-ms 500}
                                               options) [{:identity identity
                                                          :connection main}] (fn []) {}) stopped))
      (finally (.interrupt thread) (.join thread 1000)
               (is (not (.isAlive thread)))))
    (when @failure (throw @failure))))

(deftest asynchronous-successful-job-can-take-more-than-one-second
  (with-async-baseline {:baseline-job 1300} {} (fn [run! _] (is (= 0 (get-in (run!) [:covered :test-count]))))))

(deftest asynchronous-stop-is-confirmed-before-the-final-guard
  (let [seen (atom nil)]
    (with-async-baseline {:stop 100} {::mutate/baseline-guard-check! #(reset! seen :approved)}
      (fn [run! stopped]
        (let [result (run!)]
          (is @stopped)
          (is (= :approved @seen))
          (is (<= 90 (get-in result [:baseline-stages :worker-stop-ms]))))))))

(deftest missing-stop-confirmation-exits-two-without-guard-approval
  (let [approved (atom false) exit (atom nil)]
    (with-redefs [mutate/mutate (fn [& _]
                                  (scripted-baseline {::mutate/stop-wait-ms 10
                                                      ::mutate/baseline-guard-check! #(reset! approved true)}
                                                     (assoc (successful-loop-replies) :stop [])))]
      (with-out-str (reset! exit (mutate/run-cli ["app.core" "-t" "app.core-test"] ".mutate-applied.edn" nil {::mutate/folder-lock :held}))))
    (is (= 2 @exit))
    (is (false? @approved))))

(deftest namespace-lists-initialize-like-vectors
  (is (= 0 (get-in (mutate/in-jvm-baseline '() '() {} 1 (fn []) {}) [:covered :test-count])))
  (with-loop-project
    #(is (= (dissoc (:covered (loop-baseline)) :test-ms)
            (dissoc (:covered (mutate/in-jvm-baseline (map (fn [[n defs]] (list n (apply list defs))) loop-targets)
                                                      (apply list loop-test-nss) {} 3 (fn []) {})) :test-ms)))))

(defn- coordinator-state []
  (let [identity {:run-id "run"
                  :worker 1
                  :generation 1
                  :input-fingerprint "hash"}]
    {:phase :running
     :run-id "run"
     :workers {1 identity}
     :loaded #{1}
     :stopped #{}
     :assignments {0 identity}
     :dispatched #{0}
     :started #{0}
     :attempts {0 1}
     :jobs [{:id 0}]
     :records {}}))

(deftest failed-job-keeps-setup-status-and-failed-work
  (let [state (coordinator-state)
        reply (transport/message (get-in state [:workers 1]) :job-completed
                                 {:job-id 0
                                  :failure "broken"
                                  :work-ms 7
                                  :baseline-stages {:recording-ms 5}})
        failure (try (mutate/baseline-state state reply)
                     (catch clojure.lang.ExceptionInfo e e))]
    (is (= {:mutacio.error/setup true
            :baseline-stages {:recording-ms 5}
            :baseline-failed-work-ms 7
            :baseline-job-times [{:worker 1
                                  :generation 1
                                  :job-id 0
                                  :baseline-trace nil}]}
           (ex-data failure)))
    (is (= {} (:records state)))))

(deftest reply-at-the-deadline-is-too-late-even-when-present
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"missing.*worker-load-ms"
                        (scripted-baseline {::mutate/transport-wait-ms 10}
                                           (assoc (successful-loop-replies) :init [[10 :loaded {}]])))))

(deftest coordinator-ignores-each-unrelated-identity-independently
  (let [state (assoc (coordinator-state) :started #{}) identity (get-in state [:workers 1])]
    (doseq [change [{:run-id "other"} {:worker 2} {:generation 2}]]
      (is (= state (mutate/baseline-state state (transport/message (merge identity change) :job-started {:job-id 0})))))))

(deftest coordinator-retries-only-started-jobs-in-attempt-order
  (let [state (coordinator-state) identity (get-in state [:workers 1]) reply #(transport/message identity :job-retrying {:job-id 0
                                                                                                                         :attempt %})]
    (is (= 2 (get-in (mutate/baseline-state state (reply 2)) [:attempts 0])))
    (is (= state (mutate/baseline-state state (reply 3))))
    (is (= (assoc state :started #{}) (mutate/baseline-state (assoc state :started #{}) (reply 2))))
    (let [retried (mutate/baseline-state state (reply 2))]
      (is (= retried (mutate/baseline-state retried (reply 2))))
      (is (= 3 (get-in (mutate/baseline-state retried (reply 3)) [:attempts 0]))))))

(deftest coordinator-requires-stop-dispatch-before-confirmation
  (let [state (coordinator-state) reply (transport/message (get-in state [:workers 1]) :stopped {})]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unexpected baseline stop" (mutate/baseline-state state reply)))
    (is (= #{1} (:stopped (mutate/baseline-state (assoc state :phase :stopping) reply))))))

(deftest accepted-work-just-below-the-limit-is-valid
  (let [record (assoc (empty-loop-record) :ms 599999)]
    (is (= 599999 (:ms (mutate/merge-baseline-replies [] [(assoc (run/namespace-job []) :id 0)]
                                                      [{:job-id 0
                                                        :record record}] {}))))))

(deftest shared-worker-baseline-snapshots-only-after-loading-and-shutdown
  (with-loop-project
    #(fixtures/with-temp-dir
       (fn [root]
         (let [events (atom []) snapshot guard/snapshot step worker/step]
           (with-redefs [guard/snapshot (fn [& args] (swap! events conj :snapshot) (apply snapshot args))
                         worker/step (fn [state connection command] (let [next (step state connection command)] (swap! events conj (:type command)) next))]
             (with-out-str (mutate/shared-baseline loop-targets loop-test-nss {::mutate/baseline-workers 2
                                                                               :guard-root (str root)})))
           (is (= [:init :init :snapshot :snapshot :snapshot :baseline-job :baseline-job :stop :stop :snapshot] @events)))))))

(deftest baseline-cache-mode-follows-the-actual-execution-path
  (with-loop-project
    #(fixtures/with-temp-dir
       (fn [root]
         (let [modes (atom []) inputs cache/baseline-inputs]
           (with-redefs [cache/baseline-inputs (fn [root nss options] (swap! modes conj (:baseline-mode options)) (inputs root nss options))]
             (doseq [options [{::mutate/baseline-workers 1}
                              {::mutate/baseline-workers 1
                               :all-tests true}
                              {::mutate/baseline-workers 1
                               :timeout 10000}
                              {}]]
               (with-out-str (mutate/shared-baseline loop-targets loop-test-nss (assoc options :cache-dir (str (io/file root (str (count @modes)))) :guard-root (str root))))))
           (is (= [:jobs :serial :serial :serial] @modes)))))))

(deftest coordinator-ignores-undispatched-unassigned-and-accepted-work
  (let [state (coordinator-state) reply (transport/message (get-in state [:workers 1]) :job-completed {:job-id 0
                                                                                                       :work-ms 0
                                                                                                       :record (empty-loop-record)})]
    (doseq [state [(assoc state :dispatched #{}) (assoc state :assignments {}) (assoc state :records {0 :accepted})]]
      (is (= state (mutate/baseline-state state reply))))))

(deftest worker-baseline-excludes-existing-git-ignored-artifacts-from-both-snapshots
  (with-loop-project
    #(fixtures/with-temp-dir
       (fn [root]
         (fixtures/git-repo! root "ignored/")
         (fixtures/write! root "ignored/artifact.txt" "before")
         (let [baseline run/baseline result (atom nil)]
           (with-redefs [run/baseline (fn [& args] (let [result (apply baseline args)] (fixtures/write! root "ignored/artifact.txt" "after") result))]
             (with-out-str (reset! result (mutate/shared-baseline loop-targets loop-test-nss {::mutate/baseline-workers 2
                                                                                              :guard-root (str root)}))))
           (is (= 6 (get-in @result [:covered :test-count])))
           (is (= "after" (slurp (io/file root "ignored/artifact.txt")))))))))

(deftest worker-baseline-without-a-guard-does-not-scan-git-or-the-project
  (with-loop-project
    #(with-redefs [git/ignored-paths (fn [& _] (throw (AssertionError. "No git scan without a guard.")))
                   guard/snapshot (fn [& _] (throw (AssertionError. "No snapshot without a guard.")))]
       (let [result (atom nil)]
         (with-out-str (reset! result (mutate/shared-baseline loop-targets loop-test-nss {::mutate/baseline-workers 2})))
         (is (= 6 (get-in @result [:covered :test-count])))))))

(deftest worker-baseline-uses-cache-hints-only-with-cache-inputs
  (with-loop-project
    #(fixtures/with-temp-dir
       (fn [root]
         (let [lookups (atom []) result (atom nil)]
           (with-redefs [cache/baseline-timing-hints (fn [root inputs] (swap! lookups conj [root inputs]) {'mutacio.fixtures.target-test/labels 100})]
             (with-out-str (reset! result (mutate/shared-baseline loop-targets loop-test-nss {::mutate/baseline-workers 2
                                                                                              :cache-dir (str root)})))
             (is (true? (:baseline-timing-hints? @result)))
             (is (= 1 (count @lookups)))
             (is (map? (second (first @lookups))))
             (reset! lookups [])
             (with-out-str (reset! result (mutate/shared-baseline loop-targets loop-test-nss {::mutate/baseline-workers 2})))
             (is (false? (:baseline-timing-hints? @result)))
             (is (empty? @lookups))))))))

(deftest loading-each-job-and-stopping-start-separate-wait-budgets
  (let [job (run/namespace-job [])]
    (with-redefs [run/plan-jobs (fn [& _] {:jobs [(assoc job :id 0) (assoc job :id 1)]
                                           :baseline-stages {}})]
      (is (= [100 100 100 100 100 100]
             (:waits (scripted-baseline {::mutate/transport-wait-ms 100}
                                        (fn [{:keys [type job-id]}]
                                          (case type
                                            :init [[90 :loaded {}]]
                                            :baseline-job [[0 :job-started {:job-id job-id}]
                                                           [90 :job-completed {:job-id job-id
                                                                               :work-ms 90
                                                                               :record (empty-loop-record)}]]
                                            :stop [[90 :stopped {}]]
                                            [])))))))))

(deftest a-socket-load-deadline-is-not-restarted-after-init-dispatch
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"missing during worker-load-ms"
                        (scripted-baseline {::mutate/load-deadline-ns 0
                                            ::mutate/transport-wait-ms 10}
                                           (successful-loop-replies)))))

(deftest baseline-timeout-parses-as-a-positive-whole-number
  (let [{:keys [options errors]} (run-cli-options ["--baseline-timeout" "250"])]
    (is (nil? errors))
    (is (= 250 (:baseline-timeout options)))
    (is (nil? (:timeout options)))))

(deftest jobs-parses-only-positive-whole-worker-counts
  (doseq [n ["1" "2" "9223372036854775807"]]
    (let [{:keys [options errors]} (run-cli-options ["--jobs" n])]
      (is (nil? errors)) (is (= (parse-long n) (:jobs options)))))
  (is (not (contains? (:options (run-cli-options [])) :jobs)))
  (doseq [n ["0" "-1" "1.5" "auto" "abc" "" "9223372036854775808"]]
    (let [{:keys [errors]} (run-cli-options ["--jobs" n])]
      (is (= 1 (count errors)) n)
      (is (str/includes? (first errors) "Must be a whole number of at least 1") n)))
  (is (seq (:errors (run-cli-options ["--jobs"]))))
  (doseq [editing [{:apply "2:3:if"} {:restore true}]]
    (is (str/includes? (str/join (mutate/usage-errors (assoc editing :jobs 2) '[app])) "--jobs"))))

(deftest jobs-reaches-both-command-paths-and-child-arguments
  (doseq [children? [false true]]
    (let [received (atom nil) run (fn [_ _ options] (reset! received options) 0)]
      (with-redefs [mutate/run-test-namespaces (constantly [])
                    mutate/mutate run
                    mutate/mutate-in-children (fn [_ targets tests options] (run targets tests options))]
        (is (= 0 (:result (fixtures/capture-console
                           #(mutate/run-cli (cond-> ["app" "--jobs" "2"] children? (conj "--jvm-per-target")) "unused.edn" nil))))))
      (is (= 2 (:jobs @received)))))
  (is (= ["app" "--jobs" "3" "-r" "report.edn"] (mutate/child-args 'app [] {:jobs 3} "report.edn")))
  (is (= ["app" "-r" "report.edn"] (mutate/child-args 'app [] {} "report.edn"))))

(deftest jobs-selects-real-workers-and-explains-the-serial-exceptions
  (with-loop-project
    (fn []
      (doseq [[extra expected] [[{} :jobs] [{:all-tests true} :serial] [{:timeout 1} :serial]]]
        (let [calls (atom [])
              out (with-redefs [mutate/socket-baseline (fn [_ _ options & _] (is (= 2 (::mutate/worker-count options))) (swap! calls conj :jobs) {:ms 0})
                                run/baseline (fn [& _] (swap! calls conj :serial) {:ms 0})]
                    (with-out-str (mutate/shared-baseline loop-targets loop-test-nss (merge {:jobs 2} extra))))]
          (is (= [expected] @calls))
          (is (= (= expected :serial) (str/includes? out "--jobs uses the serial baseline")))
          (is (= (= expected :jobs) (str/includes? out "using 2 workers"))))))))

(deftest jobs-with-an-explicit-limit-rejects-the-combined-suite-before-every-test-mutants
  (fixtures/with-project "serial-baseline-limit"
    (fn []
      (with-redefs [socket-worker/with-workers (fn [& _] (throw (AssertionError. "started workers")))
                    run/run-all (fn [& _] (throw (AssertionError. "ran mutants after a failed baseline")))
                    cache/write-baseline! (fn [& _] (throw (AssertionError. "published a failed baseline")))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"tests ran past 1000 ms before any mutation. Raise --timeout"
                              (run-target (fixtures/target-of "serial-baseline-limit") {:jobs 2
                                                                                        :timeout 1000
                                                                                        :defs ["answer"]})))))))

(deftest parallel-start-reserves-once-and-hands-the-complete-pool-to-the-coordinator
  (let [events (atom []) snapshot! (fn []) hints {:test 3}
        options {:jobs 7
                 :folder-lock :owned
                 ::mutate/worker-count 2
                 ::mutate/load-wait-ms 41
                 ::mutate/stop-wait-ms 42
                 ::mutate/command-wait-ms 43
                 ::mutate/dump-wait-ms 44
                 :cache-dir "cache"}
        plan {:jobs [:one :two]
              :baseline-stages {}}
        workers [{:identity {:worker 1}
                  :load-deadline-ns 19}
                 {:identity {:worker 2}
                  :load-deadline-ns 23}]]
    (with-redefs-fn {#'mutate/this-jvm (constantly {:java "java"})
                     #'run/plan-jobs (fn [tests n received] (is (= '[app-test] tests)) (is (= 2 n)) (is (= hints received)) plan)
                     #'worker/input-fingerprint (fn [targets tests received]
                                                  (is (= [['app ["f"]]] targets)) (is (= '[app-test] tests))
                                                  (is (= {:timeout nil
                                                          :all-tests false
                                                          :show-test-output false}
                                                         received)) "hash")
                     #'lock/with-resources (fn [received f]
                                             (is (= {:shares 2} received)) (swap! events conj :reserve)
                                             (f {:core-paths ["core"]
                                                 :resource-locks {:core-wait-ms 3
                                                                  :machine-wait-ms 5}}))
                     #'socket-worker/with-workers (fn [description identities limits f]
                                                    (swap! events conj :start)
                                                    (is (= {:java "java"
                                                            :folder-lock :owned
                                                            :core-paths ["core"]
                                                            :resource-locks {:core-wait-ms 3
                                                                             :machine-wait-ms 5}}
                                                           description))
                                                    (is (= [1 2] (mapv :worker identities)))
                                                    (is (= 1 (->> identities (map :run-id) set count)))
                                                    (is (every? string? (map :run-id identities)))
                                                    (is (= [{:worker 1
                                                             :generation 1
                                                             :input-fingerprint "hash"}
                                                            {:worker 2
                                                             :generation 1
                                                             :input-fingerprint "hash"}]
                                                           (mapv #(dissoc % :run-id) identities)))
                                                    (is (= {:cache-dir "cache"
                                                            :load-wait-ms 41
                                                            :stop-wait-ms 42
                                                            :command-wait-ms 43
                                                            :dump-wait-ms 44}
                                                           limits))
                                                    (let [result (f workers)] (swap! events conj :ended) result))
                     #'mutate/baseline-loop (fn [targets tests received pool snapshot received-hints]
                                              (is (= [['app ["f"]]] targets)) (is (= '[app-test] tests))
                                              (is (= workers pool)) (is (identical? snapshot! snapshot)) (is (= hints received-hints))
                                              (is (= plan (::mutate/baseline-plan received)))
                                              (is (= 19 (::mutate/load-deadline-ns received)))
                                              (is (nil? (::mutate/baseline-guard-check! received)))
                                              {:baseline-stages {:jobs-ms 11}})}
      #(let [result (mutate/socket-baseline '((app ("f"))) '(app-test)
                                            (assoc options ::mutate/baseline-guard-check! (fn [] (swap! events conj :guard))) snapshot! hints)]
         (is (= 2 (:baseline-worker-count result)))
         (is (= {:jobs-ms 11
                 :worker-lock-ms 8}
                (:baseline-stages result)))))
    (is (= [:reserve :start :ended :guard] @events))))

(deftest worker-limits-have-explicit-defaults-and-accept-each-override
  (is (= {:cache-dir nil
          :load-wait-ms 300000
          :stop-wait-ms 10000
          :command-wait-ms 700000
          :dump-wait-ms 10000}
         (mutate/worker-limits {})))
  (is (= {:cache-dir "cache"
          :load-wait-ms 1
          :stop-wait-ms 2
          :command-wait-ms 3
          :dump-wait-ms 4}
         (mutate/worker-limits {:cache-dir "cache"
                                ::mutate/load-wait-ms 1
                                ::mutate/stop-wait-ms 2
                                ::mutate/command-wait-ms 3
                                ::mutate/dump-wait-ms 4}))))

(deftest parallel-resource-failure-keeps-worker-waits-and-launches-nothing
  (with-redefs [lock/with-resources (fn [options _]
                                      (is (= {:shares 2
                                              :cores 3
                                              :core-wait-ms 7
                                              :machine-wait-ms 8}
                                             options))
                                      (throw (ex-info "machine unavailable" {:resource-locks {:machine-wait-ms 8}})))]
    (let [failure (try (mutate/with-baseline-resources {:cores 3
                                                        :core-wait-ms 7
                                                        :machine-wait-ms 8
                                                        :jobs 2}
                         2
                         (fn [_] (throw (AssertionError. "launched without resources"))))
                       nil (catch clojure.lang.ExceptionInfo e e))]
      (is (= "machine unavailable" (ex-message failure)))
      (is (= {:machine-wait-ms 8} (:baseline-resource-locks (ex-data failure)))))))

(deftest an-empty-inventory-starts-no-worker-but-keeps-the-guard-barriers
  (let [events (atom [])]
    (with-redefs [socket-worker/with-workers (fn [& _] (throw (AssertionError. "started an empty pool")))
                  run/baseline (fn [targets tests options]
                                 (is (= {} targets)) (is (= [] tests)) (is (= 2 (:jobs options)))
                                 (swap! events conj :baseline) {:ms 0
                                                                :baseline-stages {}})]
      (is (= 0 (:baseline-worker-count (mutate/socket-baseline [] [] {:jobs 2
                                                                      :folder-lock :owned
                                                                      ::mutate/baseline-guard-check! #(swap! events conj :guard)}
                                                               #(swap! events conj :snapshot) {})))))
    (is (= [:snapshot :baseline :guard] @events))))

(deftest a-prepared-plan-is-used-once-without-looking-up-hints-again
  (with-loop-project
    (fn []
      (let [plan (run/plan-jobs loop-test-nss 2 {})]
        (with-redefs [run/plan-jobs (fn [& _] (throw (AssertionError. "planned twice")))]
          (let [result (mutate/in-jvm-baseline loop-targets loop-test-nss {::mutate/baseline-plan plan} 2 (fn []) {})]
            (is (= 6 (get-in result [:covered :test-count])))
            (is (= 2 (count (:baseline-job-times result))))))))))

(deftest public-jobs-reuse-crosses-worker-counts-but-never-modes
  (with-loop-project
    #(fixtures/with-temp-dir
       (fn [root]
         (let [socket-baseline (fn [targets tests options snapshot! hints]
                                 (mutate/in-jvm-baseline targets tests options 2 snapshot! hints))
               options {:jobs 2
                        :cache-dir (str root)}
               run! (fn [options] (let [result (atom nil)]
                                    (with-out-str (reset! result (mutate/shared-baseline loop-targets loop-test-nss options)))
                                    @result))]
           (with-redefs [mutate/socket-baseline socket-baseline]
             (is (false? (:baseline-reused? (run! options)))))
           (with-redefs [mutate/socket-baseline (fn [& _] (throw (AssertionError. "reuse started workers")))
                         mutate/baseline-worker-count (fn [& _] (throw (AssertionError. "reuse planned workers")))]
             (is (true? (:baseline-reused? (run! (assoc options :jobs 3))))))
           (is (false? (:baseline-reused? (run! (dissoc options :jobs)))))
           (is (true? (:baseline-reused? (run! (dissoc options :jobs)))))
           (with-redefs [mutate/socket-baseline (fn [& _] (throw (AssertionError. "reuse crossed modes")))]
             (is (true? (:baseline-reused? (run! options))))))))))

(deftest jobs-setup-failures-return-two-without-publication-or-mutants
  (with-loop-project
    #(fixtures/with-temp-dir
       (fn [root]
         (let [source (doto (io/file root "target.clj") (spit (fixtures/target-of "baseline-jobs")))
               report-file (io/file root "report.edn")]
           (doseq [phase [:start :authentication :load :job :shutdown]]
             (with-redefs [mutate/source-file (constantly source)
                           mutate/load-namespaces (fn [& _] {})
                           mutate/run-test-namespaces (constantly loop-test-nss)
                           socket-worker/with-workers (fn [& _] (throw (ex-info (name phase) {:mutacio.error/setup true})))
                           cache/write-baseline! (fn [& _] (throw (AssertionError. "published a failed baseline")))
                           run/run-all (fn [& _] (throw (AssertionError. "ran mutants after setup failed")))]
               (let [result (atom nil)]
                 (with-out-str (reset! result (mutate/run-cli ["mutacio.fixtures.target" "--jobs" "2" "-r" (str report-file)]
                                                              (str (io/file root "applied.edn")) (str (io/file root "cache")))))
                 (is (= 2 @result) (name phase))
                 (let [written (edn/read-string (slurp report-file))]
                   (is (= 2 (:exit written)))
                   (is (= :baseline-failed (:stop-reason written)))
                   (is (empty? (:mutants written))))))))))))

(deftest baseline-timeout-rejects-invalid-values
  (doseq [value ["0" "-1" "1.5" "abc" "" "9223372036854775808"]]
    (let [{:keys [errors]} (run-cli-options ["--baseline-timeout" value])]
      (is (= 1 (count errors)) value)
      (is (str/includes? (first errors) "Must be a positive whole number of milliseconds") value))))

(deftest run-cli-forwards-baseline-timeout-to-the-run
  (doseq [children? [false true]]
    (let [received (atom nil)
          run (fn [_ _ options] (reset! received options) 0)]
      (with-redefs [mutate/run-test-namespaces (constantly [])
                    mutate/mutate run
                    mutate/mutate-in-children (fn [_ targets tests options] (run targets tests options))]
        (is (= 0 (:result (fixtures/capture-console
                           #(mutate/run-cli (cond-> ["app.core" "--baseline-timeout" "250"]
                                              children? (conj "--jvm-per-target")) "unused.edn" nil))))))
      (is (= 250 (:baseline-timeout @received)))
      (is (nil? (:timeout @received))))))

(deftest baseline-timeout-stops-a-slow-baseline-and-names-the-option
  (fixtures/with-project "recording-baseline"
    (fn []
      (reset! @(ns-resolve 'mutacio.fixtures.target-test 'settings)
              {:slow-runs #{1 2}
               :slow-plain? true})
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"^The tests ran past 50 ms before any mutation\. Raise --baseline-timeout\.$"
                            (run-target (fixtures/target-of "recording-baseline")
                                        {:defs ["label"]
                                         :baseline-timeout 50})))
      (is (= 3 @@(ns-resolve 'mutacio.fixtures.target-test 'runs))))))

(deftest baseline-timeout-keeps-the-mutants-default-limit
  (fixtures/with-project "labels"
    (fn []
      (let [context (atom nil)
            baseline-ms (atom nil)
            baseline run/baseline
            run-all run/run-all]
        (with-redefs [run/baseline (fn [& args]
                                     (let [result (apply baseline args)]
                                       (reset! baseline-ms (:ms result))
                                       result))
                      run/run-all (fn [options mutants]
                                    (reset! context options)
                                    (run-all options mutants))]
          (let [summary (run-target {:baseline-timeout 1000
                                     :all-tests true})]
            (is (pos? (get-in summary [:totals :mutants])))
            (is (<= 2000 (:timeout-ms @context)))
            (is (false? (:fixed-timeout? @context)))
            (is (= (run/default-timeout-ms @baseline-ms) (:timeout-ms @context)))))))))

(deftest baseline-timeout-keeps-a-timed-out-mutants-second-run
  (fixtures/with-project "retry-timeout"
    (fn []
      (reset! @(ns-resolve 'mutacio.fixtures.target-test 'settings) {:slow-runs #{2}})
      (with-redefs [run/default-timeout-ms (constantly 50)]
        (let [summary (run-target (fixtures/target-of "retry-timeout")
                                  {:baseline-timeout 1000
                                   :all-tests true})
              mutant (first (:mutants summary))]
          (is (true? (:retried? mutant)))
          (is (= 150 (:timeout-ms mutant)))
          (is (= :survived (:outcome mutant))))))))

(deftest both-timeouts-keep-the-explicit-mutant-limit
  (fixtures/with-project "labels"
    (fn []
      (let [context (atom nil)
            run-all run/run-all]
        (with-redefs [run/run-all (fn [options mutants]
                                    (reset! context options)
                                    (run-all options mutants))]
          (run-target {:baseline-timeout 1000
                       :timeout 500
                       :all-tests true}))
        (is (= 500 (:timeout-ms @context)))
        (is (true? (:fixed-timeout? @context)))))))

(deftest child-args-pass-baseline-timeout-without-setting-mutant-timeout
  (is (= ["app.core" "-t" "app.core-test" "--baseline-timeout" "250" "-r" "report.edn"]
         (mutate/child-args 'app.core '[app.core-test] {:baseline-timeout 250} "report.edn")))
  (is (= ["app.core" "--timeout" "100" "--baseline-timeout" "250" "-r" "report.edn"]
         (mutate/child-args 'app.core [] {:timeout 100
                                          :baseline-timeout 250}
                            "report.edn"))))

(deftest worker-baselines-use-the-baseline-timeout
  (with-loop-project
    #(let [limits (atom [])
           coverage run/coverage]
       (with-redefs [run/coverage (fn [targets tests limit]
                                    (swap! limits conj limit)
                                    (coverage targets tests limit))]
         (mutate/in-jvm-baseline loop-targets loop-test-nss {:baseline-timeout 2000} 2 (fn []) {}))
       (is (seq @limits))
       (is (every? #{2000} @limits)))))

(deftest worker-accepted-work-uses-the-baseline-timeout
  (let [job (assoc (run/namespace-job []) :id 0)
        replies [{:job-id 0
                  :record (assoc (empty-loop-record) :ms 50)}]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"past 50 ms.*Raise --baseline-timeout"
                          (mutate/merge-baseline-replies [] [job] replies {:baseline-timeout 50})))
    (is (= 50 (:ms (mutate/merge-baseline-replies [] [job] replies {:baseline-timeout 51}))))))

(deftest baseline-worker-wait-follows-baseline-timeout-before-timeout
  (is (= [300000 10024 10024 10000]
         (:waits (scripted-baseline {:baseline-timeout 24
                                     :timeout 42}
                                    (successful-loop-replies))))))

(deftest a-stop-send-error-after-success-is-reported
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"stop send failed"
                        (scripted-baseline {::mutate/transport-wait-ms 50}
                                           (fn [message]
                                             (if (= :stop (:type message))
                                               (throw (ex-info "stop send failed" {}))
                                               (get (successful-loop-replies) (:type message))))))))

(deftest a-stop-send-error-keeps-the-first-failure
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"first load failed"
                        (scripted-baseline {::mutate/transport-wait-ms 50}
                                           (fn [message]
                                             (case (:type message)
                                               :init (throw (ex-info "first load failed" {}))
                                               :stop (throw (ex-info "stop send failed" {}))))))))

(deftest worker-times-are-present-only-when-a-worker-reports-transport-work
  (let [result (:result (scripted-baseline {::mutate/transport-wait-ms 50} (successful-loop-replies)))]
    (is (not (contains? result :baseline-worker-times)))
    (is (= [0] (mapv :failed-work-ms (:baseline-job-times result)))))
  (let [replies (-> (successful-loop-replies)
                    (assoc :init [[0 :loaded {:load-ms 7}]])
                    (assoc :stop [[0 :stopped {:transport-times {:write-ms 3}
                                               :lock-ms 2}]]))
        result (:result (scripted-baseline {::mutate/transport-wait-ms 50} replies))]
    (is (= [{:run-id "run"
             :worker 1
             :generation 1
             :input-fingerprint "hash"
             :load-ms 7
             :lock-ms 2
             :transport-times {:write-ms 3}}]
           (:baseline-worker-times result)))))

(deftest one-reporting-worker-is-enough-to-keep-all-worker-times
  (let [identities (mapv #(hash-map :run-id "run" :worker % :generation 1 :input-fingerprint "hash") [1 2])
        workers (mapv (fn [identity]
                        (let [pending (atom [])]
                          {:identity identity
                           :connection (reify transport/Transport
                                         (send! [_ {:keys [type job-id]}]
                                           (reset! pending
                                                   (case type
                                                     :init [(transport/message identity :loaded {:load-ms (:worker identity)})]
                                                     :baseline-job [(transport/message identity :job-started {:job-id job-id})
                                                                    (transport/message identity :job-completed {:job-id job-id
                                                                                                                :work-ms 0
                                                                                                                :record (empty-loop-record)})]
                                                     :stop [(transport/message identity :stopped (when (= 1 (:worker identity)) {:transport-times {}}))]
                                                     [])))
                                         (receive! [_ _] (let [reply (first @pending)] (swap! pending #(vec (rest %))) reply)))})) identities)
        result (mutate/baseline-loop [] [] {::mutate/transport-wait-ms 50} workers (fn []) {})]
    (is (= [(assoc (first identities) :load-ms 1 :transport-times {})
            (assoc (second identities) :load-ms 2)]
           (:baseline-worker-times result)))))

(deftest worker-baseline-selects-the-requested-driver-directly
  (let [calls (atom []) snapshot! (fn []) hints {:test 2}]
    (with-redefs [mutate/socket-baseline (fn [& args] (swap! calls conj [:socket args]) :socket-result)
                  mutate/in-jvm-baseline (fn [& args] (swap! calls conj [:queues args]) :queue-result)]
      (is (= :socket-result (mutate/worker-baseline [:target] [:test] {:jobs 1} 3 snapshot! hints)))
      (is (= :queue-result (mutate/worker-baseline [:target] [:test] {} 3 snapshot! hints))))
    (is (= [[:socket [[:target] [:test] {:jobs 1} snapshot! hints]]
            [:queues [[:target] [:test] {} 3 snapshot! hints]]] @calls))))

(deftest socket-baseline-passes-lock-identity-deadline-and-explicit-limits
  (let [events (atom []) snapshot! (fn []) hints {:test 2} options {:jobs 1
                                                                    ::mutate/worker-count 1
                                                                    ::mutate/load-wait-ms 41
                                                                    ::mutate/stop-wait-ms 42
                                                                    ::mutate/command-wait-ms 43
                                                                    ::mutate/dump-wait-ms 44
                                                                    ::mutate/baseline-guard-check! #(swap! events conj :guard)
                                                                    :cache-dir "cache"}]
    (with-redefs [run/plan-jobs (fn [& _] {:jobs []
                                           :baseline-stages {}})
                  lock/with-resources (fn [_ f] (f {:core-paths []
                                                    :resource-locks {}}))
                  lock/with-folder (fn [folder parent until-exit? f]
                                     (is (= (lock/project-folder) folder)) (is (nil? parent))
                                     (is (false? until-exit?)) (swap! events conj :lock) (f {:identity :owned
                                                                                             :ms 3}))
                  mutate/this-jvm (constantly {:java "java"})
                  worker/input-fingerprint (fn [targets tests result-options]
                                             (is (= [['app ["f"]]] targets)) (is (= '[app-test] tests))
                                             (is (= {:timeout nil
                                                     :all-tests false
                                                     :show-test-output false}
                                                    result-options)) "hash")
                  socket-worker/with-workers (fn [jvm identities limits f]
                                               (let [identity (first identities)]
                                                 (is (= {:java "java"
                                                         :folder-lock :owned
                                                         :core-paths []
                                                         :resource-locks {}}
                                                        jvm))
                                                 (is (= {:worker 1
                                                         :generation 1
                                                         :input-fingerprint "hash"}
                                                        (dissoc identity :run-id)))
                                                 (is (string? (:run-id identity)))
                                                 (is (= {:cache-dir "cache"
                                                         :load-wait-ms 41
                                                         :stop-wait-ms 42
                                                         :command-wait-ms 43
                                                         :dump-wait-ms 44}
                                                        limits))
                                                 (let [result (f [{:load-deadline-ns 123}])] (swap! events conj :cleanup) result)))
                  mutate/baseline-loop (fn [targets tests received workers snapshot hints-received]
                                         (is (= [['app ["f"]]] targets)) (is (= '[app-test] tests))
                                         (is (= (-> options (assoc :core-paths [] :folder-lock :owned ::mutate/folder-lock {:identity :owned
                                                                                                                            :ms 3}
                                                                   :lock-ms 3 :resource-locks {} ::mutate/baseline-plan {:jobs []
                                                                                                                         :baseline-stages {}}
                                                                   ::mutate/load-deadline-ns 123)
                                                    (dissoc ::mutate/baseline-guard-check!)) received))
                                         (is (= [{:load-deadline-ns 123}] workers)) (is (identical? snapshot! snapshot)) (is (= hints hints-received))
                                         {:baseline-stages {:worker-start-ms 5}})]
      (let [result (mutate/socket-baseline '((app ("f"))) '(app-test) options snapshot! hints)]
        (is (<= 5 (get-in result [:baseline-stages :worker-start-ms])))))
    (is (= [:lock :cleanup :guard] @events))))

(deftest shared-baseline-selects-socket-jobs-and-keeps-serial-exceptions
  (doseq [[options expected expected-mode expected-targets]
          [[{:jobs 1} :socket :jobs []]
           [{:jobs 1
             :timeout 20} :serial :serial {}]
           [{:jobs 1
             :all-tests true} :serial :serial {}]
           [{} :serial :serial {}]]]
    (let [calls (atom []) result (atom nil)]
      (with-redefs [mutate/socket-baseline (fn [targets tests received snapshot! hints]
                                             (is (= 0 (::mutate/worker-count received)))
                                             (swap! calls conj [:socket (:baseline-mode received) targets tests])
                                             (snapshot!) ((::mutate/baseline-guard-check! received))
                                             (is (nil? (hints))) (empty-loop-record))
                    mutate/in-jvm-baseline (fn [& _] (throw (AssertionError. "wrong baseline driver")))
                    run/baseline (fn [targets tests received]
                                   (is (not (contains? received ::mutate/worker-count)))
                                   (swap! calls conj [:serial (:baseline-mode received) targets tests]) (empty-loop-record))]
        (with-out-str (reset! result (mutate/shared-baseline {} [] options))))
      (is (= [[expected expected-mode expected-targets []]] @calls))
      (is (false? (:baseline-reused? @result))))))

(deftest exact-socket-baseline-reuse-needs-no-worker-or-test-inventory
  (let [result (atom nil) old (empty-loop-record)]
    (with-redefs-fn {#'mutate/reusable-baseline (fn [_ _ _ received]
                                                  (is (= :jobs (:baseline-mode received))) {:old old})
                     #'mutate/socket-baseline (fn [& _] (throw (AssertionError. "reused baseline started a worker")))
                     #'run/baseline (fn [& _] (throw (AssertionError. "reused baseline ran tests")))
                     #'run/test-vars-of (fn [& _] (throw (AssertionError. "reused baseline scanned tests")))}
      #(with-out-str (reset! result (mutate/shared-baseline {} [] {:jobs 1
                                                                   :cache-dir "unused"}))))
    (is (true? (:baseline-reused? @result)))
    (is (= (:covered old) (:covered @result)))))

(deftest job-deadlines-start-before-dispatch-and-cannot-accept-an-expired-retry
  (doseq [delay-type [:baseline-job :retry]]
    (let [clock (atom 0) pending (atom [])
          identity {:run-id "dispatch"
                    :worker 1
                    :generation 1
                    :input-fingerprint "hash"}
          connection (reify transport/Transport
                       (send! [_ message]
                         (case (:type message)
                           :init (reset! pending [[:loaded {}]])
                           :baseline-job (do (when (= delay-type :baseline-job) (swap! clock + 100000000))
                                             (reset! pending [[:job-started {:job-id 0}] [:job-retrying {:job-id 0
                                                                                                         :attempt 2}]
                                                              [:job-completed {:job-id 0
                                                                               :work-ms 0
                                                                               :record (empty-loop-record)}]]))
                           :stop (reset! pending [[:stopped {}]])
                           nil))
                       (receive! [_ _]
                         (let [[type payload] (first @pending)]
                           (swap! pending next)
                           (when (and (= delay-type :retry) (= type :job-retrying)) (swap! clock + 100000000))
                           (when type (transport/message identity type payload)))))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"missing during jobs-ms"
                            (mutate/baseline-loop [] [] {::mutate/job-wait-ms 100
                                                         ::mutate/load-wait-ms 10
                                                         ::mutate/stop-wait-ms 10
                                                         ::mutate/nano-time #(deref clock)}
                                                  [{:identity identity
                                                    :connection connection}] (fn []) {}))))))

(deftest baseline-failure-stops-every-worker-even-if-one-stop-send-fails
  (let [sent (atom []) identities (mapv #(hash-map :run-id "stop" :worker % :generation 1 :input-fingerprint "hash") [1 2])
        workers (mapv (fn [identity]
                        {:identity identity
                         :connection (reify transport/Transport
                                       (send! [_ m] (swap! sent conj [(:worker identity) (:type m)])
                                         (when (= :stop (:type m)) (throw (ex-info "closed" {}))))
                                       (receive! [_ _] (throw (ex-info "load connection lost" {}))))}) identities)]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"load connection lost"
                          (mutate/baseline-loop [] [] {::mutate/transport-wait-ms 10} workers (fn []) {})))
    (is (= [[1 :init] [2 :init] [1 :stop] [2 :stop]] @sent))))

(deftest worker-jobs-fit-the-slowest-workers-bound-with-three-full-attempts
  (let [clock (atom 0) sent (atom [])
        jobs (mapv #(assoc (run/namespace-job []) :id %) (range 4))
        workers (mapv (fn [slot]
                        (let [identity {:run-id "parallel"
                                        :worker slot
                                        :generation 1
                                        :input-fingerprint "hash"}
                              pending (atom [])]
                          {:identity identity
                           :connection (reify transport/Transport
                                         (send! [_ {:keys [type job-id]}]
                                           (swap! sent conj [slot type job-id])
                                           (reset! pending
                                                   (case type
                                                     :init [[@clock :loaded {}]]
                                                     :baseline-job (mapv (fn [[ms type payload]] [(+ @clock (* ms 1000000)) type (assoc payload :job-id job-id)])
                                                                         [[0 :job-started {}]
                                                                          [90 :job-retrying {:attempt 2}]
                                                                          [180 :job-retrying {:attempt 3}]
                                                                          [270 :job-completed {:work-ms 270
                                                                                               :record (empty-loop-record)}]])
                                                     :stop [[@clock :stopped {}]]
                                                     [])))
                                         (receive! [_ timeout-ms]
                                           (let [[ready type payload] (first @pending)
                                                 until (+ @clock (* timeout-ms 1000000))]
                                             (if (and ready (<= ready until))
                                               (do (swap! clock max ready) (swap! pending next) (transport/message identity type payload))
                                               (do (reset! clock until) nil)))))})) [1 2])]
    (with-redefs [run/plan-jobs (fn [& _] {:jobs jobs
                                           :baseline-stages {}})]
      (let [result (mutate/baseline-loop [] [] {::mutate/nano-time #(deref clock)
                                                ::mutate/load-wait-ms 17
                                                ::mutate/job-wait-ms 100
                                                ::mutate/stop-wait-ms 19
                                                ::mutate/event-wait-ms 20}
                                         workers (fn []) {})]
        (is (= 540000000 @clock))
        (is (< @clock (* 1000000 (+ 17 (* 2 3 100)))))
        (is (= [0 1 2 3] (mapv :id (:baseline-job-times result))))
        (is (= [270 270 270 270] (mapv :work-ms (:baseline-job-times result))))
        (is (= [0 0 0 0] (mapv :accepted-ms (:baseline-job-times result)))))
      (is (= [[1 :init nil] [2 :init nil] [1 :snapshot nil] [2 :snapshot nil] [1 :baseline-job 0] [2 :baseline-job 1]] (vec (take 6 @sent)))))))

(deftest child-lock-directory-follows-the-run-also-with-an-inherited-folder
  (doseq [[folder-lock expected-core-properties]
          [[nil []] [{:owner "run"} ["-Dmutacio.core-paths=[\"reserved\"]"]]]]
    (let [command (atom nil)]
      (with-redefs [mutate/without-option-variables (fn [builder]
                                                      (reset! command (vec (.command ^ProcessBuilder builder)))
                                                      (throw (ex-info "captured" {})))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"captured"
                              (mutate/run-child (assoc (mutate/this-jvm) :folder-lock folder-lock :core-paths ["reserved"]) [] (io/file "unused.edn")))))
      (is (= [(str "-Dmutacio.lock-dir=" (.getCanonicalPath (io/file (System/getProperty "mutacio.lock-dir"))))]
             (filterv #(str/starts-with? % "-Dmutacio.lock-dir=") @command)))
      (is (= expected-core-properties
             (filterv #(str/starts-with? % "-Dmutacio.core-paths=") @command))))))

(deftest main-keeps-machine-access-through-worker-shutdown-exact-reuse-and-mutants
  (with-loop-project
    #(fixtures/with-temp-dir
       (fn [root]
         (let [source (io/file root "target.clj")
               _ (spit source (fixtures/target-of "baseline-jobs"))
               started (atom 0) checked (atom 0)
               machine (.getCanonicalPath (io/file (System/getProperty "mutacio.lock-dir") "machine.lock"))
               check! (fn [] (is (nil? (lock/take-file! machine false))))
               options {:core-wait-ms 0
                        :machine-wait-ms 0
                        :jobs 1
                        :cache-dir (str (io/file root "cache"))
                        :guard-root (str root)}]
           (with-redefs [mutate/source-file (constantly source)
                         socket-worker/with-worker
                         (fn [_ identity _ f]
                           (swap! started inc)
                           (let [[main connection] (transport/queue-pair) state (atom {:phase :new
                                                                                       :identity identity})
                                 result (f {:load-deadline-ns (+ (System/nanoTime) 1000000000)
                                            :identity identity
                                            :connection main
                                            :advance! (fn [] (swap! state worker/step connection (transport/receive! connection 10)))}
                                           1000)]
                             (check!)
                             (is (= :stopped (:phase @state)))
                             (assoc-in result [:baseline-stages :worker-start-ms] 0)))
                         run/run-all (fn [_ _] (check!) (swap! checked inc) {:results []})]
             (dotimes [_ 2]
               (with-out-str (mutate/mutate ['mutacio.fixtures.target] loop-test-nss options)))
             (is (= 1 @started))
             (is (= 2 @checked))))))))

(deftest failed-worker-resource-waits-stay-in-the-failure-report-data
  (with-redefs [lock/with-resources (fn [& _] (throw (ex-info "machine unavailable" {:resource-locks {:machine-wait-ms 7}})))
                socket-worker/with-worker (fn [& _] (throw (AssertionError. "started without resources")))]
    (let [error (try (mutate/socket-baseline [] [] {:jobs 1
                                                    ::mutate/worker-count 1
                                                    :folder-lock :owned}
                                             (fn []) {}) nil
                     (catch clojure.lang.ExceptionInfo e e))]
      (is (= {:machine-wait-ms 7} (:baseline-resource-locks (ex-data error)))))))

(deftest failed-process-workers-use-forced-scope-cleanup-without-a-stop-write-wait
  (let [sent (atom []) identity {:run-id "scope"
                                 :worker 1
                                 :generation 1
                                 :input-fingerprint "hash"}
        connection (reify transport/Transport
                     (send! [_ message] (swap! sent conj (:type message)))
                     (receive! [_ _] (throw (ex-info "job connection lost" {}))))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"job connection lost"
                          (mutate/baseline-loop [] [] {::mutate/transport-wait-ms 10}
                                                [{:identity identity
                                                  :connection connection
                                                  :process :owned}] (fn []) {})))
    (is (= [:init] @sent))))

(deftest coordinator-writes-inherit-their-current-phase-deadline
  (let [clock (atom 0) sent (atom []) pending (atom [])
        identity {:run-id "write"
                  :worker 1
                  :generation 1
                  :input-fingerprint "hash"}
        connection (reify transport/Transport
                     (send! [_ {:keys [type job-id]}]
                       (swap! sent conj [type transport/*send-deadline-ns*])
                       (when (= :init type) (swap! clock + 5000000))
                       (reset! pending (case type
                                         :init [[:loaded {}]]
                                         :baseline-job [[:job-started {:job-id job-id}]
                                                        [:job-completed {:job-id job-id
                                                                         :work-ms 0
                                                                         :record (empty-loop-record)}]]
                                         :stop [[:stopped {}]] [])))
                     (receive! [_ _] (let [[type payload] (first @pending)] (swap! pending next) (when type (transport/message identity type payload)))))]
    (mutate/baseline-loop [] [] {::mutate/transport-wait-ms 50
                                 ::mutate/nano-time #(deref clock)}
                          [{:identity identity
                            :connection connection
                            :process :owned}] (fn []) {})
    (is (= [[:init 50000000] [:snapshot 55000000] [:baseline-job 55000000] [:stop 55000000]] @sent))))

(deftest stop-send-failure-after-merge-still-attempts-every-worker-and-keeps-the-first-error
  (let [stops (atom [])
        workers (mapv (fn [slot]
                        (let [identity {:run-id "stop-errors"
                                        :worker slot
                                        :generation 1
                                        :input-fingerprint "hash"}
                              pending (atom [])]
                          {:identity identity
                           :connection (reify transport/Transport
                                         (send! [_ {:keys [type job-id]}]
                                           (reset! pending (case type
                                                             :init [[:loaded {}]]
                                                             :baseline-job [[:job-started {:job-id job-id}]
                                                                            [:job-completed {:job-id job-id
                                                                                             :work-ms 0
                                                                                             :record (assoc (empty-loop-record) :baseline-trace {:origin-ms 100
                                                                                                                                                 :trace {:steps [{:kind :baseline
                                                                                                                                                                  :jvm 1
                                                                                                                                                                  :start-ms 0
                                                                                                                                                                  :ms 0
                                                                                                                                                                  :test-count 0}]}})}]] []))
                                           (when (= :stop type) (swap! stops conj slot) (throw (ex-info (str "stop " slot) {}))))
                                         (receive! [_ _] (let [[type payload] (first @pending)] (swap! pending next) (when type (transport/message identity type payload)))))})) [1 2])]
    (let [failure (try (mutate/baseline-loop [] [] {::mutate/transport-wait-ms 50} workers (fn []) {})
                       (catch Exception e e))
          jobs (:baseline-job-times (ex-data failure))]
      (is (= "stop 1" (ex-message failure)))
      (is (= 2 (count jobs)))
      (is (every? (fn [job] (= :baseline (get-in job [:baseline-trace :trace :steps 0 :kind]))) jobs)))
    (is (= [1 2] @stops))))

(deftest coordinator-failure-names-unaccepted-jobs-and-keeps-zero-unmeasured-work
  (with-redefs [run/time-stage! (fn [_ _ f] (f))]
    (doseq [[replies expected-messages]
            [[(assoc (successful-loop-replies) :init [[0 :loaded {:failure "load failed"}]]) ["load failed"]]
             [(assoc (successful-loop-replies) :baseline-job
                     [[0 :job-started {:job-id 0}]
                      [0 :job-completed {:job-id 0
                                         :failure "job failed"}]])
              ["job failed" "pending jobs: (0)"]]]]
      (let [failure (try (scripted-baseline {::mutate/transport-wait-ms 10} replies)
                         (catch clojure.lang.ExceptionInfo e e))]
        (is (= 0 (:baseline-failed-work-ms (ex-data failure))))
        (is (true? (:mutacio.error/setup (ex-data failure))))
        (doseq [message expected-messages]
          (is (str/includes? (ex-message failure) message)))))
    (let [failure (try (scripted-baseline {::mutate/transport-wait-ms 10}
                                          (fn [message]
                                            (if (= :stop (:type message))
                                              (throw (ex-info "stop failed" {}))
                                              (get (successful-loop-replies) (:type message)))))
                       (catch clojure.lang.ExceptionInfo e e))]
      (is (= 0 (:baseline-failed-work-ms (ex-data failure))))
      (is (true? (:mutacio.error/setup (ex-data failure)))))))

(deftest socket-stop-commands-precede-every-stop-confirmation
  (let [events (atom [])
        workers (mapv (fn [slot]
                        (let [identity {:run-id "stops"
                                        :worker slot
                                        :generation 1
                                        :input-fingerprint "hash"}
                              pending (atom [])]
                          {:identity identity
                           :connection
                           (reify transport/Transport
                             (send! [_ {:keys [type job-id]}]
                               (when (= :stop type) (swap! events conj [:send slot]))
                               (reset! pending (case type
                                                 :init [[:loaded {}]]
                                                 :baseline-job [[:job-started {:job-id job-id}]
                                                                [:job-completed {:job-id job-id
                                                                                 :work-ms 0
                                                                                 :record (empty-loop-record)}]]
                                                 :stop [[:stopped {}]] [])))
                             (receive! [_ _]
                               (let [[type payload] (first @pending)]
                                 (swap! pending next)
                                 (when (= :stopped type) (swap! events conj [:receive slot]))
                                 (when type (transport/message identity type payload)))))})) [1 2])]
    (mutate/baseline-loop [] [] {::mutate/transport-wait-ms 10} workers (fn []) {})
    (is (= [[:send 1] [:send 2] [:receive 1] [:receive 2]] @events))))

(defn- check-in-jvm-reply-wait [phase]
  (let [clock (atom 0) step worker/step calls (atom [])]
    (with-redefs [worker/step (fn [state connection command]
                                (swap! calls conj (:type command))
                                (when (= phase (:type command)) (swap! clock + 20000000))
                                (step state connection command))]
      (let [result (mutate/in-jvm-baseline [] [] {::mutate/nano-time #(deref clock)
                                                  ::mutate/load-wait-ms 10
                                                  ::mutate/job-wait-ms 10
                                                  ::mutate/stop-wait-ms 10}
                                           2 (fn []) {})]
        (is (= 0 (get-in result [:covered :test-count])))
        (is (= 2 (count (filter #{:init} @calls))))
        (is (some #{:baseline-job} @calls))
        (is (< 10000000 @clock))))))

(deftest in-jvm-loads-do-not-spend-the-reply-wait
  (check-in-jvm-reply-wait :init))

(deftest in-jvm-jobs-do-not-spend-the-reply-wait
  (check-in-jvm-reply-wait :baseline-job))

(deftest in-jvm-stops-do-not-spend-the-reply-wait
  (check-in-jvm-reply-wait :stop))

(deftest child-handoff-passes-the-serial-core-paths-for-targets-and-replacements
  (doseq [paths [[] ["core"]] handoff [nil "stuck"]]
    (fixtures/with-temp-dir
      (fn [root]
        (with-redefs [mutate/run-child (fn [jvm _ _]
                                         (is (= paths (:core-paths jvm)))
                                         (is (= :folder (:folder-lock jvm)))
                                         {:exit 2})]
          (with-out-str
            (is (= 2 (:exit (mutate/mutate-in-child {} 'app '[app-test] {:cache-dir (str root)
                                                                         :folder-lock :folder
                                                                         :core-paths paths
                                                                         :handoff-mutant handoff}
                                                    true))))))))))

(deftest command-properties-read-the-child-handoff-next-to-folder-identity
  (let [values {"mutacio.folder-lock" "{:token \"parent\"}"
                "mutacio.core-paths" "[\"core\"]"
                "mutacio.child" "true"
                "mutacio.tests-selected" "true"
                "mutacio.baseline-command" "command"
                "mutacio.baseline-targets" "[app]"
                "mutacio.run-outputs" "[\"/project/report.edn\"]"}
        previous (into {} (map (fn [[k _]] [k (System/getProperty k)])) values)]
    (try
      (doseq [[k v] values] (System/setProperty k v))
      (is (= {:until-exit? true
              :folder-lock {:token "parent"}
              :core-paths ["core"]
              :in-child? true
              :tests-selected? true
              :baseline-command "command"
              :baseline-targets '[app]
              :run-outputs ["/project/report.edn"]}
             (mutate/command-jvm)))
      (System/setProperty "mutacio.core-paths" "[]")
      (is (= [] (:core-paths (mutate/command-jvm))))
      (doseq [k (keys values)] (System/clearProperty k))
      (is (= {:until-exit? true
              :folder-lock nil
              :core-paths nil
              :in-child? false
              :tests-selected? false
              :baseline-command nil
              :baseline-targets nil
              :run-outputs nil}
             (mutate/command-jvm)))
      (finally
        (doseq [[k v] previous]
          (if v (System/setProperty k v) (System/clearProperty k)))))))

(deftest top-level-fresh-commands-ignore-the-inherited-command-property
  (fixtures/with-temp-dir
    (fn [root]
      (let [values {"mutacio.child" "false"
                    "mutacio.folder-lock" nil
                    "mutacio.baseline-command" (str (java.util.UUID/randomUUID))}
            previous (into {} (map (fn [[k _]] [k (System/getProperty k)])) values)
            file (doto (io/file root "source.clj") (spit "(ns source)"))]
        (try
          (doseq [[k v] values]
            (if v (System/setProperty k v) (System/clearProperty k)))
          (doseq [children? [false true]]
            (let [commands (atom [])
                  summary (fn [options]
                            (swap! commands conj (:baseline-command options))
                            {:totals (totals-of 0 0 0)})]
              (with-redefs [mutate/source-file (constantly file)
                            mutate/run-test-namespaces (constantly [])
                            mutate/load-namespaces (fn [& _])
                            mutate/prepare-source (fn [& _] {})
                            mutate/mutate-source (fn [_ _ _ _ options] (summary options))
                            mutate/resume-target (fn [_ _ _ options _ _] (summary options))]
                (dotimes [_ 2]
                  (with-out-str
                    (is (= 0 (mutate/run-cli (cond-> ["source" "--fresh"]
                                               children? (conj "--jvm-per-target"))
                                             (io/file root "applied.edn") nil
                                             (assoc (mutate/command-jvm) :until-exit? false
                                                    ::mutate/folder (str root)
                                                    :machine-wait-ms 0 :core-wait-ms 0)))))))
              (is (= 2 (count @commands)))
              (is (every? some? @commands))
              (is (apply distinct? @commands))
              (is (not-any? #{(get values "mutacio.baseline-command")} @commands))))
          (finally
            (doseq [[k v] previous]
              (if v (System/setProperty k v) (System/clearProperty k)))))))))

(deftest run-cli-forwards-core-paths-to-serial-and-child-runs
  (doseq [children? [false true] paths [[] ["serial-core"]]]
    (let [received (atom nil) run (fn [_ _ options] (reset! received options) 0)]
      (with-redefs [mutate/run-test-namespaces (constantly [])
                    mutate/mutate run
                    mutate/mutate-in-children (fn [_ targets tests options] (run targets tests options))]
        (with-out-str
          (is (= 0 (mutate/run-cli (cond-> ["app.core"] children? (conj "--jvm-per-target"))
                                   "unused.edn" nil {::mutate/folder-lock :held
                                                     :folder-lock :folder
                                                     :core-paths paths
                                                     :run-outputs ["/project/report.edn"]})))))
      (is (= ["/project/report.edn"] (:run-outputs @received)))
      (is (= :folder (:folder-lock @received)))
      (is (= paths (:core-paths @received))))))

(deftest baseline-failure-report-keeps-all-phase-and-resource-data
  (fixtures/with-temp-dir
    (fn [root]
      (let [file (io/file root "failed.edn")
            fields {:baseline-worker-failure {:worker 2
                                              :phase :load
                                              :waited-ms 41
                                              :limit-ms 40
                                              :log "cache/workers/2.log"}
                    :baseline-worker-times [{:worker 2
                                             :worker-connect-ms 3
                                             :worker-auth-ms 1}]
                    :baseline-stages {:worker-load-ms 5}
                    :baseline-failed-work-ms 7
                    :resource-locks {:machine-wait-ms 2}
                    :baseline-resource-locks {:machine-wait-ms 3}}
            failure (ex-info "baseline failed" fields)
            result (atom nil)]
        (with-out-str (reset! result (mutate/baseline-failure-report! failure 'app '[app-test]
                                                                      {:report (str file)
                                                                       :lock-ms 11})))
        (is (= fields (select-keys @result (keys fields))))
        (is (= {:target 'app
                :tests '[app-test]
                :exit 2
                :stop-reason :baseline-failed
                :baseline-failure "baseline failed"}
               (select-keys @result [:target :tests :exit :stop-reason :baseline-failure])))
        (is (= (assoc @result :lock-ms 11) (edn/read-string (slurp file))))))))

(deftest combined-baseline-failure-publishes-only-setup-reports
  (fixtures/with-project "labels"
    #(fixtures/with-temp-dir
       (fn [root]
         (let [file (io/file root "combined.edn")
               options {:report (str file)
                        :guard-root (str root)
                        ::mutate/folder-lock :held
                        :lock-ms 11
                        :resource-locks {:machine-wait-ms 3}}
               fields {:baseline-stages {:worker-load-ms 7}
                       :baseline-failed-work-ms 5}]
           (with-redefs-fn {#'mutate/source-file (constantly (io/file "test-projects/labels/src/mutacio/fixtures/target.clj"))
                            #'mutate/shared-baseline (fn [& _] (throw (ex-info "job failed" fields)))
                            #'run/run-all (fn [& _] (throw (AssertionError. "ran mutants after setup failed")))}
             (fn []
               (is (thrown-with-msg? clojure.lang.ExceptionInfo #"job failed"
                                     (with-out-str (mutate/mutate '[mutacio.fixtures.target mutacio.fixtures.target]
                                                                  '[mutacio.fixtures.target-test] options))))))
           (let [written (edn/read-string (slurp file))]
             (is (= 2 (:exit written)))
             (is (= 11 (:lock-ms written)))
             (is (= {:machine-wait-ms 3} (:resource-locks written)))
             (is (= 2 (count (:targets written))))
             (doseq [target (:targets written)]
               (is (= 2 (:exit target)))
               (is (= fields (select-keys target (keys fields)))))))))))

(deftest finish-run-retains-main-resource-waits-in-the-combined-report
  (fixtures/with-temp-dir
    (fn [root]
      (let [file (io/file root "combined.edn")
            summary (assoc (report/summarize {}) :exit 0)
            waits {:machine-wait-ms 3
                   :core-wait-ms 2}
            result (atom nil)]
        (with-out-str (reset! result (mutate/finish-run [['app summary]] (str file)
                                                        (java.time.Instant/now) true 11 waits)))
        (is (= 0 @result))
        (let [written (edn/read-string (slurp file))]
          (is (= waits (:resource-locks written)))
          (is (= 11 (:lock-ms written))))))))

(deftest inherited-main-without-core-paths-joins-an-empty-reservation
  (let [received (atom nil)]
    (with-redefs [lock/with-folder (fn [_ _ _ f] (f {:identity :folder
                                                     :ms 0}))
                  lock/with-resources (fn [options f]
                                        (reset! received options)
                                        (f {:core-paths []
                                            :resource-locks {}}))]
      (mutate/with-folder-lock {:folder-lock :parent} identity))
    (is (= [] (:inherited @received)))))

(deftest target-with-no-baseline-work-keeps-supplied-baseline-times
  (fixtures/with-project "labels"
    (fn []
      (let [fields {:baseline-ms 7
                    :baseline-failed-work-ms 3
                    :baseline-resource-locks {:machine-wait-ms 2}}
            prepared (assoc (mutate/prepare-source "target.clj" fixtures/target-source {:defs ["label"]})
                            :baseline? false :to-run [])
            result (atom nil)]
        (with-out-str (reset! result (run-target {:prepared prepared
                                                  :baseline-result fields})))
        (is (= fields (select-keys @result (keys fields))))))))

(defn- with-fake-target-run [root execute f]
  (let [file (doto (io/file root "input.clj") (spit "(ns example)"))]
    (with-redefs [mutate/source-file (constantly file)
                  mutate/load-namespaces (fn [& _] {})
                  mutate/prepare-source (fn [& _] {})
                  mutate/mutate-source (fn [target _ _ _ options] (execute target options))
                  mutate/resume-target (fn [_ target _ options _ _] (execute target options))]
      (f))))

(deftest a-file-check-failure-stops-plain-and-handed-off-targets
  (doseq [[handoff? expected-targets] [[false '[a]] [true '[a a]]]]
    (fixtures/with-temp-dir
      (fn [root]
        (let [path (str (io/file root "run.edn"))
              pages (str (io/file root "pages"))
              seen (atom [])
              stopped "the file check failed after mutant one"
              summary (assoc (report/summarize {}) :exit 2
                             :stop-reason :file-check-failed :stopped stopped)
              execute (fn [target _]
                        (swap! seen conj target)
                        (if (and handoff? (= 1 (count @seen)))
                          (assoc summary :stop-reason :stuck :stuck-mutant "one" :stopped "stuck")
                          summary))
              out (with-fake-target-run root execute
                    #(with-out-str
                       (is (= 2 (mutate/mutate '[a b] [] {:report path
                                                          :html pages})))))]
          (is (= expected-targets @seen))
          (let [result (edn/read-string (slurp path))]
            (is (= 2 (:exit result)))
            (is (= '[a] (mapv :target (:targets result))))
            (is (= :file-check-failed (-> result :targets first :stop-reason))))
          (is (str/includes? out (str "Stopped early: " stopped)))
          (is (str/includes? (slurp (io/file pages "a.html")) (str "The run stopped early: " stopped)))
          (is (not (.exists (io/file pages "b.html")))))))))

(deftest target-boundaries-keep-readable-partial-reports-in-both-modes
  (doseq [children? [false true]]
    (fixtures/with-temp-dir
      (fn [root]
        (let [path (str (io/file root "new/run.edn"))
              html (str (io/file root "pages"))
              seen (atom [])
              observed (atom nil)
              summary (assoc (report/summarize {}) :exit 0)
              execute (fn [target options]
                        (swap! seen conj target)
                        (when (= target 'b)
                          (reset! observed {:partial (edn/read-string (slurp path))
                                            :html? (.isFile (io/file html "a.html"))
                                            :outputs (:run-outputs options)})
                          (throw (ex-info "cancelled" {})))
                        summary)]
          (io/make-parents path)
          (spit path "old run")
          (with-fake-target-run root execute
            #(binding [*out* (StringWriter.)]
               (let [options {:report path
                              :html html}
                     run (if children?
                           (fn [] (mutate/mutate-in-children {} '[a b a c] [] options))
                           (fn [] (mutate/mutate '[a b a c] [] options)))]
                 (is (thrown-with-msg? clojure.lang.ExceptionInfo #"cancelled" (run))))))
          (is (= '[a b] @seen))
          (let [{:keys [partial html? outputs]} @observed]
            (is (= '[a] (mapv :target (:targets partial))))
            (is (= '[b a c] (:targets-pending partial)))
            (is (true? (:partial? partial)))
            (is (= 2 (:exit partial)))
            (is (nat-int? (:report-write-ms partial)))
            (is (true? html?))
            (is (seq outputs)))
          (is (not (.exists (io/file (output/temporary path)))))
          (is (= '[a] (mapv :target (:targets (edn/read-string (slurp path)))))))))))

(deftest target-folders-write-whole-targets-before-the-next-target
  (doseq [children? [false true]]
    (fixtures/with-temp-dir
      (fn [root]
        (let [folder (str (io/file root "reports"))
              summary (assoc (report/summarize {}) :exit 0)
              observed (atom nil)
              execute (fn [target _]
                        (when (= target 'b)
                          (reset! observed (edn/read-string (slurp (io/file folder "a.edn")))))
                        summary)]
          (with-fake-target-run root execute
            #(binding [*out* (StringWriter.)]
               (is (= 0 (if children?
                          (mutate/mutate-in-children {} '[a b] [] {:report folder})
                          (mutate/mutate '[a b] [] {:report folder}))))))
          (is (= 0 (:exit @observed)))
          (is (not (contains? @observed :partial?)))
          (is (not (contains? @observed :targets-pending)))
          (is (.isFile (io/file folder "b.edn"))))))))

(deftest final-reports-clear-partial-markers-and-preserve-early-stops
  (doseq [children? [false true]
          [stopped? expected-exit expected-targets] [[false 0 '[a b]] [true 2 '[a]]]]
    (fixtures/with-temp-dir
      (fn [root]
        (let [path (str (io/file root "run.edn"))
              summary (cond-> (assoc (report/summarize {}) :exit 0)
                        stopped? (assoc :exit 2 :stopped "changed" :stop-reason :files-changed))]
          (with-fake-target-run root (fn [_ _] summary)
            #(binding [*out* (StringWriter.)]
               (let [exit (if children?
                            (mutate/mutate-in-children {} '[a b] [] {:report path})
                            (mutate/mutate '[a b] [] {:report path}))]
                 (is (= expected-exit exit)))))
          (let [written (edn/read-string (slurp path))]
            (is (= expected-targets (mapv :target (:targets written))))
            (is (= expected-exit (:exit written)))
            (is (not (contains? written :partial?)))
            (is (not (contains? written :targets-pending)))
            (is (nat-int? (:report-write-ms written)))))))))

(deftest hashed-output-paths-wait-until-all-targets-finish
  (doseq [children? [false true]]
    (fixtures/with-temp-dir
      (fn [root]
        (let [path (str (io/file root "docs/run.edn"))
              html (str (io/file root "docs/pages"))
              summary (assoc (report/summarize {}) :exit 0)]
          (with-redefs [cache/source-roots [(-> (io/file ".")
                                                .getCanonicalFile
                                                .toPath
                                                (.relativize (.toPath (.getCanonicalFile (io/file root "docs"))))
                                                str)]
                        cache/classpath-roots (fn [_ _] [])]
            (with-fake-target-run root (fn [_ _]
                                         (is (not (.exists (io/file root "docs"))))
                                         summary)
              #(binding [*out* (StringWriter.)]
                 (is (= 0 (if children?
                            (mutate/mutate-in-children {} '[a b] [] {:report path
                                                                     :html html})
                            (mutate/mutate '[a b] [] {:report path
                                                      :html html})))))))
          (is (.isFile (io/file html "a.html")))
          (is (.isFile (io/file html "b.html")))
          (is (= '[a b] (mapv :target (:targets (edn/read-string (slurp path)))))))))))

(deftest a-new-run-removes-old-output-before-it-loads
  (fixtures/with-temp-dir
    (fn [root]
      (let [path (str (io/file root "old.edn"))]
        (spit path "old")
        (with-fake-target-run root (fn [& _] (throw (ex-info "not reached" {})))
          #(with-redefs [mutate/load-namespaces (fn [& _]
                                                  (is (not (.exists (io/file path))))
                                                  (throw (ex-info "load failed" {})))]
             (is (thrown-with-msg? clojure.lang.ExceptionInfo #"load failed" (mutate/mutate '[a b] [] {:report path})))))
        (is (not (.exists (io/file path))))))))

(deftest a-single-target-writes-each-output-only-once
  (doseq [children? [false true]]
    (fixtures/with-temp-dir
      (fn [root]
        (let [calls (atom [])
              write output/write!
              path (str (io/file root "run.edn"))
              page (str (io/file root "page.html"))]
          (with-fake-target-run root (fn [_ _] (assoc (report/summarize {}) :exit 0))
            #(with-redefs [output/write! (fn [file text state]
                                           (swap! calls conj file)
                                           (write file text state))]
               (binding [*out* (StringWriter.)]
                 (if children?
                   (mutate/mutate-in-children {} '[a] [] {:report path
                                                          :html page})
                   (mutate/mutate '[a] [] {:report path
                                           :html page})))))
          (is (= [path page] @calls)))))))

(deftest partial-writes-stay-silent-and-final-write-prints-once
  (fixtures/with-temp-dir
    (fn [root]
      (let [path (str (io/file root "run.edn"))
            summary (assoc (report/summarize {}) :exit 0)
            summaries [['a summary]]
            state {:deferred #{}
                   :write-ms (atom 13)}
            started (java.time.Instant/now)]
        (is (= "" (with-out-str (mutate/write-partial! summaries '[a b] path started {:report-state state}))))
        (is (= 13 (:report-write-ms (edn/read-string (slurp path)))))
        (let [out (with-out-str (mutate/finish-run summaries path started false 7 {:core-wait-ms 3} state))
              written (edn/read-string (slurp path))]
          (is (= 1 (count (re-seq #"Report written to" out))))
          (is (= 7 (:lock-ms written)))
          (is (= {:core-wait-ms 3} (:resource-locks written)))
          (is (<= 13 (:report-write-ms written)))
          (is (not (contains? written :partial?))))
        (doseq [[targets path options] [['[a] path {:report-state state}]
                                        ['[a b] nil {:report-state state}]
                                        ['[a b] path {:report-state (assoc state :deferred #{(output/canonical path)})}]]]
          (with-redefs [output/write! (fn [& _] (throw (ex-info "unexpected write" {})))]
            (mutate/write-partial! summaries targets path started options)))))))

(deftest child-handoff-carries-the-run-output-paths
  (fixtures/with-temp-dir
    (fn [root]
      (let [paths [(str (io/file root "reports/a.edn")) (str (io/file root "reports/"))]
            seen (atom nil)]
        (with-redefs [mutate/run-child (fn [jvm _ file]
                                         (reset! seen (:run-outputs jvm))
                                         (spit file (pr-str (assoc (report/summarize {}) :exit 0)))
                                         {:exit 0})]
          (binding [*out* (StringWriter.)]
            (mutate/mutate-in-child {} 'a [] {:cache-dir (str (io/file root "cache"))
                                              :run-outputs paths}
                                    true)))
        (is (= paths @seen))))))

(deftest a-killed-jvm-leaves-the-first-target-report
  (fixtures/with-temp-dir
    (fn [root]
      (let [jvm (mutate/this-jvm)
            report (io/file root "reports/run.edn")
            ready (io/file root "second-target")
            log (io/file root "child.log")
            source (doto (io/file root "input.clj") (spit "(ns example)"))
            expression (str "(require '[mutacio.main :as main] '[mutacio.report :as report])"
                            "(with-redefs [main/source-file (constantly (java.io.File. " (pr-str (str source)) "))"
                            " main/load-namespaces (fn [& _] {}) main/prepare-source (fn [& _] {})"
                            " main/mutate-source (fn [target & _]"
                            " (when (= target 'b) (spit " (pr-str (str ready)) " \"ready\") (Thread/sleep 10000))"
                            " (assoc (report/summarize {}) :exit 0))]"
                            " (main/mutate '[a b] [] {:report " (pr-str (str report)) "}))")
            process (-> (ProcessBuilder. ^java.util.List [(:java jvm)
                                                          (str "-Dmutacio.lock-dir=" (System/getProperty "mutacio.lock-dir"))
                                                          "-cp" (:classpath jvm) "clojure.main" "-e" expression])
                        mutate/without-option-variables
                        (.directory root)
                        (.redirectErrorStream true)
                        (.redirectOutput log)
                        .start)]
        (try
          (let [deadline (+ (System/nanoTime) 60000000000)]
            (while (and (.isAlive process) (not (.exists ready)) (< (System/nanoTime) deadline))
              (Thread/sleep 10)))
          (is (.exists ready) (slurp log))
          (.destroyForcibly process)
          (is (.waitFor process 3 java.util.concurrent.TimeUnit/SECONDS))
          (is (.isFile report) (slurp log))

          (let [written (edn/read-string (slurp report))]
            (is (= '[a] (mapv :target (:targets written))))
            (is (= '[b] (:targets-pending written)))
            (is (true? (:partial? written)))
            (is (= 2 (:exit written))))
          (finally
            (.destroyForcibly process)
            (.waitFor process 3 java.util.concurrent.TimeUnit/SECONDS)))))))

(deftest run-child-passes-exact-output-paths-as-a-private-property
  (let [seen (atom nil)
        paths ["/project/new/" "/project/new/run.edn" "/project/new/run.edn.mutacio.tmp"]]
    (with-redefs [mutate/without-option-variables (fn [builder]
                                                    (reset! seen (vec (.command ^ProcessBuilder builder)))
                                                    (throw (IOException. "stop before starting")))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"stop before starting"
                            (mutate/run-child {:java "java"
                                               :classpath "cp"
                                               :run-outputs paths}
                                              [] (io/file "unused.edn")))))
    (is (some #{(str "-Dmutacio.run-outputs=" (pr-str paths))} @seen))))

(deftest output-exclusions-stay-out-of-the-stored-baseline
  (with-baseline-project
    (fn [root run-project]
      (let [run-outputs [(str (io/file root "reports/mutacio.fixtures.target.edn"))]
            baseline-file #(first (filter (fn [f] (str/starts-with? (.getName ^File f) ".baseline-"))
                                          (file-seq (io/file root "cache"))))
            first-result (run-project {:run-outputs run-outputs})
            file (baseline-file)
            saved (slurp file)]
        (is (= 1 (:code first-result)))
        (is (not (str/includes? saved ":outputs")))
        (is (not (str/includes? saved ":run-outputs")))
        (forget-baseline-outcomes! root)
        (let [second-result (run-project {:run-outputs run-outputs})]
          (is (= 1 (:code second-result)))
          (is (every? :baseline-reused? (:reports second-result)))
          (is (= saved (slurp file))))))))

(deftest live-baseline-guard-gets-the-output-exclusions-after-the-record-is-saved
  (fixtures/with-temp-dir
    (fn [root]
      (let [events (atom [])
            record cache/write-baseline!
            exclude guard/with-outputs
            outputs [(str (io/file root "reports/run.edn"))]]
        (fixtures/with-project "labels"
          (fn []
            (with-redefs [cache/write-baseline! (fn [& args]
                                                  (swap! events conj :stored)
                                                  (apply record args))
                          guard/with-outputs (fn [file-guard paths]
                                               (swap! events conj [:excluded paths])
                                               (exclude file-guard paths))]
              (let [baseline (binding [*out* (StringWriter.)]
                               (mutate/shared-baseline {'mutacio.fixtures.target ["label"]}
                                                       ['mutacio.fixtures.target-test]
                                                       {:guard-root (str root)
                                                        :cache-dir (str (io/file root "cache"))
                                                        :run-outputs outputs}))]
                (is (= [:stored [:excluded outputs]] @events))
                (is (= #{"reports/run.edn"} (get-in baseline [:guard :outputs])))))))))))

(deftest a-failed-source-lookup-keeps-the-earlier-report
  (fixtures/with-temp-dir
    (fn [root]
      (let [path (str (io/file root "old.edn"))]
        (spit path "old run")
        (with-redefs [mutate/source-file (fn [_] (throw (ex-info "source missing" {})))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"source missing"
                                (mutate/mutate '[missing] [] {:report path}))))
        (is (= "old run" (slurp path)))))))

(deftest child-input-trees-use-the-child-folder-and-classpath
  (doseq [folder ["docs" "custom"]]
    (fixtures/with-temp-dir
      (fn [root]
        (let [classpath (doto (io/file root "custom") .mkdir)
              path (str (io/file root folder "run.edn"))
              key (cache/sources-hash root [folder])]
          (with-fake-target-run root (fn [_ _]
                                       (is (not (.exists (io/file path))))
                                       (is (= key (cache/sources-hash root [folder])))
                                       (assoc (report/summarize {}) :exit 0))
            #(binding [*out* (StringWriter.)]
               (is (= 0 (mutate/mutate-in-children {:dir (str root)
                                                    :classpath (str classpath)}
                                                   '[a b] [] {:report path})))))
          (is (.isFile (io/file path)))
          (is (not= key (cache/sources-hash root [folder]))))))))

(deftest baseline-worker-count-respects-fixture-units-and-empty-inventories
  (with-redefs [run/test-inventory (fn [tests]
                                     (is (= '[a b c d] tests))
                                     [{:tests '[a/one a/two a/three]
                                       :whole? false}
                                      {:tests '[b/one b/two]
                                       :whole? true}
                                      {:tests []
                                       :whole? true}
                                      {:tests []
                                       :whole? false}])]
    (doseq [[requested expected] [[1 1] [2 2] [5 5] [6 5] [Long/MAX_VALUE 5]]]
      (is (= expected (mutate/baseline-worker-count '[a b c d] requested)))))
  (is (zero? (mutate/baseline-worker-count [] 2))))

(deftest coordinator-keeps-the-slot-phase-job-and-last-test-for-read-and-write-failures
  (doseq [[command phase job-id] [[:init :load nil] [:baseline-job :job 0] [:stop :stop 0]]
          [write? expected-message] [[false "read failed"] [true "write failed"]]]
    (let [identity {:run-id "diagnostics"
                    :worker 2
                    :generation 1
                    :input-fingerprint "hash"}
          pending (atom []) current (atom nil)
          diagnostics (atom {:last-test 'app-test/last-test})
          connection (reify transport/Transport
                       (send! [_ {:keys [type job-id]}]
                         (reset! current type)
                         (when (and write? (= command type)) (throw (ex-info "write failed" {})))
                         (reset! pending
                                 (case type
                                   :init [(transport/message identity :loaded {})]
                                   :baseline-job [(transport/message identity :job-started {:job-id job-id})
                                                  (transport/message identity :job-completed {:job-id job-id
                                                                                              :work-ms 0
                                                                                              :record (empty-loop-record)})]
                                   :stop [(transport/message identity :stopped {})]
                                   [])))
                       (receive! [_ _]
                         (when (and (not write?) (= command @current)) (throw (ex-info "read failed" {})))
                         (let [reply (first @pending)] (swap! pending #(vec (rest %))) reply)))
          failure (try (mutate/baseline-loop [] [] {::mutate/transport-wait-ms 20}
                                             [{:identity identity
                                               :connection connection
                                               :diagnostics diagnostics
                                               :log "cache/workers/2.log"
                                               :tail (atom "test output")}]
                                             (fn []) {})
                       nil (catch clojure.lang.ExceptionInfo e e))
          details (:baseline-worker-failure (ex-data failure))]
      (is (= {:worker 2
              :phase phase
              :last-test 'app-test/last-test
              :limit-ms 20
              :log "cache/workers/2.log"}
             (dissoc details :waited-ms :job-id)))
      (is (= job-id (:job-id details)))
      (is (nat-int? (:waited-ms details)))
      (is (str/includes? (ex-message failure) expected-message)))))

(deftest coordinator-preserves-the-kind-and-location-of-a-failed-test-or-timeout
  (doseq [fields [{:baseline-failure-kind :test
                   :baseline-failed-test 'app-test/fails}
                  {:baseline-failure-kind :timeout
                   :baseline-timeout-frame "app_test$hangs.invoke(core.clj:9)"}]]
    (let [identity {:run-id "run"
                    :worker 1
                    :generation 1
                    :input-fingerprint "hash"}
          state {:phase :running
                 :run-id "run"
                 :workers {1 identity}
                 :assignments {0 identity}
                 :dispatched #{0}
                 :started #{0}
                 :records {}}
          failure (try (mutate/baseline-state state (transport/message identity :job-completed
                                                                       (merge {:job-id 0
                                                                               :failure "failed"
                                                                               :work-ms 7}
                                                                              fields)))
                       nil (catch Exception e e))]
      (is (= fields (select-keys (ex-data failure) (keys fields)))))))

(deftest successful-coordinator-stages-are-whole-milliseconds
  (let [identity {:run-id "run"
                  :worker 1
                  :generation 1
                  :input-fingerprint "hash"}
        pending (atom [])
        connection (reify transport/Transport
                     (send! [_ {:keys [type job-id]}]
                       (reset! pending (case type
                                         :init [(transport/message identity :loaded {})]
                                         :baseline-job [(transport/message identity :job-started {:job-id job-id})
                                                        (transport/message identity :job-completed {:job-id job-id
                                                                                                    :work-ms 0
                                                                                                    :record (empty-loop-record)})]
                                         :stop [(transport/message identity :stopped {})] [])))
                     (receive! [_ _] (let [reply (first @pending)] (swap! pending next) reply)))
        result (mutate/baseline-loop [] [] {::mutate/transport-wait-ms 50} [{:identity identity
                                                                             :connection connection}] (fn []) {})]
    (is (seq (:baseline-stages result)))
    (is (every? nat-int? (vals (:baseline-stages result))))))

(deftest trust-coverage-parses-and-reaches-both-command-paths
  (is (str/includes? (:out (fixtures/capture-console #(mutate/run-cli ["--help"] "unused.edn" nil)))
                     "[--trust-coverage]"))
  (let [parsed (run-cli-options ["--trust-coverage"])]
    (is (nil? (:errors parsed)))
    (is (true? (get-in parsed [:options :trust-coverage]))))
  (is (not (:trust-coverage (:options (run-cli-options [])))))
  (doseq [editing [{:apply "2:3:if"} {:restore true}]]
    (is (str/includes? (str/join (mutate/usage-errors (assoc editing :trust-coverage true) '[app])) "--trust-coverage")))
  (doseq [children? [false true]]
    (let [received (atom nil) run (fn [_ _ options] (reset! received options) 0)]
      (with-redefs [mutate/run-test-namespaces (constantly [])
                    mutate/mutate run
                    mutate/mutate-in-children (fn [_ targets tests options] (run targets tests options))]
        (is (= 0 (:result (fixtures/capture-console
                           #(mutate/run-cli (cond-> ["app" "--trust-coverage"] children? (conj "--jvm-per-target")) "unused.edn" nil))))))
      (is (true? (:trust-coverage @received))))))

(deftest trust-coverage-reaches-the-mutant-context
  (fixtures/with-project "retry-timeout"
    (fn []
      (doseq [trust? [true false]]
        (let [received (atom nil)]
          (with-redefs [run/run-all (fn [context _] (reset! received context) {:results []})]
            (run-target (fixtures/target-of "retry-timeout") {:trust-coverage trust?
                                                              :timeout 1000}))
          (is (= trust? (:trust-coverage @received))))))))

(deftest trust-coverage-reaches-child-arguments-and-replacements
  (is (= ["app" "--trust-coverage" "-r" "report.edn"]
         (mutate/child-args 'app [] {:trust-coverage true} "report.edn")))
  (is (= ["app" "-r" "report.edn"]
         (mutate/child-args 'app [] {:trust-coverage false} "report.edn")))
  (let [calls (atom [])
        stuck {:totals (totals-of 1 1 0)
               :stop-reason :stuck
               :stuck-mutant "id"}
        done {:totals (totals-of 2 2 0)}]
    (mutate/resume-target {} 'app [] {:trust-coverage true
                                      ::mutate/handoff-functions
                                      {:mutate-in-child (fn [_ target tests options _]
                                                          (swap! calls conj (mutate/child-args target tests options "report.edn"))
                                                          (if (= 1 (count @calls)) stuck done))}}
                          true nil)
    (is (= (repeat 2 ["app" "--trust-coverage" "-r" "report.edn"]) @calls))))

(deftest finish-run-prints-one-coverage-note-across-targets-and-skips-child-output
  (let [summaries [['a {:totals (totals-of 1 0 0)
                        :mutants [{:tests-run? false}]}]
                   ['b {:totals (totals-of 1 0 0)
                        :mutants [{:tests-run? false}]}]]
        note "2 mutants had no test that calls their function, so no test ran for them (--trust-coverage)."
        finish (fn [child?] (with-out-str (mutate/finish-run summaries nil (java.time.Instant/now) false 0 {} nil child?)))]
    (is (= 1 (->> (finish false) str/split-lines (filter #{note}) count)))
    (is (not (str/includes? (finish true) "--trust-coverage"))))
  (is (not (str/includes? (with-out-str (mutate/finish-run [['app {:totals (totals-of 0 0 0)}]] nil (java.time.Instant/now) true 0 {})) "--trust-coverage"))))

(deftest target-report-defers-coverage-notes-until-the-command-ends
  (fixtures/with-project "retry-timeout"
    (fn []
      (doseq [[options expected] [[{} nil] [{:defer-output? true} :missing] [{:in-child? true} true]]]
        (let [received (atom :missing)]
          (with-redefs [report/print-report (fn [_ options] (reset! received (:defer-coverage-note? options)))]
            (run-target (fixtures/target-of "retry-timeout") (assoc options :timeout 1000)))
          (is (= expected @received)))))))

(deftest trust-coverage-marks-the-report-and-leaves-the-mutant-for-a-full-check
  (fixtures/with-project "shared-coverage"
    (fn []
      (fixtures/with-temp-dir
        (fn [dir]
          (let [file (io/file dir "outcomes.edn")
                options {:defs ["unused"]
                         :timeout 1000
                         :cache {:file file
                                 :make-key #(cache/run-key {:test-nss '[mutacio.fixtures.target-test]})}}
                source (fixtures/target-of "shared-coverage")
                trusted (run-target source (assoc options :trust-coverage true))
                full (run-target source options)]
            (is (= 1 (count (:mutants trusted)) (count (:mutants full))))
            (is (= [false] (map :tests-run? (:mutants trusted))))
            (is (= [:no-coverage] (map :outcome (:mutants trusted))))
            (is (nat-int? (-> trusted :mutants first :ms)))
            (is (not (contains? (first (:mutants full)) :tests-run?)))
            (is (nat-int? (-> full :mutants first :ms)))
            (is (= [:no-coverage] (map :outcome (:mutants full))))))))))

(deftest shared-jvm-command-prints-the-coverage-count-only-in-the-parent
  (fixtures/with-project "shared-coverage"
    (fn []
      (doseq [[child? expected-count] [[false 1] [true 0]]]
        (let [out (with-redefs [mutate/source-file (constantly (io/file "test-projects/shared-coverage/src/mutacio/fixtures/target.clj"))]
                    (with-out-str
                      (is (= 1 (mutate/mutate '[mutacio.fixtures.target] '[mutacio.fixtures.target-test]
                                              {:defs ["unused"]
                                               :timeout 1000
                                               :trust-coverage true
                                               :in-child? child?})))))]
          (is (= expected-count (count (re-seq #"1 mutant had no test that calls their function" out)))))))))

(deftest per-target-command-prints-the-coverage-count-only-in-the-parent
  (fixtures/with-temp-dir
    (fn [dir]
      (doseq [[child? expected-count] [[false 1] [true 0]]]
        (with-children {'app {:totals (assoc (totals-of 1 0 0) :no-coverage 1)
                              :mutants [{:tests-run? false}]}}
          (fn [_]
            (let [out (with-out-str
                        (is (= 1 (mutate/mutate-in-children {} '[app] []
                                                            {:cache-dir (str dir)
                                                             :trust-coverage true
                                                             :in-child? child?}))))]
              (is (= expected-count (count (re-seq #"1 mutant had no test that calls their function" out)))))))))))

(deftest resumed-target-retains-two-stuck-attempts-without-counting-reuse
  (let [attempt (fn [id ms plan-ms]
                  {:stop-reason :stuck
                   :stuck-mutant id
                   :stopped "stuck"
                   :totals {}
                   :mutants [{:id "a"
                              :outcome :killed}
                             {:id "b"
                              :outcome :killed}
                             {:id "c"
                              :outcome :survived}]
                   :plan-ms {"f" plan-ms}
                   :plan-stages {"f" [{:ms plan-ms}]}
                   :trace {:steps [{:kind :mutant
                                    :mutant id
                                    :ms ms}]}
                   :jvms [{:ms (+ ms plan-ms)
                           :baseline-ms 0}]})
        a (assoc-in (attempt "a" 7 3) [:mutants 0 :ms] 7)
        b (assoc-in (attempt "b" 11 5) [:mutants 1 :ms] 11)
        c (-> (attempt "c" 13 17) (dissoc :stopped :stop-reason :stuck-mutant)
              (assoc-in [:mutants 2 :ms] 13))
        children (atom [b c])
        options {::mutate/handoff-functions
                 {:handoff-stop (fn [& _] nil)
                  :mutate-in-child (fn [& _] (let [next (first @children)] (swap! children rest) next))}}
        summary (mutate/resume-target {} 'app [] options true a)]
    (is (= [7 11 13] (mapv :ms (:mutants summary))))
    (is (= [:killed :killed :survived] (mapv :outcome (:mutants summary))))
    (is (= {"f" 25} (:plan-ms summary)))
    (is (= [{:ms 3} {:ms 5} {:ms 17}] (get-in summary [:plan-stages "f"])))
    (is (= ["a" "b" "c"] (mapv :mutant (get-in summary [:trace :steps]))))
    (is (= 3 (count (:jvms summary))))
    (is (empty? @children))))

(deftest a-stuck-check-after-a-restart-keeps-the-unfinished-time-apart
  (let [stuck {:stop-reason :stuck
               :stuck-mutant "a"
               :stopped "stuck"
               :totals {}
               :mutants [{:id "a"
                          :outcome :killed
                          :ms 7}]
               :jvms [{:ms 7
                       :baseline-ms 0}]}
        plan-stuck {:stop-reason :plan-stuck
                    :stuck-mutant "b"
                    :stopped "plan stuck"
                    :totals {}
                    :mutants [{:id "a"
                               :outcome :killed}]
                    :unfinished-ms 5
                    :jvms [{:ms 5
                            :baseline-ms 0}]}
        children (atom [plan-stuck])
        options {::mutate/handoff-functions
                 {:handoff-stop (fn [& _] nil)
                  :mutate-in-child (fn [& _] (let [next (first @children)] (swap! children rest) next))}}
        summary (mutate/resume-target {} 'app [] options true stuck)]
    (is (= :plan-stuck (:stop-reason summary)))
    (is (= [7] (mapv :ms (:mutants summary)))
        "the caught stuck mutant keeps its time")
    (is (= 5 (:unfinished-ms summary))
        "the unfinished mutant's time is kept apart")
    (is (empty? @children))))

(deftest child-traces-share-the-command-clock-across-targets
  (let [options {:trace-origin-ms 1000
                 :trace-jvm-counter (atom 1)}
        child {:trace-origin-ms 1500
               :trace {:steps [{:jvm 1
                                :kind :mutant
                                :start-ms 20
                                :ms 3}]}}
        a (mutate/with-child-trace child options 1200 1700)
        b (mutate/with-child-trace (assoc child :trace-origin-ms 2500) options 2200 2700)
        crashed (mutate/with-child-trace {} options 3000 3200)]
    (is (= [200 520] (mapv :start-ms (get-in a [:trace :steps]))))
    (is (= [1200 1520] (mapv :start-ms (get-in b [:trace :steps]))))
    (is (= [2 2] (mapv :jvm (get-in a [:trace :steps]))))
    (is (= [3 3] (mapv :jvm (get-in b [:trace :steps]))))
    (is (= [{:kind :jvm-start
             :jvm 4
             :start-ms 2000
             :ms 200
             :test-count 0}]
           (get-in crashed [:trace :steps])))
    (is (= 100 (:trace-origin-ms (mutate/with-child-trace {} {} 100 150))))
    (is (= 1000 (:trace-origin-ms a)))
    (is (= 300 (get-in a [:trace :steps 0 :ms])))
    (is (= 0 (get-in (mutate/with-child-trace {:trace-origin-ms 100} options 200 300)
                     [:trace :steps 0 :ms])))))

(deftest children-without-traces-still-reserve-distinct-jvm-numbers
  (let [options {:trace-jvm-counter (atom 1)}
        crashed (mutate/with-child-trace {} options 100 150)
        next-child (mutate/with-child-trace {} options 200 250)]
    (is (= [2 3] (mapv #(get-in % [:trace :steps 0 :jvm]) [crashed next-child])))))

(deftest child-traces-without-a-shared-counter-start-after-the-parent-jvm
  (is (= 2 (get-in (mutate/with-child-trace {} {} 100 150) [:trace :steps 0 :jvm]))))

(deftest plain-handoff-traces-distinguish-the-parent-and-child-jvms
  (fixtures/with-temp-dir
    (fn [dir]
      (let [file (io/file dir "target.clj")
            trace {:steps [{:kind :mutant
                            :jvm 1
                            :start-ms 0
                            :ms 1}]}
            written (atom nil)]
        (spit file "(ns a)")
        (with-redefs [mutate/source-file (constantly file)
                      mutate/load-namespaces (constantly {})
                      mutate/prepare-source (constantly {})
                      cache/project-cache (constantly nil)
                      mutate/mutate-source (fn [& _] {:totals (totals-of 1 1 0)
                                                      :stop-reason :stuck
                                                      :stuck-mutant "loop"
                                                      :trace trace})
                      mutate/run-child (fn [_ _ report-file]
                                         (spit report-file (pr-str {:totals (totals-of 1 1 0)
                                                                    :trace-origin-ms (System/currentTimeMillis)
                                                                    :trace trace}))
                                         {:exit 0})
                      mutate/write-target-report (fn [summary _] (reset! written summary))]
          (with-out-str
            (is (= 0 (mutate/mutate '[a] [] {::mutate/folder-lock :held
                                             :cache-dir (str dir)})))))
        (is (= [1 2 2] (mapv :jvm (get-in @written [:trace :steps]))))))))

(deftest stopped-handoffs-keep-the-prior-trace
  (let [prior {:steps [{:kind :baseline
                        :ms 10}]}
        summary {:trace {:steps [{:kind :mutant
                                  :ms 5}]}
                 :totals {}
                 :jvms [{:ms 5}]}]
    (with-redefs [mutate/handoff-stop (fn [s & _] (assoc s :stop-reason :files-changed :exit 2))]
      (let [result (mutate/resume-target {} 'app [] {:prior-trace prior} true summary)]
        (is (= :files-changed (:stop-reason result)))
        (is (= [{:kind :baseline
                 :ms 10}
                {:kind :mutant
                 :ms 5}] (get-in result [:trace :steps])))))))

(deftest baseline-traces-keep-current-tests-and-setup-errors
  (with-redefs [mutate/shared-baseline* (fn [& _]
                                          (report/observe-tests! {:test-ms {'a-test/check 4}})
                                          {:baseline-ms 5})]
    (let [result (mutate/shared-baseline {} [] {:trace-origin-ms (System/currentTimeMillis)})]
      (is (= {:test 'a-test/check
              :ms 4}
             (get-in result [:trace :steps 0 :slowest-test])))
      (is (= 1 (get-in result [:trace :steps 0 :test-count])))))
  (with-redefs [mutate/shared-baseline* (fn [& _] (throw (ex-info "cancelled" {:reason :cancelled})))]
    (let [failure (try (mutate/shared-baseline {} [] {}) (catch Exception e e))]
      (is (= :cancelled (:reason (ex-data failure))))
      (is (= :baseline (get-in (ex-data failure) [:trace :steps 0 :kind])))
      (with-redefs [mutate/write-target-report (fn [summary _]
                                                 (is (= (:trace (ex-data failure)) (:trace summary))))]
        (is (= 2 (:exit (mutate/baseline-failure-report! failure 'app [] {}))))))))

(deftest cached-runs-keep-no-trace-or-step-times-from-an-earlier-command
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-project "plan-timing"
        (fn []
          (let [cache-file (io/file dir "cache.edn")
                report-file (str (io/file dir "report.edn"))
                [ran] (run-cached (fixtures/target-of "plan-timing") cache-file
                                  (fixtures/tests-of "plan-timing") {:report report-file})
                [cached] (run-cached (fixtures/target-of "plan-timing") cache-file
                                     (fixtures/tests-of "plan-timing") {:report report-file})]
            (is (seq (get-in ran [:trace :steps])))
            (is (seq (get-in ran [:trace :small-steps])))
            (is (= {} (:trace cached)))
            (is (= {} (:trace (edn/read-string (slurp report-file))))))
          (is (not (str/includes? (slurp (io/file dir "cache.edn")) ":trace"))))))))

(deftest per-target-children-publish-traces-on-one-clock-with-distinct-jvms
  (fixtures/with-temp-dir
    (fn [root]
      (let [folder (str (io/file root "reports"))]
        (with-redefs [mutate/run-child (fn [_ args file]
                                         (spit file (pr-str {:target (symbol (first args))
                                                             :totals {}
                                                             :trace-origin-ms (System/currentTimeMillis)
                                                             :trace {:steps [{:jvm 1
                                                                              :kind :mutant
                                                                              :start-ms 10
                                                                              :ms 1}]}}))
                                         {:exit 0})]
          (with-out-str (is (= 0 (mutate/mutate-in-children {:dir (str root)} '[a b] []
                                                            {:report folder
                                                             :cache-dir (str (io/file root "cache"))})))))
        (let [a (edn/read-string (slurp (io/file folder "a.edn")))
              b (edn/read-string (slurp (io/file folder "b.edn")))]
          (is (= (:trace-origin-ms a) (:trace-origin-ms b)))
          (is (= [2 2] (mapv :jvm (get-in a [:trace :steps]))))
          (is (= [3 3] (mapv :jvm (get-in b [:trace :steps]))))
          (is (<= (get-in a [:trace :steps 1 :start-ms]) (get-in b [:trace :steps 1 :start-ms]))))))))

(deftest baseline-worker-traces-use-distinct-jvms-and-keep-job-clocks
  (let [frame (fn [ms] {:origin-ms (+ 1000 ms)
                        :trace {:steps [{:jvm 1
                                         :kind :baseline
                                         :start-ms 2
                                         :ms 5
                                         :test-count 1}]}})
        options {:trace-jvm-counter (atom 1)}
        result (mutate/with-baseline-trace {:steps [{:kind :baseline
                                                     :jvm 1
                                                     :start-ms 0
                                                     :ms 100}]}
                 {:baseline-job-times [{:worker 3
                                        :generation 1
                                        :id 0
                                        :baseline-trace (frame 10)}
                                       {:worker 3
                                        :generation 1
                                        :job-id 1
                                        :baseline-trace (frame 20)}
                                       {:worker 3
                                        :generation 2
                                        :id 2
                                        :baseline-trace (frame 30)}]}
                 options 1000)]
    (is (= [1 2 2 3] (mapv :jvm (:steps result))))
    (is (= [0 12 22 32] (mapv :start-ms (:steps result))))
    (is (= [0 1 2] (->> result :steps rest (mapv :job))))
    (is (every? :work? (rest (:steps result))))
    (is (= [3 3 3] (->> result :steps rest (mapv :worker))))
    (is (= [1 1 2] (->> result :steps rest (mapv :generation))))
    (is (= 3 @(:trace-jvm-counter options)))
    (is (= {:steps []} (mutate/with-baseline-trace {} {} {} 1000)))))

(deftest baseline-job-traces-keep-both-completed-and-failed-work
  (is (= [{:worker 2
           :generation 1
           :job-id 0
           :baseline-trace {:origin-ms 10}}
          {:worker 3
           :generation 1
           :job-id 1
           :baseline-trace {:origin-ms 20}}]
         (mutate/baseline-job-traces [{:worker 2
                                       :generation 1
                                       :job-id 0
                                       :record {:baseline-trace {:origin-ms 10}}}
                                      {:worker 3
                                       :generation 1
                                       :job-id 1
                                       :baseline-trace {:origin-ms 20}}]))))

(deftest child-traces-reserve-numbers-for-their-baseline-workers
  (let [options {:trace-origin-ms 100
                 :trace-jvm-counter (atom 1)}
        result (mutate/with-child-trace
                 {:trace-origin-ms 200
                  :trace {:steps [{:jvm 1
                                   :start-ms 1}
                                  {:jvm 2
                                   :start-ms 2
                                   :work? true}]
                          :small-steps {[3 :mutant "f"] {:ms 5}}}}
                 options 150 300)
        next-child (mutate/with-child-trace {} options 300 400)]
    (is (= [2 2 3] (mapv :jvm (get-in result [:trace :steps]))))
    (is (= {[4 :mutant "f"] {:ms 5}} (get-in result [:trace :small-steps])))
    (is (= 5 (get-in next-child [:trace :steps 0 :jvm])))))

(deftest baseline-worker-starts-overlap-main-wall-time-and-share-their-job-number
  (let [result (mutate/with-baseline-trace
                 {:steps [{:jvm 1
                           :kind :baseline
                           :start-ms 0
                           :ms 500}]}
                 {:baseline-worker-times [{:worker 1
                                           :generation 1
                                           :started-at-ms 1100
                                           :ready-at-ms 1200}
                                          {:worker 2
                                           :generation 1}]
                  :baseline-job-times [{:worker 1
                                        :generation 1
                                        :id 0
                                        :baseline-trace {:origin-ms 1250
                                                         :trace {:steps [{:jvm 1
                                                                          :kind :baseline
                                                                          :start-ms 5
                                                                          :ms 20}]}}}]}
                 {} 1000)]
    (is (= [{:jvm 1
             :kind :baseline
             :start-ms 0
             :ms 500}
            {:jvm 2
             :kind :jvm-start
             :worker 1
             :generation 1
             :start-ms 100
             :ms 100
             :test-count 0
             :work? true}
            {:jvm 2
             :kind :baseline
             :worker 1
             :generation 1
             :job 0
             :start-ms 255
             :ms 20
             :work? true}]
           (:steps result)))))

(deftest baseline-worker-starts-never-report-negative-durations
  (let [steps (:steps (mutate/with-baseline-trace {}
                        {:baseline-worker-times [{:worker 1
                                                  :generation 1
                                                  :started-at-ms 1100
                                                  :ready-at-ms 1000}
                                                 {:worker 2
                                                  :generation 1
                                                  :started-at-ms 1200}
                                                 {:worker 3
                                                  :generation 1
                                                  :ready-at-ms 1300}]}
                        {} 1000))]
    (is (= 1 (count steps)))
    (is (= 0 (:ms (first steps))))))

(deftest worker-load-replies-keep-startup-epochs
  (let [state (assoc (coordinator-state) :phase :loading :loaded #{})
        reply (transport/message (get-in state [:workers 1]) :loaded
                                 {:load-ms 7
                                  :started-at-ms 100
                                  :ready-at-ms 150})]
    (is (= {:load-ms 7
            :started-at-ms 100
            :ready-at-ms 150}
           (get-in (mutate/baseline-state state reply) [:worker-times 1])))))

(deftest baseline-work-errors-keep-completed-observations-and-original-details
  (let [cause (ex-info "failed" {:reason :failed})
        jobs [{:baseline-trace {:origin-ms 100}}]
        failure (mutate/baseline-work-failure cause {:baseline-job-times jobs}
                                              {:worker-times {2 {:started-at-ms 10
                                                                 :ready-at-ms 20}}}
                                              [{:worker 2
                                                :generation 1}])]
    (is (identical? cause (ex-cause failure)))
    (is (= "failed" (ex-message failure)))
    (is (= {:reason :failed
            :baseline-job-times jobs
            :baseline-worker-times [{:worker 2
                                     :generation 1
                                     :started-at-ms 10
                                     :ready-at-ms 20}]}
           (ex-data failure)))
    (is (= [:original] (:baseline-job-times (ex-data (mutate/baseline-work-failure
                                                      (ex-info "failed" {:baseline-job-times [:original]})
                                                      {:baseline-job-times jobs} {} [])))))))

(deftest baseline-guard-errors-keep-completed-worker-traces
  (with-loop-project
    #(let [failure (try (mutate/in-jvm-baseline loop-targets loop-test-nss
                                                {::mutate/baseline-guard-check! (fn [] (throw (ex-info "guard failed" {:reason :guard})))}
                                                3 (fn []) {})
                        (catch Exception e e))
           jobs (:baseline-job-times (ex-data failure))]
       (is (= :guard (:reason (ex-data failure))))
       (is (= 3 (count jobs)))
       (is (every? (fn [job] (= :baseline (get-in job [:baseline-trace :trace :steps 0 :kind]))) jobs)))))

(deftest failed-child-baselines-keep-their-clock-in-the-saved-report
  (fixtures/with-temp-dir
    (fn [root]
      (let [file (str (io/file root "failed.edn"))
            failure (ex-info "baseline failed" {:trace {:steps [{:kind :baseline
                                                                 :jvm 1
                                                                 :start-ms 50
                                                                 :ms 100}]}})]
        (with-out-str (mutate/baseline-failure-report! failure 'app [] {:report file
                                                                        :trace-origin-ms 1500}))
        (let [saved (edn/read-string (slurp file))
              child (mutate/with-child-trace saved {:trace-origin-ms 1000} 1200 2000)
              steps (get-in child [:trace :steps])]
          (is (= 1500 (:trace-origin-ms saved)))
          (is (= [200 550] (mapv :start-ms steps)))
          (is (= [300 100] (mapv :ms steps)))
          (is (every? #(<= (+ (:start-ms %) (:ms %)) 1000) steps))
          (is (= 400 (- 800 (reduce + (map :ms steps))))))))))

(deftest socket-guard-errors-keep-completed-worker-traces
  (with-loop-project
    #(fixtures/with-temp-dir
       (fn [root]
         (let [baseline run/baseline
               cleaned? (atom false)
               options {:jobs 2
                        :folder-lock :owned
                        :guard-root (str root)}
               failure (with-redefs [lock/with-resources (fn [_ f] (f {:resource-locks {}}))
                                     socket-worker/with-workers
                                     (fn [_ identities _ f]
                                       (try
                                         (f (mapv (fn [identity]
                                                    (let [[main connection] (transport/queue-pair)
                                                          state (atom {:phase :new
                                                                       :identity identity})]
                                                      {:identity identity
                                                       :load-deadline-ns (+ (System/nanoTime) 2000000000)
                                                       :connection (reify transport/Transport
                                                                     (send! [_ message] (swap! state worker/step connection message))
                                                                     (receive! [_ wait-ms] (transport/receive! main wait-ms)))})) identities))
                                         (finally (reset! cleaned? true))))
                                     run/baseline (fn [& args]
                                                    (let [record (apply baseline args)]
                                                      (spit (io/file root "changed.txt") "changed")
                                                      record))]
                         (try (mutate/shared-baseline loop-targets loop-test-nss options)
                              (catch Exception e e)))
               jobs (:baseline-job-times (ex-data failure))
               steps (get-in (ex-data failure) [:trace :steps])]
           (is @cleaned?)
           (is (str/includes? (ex-message failure) "baseline changed files"))
           (is (str/includes? (ex-message failure) "changed.txt"))
           (is (= 2 (count jobs)))
           (is (every? (fn [job] (seq (get-in job [:baseline-trace :trace :steps]))) jobs))
           (is (= #{1 2} (set (keep :worker steps))))
           (is (= 1 (count (remove :work? steps)))))))))

(deftest baseline-job-failures-keep-the-failed-worker-trace
  (let [trace {:origin-ms 100
               :trace {:steps [{:kind :baseline
                                :jvm 1
                                :start-ms 0
                                :ms 7}]}}
        replies (assoc (successful-loop-replies) :baseline-job
                       [[0 :job-started {:job-id 0}]
                        [0 :job-completed {:job-id 0
                                           :failure "test failed"
                                           :baseline-trace trace}]])
        failure (try (scripted-baseline {} replies) (catch Exception e e))]
    (is (str/includes? (ex-message failure) "Baseline job 0 failed: test failed"))
    (is (= [{:worker 1
             :generation 1
             :job-id 0
             :baseline-trace trace}]
           (:baseline-job-times (ex-data failure))))))

(deftest missing-socket-stop-replies-keep-completed-worker-traces
  (let [trace {:origin-ms 100
               :trace {:steps [{:kind :baseline
                                :jvm 1
                                :start-ms 0
                                :ms 7}]}}
        replies (-> (successful-loop-replies)
                    (assoc :stop [])
                    (assoc-in [:baseline-job 1 2 :record :baseline-trace] trace))
        approved? (atom false)
        failure (try (scripted-baseline {::process true
                                         ::mutate/stop-wait-ms 10
                                         ::mutate/baseline-guard-check! #(reset! approved? true)}
                                        replies)
                     (catch Exception e e))
        jobs (:baseline-job-times (ex-data failure))]
    (is (str/includes? (ex-message failure) "missing during worker-stop-ms"))
    (is (false? @approved?))
    (is (= 1 (count jobs)))
    (is (= trace (:baseline-trace (first jobs))))))

(defn- summary-run-output [stops mode]
  (fixtures/with-temp-dir
    (fn [dir]
      (fixtures/with-project "middle-loop"
        (fn []
          (let [_ (fixtures/write! dir "target.clj" (fixtures/target-of "middle-loop"))
                file (io/file dir "target.clj")
                attempts (atom 0)
                written (atom nil)
                run-options {::mutate/folder-lock :held
                             :defs ["before" "loop1" "loop2" "after"]}]
            (with-redefs [mutate/source-file (constantly file)
                          mutate/load-namespaces (constantly {})
                          cache/project-cache (constantly nil)
                          mutate/shared-baseline (constantly {})
                          mutate/write-target-report (fn [summary _] (reset! written summary))
                          run/run-all (fn [_ mutants]
                                        (let [at (get stops (swap! attempts inc))
                                              n (or at (count mutants))
                                              caught-loops (-> stops (select-keys (range 1 (inc @attempts))) vals set)
                                              results (mapv (fn [i mutant]
                                                              (if (contains? caught-loops (inc i))
                                                                (assoc mutant :outcome :timeout :stuck? true)
                                                                (assoc mutant :outcome :failed)))
                                                            (range) (take n mutants))]
                                          (cond-> {:results results
                                                   :unreached (drop n mutants)}
                                            at (assoc :results (update results (dec n) assoc :outcome :timeout :stuck? true)
                                                      :stopped "its tests still run"
                                                      :stop-reason :stuck
                                                      :stuck-mutant (:id (nth mutants (dec n)))))))
                          mutate/mutate-in-child (fn [_ target tests options _]
                                                   (when (> @attempts 8)
                                                     (throw (ex-info "Too many attempts." {})))
                                                   (mutate/mutate [target] tests (assoc options :in-child? true))
                                                   @written)]
              (let [out (with-out-str
                          (if (= :children mode)
                            (mutate/mutate-in-children {} '[mutacio.fixtures.target] [] run-options)
                            (mutate/mutate '[mutacio.fixtures.target] [] (assoc run-options :in-child? (= :child mode)))))]
                {:out out
                 :summary @written
                 :attempts @attempts}))))))))

(deftest resumed-runs-print-one-complete-summary
  (doseq [mode [:plain :children]
          stops [{1 2}
                 {1 2,
                  2 3}]]
    (let [{:keys [out summary attempts]} (summary-run-output stops mode)]
      (is (= (inc (count stops)) attempts))
      (is (= 1 (count (re-seq #"(?m)^4 mutants:" out))) out)
      (is (= 1 (count (re-seq #"(?m)^Score " out))) out)
      (is (not (str/includes? out "Stopped early:")) out)
      (is (= 4 (get-in summary [:totals :mutants])))
      (is (= (count stops) (get-in summary [:totals :timeout])))
      (is (= (count stops) (count (:restarts summary))))
      (is (str/includes? out (str "The mutant at loop1/4:16/body->nil is stuck. Its loop counts as caught."
                                  " Going on in a new JVM with 2 mutants left.\n")))
      (is (= (count stops) (count (re-seq #"Going on in a new JVM" out))))
      (is (= (= 2 (count stops))
             (str/includes? out (str "The mutant at loop2/5:16/body->nil is stuck. Its loop counts as caught."
                                     " Going on in a new JVM with 1 mutant left.\n")))))))

(deftest a-child-leaves-the-console-summary-to-its-parent
  (let [{:keys [out summary attempts]} (summary-run-output {1 2} :child)]
    (is (= 1 attempts))
    (is (= :stuck (:stop-reason summary)))
    (is (not (str/includes? out "Score ")))
    (is (not (str/includes? out "Stopped early:")))
    (is (not (str/includes? out "Going on in a new JVM")))))

(deftest no-progress-prints-one-summary-and-the-final-reason
  (doseq [mode [:plain :children]]
    (let [{:keys [out summary attempts]} (summary-run-output {1 2,
                                                              2 2}
                                                             mode)]
      (is (= 2 attempts))
      (is (= 1 (count (re-seq #"(?m)^Score " out))))
      (is (= 1 (count (re-seq #"Stopped early: the run made no progress" out))))
      (is (= 1 (count (re-seq #"Going on in a new JVM" out))))
      (is (str/includes? (:stopped summary) "made no progress"))
      (is (= 2 (:exit summary)))
      (is (not (str/includes? out "reached the limit"))))))

(deftest restart-limit-prints-a-summary-without-changing-the-edn-stop
  (doseq [mode [:plain :children]]
    (fixtures/with-temp-dir
      (fn [dir]
        (let [calls (atom 0)
              stopped {:totals (totals-of 6 0 0)
                       :stopped "its tests still run"
                       :stop-reason :stuck
                       :unreached [{:mutants 2} {:mutants 3}]}
              next-summary (fn [& _]
                             (when (> (swap! calls inc) 6)
                               (throw (ex-info "Too many attempts." {})))
                             (assoc stopped :stuck-mutant (str "loop" @calls)))
              final (atom nil)
              file (io/file dir "target.clj")
              _ (spit file "(ns a)")
              out (with-out-str
                    (with-redefs [mutate/source-file (constantly file)
                                  mutate/load-namespaces (constantly {})
                                  mutate/prepare-source (constantly {})
                                  mutate/mutate-source next-summary
                                  mutate/mutate-in-child next-summary
                                  mutate/write-target-report (fn [summary _] (reset! final summary))]
                      (if (= :plain mode)
                        (mutate/mutate '[a] [] {::mutate/folder-lock :held})
                        (mutate/mutate-in-children {} '[a] [] {::mutate/folder-lock :held}))))]
          (is (= 6 @calls))
          (is (= 5 (count (:restarts @final))))
          (is (= "its tests still run" (:stopped @final)))
          (is (= 1 (count (re-seq #"(?m)^Score " out))))
          (is (= 5 (count (re-seq #"Going on in a new JVM with 5 mutants left" out))))
          (is (str/includes? out "Stopped early: its tests still run The run reached the limit of 5 new JVMs for this target.")))))))

(deftest final-summary-keeps-its-context-and-console-options
  (let [summary (with-meta {:stopped "EDN reason"}
                  {:page-context {:target 'app.core
                                  :since "main"
                                  :source "one\ntwo"}
                   ::mutate/console-stop "console reason"})
        received (atom nil)]
    (with-redefs [report/print-report (fn [summary options] (reset! received [summary options]))]
      (mutate/print-target-summary summary {:target 'wrong
                                            :since "wrong"
                                            :html "page.html"
                                            :report "run.edn"})
      (is (= [{:stopped "console reason"}
              {:target 'app.core
               :since "main"
               :source-lines ["one" "two"]
               :html "page.html"
               :report "run.edn"}] @received))
      (mutate/print-target-summary {:stopped "original"} {})
      (is (= [{:stopped "original"} {:source-lines [""]}] @received))
      (mutate/print-target-summary {} {:target 'app.other})
      (is (= [{:stopped nil}
              {:target 'app.other
               :source-lines [""]}] @received)))))

(deftest final-stops-keep-their-summary-without-a-continuation-line
  (doseq [stop [{:stop-reason :plan-stuck
                 :stuck-mutant "plan"
                 :stopped "a stuck plan"}
                {:stop-reason :files-changed
                 :stopped "changed file"}
                {:stop-reason :stuck
                 :stuck-mutant "mutant"
                 :restore-error "restore failed"
                 :stopped "restore failed"}]]
    (with-children {'a (assoc stop :totals (totals-of 1 0 0))}
      (fn [ran]
        (let [out (with-out-str (mutate/mutate-in-children {} '[a] [] {::mutate/folder-lock :held}))]
          (is (= 1 (count @ran)))
          (is (= 1 (count (re-seq #"(?m)^Score " out))))
          (is (str/includes? out (str "Stopped early: " (:stopped stop))))
          (is (not (str/includes? out "Going on in a new JVM"))))))))

(deftest continuation-counts-all-mutants-left-in-the-target
  (doseq [[unreached words] [[[] "0 mutants"]
                             [[{:mutants 1}] "1 mutant"]
                             [[{:mutants 2} {:mutants 3}] "5 mutants"]]]
    (is (= (str "The mutant at f/8:9/if->if-not is stuck. Its loop counts as caught."
                " Going on in a new JVM with " words " left.\n")
           (with-out-str
             (mutate/resume-target {} 'a [] {::mutate/handoff-functions
                                             {:mutate-in-child (fn [& _] {:totals (totals-of 1 1 0)})}}
                                   true
                                   {:stopped "stuck"
                                    :stop-reason :stuck
                                    :stuck-mutant "f/8:9/if->if-not"
                                    :unreached unreached}))))))
