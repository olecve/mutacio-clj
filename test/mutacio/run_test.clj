(ns mutacio.run-test
  (:require
   [clojure.edn :as edn]
   [clojure.java.shell :as shell]
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as stest]
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [mutacio.cache :as cache]
   [mutacio.fixtures :as fixtures]
   [mutacio.forms :as forms]
   [mutacio.guard :as guard]
   [mutacio.report :as report]
   [mutacio.run :as run]
   [mutacio.transport :as transport])
  (:import (java.util.concurrent CountDownLatch Semaphore TimeUnit)))

(defn- assert-console-after-run
  [{:keys [out err]}]
  (is (= "after run System.out\n" out))
  (is (= "after run System.err\n" err)))

(deftest run-tests-captures-all-streams-and-passes-later-output-to-the-console
  (fixtures/with-project "test-output"
    (fn []
      (let [{:keys [result]
             :as console}
            (fixtures/capture-console #(fixtures/after-run (fn [] (run/run-tests '[mutacio.fixtures.target-test] 10000))))]
        (is (= :passed (:outcome result)))
        (doseq [line ["test *out*: café" "test *err*: café"
                      "test System.out: café" "test System.err: café"
                      "test thread System.out: café" "test thread System.err: café"]]
          (is (str/includes? (:output result) line) line))
        (assert-console-after-run console)))))

(deftest run-tests-passes-later-output-to-the-console-after-a-timeout
  (fixtures/with-project "test-output"
    (fn []
      (reset! @(ns-resolve 'mutacio.fixtures.target-test 'settings) {:sleep-ms 60000})
      (let [{:keys [result]
             :as console}
            (fixtures/capture-console #(fixtures/after-run (fn [] (run/run-tests '[mutacio.fixtures.target-test] 1000))))]
        (is (= :timeout (:outcome result)))
        (is (str/includes? (:output result) "test thread System.err: café"))
        (assert-console-after-run console)))))

;; Writer.write(int) writes the low 16 bits of any int, so 0x10041 is "A".
(deftest run-tests-keeps-a-wide-char-write-as-a-plain-writer-does
  (fixtures/with-project "test-output"
    (fn []
      (reset! @(ns-resolve 'mutacio.fixtures.target-test 'settings) {:wide-char? true})
      (let [{:keys [result]
             :as console}
            (fixtures/capture-console #(fixtures/after-run (fn [] (run/run-tests '[mutacio.fixtures.target-test] 10000))))]
        (is (= :passed (:outcome result)) (:output result))
        (is (str/includes? (:output result) "A"))
        (assert-console-after-run console)))))

(defn- with-nested-project
  [f]
  (fixtures/with-project "test-output"
    #(fixtures/with-namespaces "nested-output" '[mutacio.fixtures.nested-test] f)))

(defn- nested-run
  [console? timeout?]
  (with-nested-project
    (fn []
      (let [started (promise)
            finish (promise)
            outer-released (promise)
            settings (ns-resolve 'mutacio.fixtures.target-test 'settings)]
        (reset! @settings (cond-> {:console? console?}
                            timeout? (assoc :started started :finish finish :outer-released outer-released)))
        (fixtures/capture-console
         #(fixtures/after-run
           (fn []
             (let [result (run/run-tests '[mutacio.fixtures.nested-test] (if timeout? 1000 10000))]
               (is (= timeout? (realized? started))
                   "The inner run starts before the outer timeout, when requested.")
               (when timeout?
                 (deliver outer-released true)
                 (deliver finish true))
               result))))))))

(deftest run-tests-passes-later-output-to-the-console-when-a-nested-run-ends-after-the-outer-one
  (let [{:keys [result]
         :as console} (nested-run false true)]
    (is (= :timeout (:outcome result)))
    (assert-console-after-run console)))

(deftest run-tests-keeps-capturing-around-a-nested-console-and-run
  (let [{:keys [result]
         :as console} (nested-run true false)]
    (is (= :passed (:outcome result)) (:output result))
    (is (str/includes? (:output result) "after nested System.out"))
    (is (str/includes? (:output result) "after nested System.err"))
    (assert-console-after-run console)))

(deftest run-tests-passes-later-output-to-the-console-after-a-timeout-around-a-nested-console-and-run
  (let [{:keys [result]
         :as console} (nested-run true true)]
    (is (= :timeout (:outcome result)))
    (assert-console-after-run console)))

(deftest forwarding-streams-print-text-in-the-console-charset
  (let [out (java.io.ByteArrayOutputStream.)
        err (java.io.ByteArrayOutputStream.)
        out-stream (java.io.PrintStream. out true "ISO-8859-1")
        err-stream (java.io.PrintStream. err true "ISO-8859-1")]
    (run/with-console out-stream err-stream
      #(do
         (.print System/out "café")
         (.print System/err "café")
         (doseq [b (.getBytes " café" "UTF-8")]
           (.write System/out (int (bit-and b 0xff)))
           (.write System/err (int (bit-and b 0xff))))))
    (is (= "café café" (.toString out "ISO-8859-1")))
    (is (= "café café" (.toString err "ISO-8859-1")))))

(defn- text-stream
  [bytes]
  (java.io.PrintStream. ^java.io.OutputStream bytes true "UTF-8"))

;; A test that prints to the blocked stream waits as it would without the runner, so these tests print nothing.
(deftest a-console-that-blocks-does-not-stop-a-run-from-starting
  (fixtures/with-project "labels"
    (fn []
      (let [release (promise)
            blocking (java.io.PrintStream. (proxy [java.io.OutputStream] []
                                             (write
                                               ([_] @release)
                                               ([_ _ _] @release))))]
        (run/with-console blocking blocking
          (fn []
            (let [writer (future (.print System/out "waits"))
                  run (future (run/run-tests '[mutacio.fixtures.target-test] 10000))]
              (try
                (is (= :passed (:outcome (deref run 5000 :blocked))))
                (finally
                  (deliver release true)
                  @writer)))))))))

(deftest an-unfinished-character-stays-with-its-console
  (let [first-bytes (java.io.ByteArrayOutputStream.)
        second-bytes (java.io.ByteArrayOutputStream.)]
    (run/with-console (text-stream first-bytes) (text-stream first-bytes)
      #(.write System/out (int 0xC3)))
    (run/with-console (text-stream second-bytes) (text-stream second-bytes)
      #(.print System/out "ok"))
    (is (= "\uFFFD" (.toString first-bytes "UTF-8")))
    (is (= "ok" (.toString second-bytes "UTF-8")))))

(deftest closing-a-forwarding-stream-prints-an-unfinished-character
  (let [bytes (java.io.ByteArrayOutputStream.)]
    (run/with-console (text-stream bytes) (text-stream bytes)
      #(doto ^java.io.PrintStream (run/forwarding-stream :err)
         (.write (int 0xC3))
         (.close)))
    (is (= "\uFFFD" (.toString bytes "UTF-8")))))

(deftest run-tests-leaves-replaced-process-streams-in-place
  (assert-console-after-run
   (fixtures/capture-console
    #(fixtures/after-run
      (fn []
        (fixtures/with-project "test-output"
          (fn []
            (let [out System/out
                  err System/err
                  bytes (java.io.ByteArrayOutputStream.)
                  stream (java.io.PrintStream. bytes true "UTF-8")]
              (try
                (System/setOut stream)
                (System/setErr stream)
                (let [result (run/run-tests '[mutacio.fixtures.target-test] 10000)]
                  (is (= :passed (:outcome result)))
                  (is (not (str/includes? (:output result) "test System.out: café")))
                  (is (not (str/includes? (:output result) "test System.err: café"))))
                (.println System/out "after replacement out")
                (.println System/err "after replacement err")
                (is (str/includes? (.toString bytes "UTF-8") "test System.out: café"))
                (is (str/includes? (.toString bytes "UTF-8") "test System.err: café"))
                (is (str/includes? (.toString bytes "UTF-8") "after replacement out"))
                (is (str/includes? (.toString bytes "UTF-8") "after replacement err"))
                (finally
                  (System/setOut out)
                  (System/setErr err)))))))))))

(deftest show-test-output-keeps-an-outer-capture-as-the-process-stream-destination
  (with-nested-project
    (fn []
      (reset! @(ns-resolve 'mutacio.fixtures.target-test 'settings) {:show? true})
      (let [{:keys [result]
             :as console}
            (fixtures/capture-console #(fixtures/after-run (fn [] (run/run-tests '[mutacio.fixtures.nested-test] 10000))))]
        (is (= :passed (:outcome result)) (:output result))
        (is (str/includes? (:output result) "test System.out: café"))
        (is (str/includes? (:output result) "test System.err: café"))
        (assert-console-after-run console)))))

(deftest load-outcome-tells-unviable-from-killed
  (fixtures/sample-ns 'mutacio.fixtures.load)
  (try
    (is (= :unviable (run/load-outcome #(run/load-text 'mutacio.fixtures.load "(foo")))
        "unreadable")
    (is (= :unviable (run/load-outcome #(run/load-text 'mutacio.fixtures.load
                                                       "(defn f [x] (case x true :a true :b))")))
        "uncompilable")
    (is (= :failed (run/load-outcome #(run/load-text 'mutacio.fixtures.load "(def x (/ 1 0))")))
        "throws while it loads")
    (is (nil? (run/load-outcome #(run/load-text 'mutacio.fixtures.load "(def y 1)"))))
    (finally (remove-ns 'mutacio.fixtures.load))))

(deftest reader-conditionals-load-as-clojure
  (fixtures/sample-ns 'mutacio.fixtures.sample)
  (try
    (run/load-text 'mutacio.fixtures.sample "(def platform #?(:clj :jvm :cljs :js))")
    (is (= :jvm @(ns-resolve 'mutacio.fixtures.sample 'platform)))
    (finally (remove-ns 'mutacio.fixtures.sample))))

(deftest failure-inside-thrown-assertion-still-kills
  (fixtures/sample-ns 'mutacio.fixtures.thrown)
  (try
    (run/load-text 'mutacio.fixtures.thrown (fixtures/project-file "thrown-assertion" "test/mutacio/fixtures/thrown.clj"))
    (is (= :passed (:outcome (run/run-tests ['mutacio.fixtures.thrown] 10000))))
    (run/load-text 'mutacio.fixtures.thrown "(def validate (fn [_] nil))")
    (is (= :failed (:outcome (run/run-tests ['mutacio.fixtures.thrown] 10000)))
        "thrown? assertion that fails is recorded before its catch can swallow it")
    (let [{:keys [killed-by]} (run/run-tests ['mutacio.fixtures.thrown] 10000)]
      (is (= 'mutacio.fixtures.thrown/rejects-zero killed-by)
          "the failing test, as a symbol")
      (is (= killed-by (edn/read-string (pr-str killed-by)))
          "it reads back from EDN"))
    (finally (remove-ns 'mutacio.fixtures.thrown))))

(deftest coverage-records-calls-made-on-worker-threads
  (fixtures/with-project "worker-thread-call"
    (fn []
      (let [{:keys [tests recorded]} (run/coverage 'mutacio.fixtures.target
                                                   ["positive?" "label" "unused"]
                                                   ['mutacio.fixtures.target-test]
                                                   10000)
            test-var #(ns-resolve 'mutacio.fixtures.target-test %)]
        (is (= #{"positive?" "label" "unused"} recorded))
        (is (= '#{mutacio.fixtures.target-test/labels mutacio.fixtures.target-test/on-thread} (get tests "label"))
            "call on a raw thread is recorded")
        (is (nil? (get tests "unused")))
        (is (= :up ((ns-resolve 'mutacio.fixtures.target 'label) 1))
            "vars are restored")
        (is (fn? (:test (meta (test-var 'labels))))
            "tests are restored")))))

(defmulti ^:private dispatcher identity)

(defn- plain [x] x)

(defn- counter ^long [^long n] (inc n))

(defn- partly-hinted
  ([^long n _] n)
  ([x] x))

(deftest wrappable-means-a-plain-function
  (is (true? (run/wrappable? #'plain)))
  (is (false? (run/wrappable? #'dispatcher))
      "multimethod")
  (is (false? (run/wrappable? #'counter))
      "primitive hint")
  (is (false? (run/wrappable? #'partly-hinted))
      "primitive hint on one parameter of one arity")
  (is (false? (run/wrappable? #'fixtures/target-source))
      "data"))

(defn- coverage-of []
  (run/coverage 'mutacio.fixtures.target ["positive?" "label" "unused"]
                ['mutacio.fixtures.target-test] 10000))

(deftest coverage-tells-fixture-calls-and-nested-tests
  (fixtures/with-project "fixture-calls"
    (fn []
      (let [{:keys [tests reached-outside hooked?]} (coverage-of)]
        (is (contains? reached-outside "positive?")
            "call from a fixture is reached outside a test")
        (is (contains? (get tests "label") 'mutacio.fixtures.target-test/all-labels)
            "call after a nested test returns is still the outer test's")
        (is (= '#{mutacio.fixtures.target-test/labels mutacio.fixtures.target-test/all-labels} (get tests "positive?"))
            "call inside a nested test also belongs to the test that called it")
        (is (false? hooked?))))))

(deftest own-test-ns-is-the-target-name-with-test
  (is (= 'app.core-test (run/own-test-ns 'app.core ['app.other-test 'app.core-test])))
  (is (= 'app.core-test (run/own-test-ns 'app.core ["app.core-test"]))
      "a name given as a string")
  (is (nil? (run/own-test-ns 'app.core ['app.other-test])))
  (is (nil? (run/own-test-ns 'app.core []))))

(defn- run-project
  "Load the namespaces `nss` of the test project `project` in order, run its mutants, call `check` with the run, and remove them.

  The tests run in the order of `test-nss`: every test, or for `width` only the tests that
  `width-tests` names. `release` names an atom of a test namespace that ends a wait of its
  tests, set after the run."
  [project {:keys [nss test-nss width-tests release]} check]
  (fixtures/with-namespaces project nss
    (fn []
      (try
        (check (binding [*out* (java.io.StringWriter.)]
                 (run/run-all {:target 'mutacio.fixtures.target
                               :file "target.clj"
                               :test-nss test-nss
                               :timeout-ms 200
                               :select? false
                               :covered {}
                               :plans (atom (if width-tests
                                              {"width" {:kind :subset
                                                        :tests (vec width-tests)}}
                                              {}))}
                              (:selected (forms/scope (fixtures/target-of project) {})))))
        (finally
          (when release
            (reset! @(resolve release) true)))))))

(deftest run-all-runs-the-own-tests-again-after-a-kill-by-a-nested-test
  (run-project "killed-by-nested-test"
               {:nss '[mutacio.fixtures.target mutacio.fixtures.helper-test
                       mutacio.fixtures.page-test mutacio.fixtures.target-test]
                :test-nss '[mutacio.fixtures.page-test mutacio.fixtures.target-test mutacio.fixtures.helper-test]}
               (fn [{:keys [results]}]
                 (is (seq results))
                 (is (every? #(= 'mutacio.fixtures.helper-test/checks-the-width (symbol (:killed-by %))) results)
                     "page-test calls the test that fails, so the run never reached target-test")
                 (is (not-any? :own-tests-passed? results)
                     "target-test kills each mutant too"))))

(deftest run-all-runs-the-selected-own-tests-again
  (run-project "killed-elsewhere"
               {:nss '[mutacio.fixtures.target mutacio.fixtures.page-test mutacio.fixtures.target-test]
                :test-nss '[mutacio.fixtures.page-test mutacio.fixtures.target-test]
                :width-tests '[mutacio.fixtures.page-test/page-is-80-wide mutacio.fixtures.target-test/has-a-width]}
               (fn [{:keys [results]}]
                 (is (= [["body" nil] ["80" true]]
                        (map (juxt :from :own-tests-passed?) (filter #(= "width" (:def %)) results)))
                     "has-a-width kills nil, not 81, and page-is-80-wide does not run again"))))

(deftest run-all-marks-no-far-kill-that-the-selected-own-tests-catch
  (run-project "killed-by-nested-test"
               {:nss '[mutacio.fixtures.target mutacio.fixtures.helper-test
                       mutacio.fixtures.page-test mutacio.fixtures.target-test]
                :test-nss '[mutacio.fixtures.page-test mutacio.fixtures.target-test mutacio.fixtures.helper-test]
                :width-tests '[mutacio.fixtures.page-test/page-checks-the-width mutacio.fixtures.target-test/is-80-wide]}
               (fn [{:keys [results]}]
                 (is (seq results))
                 (is (not-any? :own-tests-passed? results)))))

(deftest run-all-runs-the-own-tests-again-through-their-test-ns-hook
  (run-project "far-kill-test-ns-hook"
               {:nss '[mutacio.fixtures.target mutacio.fixtures.wide-test mutacio.fixtures.target-test]
                :test-nss '[mutacio.fixtures.wide-test mutacio.fixtures.target-test]}
               (fn [{:keys [results]}]
                 (is (seq results))
                 (is (every? #(= 'mutacio.fixtures.wide-test/is-80-wide (symbol (:killed-by %))) results))
                 (is (not-any? :own-tests-passed? results)
                     "the hook of target-test makes its test check the exact width"))))

(deftest run-all-skips-the-own-tests-while-the-first-run-is-stuck
  (run-project "far-kill-cleanup-hangs"
               {:nss '[mutacio.fixtures.target mutacio.fixtures.hanging-test mutacio.fixtures.target-test]
                :test-nss '[mutacio.fixtures.hanging-test mutacio.fixtures.target-test]
                :release 'mutacio.fixtures.hanging-test/release}
               (fn [{:keys [results stop-reason]}]
                 (is (= :stuck stop-reason))
                 (is (= [[:failed true nil]] (map (juxt :outcome :stuck? :own-tests-passed?) results)))
                 (is (false? @@(resolve 'mutacio.fixtures.target-test/ran))
                     "the own tests never ran while the cleanup of the first run still ran"))))

(deftest run-all-watches-every-test-namespace-while-the-own-tests-run-again
  (run-project "own-test-waits-on-other-namespace"
               {:nss '[mutacio.fixtures.target mutacio.fixtures.waiting-test mutacio.fixtures.target-test]
                :test-nss '[mutacio.fixtures.waiting-test mutacio.fixtures.target-test]
                :release 'mutacio.fixtures.waiting-test/release}
               (fn [{:keys [results stop-reason]}]
                 (is (= :stuck stop-reason)
                     "the worker that the own test started runs the code of waiting-test")
                 (is (= [[:failed true]] (map (juxt :outcome :stuck?) results))))))

(deftest test-plan-runs-every-test-when-selection-is-unsafe
  (fixtures/with-project "state-between-tests"
    (fn []
      (let [test-var #(symbol "mutacio.fixtures.target-test" (name %))
            context (fn [covered] {:test-nss ['mutacio.fixtures.target-test]
                                   :timeout-ms 10000
                                   :select? true
                                   :covered covered
                                   :plans (atom {})})
            covered {:tests {"label" #{(test-var 'labels)}
                             "unused" #{(test-var 'needs-state)}
                             "positive?" #{(test-var 'labels)}}
                     :recorded #{"label" "unused" "positive?" "never"}
                     :reached-outside #{"positive?"}}]
        (let [plan (run/test-plan (context covered) "label")]
          (is (= {:kind :subset
                  :tests [(test-var 'labels)]}
                 (select-keys plan [:kind :tests])))
          (is (< (:timeout-ms plan) 10000)
              "subset is timed by its own run"))
        (is (= 10000 (:timeout-ms (run/test-plan (assoc (context covered) :fixed-timeout? true) "label")))
            "given timeout is kept")
        (is (= {:kind :every} (run/test-plan (assoc (context covered) :select? false) "label"))
            "selection turned off runs every test")
        (is (= {:kind :every} (run/test-plan (context covered) "unused"))
            "selected tests that fail on their own run every test")
        (is (= {:kind :every} (run/test-plan (context covered) "positive?"))
            "definition reached outside a test runs every test")
        (is (= {:kind :uncovered} (run/test-plan (context covered) "never")))
        (is (= {:kind :every} (run/test-plan (context (assoc covered :test-count 1)) "label"))
            "definition every test calls runs every test, with no extra check")
        (is (= {:kind :every} (run/test-plan (context {:recorded #{}}) "label"))
            "definition not recorded runs every test")
        (is (= {:kind :every} (run/test-plan (context (assoc covered :hooked? true)) "label"))
            "test-ns-hook runs every test")))))

(def ^:private speed-test-nss
  '[mutacio.fixtures.a-slow-test mutacio.fixtures.b-fast-test
    mutacio.fixtures.c-fast-test mutacio.fixtures.target-test])

(def ^:private speed-test-ms
  '{mutacio.fixtures.a-slow-test/a-slow 8
    mutacio.fixtures.a-slow-test/z-fast 1
    mutacio.fixtures.b-fast-test/a-slow 2
    mutacio.fixtures.b-fast-test/z-fast 2
    mutacio.fixtures.c-fast-test/a-slow 2
    mutacio.fixtures.c-fast-test/z-fast 2
    mutacio.fixtures.target-test/a-slow 30
    mutacio.fixtures.target-test/z-fast 0})

(defn- with-speed-project
  "Call `f` with real coverage and fixed test times, so clock noise cannot change the expected order."
  [f]
  (fixtures/with-namespaces "fast-tests-first" (cons 'mutacio.fixtures.target speed-test-nss)
    (fn []
      (let [{:keys [covered]} (run/baseline 'mutacio.fixtures.target ["width"] speed-test-nss 10000)]
        (f {:target 'mutacio.fixtures.target
            :test-nss speed-test-nss
            :timeout-ms 10000
            :select? true
            :covered (assoc covered :test-ms speed-test-ms)
            :plans (atom {})})))))

(deftest fast-test-kills-a-mutant-before-a-slow-test-runs
  (with-speed-project
    (fn [context]
      (let [context (-> context
                        (update :test-nss #(vec (butlast %)))
                        (update-in [:covered :tests "width"]
                                   #(set (remove (fn [test] (= "mutacio.fixtures.target-test" (namespace test))) %))))
            ran @(resolve 'mutacio.fixtures.target/ran)
            _ (run/test-plan context "width")
            _ (reset! ran [])
            mutant (first (:selected (forms/scope (fixtures/target-of "fast-tests-first") {:defs ["width"]})))
            {:keys [results]} (run/run-all context [mutant])]
        (is (= [:failed] (map :outcome results)))
        (is (= 'mutacio.fixtures.b-fast-test/a-slow (:killed-by (first results))))
        (is (= '[:b-fast-fixture mutacio.fixtures.b-fast-test/a-slow] @ran)
            "both namespaces kill the mutant; only the faster one runs")))))

(deftest selected-tests-run-by-namespace-total-then-test-time-with-name-ties
  (with-speed-project
    (fn [context]
      (let [expected '[mutacio.fixtures.b-fast-test/a-slow mutacio.fixtures.b-fast-test/z-fast
                       mutacio.fixtures.c-fast-test/a-slow mutacio.fixtures.c-fast-test/z-fast
                       mutacio.fixtures.a-slow-test/z-fast mutacio.fixtures.a-slow-test/a-slow
                       mutacio.fixtures.target-test/z-fast mutacio.fixtures.target-test/a-slow]
            ran @(resolve 'mutacio.fixtures.target/ran)
            calls (atom [])
            run-tests run/run-tests]
        (with-redefs [run/run-tests (fn [& args]
                                      (when (= 4 (count args))
                                        (swap! calls conj (nth args 2)))
                                      (apply run-tests args))]
          (doseq [tests [expected (reverse expected)]]
            (reset! ran [])
            (let [plan (run/test-plan (-> context
                                          (assoc :plans (atom {}))
                                          (assoc-in [:covered :tests "width"] (set tests))) "width")]
              (is (= :subset (:kind plan)))
              (is (= expected (:tests plan)))
              (is (= expected (filter symbol? @ran)))
              (is (= [:b-fast-fixture :c-fast-fixture :a-slow-fixture :target-fixture]
                     (filter keyword? @ran))))))
        (is (= [expected expected] @calls)
            "the check without a mutation receives the same order")))))

(deftest test-with-no-baseline-time-runs-last-in-its-namespace
  (with-speed-project
    (fn [context]
      (let [plan (run/test-plan (update-in context [:covered :test-ms]
                                           dissoc 'mutacio.fixtures.b-fast-test/a-slow) "width")
            tests (:tests plan)]
        (is (= '[mutacio.fixtures.b-fast-test/z-fast mutacio.fixtures.b-fast-test/a-slow]
               (filter #(= "mutacio.fixtures.b-fast-test" (namespace %)) tests)))))))

;; Every test runs through clojure.test/run-tests, as without time order, so namespaces with
;; fixtures and no tests, and the counters of each namespace, stay as they were.
(deftest every-test-runs-each-namespace-as-before
  (with-speed-project
    (fn [context]
      (let [mutant (first (:selected (forms/scope (fixtures/target-of "fast-tests-first") {:defs ["width"]})))
            run-tests run/run-tests
            calls (atom [])]
        (with-redefs [run/run-tests (fn [& args]
                                      (when (= 4 (count args))
                                        (swap! calls conj (nth args 2)))
                                      (apply run-tests args))]
          (run/run-all (assoc context :select? false) [mutant]))
        (is (seq @calls))
        (is (= [nil] @calls))))))

(def ran-namespaces
  "The namespaces whose test ran, in order, for the test of more than eight namespaces."
  (atom []))

(deftest run-tests-keeps-the-order-of-more-than-eight-namespaces
  (let [names (mapv #(symbol (str "mutacio.fixtures.order-" % "-test")) (range 12))]
    (reset! ran-namespaces [])
    (try
      (doseq [ns-name names]
        (binding [*ns* (create-ns ns-name)]
          (refer-clojure)
          (eval `(clojure.test/deftest ~'a-test (swap! ran-namespaces conj '~ns-name)))))
      (let [order (vec (reverse names))]
        (is (= :passed (:outcome (run/run-tests names 10000 (mapv #(symbol (str %) "a-test") order)))))
        (is (= order @ran-namespaces)))
      (finally
        (run! remove-ns names)))))

(deftest selected-timeout-uses-the-sum-of-larger-baseline-times
  (fixtures/with-project "state-between-tests"
    (fn []
      (reset! @(ns-resolve 'mutacio.fixtures.target-test 'state) 1)
      (let [context {:test-nss ['mutacio.fixtures.target-test]
                     :timeout-ms 100000
                     :select? true
                     :covered {:tests {"label" '#{mutacio.fixtures.target-test/labels
                                                  mutacio.fixtures.target-test/needs-state}}
                               :recorded #{"label"}
                               :test-count 3
                               :test-ms {'mutacio.fixtures.target-test/labels 20000
                                         'mutacio.fixtures.target-test/needs-state 30000
                                         'mutacio.fixtures.target-test/unselected 900000}}
                     :plans (atom {})}
            plan (run/test-plan context "label")]
        (is (= 32000 (:timeout-ms plan)))
        (is (= 77000 (:timeout-ms (run/checked-test-plan (run/next-test-plan context "label" plan)))))
        (is (= 100000 (:timeout-ms (run/test-plan (assoc context :fixed-timeout? true :plans (atom {})) "label"))))))))

(defn- retry-context [options]
  (merge {:target 'mutacio.fixtures.target
          :file "target.clj"
          :test-nss ['mutacio.fixtures.target-test]
          :timeout-ms 1000
          :covered {}
          :plans (atom {})}
         options))

(defn- retry-mutant [swap]
  (->> (forms/scope (fixtures/target-of "retry-timeout") {})
       :selected
       (filter #(= swap (:swap %)))
       first))

(defn- run-slow-once [settings options]
  (reset! @(ns-resolve 'mutacio.fixtures.target-test 'settings) settings)
  (first (:results (run/run-batch (retry-context options) [(retry-mutant :body)]))))

(deftest default-timeout-retries-a-slow-kill
  (fixtures/with-project "retry-timeout"
    (fn []
      (let [result (run-slow-once {:slow-runs #{1}
                                   :check? true}
                                  {})]
        (is (= :failed (:outcome result)))
        (is (= 'mutacio.fixtures.target-test/checks-width (:killed-by result)))
        (is (true? (:retried? result)))
        (is (= 3000 (:timeout-ms result)))
        (is (= 2 @@(ns-resolve 'mutacio.fixtures.target-test 'runs)))))))

(deftest default-timeout-retry-runs-with-three-times-the-limit
  (fixtures/with-project "retry-timeout"
    (fn []
      (let [result (run-slow-once {:slow-runs #{1}
                                   :delay-ms 1800
                                   :check? true}
                                  {})]
        (is (= :failed (:outcome result))
            "the second run takes 1.8 s, past the first limit of 1 s, and ends its tests within 3 s")
        (is (= 3000 (:timeout-ms result)))))))

(deftest default-timeout-retries-a-slow-survivor-with-its-selected-tests
  (fixtures/with-project "retry-timeout"
    (fn []
      (intern 'mutacio.fixtures.target-test (with-meta 'unrelated {:test #(is true)}) (fn []))
      (let [tests '[mutacio.fixtures.target-test/checks-width]
            context (retry-context {:select? true
                                    :covered {:tests {"width" (set tests)}
                                              :recorded #{"width"}
                                              :test-count 2
                                              :test-ms {'mutacio.fixtures.target-test/checks-width 1
                                                        'mutacio.fixtures.target-test/unrelated 1}}})
            plan (with-redefs [run/default-timeout-ms (constantly 200)]
                   (run/test-plan context "width"))
            calls (atom [])
            run-tests run/run-tests]
        (is (= [tests] (mapv :tests (:stages plan))))
        (is (= 1 (:checked-count plan)))
        (reset! @(ns-resolve 'mutacio.fixtures.target-test 'runs) 0)
        (reset! @(ns-resolve 'mutacio.fixtures.target-test 'settings) {:slow-runs #{1}})
        (let [result (with-redefs [run/run-tests (fn [& args]
                                                   (when (= 4 (count args))
                                                     (swap! calls conj [(nth args 2) (second args)]))
                                                   (apply run-tests args))]
                       (first (:results (run/run-batch context [(retry-mutant :body)]))))]
          (is (= :passed (:outcome result)))
          (is (true? (:retried? result)))
          (is (nil? (:killed-by result)))
          (is (= 600 (:timeout-ms result)))
          (is (= [[tests 200] [tests 600]] @calls))
          (is (= 2 @@(ns-resolve 'mutacio.fixtures.target-test 'runs))))))))

(deftest default-timeout-retry-keeps-no-coverage-for-a-pass
  (fixtures/with-project "retry-timeout"
    (fn []
      (let [result (run-slow-once {:slow-runs #{1}} {:covered {:recorded #{"width"}}})]
        (is (= :no-coverage (:outcome result)))
        (is (true? (:retried? result)))))))

(deftest default-timeout-retries-only-once-when-tests-still-take-too-long
  (fixtures/with-project "retry-timeout"
    (fn []
      (let [result (run-slow-once {:always-slow? true} {})]
        (is (= :timeout (:outcome result)))
        (is (true? (:retried? result)))
        (is (= 3000 (:timeout-ms result)))
        (is (false? (:stuck? result)))
        (is (= 2 @@(ns-resolve 'mutacio.fixtures.target-test 'runs)))))))

(deftest explicit-timeout-gets-no-retry
  (fixtures/with-project "retry-timeout"
    (fn []
      (let [result (run-slow-once {:slow-runs #{1}} {:fixed-timeout? true})]
        (is (= :timeout (:outcome result)))
        (is (= 1000 (:timeout-ms result)))
        (is (nil? (:retried? result)))
        (is (= 1 @@(ns-resolve 'mutacio.fixtures.target-test 'runs)))))))

(deftest retry-checks-for-a-far-kill-with-the-longer-limit
  (fixtures/with-namespaces "retry-timeout"
    '[mutacio.fixtures.target mutacio.fixtures.target-test mutacio.fixtures.page-test]
    (fn []
      (reset! @(ns-resolve 'mutacio.fixtures.target-test 'settings) {:delay-ms 1400})
      (let [result (first (:results (run/run-batch
                                     (retry-context {:test-nss '[mutacio.fixtures.page-test mutacio.fixtures.target-test]})
                                     [(retry-mutant :number)])))]
        (is (= :failed (:outcome result)))
        (is (= 'mutacio.fixtures.page-test/checks-page-width (:killed-by result)))
        (is (true? (:retried? result)))
        (is (true? (:own-tests-passed? result)))
        (is (= 1 @@(ns-resolve 'mutacio.fixtures.target-test 'runs)))))))

(deftest coverage-notices-a-test-ns-hook
  (fixtures/with-project "test-ns-hook"
    (fn []
      (fixtures/sample-ns 'mutacio.fixtures.plain-test)
      (try
        (is (true? (:hooked? (run/coverage 'mutacio.fixtures.target ["label"]
                                           ['mutacio.fixtures.plain-test
                                            'mutacio.fixtures.target-test]
                                           10000)))
            "one hooked namespace among several is enough")
        (finally (remove-ns 'mutacio.fixtures.plain-test))))))

(deftest test-plan-notices-tests-that-loop-without-a-mutation
  (fixtures/with-project "loop-without-mutation"
    (fn []
      (let [release @(ns-resolve 'mutacio.fixtures.target-test 'release)
            spins 'mutacio.fixtures.target-test/spins]
        (try
          (is (= {:kind :stuck}
                 (run/test-plan {:test-nss ['mutacio.fixtures.target-test]
                                 :timeout-ms 200
                                 :select? true
                                 :covered {:tests {"label" #{spins}}
                                           :recorded #{"label"}}
                                 :plans (atom {})}
                                "label")))
          (finally (reset! release true)))))))

(deftest run-tests-names-innermost-failing-test
  (fixtures/with-project "nested-tests"
    (fn []
      (is (= "mutacio.fixtures.target-test/inner"
             (-> (run/run-tests ['mutacio.fixtures.target-test]
                                5000
                                ['mutacio.fixtures.target-test/outer])
                 :killed-by
                 symbol
                 str))
          "failure inside nested test names that test"))))

(deftest run-all-stops-at-mutant-whose-tests-keep-running
  (fixtures/with-project "loop-until-done"
    (fn []
      (let [release @(ns-resolve 'mutacio.fixtures.target-test 'release)
            source (fixtures/target-of "loop-until-done")]
        (try
          (let [{:keys [stopped unreached stop-reason results]}
                (binding [*out* (java.io.StringWriter.)]
                  (run/run-all {:target 'mutacio.fixtures.target
                                :file "target.clj"
                                :test-nss ['mutacio.fixtures.target-test]
                                :timeout-ms 200
                                :select? false
                                :covered {}
                                :plans (atom {})}
                               (:selected (forms/scope source {}))))]
            (is (str/starts-with? stopped "the tests of the mutant at 2:16 body still run after the timeout")
                "message names position and operator")
            (is (= :stuck stop-reason))
            (is (= [[:timeout true nil]] (map (juxt :outcome :stuck? :retried?) results)))
            (is (= ["true"] (map :from unreached))
                "later mutant at same position left unreached"))
          (finally (reset! release true)))))))

(deftest run-all-keeps-spec-instrumentation-of-a-mutated-function
  (fixtures/with-project "instrumented-function"
    (fn []
      (try
        (let [{:keys [results]}
              (binding [*out* (java.io.StringWriter.)]
                (run/run-all {:target 'mutacio.fixtures.target
                              :file "target.clj"
                              :test-nss ['mutacio.fixtures.target-test]
                              :timeout-ms 10000
                              :select? false
                              :covered {}
                              :plans (atom {})}
                             (:selected (forms/scope (fixtures/target-of "instrumented-function") {}))))
              f @(ns-resolve 'mutacio.fixtures.target 'f)]
          (is (= [["body" :passed] ["inc" :passed]] (map (juxt :from :outcome) results))
              "the spec check rejects :bad with every mutant, so no mutant is caught")
          (is (thrown? clojure.lang.ExceptionInfo (f :bad))
              "the original is instrumented after the run")
          (is (= 2 (f 1))
              "and it is the original"))
        (finally (stest/unstrument 'mutacio.fixtures.target/f))))))

(deftest run-all-leaves-a-function-that-is-not-instrumented-alone
  (fixtures/with-project "fdef-not-instrumented"
    (fn []
      (let [{:keys [results]}
            (binding [*out* (java.io.StringWriter.)]
              (run/run-all {:target 'mutacio.fixtures.target
                            :file "target.clj"
                            :test-nss ['mutacio.fixtures.target-test]
                            :timeout-ms 10000
                            :select? false
                            :covered {}
                            :plans (atom {})}
                           (:selected (forms/scope (fixtures/target-of "fdef-not-instrumented") {}))))
            f @(ns-resolve 'mutacio.fixtures.target 'f)]
        (is (every? #(= :failed (:outcome %)) results)
            "a defmethod, whose name is no var, runs too")
        (is (thrown? ClassCastException (f :bad))
            "f has an fdef, but nobody instrumented it, so the run does not either")))))

(defn- run-all-quietly [project]
  (binding [*out* (java.io.StringWriter.)]
    (run/run-all {:target 'mutacio.fixtures.target
                  :file "target.clj"
                  :test-nss ['mutacio.fixtures.target-test]
                  :timeout-ms 10000
                  :select? false
                  :covered {}
                  :plans (atom {})}
                 (:selected (forms/scope (fixtures/target-of project) {})))))

(deftest run-all-instruments-again-with-the-options-the-tests-gave
  (fixtures/with-project "instrumented-with-options"
    (fn []
      (try
        (run/with-instrument-recording
          #(run/load-text 'mutacio.fixtures.target-test (fixtures/tests-of "instrumented-with-options")))
        (let [{:keys [results]} (run/with-instrument-recording #(run-all-quietly "instrumented-with-options"))
              f @(ns-resolve 'mutacio.fixtures.target 'f)]
          (is (= [["f" "body" :failed] ["f" "inc" :failed] ["g" "when" :failed] ["g" "false" :failed] ["g" "inc" :passed]]
                 (map (juxt :def :from :outcome) results))
              "g holds nil, and is not instrumented, so it stays nil after its inc mutant")
          (is (= 0 (f -1))
              "the options recorded while the tests loaded hold in a later recording")
          (is (nil? @(ns-resolve 'mutacio.fixtures.target 'g))))
        (finally (stest/unstrument 'mutacio.fixtures.target/f))))))

(deftest run-all-instruments-again-with-the-options-a-fixture-gave
  (fixtures/with-project "instrumented-in-fixture"
    (fn []
      (try
        (let [{:keys [results]} (run/with-instrument-recording #(run-all-quietly "instrumented-in-fixture"))
              f @(ns-resolve 'mutacio.fixtures.target 'f)]
          (is (= [["f" "body" :failed] ["f" "inc" :failed]] (map (juxt :def :from :outcome) results)))
          (is (= 0 (f -1))
              "the fixture's override holds after the run"))
        (finally (stest/unstrument 'mutacio.fixtures.target/f))))))

(deftest with-instrument-recording-records-what-each-call-instrumented
  (fixtures/sample-ns 'mutacio.fixtures.spec)
  (try
    (run/load-text 'mutacio.fixtures.spec (str "(require '[clojure.spec.alpha :as s])\n"
                                               "(defn a [x] x)\n"
                                               "(defn b [x] x)\n"
                                               "(s/fdef b :args (s/cat :x int?))\n"))
    (let [a (ns-resolve 'mutacio.fixtures.spec 'a)
          b (ns-resolve 'mutacio.fixtures.spec 'b)
          any-int (s/fspec :args (s/cat :x int?))
          instrument stest/instrument
          recorded #(run/recorded-instrument-options %)]
      (is (= 7 (run/with-instrument-recording (constantly 7)))
          "it returns what f returns")
      (run/with-instrument-recording #(stest/instrument 'mutacio.fixtures.spec/a {:spec {'mutacio.fixtures.spec/a any-int}}))
      (is (= {'mutacio.fixtures.spec/a any-int} (:spec (recorded a)))
          "a has no fdef, but its override instruments it")
      (run/with-instrument-recording #(stest/instrument))
      (is (= {'mutacio.fixtures.spec/a any-int} (:spec (recorded a)))
          "a call with no arguments instruments only the vars with an fdef, so a keeps its options")
      (is (nil? (recorded b))
          "b gets no options")
      (binding [*ns* (the-ns 'mutacio.fixtures.spec)]
        (run/with-instrument-recording #(stest/instrument 'b {:spec {'b any-int}
                                                              :replace {'b identity}})))
      (is (= {:spec {'mutacio.fixtures.spec/b any-int}
              :replace {'mutacio.fixtures.spec/b identity}}
             (recorded b))
          "a short symbol in the options gets its full name, so a replay by the full name matches it")
      (is (identical? instrument stest/instrument)
          "spec's own instrument is back"))
    (finally
      (stest/unstrument '[mutacio.fixtures.spec/a mutacio.fixtures.spec/b])
      (remove-ns 'mutacio.fixtures.spec))))

(deftest var-options-keeps-the-entries-of-the-symbol-given
  (let [v #'clojure.core/inc
        opts {:spec {'inc :s
                     'clojure.core/inc :full}
              :replace {'inc :r}
              :stub #{'inc}
              :gen {'inc :g}}]
    (is (= {:spec {'clojure.core/inc :s}
            :replace {'clojure.core/inc :r}
            :stub #{'clojure.core/inc}
            :gen {'inc :g}}
           (run/var-options opts 'inc v))
        "a short symbol: its entries get the full name, and :gen keys are specs, not vars")
    (is (= {:spec {'clojure.core/inc :full}
            :gen {'inc :g}}
           (run/var-options opts 'clojure.core/inc v))
        "spec ignores the entries of the short symbol when it gets the full one")
    (is (= {:replace {'clojure.core/inc nil}} (run/var-options {:replace {'inc nil}} 'inc v))
        "an entry whose value is nil still counts")
    (is (= {} (run/var-options {} 'inc v)))))

(deftest recorded-options-go-stale-when-the-var-is-instrumented-again
  (fixtures/sample-ns 'mutacio.fixtures.spec)
  (try
    (run/load-text 'mutacio.fixtures.spec (str "(require '[clojure.spec.alpha :as s])\n"
                                               "(defn b [x] x)\n"
                                               "(s/fdef b :args (s/cat :x int?))\n"))
    (let [b (ns-resolve 'mutacio.fixtures.spec 'b)]
      (run/with-instrument-recording #(stest/instrument 'mutacio.fixtures.spec/b {:replace {'mutacio.fixtures.spec/b inc}}))
      (is (= {:replace {'mutacio.fixtures.spec/b inc}} (run/recorded-instrument-options b)))
      (stest/unstrument 'mutacio.fixtures.spec/b)
      (stest/instrument 'mutacio.fixtures.spec/b)
      (is (nil? (run/recorded-instrument-options b))
          "instrumented again outside a recording, so the old options no longer describe it"))
    (finally
      (stest/unstrument 'mutacio.fixtures.spec/b)
      (remove-ns 'mutacio.fixtures.spec))))

(deftest of-namespace-matches-functions-and-types-of-that-namespace-only
  (fixtures/sample-ns 'mutacio.fixtures.target.inner)
  (try
    (run/load-text 'mutacio.fixtures.target.inner
                   (fixtures/project-file "namespace-classes" "src/mutacio/fixtures/target/inner.clj"))
    (fixtures/with-project "namespace-classes"
      (fn []
        (let [code (run/namespace-code 'mutacio.fixtures.target)
              of-target? #(run/of-namespace? % code)]
          (is (of-target? "mutacio.fixtures.target$f"))
          (is (of-target? "mutacio.fixtures.target$f$fn__12"))
          (is (of-target? "mutacio.fixtures.target.Runner")
              "a deftype")
          (is (of-target? "mutacio.fixtures.target.Point")
              "a defrecord")
          (is (of-target? "mutacio.fixtures.target.Runner$fn__12")
              "a function in a type's method")
          (is (of-target? "mutacio.fixtures.target.Worker$Impl")
              "a type with a $ in its name")
          (is (not (of-target? "mutacio.fixtures.target.Point2"))
              "a class whose name only starts like a type's")
          (is (not (of-target? "mutacio.fixtures.target.inner$f"))
              "a function of a child namespace")
          (is (not (of-target? "mutacio.fixtures.target.inner.Helper"))
              "a type of a child namespace, imported")
          (is (not (of-target? "mutacio.fixtures.target.Other"))
              "a class the namespace does not define")
          (is (not (of-target? "mutacio.fixtures.target_test$f"))
              "a namespace whose name only starts the same")
          (is (not (of-target? "other.target$f"))))))
    (finally (remove-ns 'mutacio.fixtures.target.inner))))

(deftest run-all-stops-at-mutant-whose-future-keeps-running
  (fixtures/with-project "future-until-done"
    (fn []
      (let [release @(ns-resolve 'mutacio.fixtures.target-test 'release)]
        (try
          (let [{:keys [results stop-reason]}
                (binding [*out* (java.io.StringWriter.)]
                  (run/run-all {:target 'mutacio.fixtures.target
                                :file "target.clj"
                                :test-nss ['mutacio.fixtures.target-test]
                                :timeout-ms 200
                                :select? false
                                :covered {}
                                :plans (atom {})}
                               (:selected (forms/scope (fixtures/target-of "future-until-done") {}))))]
            (is (= :stuck stop-reason)
                "the interrupt ends the deref in the test thread, but the future still runs")
            (is (= [[:timeout true]] (map (juxt :outcome :stuck?) results))))
          (finally (reset! release true)))))))

(deftest test-plan-notices-a-thread-the-target-started
  (fixtures/with-project "target-starts-thread"
    (fn []
      (let [release @(ns-resolve 'mutacio.fixtures.target 'release)
            spins 'mutacio.fixtures.target-test/spins]
        (try
          (is (= {:kind :stuck}
                 (run/test-plan {:target 'mutacio.fixtures.target
                                 :test-nss ['mutacio.fixtures.target-test]
                                 :timeout-ms 200
                                 :select? true
                                 :covered {:tests {"spin" #{spins}}
                                           :recorded #{"spin"}}
                                 :plans (atom {})}
                                "spin"))
              "the looping thread runs only code of the target")
          (finally (reset! release true)))))))

(deftest test-plan-notices-a-looping-deftype
  (fixtures/with-project "looping-type"
    (fn []
      (let [release @(ns-resolve 'mutacio.fixtures.target 'release)
            spins 'mutacio.fixtures.target-test/spins]
        (try
          (is (= {:kind :stuck}
                 (run/test-plan {:target 'mutacio.fixtures.target
                                 :test-nss ['mutacio.fixtures.target-test]
                                 :timeout-ms 200
                                 :select? true
                                 :covered {:tests {"spin" #{spins}}
                                           :recorded #{"spin"}}
                                 :plans (atom {})}
                                "spin"))
              "the looping thread runs only the method of a type")
          (finally (reset! release true)))))))

(deftest test-plan-notices-a-task-that-starts-looping-during-the-grace
  (fixtures/with-project "scheduled-task"
    (fn []
      (let [release @(ns-resolve 'mutacio.fixtures.target-test 'release)
            ^java.util.concurrent.ExecutorService pool @(ns-resolve 'mutacio.fixtures.target-test 'pool)
            spins 'mutacio.fixtures.target-test/spins]
        (try
          (is (= {:kind :stuck}
                 (run/test-plan {:target 'mutacio.fixtures.target
                                 :test-nss ['mutacio.fixtures.target-test]
                                 :timeout-ms 100
                                 :select? true
                                 :covered {:tests {"label" #{spins}}
                                           :recorded #{"label"}}
                                 :plans (atom {})}
                                "label"))
              "the task starts after the test thread ends, and before the grace ends")
          (finally (reset! release true)
                   (.shutdown pool)))))))

(deftest test-plan-ignores-a-future-that-ends-during-the-grace
  (fixtures/with-project "future-ends-in-grace"
    (fn []
      (is (= {:kind :every}
             (run/test-plan {:target 'mutacio.fixtures.target
                             :test-nss ['mutacio.fixtures.target-test]
                             :timeout-ms 100
                             :select? true
                             :covered {:tests {"label" #{'mutacio.fixtures.target-test/waits}}
                                       :recorded #{"label"}}
                             :plans (atom {})}
                            "label"))
          "the future's pool thread stays alive, but no longer runs the tests' code"))))

(deftest test-plan-notices-a-type-the-tests-define
  (fixtures/with-project "type-defined-by-test"
    (fn []
      (let [release @(ns-resolve 'mutacio.fixtures.target-test 'release)]
        (try
          (is (= {:kind :stuck}
                 (run/test-plan {:target 'mutacio.fixtures.target
                                 :test-nss ['mutacio.fixtures.target-test]
                                 :timeout-ms 200
                                 :select? true
                                 :covered {:tests {"label" #{'mutacio.fixtures.target-test/spins}}
                                           :recorded #{"label"}}
                                 :plans (atom {})}
                                "label"))
              "the looping thread runs only the method of a type the test defined")
          (finally (reset! release true)))))))

(deftest test-plan-ignores-an-idle-pool-thread-that-a-factory-wraps
  (fixtures/with-project "wrapped-pool"
    (fn []
      (let [^java.util.concurrent.ExecutorService pool @(ns-resolve 'mutacio.fixtures.target-test 'pool)]
        (try
          (is (= {:kind :every}
                 (run/test-plan {:target 'mutacio.fixtures.target
                                 :test-nss ['mutacio.fixtures.target-test]
                                 :timeout-ms 200
                                 :select? true
                                 :covered {:tests {"label" #{'mutacio.fixtures.target-test/waits}}
                                           :recorded #{"label"}}
                                 :plans (atom {})}
                                "label"))
              "the factory's function stays below the task loop while the thread waits for a task")
          (finally (.shutdown pool)))))))

(deftest test-plan-notices-a-thread-that-waits-on-a-pool
  (fixtures/with-project "waits-on-pool"
    (fn []
      (let [^java.util.concurrent.ExecutorService pool @(ns-resolve 'mutacio.fixtures.target-test 'pool)]
        (try
          (is (= {:kind :stuck}
                 (run/test-plan {:target 'mutacio.fixtures.target
                                 :test-nss ['mutacio.fixtures.target-test]
                                 :timeout-ms 200
                                 :select? true
                                 :covered {:tests {"label" #{'mutacio.fixtures.target-test/waits}}
                                           :recorded #{"label"}}
                                 :plans (atom {})}
                                "label"))
              "a pool's method above the test's code is no task loop")
          (finally (.shutdown pool)))))))

(deftest test-plan-ignores-threads-that-ran-before-or-stopped-running-the-code
  (fixtures/with-project "thread-before-tests"
    (fn []
      (let [release @(ns-resolve 'mutacio.fixtures.target-test 'release)
            started @(ns-resolve 'mutacio.fixtures.target-test 'started)
            spin @(ns-resolve 'mutacio.fixtures.target-test 'spin)
            waits 'mutacio.fixtures.target-test/waits
            spinner (future (spin))]
        (deref started 5000 nil)
        (try
          (is (= {:kind :every}
                 (run/test-plan {:target 'mutacio.fixtures.target
                                 :test-nss ['mutacio.fixtures.target-test]
                                 :timeout-ms 200
                                 :select? true
                                 :covered {:tests {"label" #{waits}}
                                           :recorded #{"label"}}
                                 :plans (atom {})}
                                "label"))
              "a thread that looped before the tests, and the idle thread of a finished future, are no stuck run")
          (finally (reset! release true)
                   (deref spinner 5000 nil)))))))

(deftest run-all-stops-at-definition-whose-tests-loop-without-mutation
  (fixtures/with-project "loop-without-mutation"
    (fn []
      (let [release @(ns-resolve 'mutacio.fixtures.target-test 'release)
            spins 'mutacio.fixtures.target-test/spins]
        (try
          (let [{:keys [stop-reason results unreached]}
                (binding [*out* (java.io.StringWriter.)]
                  (run/run-all {:target 'mutacio.fixtures.target
                                :file "target.clj"
                                :test-nss ['mutacio.fixtures.target-test]
                                :timeout-ms 200
                                :select? true
                                :covered {:tests {"label" #{spins}}
                                          :recorded #{"label"}
                                          :test-count 2}
                                :plans (atom {})}
                               (filter #(= "label" (:def %)) (:selected (forms/scope fixtures/target-source {})))))]
            (is (= :plan-stuck stop-reason))
            (is (empty? results))
            (is (= 2 (count unreached))))
          (finally (reset! release true)))))))

(deftest run-all-runs-one-batch-for-each-definition-and-stops-where-a-batch-stops
  (let [batches (atom [])
        mutants (mapv #(hash-map :def %1 :id %2) ["a" "a" "b" "c" "c"] [1 2 3 4 5])]
    (with-redefs [run/run-batch (fn [_ batch]
                                  (swap! batches conj (mapv :id batch))
                                  (if (= "b" (:def (first batch)))
                                    {:results []
                                     :unreached batch
                                     :stop-reason :plan-stuck
                                     :stopped "stuck"}
                                    {:results (mapv #(assoc % :outcome :failed) batch)}))]
      (let [{:keys [results unreached stop-reason stopped]} (run/run-all {} mutants)]
        (is (= [[1 2] [3]] @batches)
            "c does not run after b stops")
        (is (= [1 2] (map :id results)))
        (is (= [3 4 5] (map :id unreached))
            "the rest of b and every later batch")
        (is (= [:plan-stuck "stuck"] [stop-reason stopped])))
      (reset! batches [])
      (is (= [1 2 4 5] (map :id (:results (run/run-all {} (remove #(= "b" (:def %)) mutants)))))
          "with no stop, every batch runs")
      (is (= [[1 2]] (do (reset! batches []) (run/run-all {} (take 2 mutants)) @batches))))))

(deftest run-tests-fails-on-a-test-that-is-not-loaded
  (fixtures/with-project "labels"
    (fn []
      (is (= :failed (:outcome (run/run-tests ['mutacio.fixtures.target-test] 10000
                                              ['mutacio.fixtures.target-test/labels
                                               'mutacio.fixtures.target-test/removed])))
          "a name that a mutant may have removed fails the run in its thread, and throws nothing"))))

(deftest run-tests-times-a-test-that-calls-itself-from-its-outermost-call
  (fixtures/sample-ns 'mutacio.fixtures.again)
  (try
    (run/load-text 'mutacio.fixtures.again
                   (str "(require '[clojure.test :refer [deftest is]])\n"
                        "(def calls (atom 0))\n"
                        "(deftest again\n"
                        "  (when (= 1 (swap! calls inc))\n"
                        "    (again))\n"
                        "  (Thread/sleep 200)\n"
                        "  (is true))\n"))
    (let [result (run/run-tests ['mutacio.fixtures.again] 2000)
          ms (get-in result [:test-ms 'mutacio.fixtures.again/again])]
      (is (= 1 (:test-count result)))
      (is (<= 400 ms)
          "the outer call, with the inner call and its own sleep, 200 ms each")
      (is (< ms 550)
          "counted once: the inner call again would make it about 600 ms"))
    (finally (remove-ns 'mutacio.fixtures.again))))

(deftest plans-and-results-are-plain-data
  (fixtures/with-project "labels"
    (fn []
      (let [context {:target 'mutacio.fixtures.target
                     :test-nss ['mutacio.fixtures.target-test]
                     :timeout-ms 10000
                     :select? true
                     :covered {:tests {"label" #{'mutacio.fixtures.target-test/labels}}
                               :recorded #{"label"}
                               :test-count 2}
                     :plans (atom {})}
            plan (run/test-plan context "label")]
        (is (= :subset (:kind plan)))
        (is (= plan (edn/read-string (pr-str plan)))
            "a plan reads back from EDN as it was")))))

(deftest recorded-plans-name-tests-coverage-saw-call-each-definition
  (let [covered {:tests {"a" #{'clojure.core/inc}
                         "b" #{}
                         "c" #{'clojure.core/inc}
                         "e" #{'clojure.core/inc}}
                 :recorded #{"a" "b" "e" "f"}
                 :reached-outside #{"e" "f"}
                 :test-count 2}]
    (is (= {"a" {:kind :subset
                 :tests ['clojure.core/inc]}}
           (run/recorded-plans covered ["a" "b"] true))
        "no call gives no test list")
    (is (= {"c" {:kind :every}
            "d" {:kind :every}}
           (run/recorded-plans covered ["c" "d"] true))
        "definition pass could not record runs every test")
    (is (= {"e" {:kind :every}
            "f" {:kind :every}}
           (run/recorded-plans covered ["e" "f"] true))
        "call outside test runs every test, also with no test calling it")
    (is (= {:kind :every} (get (run/recorded-plans covered ["a"] false) "a"))
        "selection off")
    (is (= {:kind :every} (get (run/recorded-plans (assoc covered :hooked? true) ["a"] true) "a"))
        "test-ns-hook")
    (is (= {:kind :every} (get (run/recorded-plans (assoc covered :test-count 1) ["a"] true) "a"))
        "every test calls it"))
  (is (= {} (run/recorded-plans nil ["a"] true))
      "no baseline, no test lists"))

(defn- guard-on
  "Return a guard on `root` whose reference is the snapshot of now."
  [root]
  (let [snapshot (guard/snapshot root #{})]
    (guard/start root #{} snapshot snapshot false)))

(def ^:private arming-source
  "A target whose `step` cannot load again once its tests armed it, so its restore fails."
  (fixtures/target-of "failing-restore"))

(defn- run-guarded
  "Run `mutants` with a guard on `root`, by default the two of `step`: one fails at load, and one fails its restore.

  The other `options` merge into the context of the run."
  [root {:keys [mutants]
         :as options}]
  (binding [*out* (java.io.StringWriter.)]
    (run/run-all (merge {:target 'mutacio.fixtures.target
                         :file "target.clj"
                         :test-nss ['mutacio.fixtures.target-test]
                         :timeout-ms 5000
                         :select? false
                         :covered {}
                         :plans (atom {})
                         :guard (guard-on root)}
                        (dissoc options :mutants))
                 (or mutants
                     (->> (forms/scope arming-source {})
                          :selected
                          (filter #(= "step" (:def %)))
                          cache/with-ids)))))

(deftest run-all-stops-at-mutant-whose-tests-changed-file-and-tells-failed-restore
  (fixtures/with-temp-dir
    (fn [root]
      (fixtures/with-project "failing-restore-writes" {:root root}
        (fn []
          (let [recorded (atom [])
                forgotten (atom [])
                {:keys [stop-reason stopped results unreached unfinished-ms]}
                (run-guarded root {:on-result #(swap! recorded conj (:id %))
                                   :on-forget #(swap! forgotten conj (:id %))})]
            (is (= :files-changed stop-reason))
            (is (nat-int? unfinished-ms)
                "the time of the mutant with no outcome stays")
            (is (str/starts-with? stopped (str "the tests of the mutant step/3:66/inc->dec changed files in "
                                               (guard/folder-name root)
                                               ", and the runner did not undo them:\n  added note.txt\n")))
            (is (str/includes? stopped "\nIf an editor or another program changed them during the run, keep the changes and run again."))
            (is (not (str/includes? stopped "check of its next stage")))
            (is (not (str/includes? stopped "The check of the next stage")))
            (is (str/includes? stopped "\nAlso, restoring step failed, so the namespace stays mutated: "))
            (is (= ["step/3:16/when->when-not"] @recorded (map :id results))
                "mutant that changed file gets no outcome")
            (is (= ["step/3:66/inc->dec"] @forgotten)
                "cache drops what it held of that mutant")
            (is (empty? unreached)
                "stopping mutant is named in stop, not as unreached")))))))

(deftest run-all-takes-snapshot-after-mutant-caught-at-load
  (fixtures/with-temp-dir
    (fn [root]
      (fixtures/with-project "failing-restore"
        (fn []
          (let [guard (guard-on root)
                _ (spit (java.io.File. root "early.txt") "x")
                {:keys [stopped]} (run-guarded root {:guard guard})]
            (is (str/starts-with? stopped "loading the mutant step/3:16/when->when-not changed files")
                "form of mutant runs while it loads, and may write")
            (is (str/includes? stopped (str "\nLoading the mutated definition step, or putting the original back, changed"
                                            " them. Delete or restore them, and look at the top-level code of step.")))
            (is (str/includes? stopped "\nIf an editor or another program changed them during the run, keep the changes and run again."))
            (is (not (str/includes? stopped "Files/createTempDirectory"))
                "no test ran, so no test folder to fix")))))))

(def ^:private unviable-source (fixtures/target-of "duplicate-case"))

(deftest run-all-takes-no-snapshot-after-unviable-mutant
  (fixtures/with-temp-dir
    (fn [root]
      (fixtures/with-project "duplicate-case"
        (fn []
          (let [guard (guard-on root)
                _ (spit (java.io.File. root "early.txt") "x")
                {:keys [stopped results]}
                (run-guarded root {:guard guard
                                   :mutants (->> (forms/scope unviable-source {})
                                                 :selected
                                                 cache/with-ids
                                                 (remove #(= :body (:swap %))))})]
            (is (nil? stopped))
            (is (= [:unviable :unviable] (map :outcome results))
                "duplicate case constant does not compile, so no code ran")))))))

(deftest run-all-stops-at-failed-restore-when-no-file-changed
  (fixtures/with-temp-dir
    (fn [root]
      (fixtures/with-project "failing-restore"
        (fn []
          (let [{:keys [stop-reason stopped]} (run-guarded root {})]
            (is (= :restore-error stop-reason))
            (is (str/starts-with? stopped "restoring step failed"))))))))

(def ^:private done-source (fixtures/target-of "loop-writes-note"))

(deftest run-all-tells-changed-files-of-mutant-whose-tests-still-run
  (fixtures/with-temp-dir
    (fn [root]
      (fixtures/with-project "loop-writes-note" {:root root}
        (fn []
          (let [release @(ns-resolve 'mutacio.fixtures.target-test 'release)]
            (try
              (let [{:keys [stop-reason stopped]}
                    (run-guarded root {:timeout-ms 200
                                       :mutants (cache/with-ids (:selected (forms/scope done-source {})))})]
                (is (= :files-changed stop-reason))
                (is (str/includes? stopped "  added note.txt\n"))
                (is (str/includes? stopped "\nIts tests also still run after the timeout, and would disturb every later run.")))
              (finally (reset! release true)))))))))

(def ^:private shared-targets
  {'mutacio.fixtures.target ["label" "fixture-only" "unused" "primitive" "missing"]
   'mutacio.fixtures.other ["label"]})

(def ^:private shared-namespaces
  '[mutacio.fixtures.target mutacio.fixtures.other mutacio.fixtures.target-test mutacio.fixtures.other-test])

(deftest shared-baseline-keeps-coverage-and-times-as-data
  (fixtures/with-namespaces "shared-coverage" shared-namespaces
    (fn []
      (let [{:keys [ms covered note]} (run/baseline shared-targets
                                                    '[mutacio.fixtures.target-test mutacio.fixtures.other-test] nil)
            target (run/target-coverage covered 'mutacio.fixtures.target)
            other (run/target-coverage covered 'mutacio.fixtures.other)]
        (is (nat-int? ms))
        (is (nil? note))
        (is (= covered (edn/read-string (pr-str covered))))
        (is (= '#{[mutacio.fixtures.target label] [mutacio.fixtures.target fixture-only]
                  [mutacio.fixtures.target unused] [mutacio.fixtures.other label]}
               (:recorded covered)))
        (is (= '#{[mutacio.fixtures.target fixture-only]} (:reached-outside covered)))
        (is (= 3 (:test-count covered)))
        (is (false? (:hooked? covered)))
        (is (= '#{mutacio.fixtures.target-test/labels mutacio.fixtures.target-test/all-labels}
               (get-in target [:tests "label"])))
        (is (= '#{mutacio.fixtures.other-test/labels} (get-in other [:tests "label"])))
        (is (= #{"label" "fixture-only" "unused"} (:recorded target)))
        (is (= #{"fixture-only"} (:reached-outside target)))
        (is (= #{"label"} (:recorded other)))
        (is (empty? (:reached-outside other)))
        (is (= '#{mutacio.fixtures.target-test/labels mutacio.fixtures.target-test/all-labels
                  mutacio.fixtures.other-test/labels}
               (-> covered :test-ms keys set)))
        (is (every? nat-int? (vals (:test-ms covered))))
        (doseq [[target-sym record expected] [['mutacio.fixtures.target target :subset]
                                              ['mutacio.fixtures.other other :subset]]]
          (is (= expected (:kind (run/test-plan {:target target-sym
                                                 :test-nss '[mutacio.fixtures.target-test mutacio.fixtures.other-test]
                                                 :timeout-ms 10000
                                                 :select? true
                                                 :covered record
                                                 :plans (atom {})}
                                                "label")))))
        (is (= :up ((ns-resolve 'mutacio.fixtures.target 'label) 1)))
        (is (= 80 ((ns-resolve 'mutacio.fixtures.other 'label))))))))

(deftest timeout-does-not-count-an-interrupted-sleep-as-a-test-failure
  (fixtures/with-project "recording-interrupt"
    (fn []
      (reset! @(ns-resolve 'mutacio.fixtures.target-test 'fail-before-interrupt?) false)
      (let [waiting @(ns-resolve 'mutacio.fixtures.target-test 'waiting)
            interrupted @(ns-resolve 'mutacio.fixtures.target-test 'interrupted)
            interrupt! run/interrupt-test-thread!]
        (with-redefs-fn {#'run/interrupt-test-thread!
                         (fn [^Thread thread]
                           (is (true? (deref waiting 5000 :unfinished)))
                           (interrupt! thread)
                           (is (true? (deref interrupted 5000 :unfinished)))
                           (.join thread 5000)
                           (is (not (.isAlive thread))))}
          (fn []
            (let [{:keys [outcome killed-by output]} (run/run-tests '[mutacio.fixtures.target-test] 2000)]
              (is (= :timeout outcome))
              (is (nil? killed-by))
              (is (not (str/includes? output "failure after interrupt"))))))))))

(deftest shared-baseline-keeps-hooks-for-every-target
  (fixtures/with-namespaces "shared-coverage"
    (conj shared-namespaces 'mutacio.fixtures.hooked-test)
    (fn []
      (let [{:keys [covered]} (run/baseline shared-targets '[mutacio.fixtures.hooked-test] 10000)]
        (is (true? (:hooked? covered)))
        (is (true? (:hooked? (run/target-coverage covered 'mutacio.fixtures.other))))))))

(deftest shared-recording-failure-disables-selection-for-every-target
  (fixtures/with-namespaces "shared-coverage"
    (conj shared-namespaces 'mutacio.fixtures.identity-test)
    (fn []
      (let [{:keys [covered note ms]} (run/baseline shared-targets
                                                    '[mutacio.fixtures.identity-test mutacio.fixtures.other-test] nil)]
        (is (nat-int? ms))
        (is (str/includes? note "Every mutant now runs all 2 tests"))
        (is (= covered (edn/read-string (pr-str covered))))
        (is (= '#{mutacio.fixtures.identity-test/stored-function mutacio.fixtures.other-test/labels}
               (-> covered :test-ms keys set)))
        (doseq [target-sym (keys shared-targets)
                :let [record (run/target-coverage covered target-sym)]]
          (is (empty? (:recorded record)))
          (is (= {"label" {:kind :every}} (run/recorded-plans record ["label"] true)))
          (is (= {:kind :every}
                 (run/test-plan {:target target-sym
                                 :select? true
                                 :covered record
                                 :plans (atom {})}
                                "label"))))))))

(deftest baseline-of-one-target-keeps-the-plan-interface
  (fixtures/with-project "labels"
    (fn []
      (let [{:keys [covered]} (run/baseline 'mutacio.fixtures.target ["label"] '[mutacio.fixtures.target-test] 10000)]
        (is (= #{"label"} (:recorded covered)))
        (is (= '#{mutacio.fixtures.target-test/labels} (get-in covered [:tests "label"])))
        (is (= 1 (:test-count covered)))))))

(deftest recording-that-fails-once-keeps-the-second-record
  (fixtures/with-project "recording-baseline"
    (fn []
      (let [{:keys [covered note retry-note ms]}
            (run/baseline 'mutacio.fixtures.target ["label" "unused"] '[mutacio.fixtures.target-test] nil)]
        (is (= 2 @@(ns-resolve 'mutacio.fixtures.target-test 'runs)))
        (is (nil? note))
        (is (nat-int? ms))
        (is (= #{"label" "unused"} (:recorded covered)))
        (is (= '#{mutacio.fixtures.target-test/labels} (get-in covered [:tests "label"])))
        (is (= 2 (:test-count covered)))
        (is (= '#{mutacio.fixtures.target-test/labels mutacio.fixtures.target-test/unrelated}
               (-> covered :test-ms keys set)))
        (is (str/includes? retry-note "test mutacio.fixtures.target-test/labels failed."))
        (is (str/includes? retry-note "recording failure")
            "the start of the test output names the failure")
        (is (re-find #"\(\d+ more lines of its output left out\)" retry-note)
            "a long output is cut, since the note goes to every report and the cache")
        (is (< (count (str/split-lines retry-note)) 30))
        (is (str/includes? retry-note "The second recording run passed; using its record."))))))

(deftest recording-retry-keeps-fixture-instrumentation-removable
  (fixtures/with-project "recording-instrumentation"
    (fn []
      (try
        (let [{:keys [covered note retry-note]}
              (run/with-instrument-recording
                #(run/baseline 'mutacio.fixtures.target ["label"] '[mutacio.fixtures.target-test] nil))]
          (is (= 2 @@(ns-resolve 'mutacio.fixtures.target-test 'runs)))
          (is (= (repeat 2 {:entry nil
                            :options nil}) @@(ns-resolve 'mutacio.fixtures.target-test 'starts)))
          (is (nil? note))
          (is (= #{"label"} (:recorded covered)))
          (is (= '#{mutacio.fixtures.target-test/unstrument-removes-the-check} (get-in covered [:tests "label"])))
          (is (str/includes? retry-note "The second recording run passed; using its record."))
          (stest/unstrument 'mutacio.fixtures.target/label)
          (is (= :up ((ns-resolve 'mutacio.fixtures.target 'label) :invalid))))
        (finally (stest/unstrument 'mutacio.fixtures.target/label))))))

(deftest recording-keeps-options-from-test-load
  (doseq [[fail-first? expected-runs] [[false 1] [true 2]]]
    (run/with-instrument-recording
      #(fixtures/with-project "recording-load-options"
         (fn []
           (let [v (ns-resolve 'mutacio.fixtures.target 'label)
                 options @(ns-resolve 'mutacio.fixtures.target-test 'options)
                 wrapper @v]
             (try
               (reset! @(ns-resolve 'mutacio.fixtures.target-test 'fail-first?) fail-first?)
               (let [{:keys [covered note retry-note]}
                     (run/baseline 'mutacio.fixtures.target ["label"] '[mutacio.fixtures.target-test] nil)]
                 (is (nil? note))
                 (is (= expected-runs @@(ns-resolve 'mutacio.fixtures.target-test 'runs)))
                 (is (= '#{mutacio.fixtures.target-test/labels} (get-in covered [:tests "label"])))
                 (is (= fail-first? (some? retry-note)))
                 (is (identical? wrapper @v))
                 (is (= options (run/recorded-instrument-options v)))
                 (is (= :up (@v -1))))
               (finally (stest/unstrument 'mutacio.fixtures.target/label)))))))))

(deftest recording-sees-calls-to-a-spec-replacement
  (run/with-instrument-recording
    #(fixtures/with-project "recording-replacement"
       (fn []
         (try
           (let [{:keys [covered note retry-note]}
                 (run/baseline 'mutacio.fixtures.target ["label"] '[mutacio.fixtures.target-test] nil)]
             (is (nil? note))
             (is (nil? retry-note))
             (is (= '#{mutacio.fixtures.target-test/labels} (get-in covered [:tests "label"])))
             (is (= :replacement ((ns-resolve 'mutacio.fixtures.target 'label) 1))))
           (finally (stest/unstrument 'mutacio.fixtures.target/label)))))))

(deftest recording-retry-restores-spec-state-changed-by-the-first-run
  (run/with-instrument-recording
    #(fixtures/with-project "recording-spec-state"
       (fn []
         (let [v (ns-resolve 'mutacio.fixtures.target 'label)
               entry (run/spec-entry v)
               options (run/recorded-instrument-options v)
               wrapper @v]
           (try
             (let [{:keys [covered note retry-note]}
                   (run/baseline 'mutacio.fixtures.target ["label"] '[mutacio.fixtures.target-test] nil)
                   starts @@(ns-resolve 'mutacio.fixtures.target-test 'starts)]
               (is (nil? note))
               (is (some? retry-note))
               (is (= (repeat 2 {:entry entry
                                 :options options}) starts))
               (is (= '#{mutacio.fixtures.target-test/labels} (get-in covered [:tests "label"])))
               (is (identical? wrapper @v))
               (is (= options (run/recorded-instrument-options v)))
               (is (= :up (@v -1)))
               (stest/unstrument 'mutacio.fixtures.target/label)
               (is (= :up (@v :invalid))))
             (finally (stest/unstrument 'mutacio.fixtures.target/label))))))))

(deftest recording-failure-keeps-output-when-fixture-cleanup-needs-an-interrupt
  (fixtures/with-project "recording-interrupt"
    (fn []
      (let [{:keys [retry-note covered]}
            (run/baseline 'mutacio.fixtures.target ["label"] '[mutacio.fixtures.target-test] 2000)]
        (is (true? (deref @(ns-resolve 'mutacio.fixtures.target-test 'interrupted) 5000 :unfinished)))
        (is (= 2 @@(ns-resolve 'mutacio.fixtures.target-test 'runs)))
        (is (= #{"label"} (:recorded covered)))
        (is (str/includes? retry-note "test mutacio.fixtures.target-test/labels failed."))
        (is (str/includes? retry-note "assertion before cleanup waits"))
        (is (str/includes? retry-note "The second recording run passed; using its record."))))))

(deftest recording-keeps-the-spec-wrapper-that-a-value-stored
  (fixtures/with-project "stored-instrumented"
    (fn []
      (let [stored (:label @(ns-resolve 'mutacio.fixtures.target 'handlers))
            {:keys [note]} (run/baseline 'mutacio.fixtures.target ["label"] '[mutacio.fixtures.target-test] nil)]
        (is (str/includes? note "test mutacio.fixtures.target-test/same-function failed")
            "the record breaks the identity, so the run falls back as for any stored function")
        (is (identical? stored @(ns-resolve 'mutacio.fixtures.target 'label))
            "the same spec wrapper is back, so the plain run passes")
        ((requiring-resolve 'clojure.spec.test.alpha/unstrument) 'mutacio.fixtures.target/label)
        (is (= :up ((deref (ns-resolve 'mutacio.fixtures.target 'label)) 1)))
        (is (not (identical? stored @(ns-resolve 'mutacio.fixtures.target 'label)))
            "unstrument still finds the raw function")))))

(deftest recording-that-always-breaks-function-identity-names-the-test-and-cost
  (fixtures/with-project "stored-function"
    (fn []
      (let [{:keys [covered note retry-note]}
            (run/baseline 'mutacio.fixtures.target ["positive?" "label" "unused"] '[mutacio.fixtures.target-test] nil)]
        (is (empty? (:recorded covered)))
        (is (nil? retry-note))
        (is (str/includes? note "Recording which tests call each function failed twice."))
        (is (= 2 (count (re-seq #"test mutacio.fixtures.target-test/same-function failed\." note))))
        (is (str/includes? note "expected: (= target/label (:label target/handlers))"))
        (is (str/includes? note "Every mutant now runs all 2 tests, and none is reported as having no coverage."))))))

(deftest capture-scan-checks-roots-and-collections-one-level-deep
  (fixtures/with-namespaces "captured-function-scan" '[mutacio.fixtures.target mutacio.fixtures.other]
    (fn []
      (let [scanned (atom [])
            interns ns-interns
            pairs (with-bindings {(ns-resolve 'mutacio.fixtures.other '*direct*) nil}
                    (with-redefs [ns-interns (fn [n] (swap! scanned conj (ns-name n)) (interns n))]
                      (run/captured-functions {'mutacio.fixtures.target ["handle-list" "primitive" "missing"]})))]
        (is (= '[[mutacio.fixtures.other/*direct* mutacio.fixtures.target/handle-list]
                 [mutacio.fixtures.other/in-map mutacio.fixtures.target/handle-list]
                 [mutacio.fixtures.other/in-map-key mutacio.fixtures.target/handle-list]
                 [mutacio.fixtures.other/in-set mutacio.fixtures.target/handle-list]
                 [mutacio.fixtures.other/in-vector mutacio.fixtures.target/handle-list]]
               pairs))
        (is (= (set (map ns-name (all-ns))) (set @scanned)))
        (is (every? #{1} (vals (frequencies @scanned))))))))

(deftest capture-scan-keeps-every-wrapped-var-that-shares-a-root
  (fixtures/with-project "labels"
    (fn []
      (intern 'mutacio.fixtures.target 'label-copy @(ns-resolve 'mutacio.fixtures.target 'label))
      (is (= '[[mutacio.fixtures.target/label mutacio.fixtures.target/label-copy]
               [mutacio.fixtures.target/label-copy mutacio.fixtures.target/label]]
             (run/captured-functions {'mutacio.fixtures.target ["label" "label-copy" "label"]}))))))

(deftest capture-scan-excludes-functions-that-recording-will-not-wrap
  (fixtures/with-namespaces "captured-function-scan" '[mutacio.fixtures.target mutacio.fixtures.other]
    (fn []
      (is (= [] (run/captured-functions {'mutacio.fixtures.target ["primitive" "missing"]}))))))

(deftest capture-note-limits-the-list-to-ten-pairs
  (fixtures/with-namespaces "captured-function-identity"
    '[mutacio.fixtures.target mutacio.fixtures.other mutacio.fixtures.target-test]
    (fn []
      (doseq [i (range 12)]
        (intern 'mutacio.fixtures.other (symbol (format "copy-%02d" i))
                @(ns-resolve 'mutacio.fixtures.target 'handle-list)))
      (let [{:keys [note captured-functions baseline-stages]}
            (run/baseline 'mutacio.fixtures.target ["handle-list"] '[mutacio.fixtures.target-test] nil)]
        (is (= 13 (count captured-functions)))
        (is (<= 0 (:capture-scan-ms baseline-stages)))
        (is (= 10 (count (re-seq #" holds mutacio.fixtures.target/handle-list" note))))
        (is (str/includes? note "copy-09 holds"))
        (is (not (str/includes? note "copy-10 holds")))
        (is (str/includes? note "3 more pairs left out"))
        (is (str/includes? note "Do not keep a copy: read the var each time the value is needed."))))))

(deftest capture-warning-shows-three-pairs-and-the-remaining-count
  (let [pairs (mapv #(vector (symbol "app.holders" (str "copy" %)) 'app.target/f) (range 5))
        warning (run/capture-warning pairs)]
    (is (str/includes? warning "5 captured function copies hide calls from test selection"))
    (is (str/includes? warning "app.holders/copy2 holds app.target/f; 2 more"))
    (is (not (str/includes? warning "copy3")))
    (is (str/includes? warning "See docs/mutation-testing.md."))))

(deftest recording-that-times-out-once-keeps-the-second-record
  (fixtures/with-project "recording-baseline"
    (fn []
      (reset! @(ns-resolve 'mutacio.fixtures.target-test 'settings) {:slow-runs #{1}})
      (let [{:keys [covered note retry-note]}
            (run/baseline 'mutacio.fixtures.target ["label"] '[mutacio.fixtures.target-test] 2000)]
        (is (= 2 @@(ns-resolve 'mutacio.fixtures.target-test 'runs)))
        (is (nil? note))
        (is (= #{"label"} (:recorded covered)))
        (is (str/includes? retry-note "The first recording run failed: the tests ran past 2000 ms."))
        (is (str/includes? retry-note "The second recording run passed; using its record."))))))

(deftest recording-that-times-out-twice-names-the-given-limit-and-cost
  (fixtures/with-project "recording-baseline"
    (fn []
      (reset! @(ns-resolve 'mutacio.fixtures.target-test 'settings) {:slow-runs #{1 2}})
      (let [{:keys [covered note]}
            (run/baseline 'mutacio.fixtures.target ["label"] '[mutacio.fixtures.target-test] 2000)]
        (is (= 3 @@(ns-resolve 'mutacio.fixtures.target-test 'runs)))
        (is (empty? (:recorded covered)))
        (is (str/includes? note "failed twice"))
        (is (str/includes? note "First run: the tests ran past 2000 ms."))
        (is (str/includes? note "Second run: the tests ran past 2000 ms."))
        (is (str/includes? note "Every mutant now runs all 2 tests, and none is reported as having no coverage."))))))

(deftest recording-with-different-failures-keeps-both-reasons
  (fixtures/with-project "recording-baseline"
    (fn []
      (reset! @(ns-resolve 'mutacio.fixtures.target-test 'settings) {:fail-runs #{1}
                                                                     :slow-runs #{2}})
      (let [{:keys [note]} (run/baseline 'mutacio.fixtures.target ["label"] '[mutacio.fixtures.target-test] 2000)]
        (is (str/includes? note "First run: test mutacio.fixtures.target-test/labels failed."))
        (is (str/includes? note "Second run: the tests ran past 2000 ms."))))))

(deftest failing-plain-baseline-still-stops-with-its-test-output
  (fixtures/with-project "failing-test"
    (fn []
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"(?s)The tests fail before any mutation; fix them first\.\n.*FAIL in \(broken\)"
                            (run/baseline 'mutacio.fixtures.target ["label"] '[mutacio.fixtures.target-test] nil))))))

(deftest timed-out-plain-baseline-still-stops
  (fixtures/with-project "recording-baseline"
    (fn []
      (reset! @(ns-resolve 'mutacio.fixtures.target-test 'settings) {:fail-runs #{1 2}
                                                                     :slow-plain? true})
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"The tests ran past 2000 ms before any mutation. Raise --timeout."
                            (run/baseline 'mutacio.fixtures.target ["label"] '[mutacio.fixtures.target-test] 2000)))
      (is (= 3 @@(ns-resolve 'mutacio.fixtures.target-test 'runs))))))

(deftest stuck-first-recording-stops-without-a-retry
  (fixtures/with-project "recording-baseline"
    (fn []
      (reset! @(ns-resolve 'mutacio.fixtures.target-test 'settings) {:stuck-runs #{1}})
      (try
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"The tests ran past 2000 ms before any mutation"
                              (run/baseline 'mutacio.fixtures.target ["label"] '[mutacio.fixtures.target-test] 2000)))
        (is (= 1 @@(ns-resolve 'mutacio.fixtures.target-test 'runs)))
        (finally
          (reset! @(ns-resolve 'mutacio.fixtures.target-test 'release) true)
          (is (true? (deref @(ns-resolve 'mutacio.fixtures.target-test 'finished) 5000 :unfinished))))))))

(deftest stuck-second-recording-stops-without-a-plain-run
  (fixtures/with-project "recording-baseline"
    (fn []
      (reset! @(ns-resolve 'mutacio.fixtures.target-test 'settings) {:fail-runs #{1}
                                                                     :stuck-runs #{2}})
      (try
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"The tests ran past 2000 ms before any mutation"
                              (run/baseline 'mutacio.fixtures.target ["label"] '[mutacio.fixtures.target-test] 2000)))
        (is (= 2 @@(ns-resolve 'mutacio.fixtures.target-test 'runs)))
        (finally
          (reset! @(ns-resolve 'mutacio.fixtures.target-test 'release) true)
          (is (true? (deref @(ns-resolve 'mutacio.fixtures.target-test 'finished) 5000 :unfinished))))))))

(deftest recording-past-the-default-baseline-limit-stops-without-a-retry
  (let [limits (atom [])]
    (with-redefs [run/coverage (fn [_ _ limit]
                                 (swap! limits conj limit)
                                 {:outcome :timeout})]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"The tests ran past 600000 ms before any mutation"
                            (run/baseline {} [] nil)))
      (is (= [600000] @limits)))))

(deftest retry-past-the-default-baseline-limit-stops-without-a-plain-run
  (let [limits (atom [])]
    (with-redefs [run/coverage (fn [_ _ limit]
                                 (swap! limits conj limit)
                                 {:outcome (if (= 1 (count @limits)) :failed :timeout)})]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"The tests ran past 600000 ms before any mutation"
                            (run/baseline {} [] nil)))
      (is (= [600000 600000] @limits)))))

(deftest shared-baseline-watches-every-target-in-the-recorded-and-plain-runs
  (fixtures/with-namespaces "shared-coverage" shared-namespaces
    (fn []
      (let [watched (atom [])]
        (with-redefs [run/run-tests (fn [_ _ _ target nss]
                                      (swap! watched conj [target (set nss)])
                                      {:outcome (if (<= (count @watched) 2) :failed :passed)
                                       :test-ms {'mutacio.fixtures.other-test/labels 12}})]
          (let [{:keys [covered note]} (run/baseline shared-targets '[mutacio.fixtures.other-test] 10000)]
            (is (= 3 (count @watched)))
            (is (every? #{[nil '#{mutacio.fixtures.target mutacio.fixtures.other mutacio.fixtures.other-test}]}
                        @watched))
            (is (= {'mutacio.fixtures.other-test/labels 12} (:test-ms covered)))
            (is (str/includes? note "Every mutant now runs all 1 test, and none"))))))))

(defn- with-looping-batch [f]
  (fixtures/with-project "last-loop"
    (fn []
      (let [release @(ns-resolve 'mutacio.fixtures.target-test 'release)
            threads @(ns-resolve 'mutacio.fixtures.target-test 'threads)
            context {:target 'mutacio.fixtures.target
                     :file "target.clj"
                     :test-nss ['mutacio.fixtures.target-test]
                     :timeout-ms 200
                     :fixed-timeout? true
                     :covered {}
                     :plans (atom {})}
            selected (:selected (forms/scope (fixtures/target-of "last-loop") {}))]
        (try
          (f context selected)
          (finally
            (reset! release true)
            (doseq [^Thread thread @threads]
              (.join thread 2000)
              (is (not (.isAlive thread))
                  "the looping test thread ended"))))))))

(deftest run-batch-finishes-on-a-stuck-final-mutant
  (with-looping-batch
    (fn [context selected]
      (let [{:keys [results stopped stop-reason unreached]}
            (run/run-batch context (filter #(= "done?" (:def %)) selected))]
        (is (= [[:timeout true]] (map (juxt :outcome :stuck?) results)))
        (is (nil? stopped))
        (is (nil? stop-reason))
        (is (empty? unreached))))))

(deftest run-all-stops-when-a-later-batch-is-left
  (with-looping-batch
    (fn [context selected]
      (let [{:keys [results stop-reason unreached]} (run/run-all context (reverse selected))]
        (is (= [[:timeout true]] (map (juxt :outcome :stuck?) results)))
        (is (= :stuck stop-reason))
        (is (= ["gap"] (map :def unreached)))))))

(deftest run-batch-stops-when-a-later-target-is-left
  (with-looping-batch
    (fn [context selected]
      (let [{:keys [results stop-reason unreached]}
            (run/run-batch (assoc context :more-mutants? true) (filter #(= "done?" (:def %)) selected))]
        (is (= [[:timeout true]] (map (juxt :outcome :stuck?) results)))
        (is (= :stuck stop-reason))
        (is (empty? unreached))))))

(deftest mutant-time-includes-loading-and-restoring
  (fixtures/with-project "labels"
    (fn []
      (let [load-text run/load-text
            results (with-redefs [run/load-text (fn [& args]
                                                  (Thread/sleep 25)
                                                  (apply load-text args))]
                      (:results (run/run-all {:target 'mutacio.fixtures.target
                                              :file "target.clj"
                                              :test-nss '[mutacio.fixtures.target-test]
                                              :timeout-ms 10000
                                              :plans (atom {})}
                                             (:selected (forms/scope fixtures/target-source {})))))]
        (is (seq results))
        (is (every? #(nat-int? (:ms %)) results))
        (is (every? #(and (nat-int? (:ms %)) (<= 50 (:ms %))) results))))))

(def ^:private staged-test-nss
  '[mutacio.fixtures.fast-test mutacio.fixtures.slow-test mutacio.fixtures.target-test])

(defn- with-staged-project
  [f]
  (fixtures/with-namespaces "staged-plan" (cons 'mutacio.fixtures.target staged-test-nss)
    (fn []
      (let [{:keys [covered]} (run/baseline 'mutacio.fixtures.target ["width"] staged-test-nss 10000)
            context {:target 'mutacio.fixtures.target
                     :file "target.clj"
                     :test-nss staged-test-nss
                     :timeout-ms 10000
                     :select? true
                     :covered (assoc covered :test-ms '{mutacio.fixtures.fast-test/a-number 600
                                                        mutacio.fixtures.fast-test/b-number 600
                                                        mutacio.fixtures.slow-test/exact-width 3000})
                     :plans (atom {})
                     :plan-ms (atom {})
                     :plan-stages (atom {})}
            mutants (:selected (forms/scope (fixtures/target-of "staged-plan") {:defs ["width"]}))]
        (reset! @(resolve 'mutacio.fixtures.target/events) [])
        (f context mutants)))))

(defn- quietly-run [context mutants]
  (binding [*out* (java.io.StringWriter.)]
    (run/run-all context mutants)))

(defn- with-split-staged-project
  [f]
  (fixtures/with-namespaces "staged-plan" '[mutacio.fixtures.target mutacio.fixtures.split-test mutacio.fixtures.target-test]
    (fn []
      (let [test-nss '[mutacio.fixtures.split-test mutacio.fixtures.target-test]
            {:keys [covered]} (run/baseline 'mutacio.fixtures.target ["width"] test-nss 10000)
            context {:target 'mutacio.fixtures.target
                     :file "target.clj"
                     :test-nss test-nss
                     :timeout-ms 10000
                     :select? true
                     :covered (assoc covered :test-ms '{mutacio.fixtures.split-test/a-fast 200
                                                        mutacio.fixtures.split-test/b-fast 300
                                                        mutacio.fixtures.split-test/c-slow 3000})
                     :plans (atom {})
                     :plan-stages (atom {})}
            mutants (:selected (forms/scope (fixtures/target-of "staged-plan") {:defs ["width"]}))]
        (reset! @(resolve 'mutacio.fixtures.target/events) [])
        (f context mutants)))))

(deftest a-namespace-without-once-fixtures-splits-at-the-fast-tests
  (with-split-staged-project
    (fn [context _]
      (let [plan (run/test-plan context "width")]
        (is (= '[mutacio.fixtures.split-test/a-fast mutacio.fixtures.split-test/b-fast]
               (get-in plan [:stages 0 :tests])))
        (is (= '[mutacio.fixtures.split-test/a-fast mutacio.fixtures.split-test/b-fast mutacio.fixtures.split-test/c-slow]
               (:tests plan)))
        (is (= [[:a-fast 80] [:b-fast 80]] @@(resolve 'mutacio.fixtures.target/events)))))))

(deftest each-fixtures-run-per-test-in-a-split-namespace
  (with-split-staged-project
    (fn [context _]
      (let [events @(resolve 'mutacio.fixtures.target/events)]
        (alter-meta! (find-ns 'mutacio.fixtures.split-test) assoc :clojure.test/once-fixtures [] :clojure.test/each-fixtures
                     [(fn [f] (swap! events conj :each) (f))])
        (let [plan (run/test-plan context "width")]
          (is (= '[mutacio.fixtures.split-test/a-fast mutacio.fixtures.split-test/b-fast]
                 (get-in plan [:stages 0 :tests])))
          (is (= [:each [:a-fast 80] :each [:b-fast 80]] @events)))))))

(deftest a-namespace-with-once-fixtures-stays-whole-in-the-first-stage
  (with-split-staged-project
    (fn [context _]
      (let [events @(resolve 'mutacio.fixtures.target/events)]
        (alter-meta! (find-ns 'mutacio.fixtures.split-test) assoc :clojure.test/once-fixtures
                     [(fn [f] (swap! events conj :once) (f))])
        (let [plan (run/test-plan context "width")]
          (is (= 1 (count (:stages plan))))
          (is (= '[mutacio.fixtures.split-test/a-fast mutacio.fixtures.split-test/b-fast mutacio.fixtures.split-test/c-slow]
                 (:tests plan)))
          (is (= [:once [:a-fast 80] [:b-fast 80] [:c-slow 80]] @events)))))))

(deftest a-split-namespace-has-the-same-outcomes-as-all-tests
  (let [run-project (fn [all-tests?]
                      (with-split-staged-project
                        (fn [context mutants]
                          (let [result (quietly-run (assoc context :select? (not all-tests?))
                                                    (concat mutants (filter #(= :number (:swap %)) mutants)))]
                            {:outcomes (mapv #(select-keys % [:def :swap :outcome :stuck? :own-tests-passed?]) (:results result))
                             :stages (get @(:plan-stages context) "width")
                             :events @@(resolve 'mutacio.fixtures.target/events)}))))
        staged (run-project false)
        every (run-project true)]
    (is (= (:outcomes every) (:outcomes staged)))
    (is (= [:failed :failed :failed] (mapv :outcome (:outcomes staged))))
    (is (= [2 3] (mapv (comp count :tests) (:stages staged))))
    (is (= [[:a-fast 80] [:b-fast 80]
            [:a-fast nil]
            [:a-fast 81] [:b-fast 81]
            [:a-fast 80] [:b-fast 80] [:c-slow 80]
            [:a-fast 81] [:b-fast 81] [:c-slow 81]
            [:a-fast 81] [:b-fast 81] [:c-slow 81]]
           (:events staged)))
    (is (empty? (:stages every)))))

(deftest staged-plans-check-only-the-fast-prefix-for-fast-kills
  (with-staged-project
    (fn [context mutants]
      (let [mutant (first (filter #(= :body (:swap %)) mutants))
            result (quietly-run context [mutant])
            stages (get @(:plan-stages context) "width")]
        (is (= [:failed] (map :outcome (:results result))))
        (is (= '[mutacio.fixtures.fast-test/a-number mutacio.fixtures.fast-test/b-number]
               (:tests (first stages)))
            "a once-fixture group stays whole even when it exceeds the budget")
        (is (= 1 (count stages)))
        (is (= [:fast-fixture [:fast 80] :fast-fixture [:fast nil]] @@(resolve 'mutacio.fixtures.target/events)))
        (is (= (reduce + (map :ms stages)) (get @(:plan-ms context) "width")))))))

(deftest staged-and-eager-plans-agree-on-slow-kills-and-survivors
  (doseq [[survive? expected-outcomes] [[false [:failed :failed :failed]]
                                        [true [:failed :passed :passed]]]]
    (let [run-project (fn [eager?]
                        (with-staged-project
                          (fn [context mutants]
                            (reset! @(resolve 'mutacio.fixtures.target/settings) {:survive? survive?})
                            (let [run #(quietly-run context (concat mutants (filter (fn [m] (= :number (:swap m))) mutants)))
                                  result (if eager? (with-redefs [run/stage-budgets-ms []] (run)) (run))]
                              {:outcomes (mapv #(select-keys % [:id :outcome :killed-by :stuck? :own-tests-passed?]) (:results result))
                               :events @@(resolve 'mutacio.fixtures.target/events)
                               :stages (get @(:plan-stages context) "width")}))))
          eager (run-project true)
          staged (run-project false)]
      (is (= (:outcomes eager) (:outcomes staged)))
      (is (= expected-outcomes (map :outcome (:outcomes staged))))
      (is (= 2 (count (:stages staged)))
          "the full check runs once, even for later passing mutants")
      (is (= 1 (->> staged :events (filter #{[:slow 80]}) count))
          "the full check runs without a mutation")
      (is (= 2 (->> staged :events (filter #{[:slow 81]}) count))
          "the slow test decides the numeric mutant")
      (is (= :fast-fixture (first (:events staged)))))))

(deftest staged-plan-timeouts-use-the-stage-that-ran
  (with-staged-project
    (fn [context mutants]
      (let [limits (atom [])
            run-tests run/run-tests]
        (with-redefs [run/run-tests (fn [& args]
                                      (when (= 4 (count args)) (swap! limits conj [(nth args 2) (second args)]))
                                      (apply run-tests args))]
          (quietly-run context mutants))
        (is (= [10000 3800 3800 10000 8300] (mapv second @limits)))
        (is (= [2 2 2 3 3] (mapv (comp count first) @limits)))
        (let [plan (get @(:plans context) "width")]
          (is (= 3800 (get-in plan [:stages 0 :timeout-ms])))
          (is (= 8300 (get-in plan [:stages 1 :timeout-ms]))))))))

(deftest each-definition-keeps-its-own-checked-stages
  (with-staged-project
    (fn [context _]
      (let [context (-> context
                        (update-in [:covered :recorded] conj "other")
                        (assoc-in [:covered :tests "other"] (get-in context [:covered :tests "width"])))
            first-plan (run/test-plan context "width")
            second-plan (run/test-plan context "other")]
        (is (= first-plan second-plan))
        (is (= [:fast-fixture [:fast 80] :fast-fixture [:fast 80]] @@(resolve 'mutacio.fixtures.target/events)))
        (is (= 1 (count (get @(:plan-stages context) "other"))))
        (run/test-plan context "width")
        (is (= 2 (count (filter #{[:fast 80]} @@(resolve 'mutacio.fixtures.target/events))))
            "later mutants keep their definition's check")
        (run/test-plan (assoc context :plans (atom {})) "width")
        (is (= 3 (count (filter #{[:fast 80]} @@(resolve 'mutacio.fixtures.target/events))))
            "a new run checks again")))))

(deftest a-loop-in-the-lazy-full-check-is-a-stuck-plan
  (doseq [eager? [true false]]
    (with-staged-project
      (fn [context mutants]
        (reset! @(resolve 'mutacio.fixtures.target/settings) {:loop? true})
        (try
          (let [run #(quietly-run (assoc context :timeout-ms 100 :fixed-timeout? true)
                                  (filter (fn [m] (= :number (:swap m))) mutants))
                result (if eager? (with-redefs [run/stage-budgets-ms []] (run)) (run))]
            (is (= :plan-stuck (:stop-reason result)))
            (is (empty? (:results result)))
            (is (= 1 (count (:unreached result)))))
          (finally (reset! @(resolve 'mutacio.fixtures.target/release) true)))))))

(deftest first-stage-budget-is-one-second-whatever-the-plan-takes
  (let [split (fn [tests times] (:tests (first (run/test-stages tests times))))
        tests '[a-test/a b-test/b c-test/c]]
    (is (= '[a-test/a b-test/b] (split tests '{a-test/a 400
                                               b-test/b 500
                                               c-test/c 2000})))
    (is (= '[a-test/a] (split tests '{a-test/a 400
                                      b-test/b 1500
                                      c-test/c 18100}))
        "a long plan does not widen the first stage to slow tests")
    (is (= '[a-test/a] (split tests '{a-test/a 3000
                                      b-test/b 4000
                                      c-test/c 5000})))
    (is (= tests (split tests '{a-test/a 10
                                b-test/b 20}))
        "an unknown time keeps one stage")))

(deftest checked-stages-keep-test-order
  (with-staged-project
    (fn [context _]
      (let [check run/check-stage
            tests '[mutacio.fixtures.fast-test/a-number mutacio.fixtures.fast-test/b-number]]
        (check context "one" tests 1)
        (check context "two" (vec (reverse tests)) 1)
        (is (= tests (get-in @(:plan-stages context) ["one" 0 :tests])))
        (is (= (vec (reverse tests)) (get-in @(:plan-stages context) ["two" 0 :tests])))))))

(deftest unsafe-first-stage-falls-back-like-an-eager-plan
  (let [run-project (fn [eager?]
                      (fixtures/with-namespaces "state-between-tests"
                        '[mutacio.fixtures.target mutacio.fixtures.target-test mutacio.fixtures.state-setup-test]
                        (fn []
                          (let [needs-state 'mutacio.fixtures.target-test/needs-state
                                context {:target 'mutacio.fixtures.target
                                         :file "target.clj"
                                         :test-nss '[mutacio.fixtures.state-setup-test mutacio.fixtures.target-test]
                                         :timeout-ms 10000
                                         :select? true
                                         :covered {:tests {"unused" #{needs-state}}
                                                   :recorded #{"unused"}
                                                   :test-count 3
                                                   :test-ms {needs-state 10}}
                                         :plans (atom {})
                                         :plan-stages (atom {})}
                                mutants (:selected (forms/scope (fixtures/target-of "state-between-tests") {:defs ["unused"]}))
                                result (if eager? (with-redefs [run/stage-budgets-ms []] (quietly-run context mutants))
                                           (quietly-run context mutants))]
                            (is (= :every (:kind (get @(:plans context) "unused"))))
                            (is (= [:every] (mapv :kind (get @(:plan-stages context) "unused"))))
                            (mapv #(select-keys % [:id :outcome :killed-by]) (:results result))))))]
    (is (= (run-project true) (run-project false)))
    (is (every? #(= :passed (:outcome %)) (run-project false))
        "no failure without a mutation counts as a kill")))

(deftest either-unsafe-stage-falls-back-to-every-test
  (doseq [unsafe [:unsafe-first? :unsafe-full?]]
    (let [run-project (fn [eager?]
                        (with-staged-project
                          (fn [context mutants]
                            (reset! @(resolve 'mutacio.fixtures.target/settings) {unsafe true
                                                                                  :survive? true})
                            (reset! @(resolve 'mutacio.fixtures.target/ready) false)
                            (let [context (assoc context :test-nss '[mutacio.fixtures.target-test mutacio.fixtures.fast-test mutacio.fixtures.slow-test])
                                  numeric (filter #(= :number (:swap %)) mutants)
                                  run #(quietly-run context (concat numeric numeric))
                                  result (if eager? (with-redefs [run/stage-budgets-ms []] (run)) (run))]
                              (is (= :every (:kind (get @(:plans context) "width"))))
                              (is (= :every (-> @(:plan-stages context) (get "width") last :kind)))
                              (mapv #(select-keys % [:id :outcome :killed-by]) (:results result))))))
          staged (run-project false)]
      (is (= (run-project true) staged))
      (is (= [:passed :passed] (mapv :outcome staged))))))

(deftest a-fixed-timeout-applies-to-both-stages-and-their-checks
  (with-staged-project
    (fn [context mutants]
      (let [limits (atom [])
            run-tests run/run-tests]
        (with-redefs [run/run-tests (fn [& args]
                                      (when (= 4 (count args)) (swap! limits conj (second args)))
                                      (apply run-tests args))]
          (quietly-run (assoc context :fixed-timeout? true :timeout-ms 1234) mutants))
        (is (= (repeat 5 1234) @limits))))))

(deftest a-timeout-in-the-remaining-stage-uses-the-full-limit-and-retry-rule
  (doseq [[fixed? expected-outcome expected-limits expected-timeout expected-retried?]
          [[false :failed [8300 24900] 24900 true]
           [true :timeout [1234] 1234 nil]]]
    (with-staged-project
      (fn [context mutants]
        (let [limits (atom [])
              timed-out? (atom false)
              run-tests run/run-tests
              result (with-redefs [run/run-tests (fn [& args]
                                                   (let [remaining? (and (= 4 (count args)) (= '[mutacio.fixtures.slow-test/exact-width] (nth args 2))
                                                                         (= 81 ((resolve 'mutacio.fixtures.target/width))))]
                                                     (when (and (= 4 (count args)) (or remaining? (= 24900 (second args)))
                                                                (= 81 ((resolve 'mutacio.fixtures.target/width))))
                                                       (swap! limits conj (second args)))
                                                     (if (and remaining? (compare-and-set! timed-out? false true))
                                                       {:outcome :timeout}
                                                       (apply run-tests args))))]
                       (quietly-run (cond-> context fixed? (assoc :fixed-timeout? true :timeout-ms 1234))
                                    (concat mutants (filter #(= :number (:swap %)) mutants))))
              last-result (last (:results result))]
          (is (= expected-outcome (:outcome last-result)))
          (is (= expected-limits @limits))
          (is (= expected-timeout (:timeout-ms last-result)))
          (is (= expected-retried? (:retried? last-result))))))))

(defn- with-staged-state-project
  [scenario f]
  (fixtures/with-namespaces "staged-state" (concat '[mutacio.fixtures.target mutacio.fixtures.setup-test] staged-test-nss)
    (fn []
      (reset! @(resolve 'mutacio.fixtures.target/settings) {:scenario scenario})
      (let [test-nss '[mutacio.fixtures.setup-test mutacio.fixtures.fast-test mutacio.fixtures.slow-test mutacio.fixtures.target-test]
            {:keys [covered]} (run/baseline 'mutacio.fixtures.target ["width" "height"] test-nss 10000)
            context {:target 'mutacio.fixtures.target
                     :file "target.clj"
                     :test-nss test-nss
                     :timeout-ms 10000
                     :select? true
                     :covered (assoc covered :test-ms `{mutacio.fixtures.fast-test/shared 10
                                                        mutacio.fixtures.slow-test/finish 3000
                                                        mutacio.fixtures.target-test/slow-own ~(if (= scenario :own-fixture-timeout) 0.3 2500)
                                                        mutacio.fixtures.setup-test/setup 1})
                     :plans (atom {})
                     :plan-stages (atom {})}
            mutants (:selected (forms/scope (fixtures/target-of "staged-state") {:defs ["width" "height"]}))]
        (reset! @(resolve 'mutacio.fixtures.target/events) [])
        (f context mutants)))))

(deftest each-definition-checks-shared-tests-after-a-mutant-dirties-state
  (with-staged-state-project
    :between-definitions
    (fn [context mutants]
      (let [body (first (filter #(and (= "width" (:def %)) (= :body (:swap %))) mutants))
            numeric (first (filter #(and (= "height" (:def %)) (= :number (:swap %))) mutants))
            result (quietly-run context [body numeric])]
        (is (= [:failed :passed] (mapv :outcome (:results result))))
        (is (= :every (:kind (get @(:plans context) "height"))))
        (is (= [:every] (mapv :kind (get @(:plan-stages context) "height"))))))))

(deftest all-tests-preserve-the-usual-order-for-shared-state
  (doseq [[scenario outcomes events] [[:between-definitions [:failed :passed] [:setup :fast :setup :fast :slow]]
                                      [:cleanup [:passed :passed] [:setup :fast :slow :setup :fast :slow]]
                                      [:confirmation-cache [:failed :failed] [:setup :fast :setup :fast]]]]
    (with-staged-state-project
      scenario
      (fn [context mutants]
        (let [body (first (filter #(and (= "width" (:def %)) (= :body (:swap %))) mutants))
              numeric (first (filter #(and (= (if (= scenario :between-definitions) "height" "width") (:def %)) (= :number (:swap %))) mutants))
              result (quietly-run (assoc context :select? false) [(if (= scenario :cleanup) numeric body) numeric])]
          (is (= outcomes (mapv :outcome (:results result))) (name scenario))
          (is (= events @@(resolve 'mutacio.fixtures.target/events)) (name scenario))
          (is (empty? @(:plan-stages context)))
          (is (every? #(= :every (:kind %)) (vals @(:plans context)))))))))

(deftest an-expanded-plan-retry-replays-the-prefix-that-prepares-a-consumed-token
  (with-staged-state-project
    :token
    (fn [context mutants]
      (let [numeric (first (filter #(and (= "width" (:def %)) (= :number (:swap %))) mutants))]
        (is (= :passed (-> (quietly-run context [numeric]) :results first :outcome)))
        (swap! (:plans context) update "width" #(-> % (assoc-in [:stages 0 :timeout-ms] 100) (assoc-in [:stages 1 :timeout-ms] 100)))
        (reset! @(resolve 'mutacio.fixtures.target/events) [])
        (let [result (first (:results (quietly-run context [numeric])))]
          (is (= :passed (:outcome result)))
          (is (true? (:retried? result)))
          (is (= 300 (:timeout-ms result)))
          (is (= [:fast :slow :fast :slow] @@(resolve 'mutacio.fixtures.target/events))))))))

(deftest own-test-classification-allows-a-slow-own-test
  (with-staged-state-project
    :own-timeout
    (fn [context mutants]
      (let [body (first (filter #(and (= "width" (:def %)) (= :body (:swap %))) mutants))
            result (first (:results (quietly-run context [body])))]
        (is (= :failed (:outcome result)))
        (is (= 'mutacio.fixtures.fast-test/shared (:killed-by result)))
        (is (true? (:own-tests-passed? result)))))))

(deftest own-test-classification-includes-once-fixture-time
  (doseq [expanded? [false true]]
    (with-staged-state-project
      :own-fixture-timeout
      (fn [context mutants]
        (let [body (first (filter #(and (= "width" (:def %)) (= :body (:swap %))) mutants))
              numeric (first (filter #(and (= "width" (:def %)) (= :number (:swap %))) mutants))]
          (when expanded? (quietly-run context [numeric]))
          (let [result (first (:results (quietly-run context [body])))]
            (is (= :failed (:outcome result)))
            (is (= 'mutacio.fixtures.fast-test/shared (:killed-by result)))
            (is (true? (:own-tests-passed? result)) (str "expanded: " expanded?))))))))

;; A retried first stage marks the mutant as retried, but the timeout it records is the one of the run that decided it.
(deftest an-expanded-run-keeps-its-own-timeout-after-a-retried-first-stage
  (let [stage-runs (atom [{:outcome :passed
                           :retried? true
                           :timeout-ms 11400
                           :ms 1}
                          {:outcome :timeout
                           :timeout-ms 8300
                           :ms 2}])]
    (with-redefs [run/test-plan (fn [& _] {:kind :subset
                                           :tests '[a/one a/two]
                                           :checked-count 1
                                           :stages [{:kind :subset
                                                     :tests '[a/one]}
                                                    {:tests '[a/two]}]})
                  run/next-test-plan (fn [_ _ plan] (assoc plan :checked-count 2))
                  run/run-mutant-stage (fn [& _] (let [[run & more] @stage-runs]
                                                   (reset! stage-runs more)
                                                   run))]
      (let [result (first (:results (run/run-batch {} [{:def "f"}])))]
        (is (= :timeout (:outcome result)))
        (is (:retried? result))
        (is (= 8300 (:timeout-ms result)))))))

(deftest coverage-does-not-wrap-an-imported-class
  (fixtures/with-project "labels"
    #(is (false? (run/wrappable? String)))))

(deftest coverage-does-not-wrap-an-unbound-var
  (fixtures/with-project "labels"
    #(is (false? (run/wrappable? (intern 'mutacio.fixtures.target 'not-yet-bound))))))

(deftest baseline-sums-the-stages-of-both-recordings
  (fixtures/with-project "recording-baseline"
    (fn []
      (let [recordings (atom [])
            coverage run/coverage
            result (with-redefs [run/coverage (fn [& args]
                                                (let [result (apply coverage args)]
                                                  (swap! recordings conj (:recording-stages result))
                                                  result))]
                     (run/baseline 'mutacio.fixtures.target ["label"] '[mutacio.fixtures.target-test] nil))]
        (is (= 2 (count @recordings)))
        (is (= (apply merge-with + @recordings) (:baseline-recording-stages result)))
        (is (nat-int? (get-in result [:baseline-stages :retry-restore-ms])))
        (is (<= (:ms result) (get-in result [:baseline-stages :recording-ms])))
        (is (not (contains? (:baseline-stages result) :plain-ms)))))))

(deftest baseline-times-the-plain-fallback-after-both-recordings
  (fixtures/with-project "stored-function"
    (fn []
      (let [recordings (atom [])
            coverage run/coverage
            result (with-redefs [run/coverage (fn [& args]
                                                (let [result (apply coverage args)]
                                                  (swap! recordings conj (:recording-stages result))
                                                  result))]
                     (run/baseline 'mutacio.fixtures.target ["label"] '[mutacio.fixtures.target-test] nil))]
        (is (= 2 (count @recordings)))
        (is (= (apply merge-with + @recordings) (:baseline-recording-stages result)))
        (is (nat-int? (get-in result [:baseline-stages :recording-ms])))
        (is (nat-int? (get-in result [:baseline-stages :retry-restore-ms])))
        (is (<= (:ms result) (get-in result [:baseline-stages :plain-ms])))
        (is (empty? (get-in result [:covered :recorded])))))))

(deftest coverage-times-wrapping-tests-and-restoring
  (fixtures/with-project "labels"
    (fn []
      (let [alter-root alter-var-root
            run-tests run/run-tests
            result (with-redefs [alter-var-root (fn [& args] (Thread/sleep 20) (apply alter-root args))
                                 run/run-tests (fn [& args] (Thread/sleep 30) (apply run-tests args))]
                     (run/coverage 'mutacio.fixtures.target ["label"] '[mutacio.fixtures.target-test] 10000))
            stages (:recording-stages result)]
        (is (= :passed (:outcome result)))
        (is (<= 20 (:wrap-ms stages)))
        (is (<= 20 (:unwrap-ms stages)))
        (is (= (->> result :test-ms vals (reduce +)) (:tests-ms stages)))
        (is (<= 30 (:fixtures-and-test-overhead-ms stages)))))))

(def ^:private job-test-nss '[mutacio.fixtures.target-test mutacio.fixtures.job-once-test mutacio.fixtures.job-hook-test])
(def ^:private job-targets {'mutacio.fixtures.target ["label" "fixture" "unused"]})

(defn- with-job-project [f]
  (fixtures/with-namespaces "baseline-jobs" (cons 'mutacio.fixtures.target job-test-nss) f))

(deftest serial-job-preserves-the-existing-baseline-record
  (with-job-project
    (fn []
      (let [legacy (run/baseline job-targets job-test-nss nil)
            job (run/baseline job-targets (run/namespace-job job-test-nss) nil)]
        (is (= (dissoc (:covered legacy) :test-ms) (dissoc (:covered job) :test-ms)))
        (is (= (:captured-functions legacy) (:captured-functions job)))
        (is (nil? (:note job)))
        (is (= 6 (get-in job [:covered :test-count])))
        (is (= '#{[mutacio.fixtures.target unused] [mutacio.fixtures.target label] [mutacio.fixtures.target fixture]}
               (get-in job [:covered :recorded])))
        (is (not (contains? (get-in job [:covered :test-ms]) 'mutacio.fixtures.job-hook-test/uncalled)))))))

(deftest sequential-single-test-jobs-merge-to-the-serial-record
  (with-job-project
    (fn []
      (let [serial (run/baseline job-targets job-test-nss nil)
            _ (reset! @(ns-resolve 'mutacio.fixtures.target 'events) [])
            {:keys [baseline-stages]
             :as plan} (run/plan-jobs job-test-nss 4 {})
            merged (run/baseline job-targets plan nil)]
        (is (= (dissoc (:covered serial) :test-ms) (dissoc (:covered merged) :test-ms)))
        (is (= '#{mutacio.fixtures.target-test/inner mutacio.fixtures.target-test/outer
                  mutacio.fixtures.job-once-test/first-test mutacio.fixtures.job-once-test/second-test mutacio.fixtures.job-hook-test/chosen}
               (get-in merged [:covered :tests ['mutacio.fixtures.target 'label]])))
        (is (= 3 (count @@(ns-resolve 'mutacio.fixtures.target 'events))))
        (is (= 4 (count (:baseline-job-times merged))))
        (is (every? nat-int? (vals baseline-stages)))
        (is (every? nat-int? (map :work-ms (:baseline-job-times merged))))
        (is (contains? (:baseline-stages merged) :merge-ms))
        (is (contains? (:baseline-stages merged) :jobs-ms))))))

(deftest wrapping-the-full-inventory-keeps-a-nested-unassigned-test-identity
  (with-job-project
    (fn []
      (let [result (run/coverage job-targets (run/test-job job-test-nss '[mutacio.fixtures.target-test/outer]) 10000)]
        (is (= :passed (:outcome result)))
        (is (= 6 (:test-count result)))
        (is (= '#{mutacio.fixtures.target-test/outer mutacio.fixtures.target-test/inner}
               (get-in result [:tests ['mutacio.fixtures.target 'label]])))))))

(deftest empty-jobs-run-no-tests
  (with-job-project
    (fn []
      (doseq [job [(run/test-job job-test-nss []) (run/namespace-job job-test-nss [])
                   {:type :batch
                    :test-nss job-test-nss
                    :jobs []}]]
        (let [result (run/baseline job-targets job nil)]
          (is (= {} (get-in result [:covered :tests])))
          (is (= {} (get-in result [:covered :test-ms])))
          (is (= 6 (get-in result [:covered :test-count])))))
      (is (empty? @@(ns-resolve 'mutacio.fixtures.target 'events))))))

(deftest a-list-of-jobs-can-be-recorded-in-one-coverage-attempt
  (with-job-project
    (fn []
      (let [result (run/coverage job-targets [(run/test-job job-test-nss '[mutacio.fixtures.target-test/outer])
                                              (run/test-job job-test-nss '[mutacio.fixtures.target-test/inner])] 10000)]
        (is (= :passed (:outcome result)))
        (is (= 2 (count @@(ns-resolve 'mutacio.fixtures.target 'events))))
        (is (= 6 (:test-count result)))))))

(deftest recording-retries-only-the-assigned-job-and-replaces-failed-calls
  (fixtures/with-project "baseline-job-retries"
    (fn []
      (let [result (run/baseline {'mutacio.fixtures.target ["label" "first-attempt" "accepted-attempt"]}
                                 (run/test-job '[mutacio.fixtures.target-test] '[mutacio.fixtures.target-test/labels]) nil)]
        (is (= 2 @@(ns-resolve 'mutacio.fixtures.target-test 'runs)))
        (is (zero? @@(ns-resolve 'mutacio.fixtures.target-test 'unrelated-runs)))
        (is (some? (:retry-note result)))
        (is (not (contains? (get-in result [:covered :tests]) '[mutacio.fixtures.target first-attempt])))
        (is (= '#{mutacio.fixtures.target-test/labels}
               (get-in result [:covered :tests '[mutacio.fixtures.target accepted-attempt]])))))))

(deftest plain-fallback-runs-only-its-job-and-disables-selection-globally
  (fixtures/with-project "baseline-job-retries"
    (fn []
      (reset! @(ns-resolve 'mutacio.fixtures.target-test 'settings) {:fail-runs #{1 2}})
      (let [nss '[mutacio.fixtures.target-test]
            jobs [(assoc (run/test-job nss '[mutacio.fixtures.target-test/unrelated]) :id :other)
                  (assoc (run/test-job nss '[mutacio.fixtures.target-test/labels]) :id :fallback)]
            result (run/baseline {'mutacio.fixtures.target ["label"]} jobs nil)]
        (is (= 3 @@(ns-resolve 'mutacio.fixtures.target-test 'runs)))
        (is (= 1 @@(ns-resolve 'mutacio.fixtures.target-test 'unrelated-runs)))
        (is (= #{} (get-in result [:covered :recorded])))
        (is (= {} (get-in result [:covered :tests])))
        (is (= 2 (get-in result [:covered :test-count])))
        (is (= '#{mutacio.fixtures.target-test/labels mutacio.fixtures.target-test/unrelated}
               (-> result (get-in [:covered :test-ms]) keys set)))
        (is (str/includes? (:note result) "Job :fallback"))))))

(deftest a-failed-plain-job-stops-the-baseline
  (fixtures/with-project "baseline-job-retries"
    (fn []
      (reset! @(ns-resolve 'mutacio.fixtures.target-test 'settings) {:fail-runs #{1 2}
                                                                     :fail-plain? true})
      (let [nss '[mutacio.fixtures.target-test]
            jobs [(assoc (run/test-job nss '[mutacio.fixtures.target-test/labels]) :id 0)
                  (assoc (run/test-job nss '[mutacio.fixtures.target-test/unrelated]) :id 1)]]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"The tests fail before any mutation"
                              (run/baseline {'mutacio.fixtures.target ["label"]} jobs nil)))
        (is (zero? @@(ns-resolve 'mutacio.fixtures.target-test 'unrelated-runs)))))))

(def ^:private merge-inventory [{:ns 'example.a
                                 :tests '[example.a/first-test example.a/second-test]
                                 :whole? false}])
(def ^:private merge-jobs [(assoc (run/test-job '[example.a] '[example.a/first-test]) :id :first)
                           (assoc (run/test-job '[example.a] '[example.a/second-test]) :id :second)])

(defn- accepted-job [id ms test-sym]
  {:id id
   :baseline {:ms ms
              :captured-functions []
              :covered {:tests {['target 'called] #{test-sym}}
                        :recorded #{['target 'called] ['target 'uncalled]}
                        :reached-outside #{}
                        :hooked? false
                        :test-count 2
                        :test-ms {test-sym 3}}}})

(defn- accepted-jobs []
  [(accepted-job :first 700 'example.a/first-test) (accepted-job :second 700 'example.a/second-test)])

(deftest merging-unions-calls-and-intersects-recordable-definitions
  (let [records (-> (accepted-jobs)
                    (assoc-in [0 :baseline :covered :reached-outside] #{['target 'fixture]})
                    (assoc-in [1 :baseline :covered :recorded] #{['target 'uncalled]})
                    (assoc-in [1 :baseline :covered :hooked?] true))
        merged (run/merge-baselines merge-inventory merge-jobs records)]
    (is (= '#{example.a/first-test example.a/second-test} (get-in merged [:covered :tests ['target 'called]])))
    (is (= #{['target 'uncalled]} (get-in merged [:covered :recorded])))
    (is (= #{['target 'fixture]} (get-in merged [:covered :reached-outside])))
    (is (true? (get-in merged [:covered :hooked?])))
    (is (= 2 (get-in merged [:covered :test-count])))
    (is (= 1400 (:ms merged)))))

(deftest nested-timing-keys-notes-and-captures-merge-in-manifest-order
  (let [records (-> (accepted-jobs)
                    (assoc-in [0 :baseline :covered :test-ms] {'example.a/first-test 1.0e16
                                                               'example.a/nested 2})
                    (assoc-in [1 :baseline :covered :test-ms] {'example.a/first-test 1
                                                               'example.a/nested 3})
                    (assoc-in [0 :baseline :retry-note] "first retry")
                    (assoc-in [1 :baseline :retry-note] "second retry")
                    (assoc-in [0 :baseline :captured-functions] '[[holder/z target/z] [holder/a target/a]])
                    (assoc-in [1 :baseline :captured-functions] '[[holder/a target/a]]))
        result (run/merge-baselines merge-inventory merge-jobs records)]
    (is (= result (run/merge-baselines merge-inventory merge-jobs (reverse records))))
    (is (= 5 (get-in result [:covered :test-ms 'example.a/nested])))
    (is (= "Job :first: first retry\nJob :second: second retry" (:retry-note result)))
    (is (= '[[holder/a target/a] [holder/z target/z]] (:captured-functions result)))
    (is (= [:first :second] (mapv :id (:capture-provenance result))))))

(deftest a-missing-job-produces-no-baseline
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"missing"
                        (run/merge-baselines merge-inventory merge-jobs (take 1 (accepted-jobs))))))

(deftest duplicate-job-records-produce-no-baseline
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"duplicate"
                        (run/merge-baselines merge-inventory merge-jobs (conj (accepted-jobs) (first (accepted-jobs)))))))

(deftest duplicate-top-level-test-assignment-is-rejected
  (let [jobs (assoc-in merge-jobs [1 :tests] '[example.a/first-test example.a/second-test])]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"exactly once"
                          (run/merge-baselines merge-inventory jobs (accepted-jobs))))))

(deftest unknown-or-unassigned-tests-are-rejected
  (doseq [tests ['[] '[example.a/unknown]]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"exactly once"
                          (run/merge-baselines merge-inventory (assoc-in merge-jobs [1 :tests] tests) (accepted-jobs))))))

(deftest duplicate-job-identities-are-rejected
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"distinct job IDs"
                        (run/merge-baselines merge-inventory (assoc-in merge-jobs [1 :id] :first) (accepted-jobs)))))

(deftest a-failed-job-record-is-rejected
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"failed"
                        (run/merge-baselines merge-inventory merge-jobs (assoc-in (accepted-jobs) [1 :baseline :outcome] :failed)))))

(deftest accepted-work-at-or-above-the-default-limit-stops-setup
  (doseq [limit [1000 1400]]
    (try
      (run/merge-baselines merge-inventory merge-jobs (accepted-jobs) {:baseline-limit limit})
      (is false
          "The accepted work must stop setup.")
      (catch clojure.lang.ExceptionInfo e
        (is (:mutacio.error/setup (ex-data e)))
        (is (= (str "The tests ran past " limit " ms before any mutation. Raise --baseline-timeout.") (ex-message e)))))))

(deftest accepted-work-below-the-default-limit-passes
  (is (= 1400 (:ms (run/merge-baselines merge-inventory merge-jobs (accepted-jobs) {:baseline-limit 1401}))))
  (is (= 1400 (:ms (run/merge-baselines merge-inventory merge-jobs (accepted-jobs) {:baseline-limit 1000
                                                                                    :timeout-ms 1000})))))

(deftest a-serial-job-keeps-its-test-thread-limit-instead-of-the-sum-check
  (let [job (assoc (run/namespace-job '[example.a]) :id :serial)
        record (accepted-job :serial 1400 'example.a/first-test)]
    (is (= 1400 (:ms (run/merge-baselines merge-inventory [job] [record] {:baseline-limit 1000}))))))

(deftest a-plain-job-clears-all-calls-but-keeps-accepted-times-and-conservative-flags
  (let [records (-> (accepted-jobs)
                    (assoc-in [0 :baseline :note] "plain fallback")
                    (assoc-in [1 :baseline :covered :hooked?] true)
                    (assoc-in [1 :baseline :covered :reached-outside] #{['target 'fixture]}))
        result (run/merge-baselines merge-inventory merge-jobs records)]
    (is (= #{} (get-in result [:covered :recorded])))
    (is (= {} (get-in result [:covered :tests])))
    (is (= 2 (get-in result [:covered :test-count])))
    (is (= {'example.a/first-test 3
            'example.a/second-test 3}
           (get-in result [:covered :test-ms])))
    (is (true? (get-in result [:covered :hooked?])))
    (is (= #{['target 'fixture]} (get-in result [:covered :reached-outside])))
    (is (str/includes? (:note result) "Job :first: plain fallback"))
    (is (str/includes? (:note result) "all 2 tests"))))

(def ^:private packing-inventory
  [{:ns 'a
    :tests '[a/slow a/medium a/new a/fast]
    :whole? false}
   {:ns 'once
    :tests '[once/a once/b]
    :whole? true}
   {:ns 'hook
    :tests '[hook/a hook/uncalled]
    :whole? true}])

(defn- assignments [inventory jobs]
  (mapv #(vec (run/assigned-tests inventory %)) jobs))

(deftest packing-by-time-keeps-fixture-units-and-assigns-missing-times
  (let [hints {'a/slow 100
               'a/medium 50
               'a/fast 5
               'once/a 40
               'once/b 40
               'hook/a 5
               'old/gone 900}
        jobs (run/pack-jobs packing-inventory 2 hints)]
    (is (= '[[a/slow a/new a/fast hook/a hook/uncalled] [a/medium once/a once/b]] (assignments packing-inventory jobs)))
    (is (= (frequencies (mapcat :tests packing-inventory)) (frequencies (mapcat identity (assignments packing-inventory jobs)))))
    (is (= jobs (run/pack-jobs packing-inventory 2 hints)))
    (is (= 2 (->> jobs (mapcat :jobs) (filter #(= :namespaces (:type %))) count)))))

(deftest packing-without-hints-balances-by-count
  (let [inventory [{:ns 'a
                    :tests '[a/one a/two a/three a/four a/five]
                    :whole? false}]
        jobs (run/pack-jobs inventory 2 nil)]
    (is (= '[[a/one a/three a/five] [a/two a/four]] (assignments inventory jobs)))
    (is (= [3 2] (mapv count (assignments inventory jobs))))))

(deftest packing-with-stale-hints-still-assigns-every-test-once
  (let [jobs (run/pack-jobs packing-inventory 12 {'gone/test 300})]
    (is (= 12 (count jobs)))
    (is (= (frequencies (mapcat :tests packing-inventory)) (frequencies (mapcat identity (assignments packing-inventory jobs)))))))

(deftest a-test-job-cannot-span-namespaces
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"one namespace" (run/test-job '[a b] '[a/one b/two]))))

(deftest packing-rejects-a-nonpositive-job-count
  (doseq [n [0 -1 1.5]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"positive" (run/pack-jobs packing-inventory n {})))))

(deftest accepted-job-work-includes-once-and-each-fixtures
  (with-job-project
    (fn []
      (reset! @(ns-resolve 'mutacio.fixtures.target 'fixture-ms) 40)
      (let [plan (run/plan-jobs job-test-nss 3 {})
            result (run/baseline job-targets plan nil)]
        (is (<= 120 (:ms result)))
        (is (<= 117 (->> result :baseline-job-times (map :accepted-ms) (reduce +))))
        (is (= 3 (count @@(ns-resolve 'mutacio.fixtures.target 'events))))))))

(deftest failed-attempt-work-is-separate-from-accepted-job-times
  (fixtures/with-project "baseline-job-retries"
    (fn []
      (let [nss '[mutacio.fixtures.target-test]
            coverage run/coverage
            attempts (atom [])
            result (with-redefs [run/coverage (fn [& args]
                                                (let [result (apply coverage args)]
                                                  (swap! attempts conj result)
                                                  result))]
                     (run/baseline {'mutacio.fixtures.target ["label"]} (run/plan-jobs nss 2 {}) nil))]
        (is (= 3 (count @attempts)))
        (is (= (apply merge-with + (map :test-ms (filter #(= :passed (:outcome %)) @attempts)))
               (get-in result [:covered :test-ms])))
        (is (= 2 (count (:baseline-job-times result))))
        (is (false? (:baseline-timing-hints? result)))
        (is (every? #(<= (:accepted-ms %) (:work-ms %)) (:baseline-job-times result)))))))

(deftest a-job-manifest-with-different-loaded-inventories-stops-before-tests
  (with-job-project
    (fn []
      (let [jobs (assoc-in (run/pack-jobs (run/test-inventory job-test-nss) 2 {}) [1 :test-nss] [])]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"same full inventory" (run/baseline job-targets jobs nil)))
        (is (empty? @@(ns-resolve 'mutacio.fixtures.target 'events)))))))

(deftest a-whole-namespace-cannot-be-replaced-with-test-var-execution
  (let [inventory [{:ns 'hook
                    :tests '[hook/a hook/b]
                    :whole? true}]
        job (assoc (run/test-job '[hook] '[hook/a hook/b]) :id 0)]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"must run whole" (run/merge-baselines inventory [job] [])))))

(deftest a-hook-with-no-test-vars-still-gets-a-namespace-job
  (let [inventory [{:ns 'hook
                    :tests []
                    :whole? true}]
        jobs (run/pack-jobs inventory 2 {})]
    (is (= [1 0] (mapv (comp count :jobs) jobs)))
    (is (= :namespaces (get-in jobs [0 :jobs 0 :type])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"must run whole" (run/merge-baselines inventory [(assoc (run/test-job '[hook] []) :id 0)] [])))))

(deftest a-malformed-accepted-record-is-a-setup-error
  (doseq [[path value] [[[:covered :recorded] nil] [[:covered :test-ms] nil] [[:ms] ##Inf]]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"baseline job failed"
                          (run/merge-baselines merge-inventory merge-jobs (update-in (accepted-jobs) [0 :baseline] assoc-in path value))))))

(deftest an-ordered-job-list-gets-stable-default-identities
  (fixtures/with-project "labels"
    (fn []
      (let [nss '[mutacio.fixtures.target-test]
            result (run/baseline {'mutacio.fixtures.target ["label"]}
                                 [(run/test-job nss '[mutacio.fixtures.target-test/labels]) (run/test-job nss [])] nil)]
        (is (= [0 1] (mapv :id (:baseline-job-times result))))
        (is (= 1 (get-in result [:covered :test-count])))))))

(deftest floating-test-times-sum-in-manifest-order-with-three-arrivals
  (let [inventory (update-in merge-inventory [0 :tests] conj 'example.a/third-test)
        jobs (conj merge-jobs (assoc (run/test-job '[example.a] '[example.a/third-test]) :id :third))
        records (-> (accepted-jobs)
                    (conj (accepted-job :third 700 'example.a/third-test))
                    (assoc-in [0 :baseline :covered :test-ms] {'example.a/first-test 1.0e16})
                    (assoc-in [1 :baseline :covered :test-ms] {'example.a/first-test 1})
                    (assoc-in [2 :baseline :covered :test-ms] {'example.a/first-test 1}))
        result (run/merge-baselines inventory jobs records)]
    (is (= result (run/merge-baselines inventory jobs (reverse records))))
    (is (zero? (compare 1.0e16 (get-in result [:covered :test-ms 'example.a/first-test]))))))

(deftest baseline-timeout-applies-to-the-recording-retry-and-plain-run
  (fixtures/with-project "recording-baseline"
    (fn []
      (reset! @(ns-resolve 'mutacio.fixtures.target-test 'settings) {:slow-runs #{1 2}
                                                                     :slow-plain? true})
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"^The tests ran past 50 ms before any mutation\. Raise --baseline-timeout\.$"
                            (run/baseline 'mutacio.fixtures.target ["label"] '[mutacio.fixtures.target-test]
                                          {:baseline-timeout 50
                                           :timeout 2000})))
      (is (= 3 @@(ns-resolve 'mutacio.fixtures.target-test 'runs))))))

(deftest explicit-timeout-alone-keeps-its-baseline-limit-and-message
  (fixtures/with-project "recording-baseline"
    (fn []
      (reset! @(ns-resolve 'mutacio.fixtures.target-test 'settings) {:slow-runs #{1 2}
                                                                     :slow-plain? true})
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"^The tests ran past 50 ms before any mutation\. Raise --timeout\.$"
                            (run/baseline 'mutacio.fixtures.target ["label"] '[mutacio.fixtures.target-test] 50)))
      (is (= 3 @@(ns-resolve 'mutacio.fixtures.target-test 'runs))))))

(deftest baseline-timeout-can-recover-a-slow-first-recording
  (fixtures/with-project "recording-baseline"
    (fn []
      (reset! @(ns-resolve 'mutacio.fixtures.target-test 'settings) {:slow-runs #{1}})
      (let [{:keys [retry-note ms note]}
            (run/baseline 'mutacio.fixtures.target ["label"] '[mutacio.fixtures.target-test] {:baseline-timeout 50})]
        (is (= 2 @@(ns-resolve 'mutacio.fixtures.target-test 'runs)))
        (is (str/includes? retry-note "ran past 50 ms"))
        (is (< ms 50))
        (is (nil? note))))))

(deftest merged-baselines-use-the-baseline-timeout-even-with-an-explicit-timeout
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"past 1400 ms.*Raise --baseline-timeout"
                        (run/merge-baselines merge-inventory merge-jobs (accepted-jobs)
                                             {:baseline-timeout 1400
                                              :timeout-ms 2000})))
  (is (= 1400 (:ms (run/merge-baselines merge-inventory merge-jobs (accepted-jobs)
                                        {:baseline-timeout 1401
                                         :timeout-ms 1000})))))

(deftest baseline-failed-work-is-separate-from-the-accepted-attempt
  (let [attempts (atom []) replies (atom [{:outcome :failed
                                           :ms 900
                                           :output "first failed"}
                                          {:outcome :passed
                                           :ms 900
                                           :tests {}
                                           :recorded #{}
                                           :reached-outside #{}
                                           :hooked? false
                                           :test-count 0
                                           :test-ms {}}])]
    (with-redefs-fn {#'run/timed (fn [f] (f))
                     #'run/coverage (fn [_ _ limit] (swap! attempts conj limit)
                                      (let [reply (first @replies)] (swap! replies next) reply))}
      #(let [result (run/baseline {} [] {:timeout 1000})]
         (is (= [1000 1000] @attempts))
         (is (= 900 (:ms result)))
         (is (= 900 (:baseline-failed-work-ms result)))
         (is (string? (:retry-note result)))))))

(deftest baseline-plain-fallback-keeps-both-failed-attempt-times
  (with-redefs-fn {#'run/timed (fn [f] (f))
                   #'run/coverage (fn [& _] {:outcome :failed
                                             :ms 7
                                             :output "recording failed"
                                             :test-count 0})
                   #'run/run-job (fn [_ limit _] (is (= 13 limit)) {:outcome :passed
                                                                    :ms 3
                                                                    :test-ms {}})}
    #(let [result (run/baseline {} [] {:baseline-timeout 13})]
       (is (= 3 (:ms result))) (is (= 14 (:baseline-failed-work-ms result)))
       (is (= #{} (get-in result [:covered :recorded]))) (is (string? (:note result))))))

(deftest failed-plain-work-has-timings-but-no-accepted-record
  (doseq [outcome [:failed :timeout]]
    (with-redefs-fn {#'run/timed (fn [f] (f))
                     #'run/coverage (fn [& _] {:outcome :failed
                                               :ms 7
                                               :output "recording failed"
                                               :test-count 0})
                     #'run/run-job (fn [& _] {:outcome outcome
                                              :ms 3
                                              :output "plain failed"})}
      #(let [error (try (run/baseline {} [] {:baseline-timeout 13}) nil (catch clojure.lang.ExceptionInfo e e))]
         (is (some? error)) (is (= 17 (:baseline-failed-work-ms (ex-data error))))
         (is (not (contains? (ex-data error) :ms)))))))

(deftest stuck-attempt-and-default-timeout-stop-without-another-attempt
  (doseq [[outcome stuck? options] [[:timeout false {}] [:failed true {:timeout 13}] [:timeout true {:baseline-timeout 13}]]]
    (let [calls (atom 0)]
      (with-redefs-fn {#'run/timed (fn [f] (f))
                       #'run/coverage (fn [& _] (swap! calls inc) {:outcome outcome
                                                                   :ms 7
                                                                   :output "failed"})
                       #'run/stuck? (constantly stuck?)}
        #(let [error (try (run/baseline {} [] options) nil (catch clojure.lang.ExceptionInfo e e))]
           (is (some? error)) (is (= 1 @calls))
           (is (= 7 (:baseline-failed-work-ms (ex-data error)))))))))

(deftest failure-times-add-nested-phases-and-keep-the-cause
  (let [cause (ex-info "setup failed" {:baseline-stages {:load-ms 2
                                                         :jobs-ms 3}
                                       :kept true})
        error (try (run/with-failure-times (atom {:load-ms 4.9
                                                  :stop-ms 1.9}) #(throw cause)) nil
                   (catch clojure.lang.ExceptionInfo e e))]
    (is (= {:load-ms 6
            :jobs-ms 3
            :stop-ms 1}
           (:baseline-stages (ex-data error))))
    (is (true? (:kept (ex-data error))))
    (is (identical? cause (ex-cause error)))
    (is (= :passed (run/with-failure-times (atom {}) (constantly :passed))))))

(deftest test-start-observer-sees-namespace-and-tests-through-output-capture
  (fixtures/with-project "labels"
    (fn []
      (let [starts (atom [])
            result (binding [run/*test-start!* #(swap! starts conj %)]
                     (run/run-tests '[mutacio.fixtures.target-test] 1000))]
        (try
          (is (nil? (:thread result)))
          (is (= :passed (:outcome result)))
          (is (= 'mutacio.fixtures.target-test (first @starts)))
          (is (= (set (map symbol (run/test-vars-of '[mutacio.fixtures.target-test]))) (set (rest @starts))))
          (is (= (count @starts) (count (set @starts))))
          (finally (let [^Thread thread (:thread result)]
                     (when thread
                       (.interrupt thread)
                       (.join thread 1000))
                     (is (not (some-> thread .isAlive))))))))))

(deftest retry-observer-gets-the-recording-failure-for-both-next-attempts
  (let [reasons (atom [])]
    (with-redefs [run/coverage (fn [& _] {:outcome :failed
                                          :output "assertion detail"
                                          :test-count 0})]
      (binding [run/*baseline-retry!* #(swap! reasons conj [% run/*baseline-retry-reason*])]
        (run/baseline {} [] {})))
    (is (= [2 3] (mapv first @reasons)))
    (doseq [[_ reason] @reasons] (is (str/includes? reason "assertion detail")))))

(deftest measured-times-are-whole-at-their-source-including-failure
  (let [times (atom {})]
    (is (= :ok (run/time-stage! times :work-ms (constantly :ok))))
    (is (thrown-with-msg? Exception #"failed" (run/time-stage! times :work-ms #(throw (Exception. "failed")))))
    (is (nat-int? (:work-ms @times)))
    (is (nat-int? (:ms (run/timed (constantly {})))))
    (let [failure (try (run/with-failure-times times #(throw (ex-info "failed" {}))) nil
                       (catch Exception e e))]
      (is (every? nat-int? (vals (:baseline-stages (ex-data failure)))))))
  (fixtures/with-project "labels"
    (fn []
      (let [record (run/baseline {'mutacio.fixtures.target ["label"]} '[mutacio.fixtures.target-test] 1000)]
        (is (nat-int? (:ms record)))
        (doseq [times [(:baseline-stages record) (:baseline-recording-stages record) (get-in record [:covered :test-ms])]]
          (is (seq times))
          (is (every? nat-int? (vals times))))))))

(deftest failed-plain-baseline-identifies-the-test-and-timeouts-have-their-own-kind
  (doseq [[outcome expected-kind expected-test expected-output-count]
          [[:failed :test 'app-test/fails 1] [:timeout :timeout nil 0]]]
    (with-redefs-fn {#'run/coverage (fn [& _] {:outcome :failed
                                               :test-count 1})
                     #'run/run-job (fn [& _] {:outcome outcome
                                              :killed-by 'app-test/fails
                                              :output "assertion output"})}
      #(let [failure (try (run/baseline {} [] {:baseline-timeout 100}) nil (catch Exception e e))]
         (is (= expected-kind (:baseline-failure-kind (ex-data failure))))
         (is (= expected-test (:baseline-failed-test (ex-data failure))))
         (is (= expected-output-count (count (re-seq #"assertion output" (ex-message failure)))))))))

(deftest worker-timeout-observer-sees-the-blocked-test-thread-before-interrupt
  (let [queue (java.util.concurrent.LinkedBlockingQueue.) frames (atom nil) ended (promise)
        interrupt run/interrupt-test-thread!]
    (with-redefs-fn {#'run/execute-job! (fn [_] (try (.take queue) (finally (deliver ended true))))
                     #'run/interrupt-test-thread! (fn [thread]
                                                    (is (seq @frames))
                                                    (is (some #(= "java.util.concurrent.LinkedBlockingQueue" (.getClassName ^StackTraceElement %)) @frames))
                                                    (interrupt thread))}
      #(binding [run/*test-timeout!* (fn [stack] (reset! frames stack))]
         (let [result (run/run-tests [] 200 (run/test-job [] []))]
           (try
             (is (= :timeout (:outcome result)))
             (is (true? (deref ended 500 false)))
             (finally
               (let [^Thread thread (:thread result)]
                 (when thread
                   (.interrupt thread)
                   (.join thread 500))
                 (is (not (some-> thread .isAlive)))))))))))

(deftest timeout-observer-is-unset-for-ordinary-runs-and-quiet-on-a-pass
  (is (nil? run/*test-timeout!*))
  (with-redefs-fn {#'run/execute-job! (fn [_])}
    #(binding [run/*test-timeout!* (fn [_] (throw (AssertionError. "a passing test has no timeout stack")))]
       (is (= :passed (:outcome (run/run-tests [] 500 (run/test-job [] []))))))))

(deftest retry-observer-receives-full-output-while-console-notes-stay-short
  (let [output (str/join "\n" (map #(str "line " %) (range 70))) reasons (atom []) calls (atom 0)]
    (with-redefs [run/coverage (fn [& _] (if (= 1 (swap! calls inc))
                                           {:outcome :failed
                                            :killed-by 'app-test/fails
                                            :output output}
                                           {:outcome :passed
                                            :tests {}
                                            :recorded #{}
                                            :reached-outside #{}
                                            :hooked? false
                                            :test-count 0
                                            :test-ms {}}))]
      (binding [run/*baseline-retry!* (fn [_] (swap! reasons conj run/*baseline-retry-reason*))]
        (let [record (run/baseline {} [] 1000)]
          (is (= [(str "test app-test/fails failed.\n" output)] @reasons))
          (is (not (str/includes? (:retry-note record) "line 69")))
          (is (str/includes? (:retry-note record) "more lines of its output left out")))))))

(deftest namespace-report-times-round-after-summing-legacy-fractional-test-times
  (is (= '{a-test 2
           b-test 0}
         (run/test-namespace-ms '{a-test/one 0.9
                                  a-test/two 1.9
                                  b-test/one 0.9}))))

(deftest trust-coverage-skips-only-uncovered-mutants
  (fixtures/with-project "retry-timeout"
    (fn []
      (doseq [[options kind expected calls expected-tests-run]
              [[{:trust-coverage true} :uncovered :no-coverage 0 {:tests-run? false}]
               [{} :uncovered :no-coverage 1 {}]
               [{:trust-coverage false} :uncovered :no-coverage 1 {}]
               [{:trust-coverage true} :every :passed 1 {}]
               [{:trust-coverage true} :subset :passed 1 {}]]]
        (let [runs (atom [])
              loads (atom 0)
              load-text run/load-text
              mutant (assoc (retry-mutant :body) :id "width/body")
              context (retry-context (assoc options :plans (atom {"width" {:kind kind}})))
              result (with-redefs [run/load-text (fn [& args] (swap! loads inc) (apply load-text args))]
                       (with-redefs-fn {#'run/run-stage (fn [_ plan _]
                                                          (swap! runs conj (:kind plan))
                                                          {:outcome :passed
                                                           :timeout-ms 1000})}
                         #(first (:results (run/run-batch context [mutant])))))]
          (is (= expected (:outcome result)) (str options kind))
          (is (= (repeat calls kind) @runs))
          (is (= (* 2 calls) @loads))
          (is (= "width/body" (:id result)))
          (is (nat-int? (:ms result)))
          (is (= expected-tests-run (select-keys result [:tests-run?])))
          (is (< (:ms result) 1000)))))))

(deftest trust-coverage-records-the-measured-time
  (let [calls (atom 0)]
    (with-redefs-fn {#'run/timed (fn [f] (swap! calls inc) (assoc (f) :ms 42))
                     #'run/test-plan (fn [& _] {:kind :uncovered})}
      #(is (= {:id "one"
               :outcome :no-coverage
               :tests-run? false
               :ms 42}
              (first (:results (run/run-batch {:trust-coverage true} [{:id "one"}]))))))
    (is (= 1 @calls))))

(deftest trace-test-times-include-active-outer-calls-and-whole-milliseconds
  (is (= {'done 7
          'active 5
          'nested 9}
         (run/observed-test-times {'done 7
                                   'active 2}
                                  {'done '()
                                   'active '(7000001)
                                   'nested '(9000000 1000000)}
                                  10000001))))

(deftest trace-counts-failed-tests-and-records-their-elapsed-time
  (fixtures/with-project "labels"
    (fn []
      (let [test (ns-resolve 'mutacio.fixtures.target-test 'labels)]
        (alter-meta! test assoc :test #(clojure.test/is false))
        (let [result (run/run-tests '[mutacio.fixtures.target-test] 1000)]
          (try
            (is (= :failed (:outcome result)))
            (is (= 1 (:test-count result)))
            (is (nat-int? (get-in result [:test-ms 'mutacio.fixtures.target-test/labels])))
            (finally
              (let [^Thread thread (:thread result)]
                (when thread
                  (.interrupt thread)
                  (.join thread 1000))
                (is (not (some-> thread .isAlive)))))))))))

(deftest trace-records-checked-stages-and-mutant-executions-in-order
  (with-redefs [run/baseline (fn [& _]
                               {:covered {:recorded #{"width"}
                                          :test-count 4
                                          :tests {"width" '#{mutacio.fixtures.fast-test/a-number
                                                             mutacio.fixtures.fast-test/b-number
                                                             mutacio.fixtures.slow-test/exact-width}}}})]
    (with-staged-project
      (fn [context mutants]
        (let [trace (atom {})
              entries (atom [])
              add-step report/add-trace-step
              run-tests run/run-tests
              context (assoc context :timeout-ms 1000 :fixed-timeout? true :trace trace :trace-origin-ms (- (System/currentTimeMillis) 200))]
          (with-redefs [run/run-tests (fn [& args]
                                        (update (apply run-tests args) :test-ms
                                                (fn [times] (update-vals times (constantly 1)))))
                        report/add-trace-step (fn [state step]
                                                (swap! entries conj step)
                                                (add-step state step))]
            (quietly-run context (map #(assoc % :id "width/number") (filter (fn [m] (= :number (:swap m))) mutants))))
          (is (= [:plan-check :mutant :plan-check :mutant] (mapv :kind @entries)))
          (is (= [2 2 3 3] (mapv :test-count @entries)))
          (is (= ["width" "width" "width" "width"] (mapv :def @entries)))
          (is (every? :mutant (filter #(= :mutant (:kind %)) @entries)))
          (is (= '[mutacio.fixtures.fast-test/a-number mutacio.fixtures.fast-test/a-number]
                 (mapv (comp :test :slowest-test) (drop 2 @entries))))
          (is (every? #(and (integer? (:ms %)) (<= 200 (:start-ms %))) @entries))
          (is (= 4 (->> @trace :small-steps vals (map :count) (reduce +)))))))))

(deftest trace-skips-a-mutant-when-its-plan-is-stuck
  (let [trace (atom {})
        mutant {:id "f/1"
                :def "f"}]
    (with-redefs [run/test-plan (fn [& _] {:kind :stuck})
                  run/run-mutant-stage* (fn [_ m] (assoc m :plan-stuck? true))]
      (is (= :plan-stuck (:stop-reason (run/run-batch {:trace trace
                                                       :trace-origin-ms 0}
                                                      [mutant]))))
      (is (= {} @trace)))))

(deftest trace-observes-continuations-retries-and-own-test-checks
  (let [trace (atom {})
        calls (atom 0)]
    (with-redefs [run/run-tests (fn [& _]
                                  (let [n (swap! calls inc)]
                                    {:outcome (if (= n 2) :timeout :passed)
                                     :test-count 1
                                     :test-ms {(symbol (str "test/" n)) n}}))]
      (report/trace-step! trace (System/currentTimeMillis) {:kind :baseline}
                          #(do (run/run-stage {:retry-plan {:timeout-ms 2}} {:timeout-ms 1} [{:timeout-ms 2}])
                               (run/own-tests-run {:test-nss '[own-test]} 'own-test nil 2)
                               (run/own-tests-run {:test-nss '[own-test]} 'own-test '[own-test/check] 2))))
    (is (= 5 @calls))
    (is (= 5 (get-in @trace [:steps 0 :test-count])))
    (is (= {:test (symbol "test" "5")
            :ms 5}
           (get-in @trace [:steps 0 :slowest-test])))))

(deftest trace-collector-stays-callable-while-report-functions-are-mutated
  (let [trace (atom {})]
    (with-redefs [run/run-tests (fn [& _] {:outcome :passed
                                           :test-ms {'a/check 8}})]
      (report/trace-step! trace (System/currentTimeMillis) {:kind :baseline}
                          #(with-redefs [report/observe-tests! (fn [& _] (throw (ex-info "mutated observer" {})))
                                         report/slowest-test (fn [& _] (throw (ex-info "mutated chooser" {})))]
                             (run/run-stage {} {:timeout-ms 1} nil))))
    (is (= {:test 'a/check
            :ms 8}
           (get-in @trace [:steps 0 :slowest-test])))))

(deftest trace-keeps-a-running-tests-time-when-it-times-out
  (fixtures/with-project "recording-baseline"
    (fn []
      (reset! @(ns-resolve 'mutacio.fixtures.target-test 'settings) {:pause-first-ms 2000})
      (let [result (run/run-tests '[mutacio.fixtures.target-test] 200 '[mutacio.fixtures.target-test/labels])]
        (try
          (is (= :timeout (:outcome result)))
          (is (= 1 (:test-count result)))
          (is (pos-int? (get-in result [:test-ms 'mutacio.fixtures.target-test/labels])))
          (finally
            (let [^Thread thread (:thread result)]
              (when thread
                (.interrupt thread)
                (.join thread 1000))
              (is (not (some-> thread .isAlive))))))))))

(deftest stages-use-cumulative-budgets-and-skip-budgets-a-unit-passes
  (let [tests '[a/a b/b c/c d/d e/e]
        split (fn [times] (mapv :tests (run/test-stages tests (zipmap tests times))))]
    (is (= '[[a/a] [b/b] [c/c] [d/d] [e/e]] (split [1000 9000 50000 120000 1])))
    (is (= '[[a/a] [b/b] [c/c] [d/d e/e]] (split [1000 9000 50000 60000 60000])))
    (is (= '[[a/a] [b/b c/c d/d e/e]] (split [200000 1 1 1 1])))
    (is (= '[[a/a] [b/b c/c] [d/d e/e]] (split [10000 20000 30000 1 1])))
    (is (= '[[a/a] [b/b] [c/c] [d/d e/e]] (split [2000 20000 200000 1 1])))
    (is (= [tests] (split [1 1 1 1 1])))
    (is (= [tests] (split [1000 9000 50000 120000])))
    (is (= [tests] (mapv :tests (run/test-stages tests {'a/a 1}))))
    (is (= '[[a/a b/b] [c/c d/d e/e]] (split [1000 0 9000 0 0])))))

(defn- with-more-stages
  [settings f]
  (fixtures/with-namespaces "more-stages"
    '[mutacio.fixtures.target mutacio.fixtures.setup-test mutacio.fixtures.checks-test mutacio.fixtures.target-test]
    (fn []
      (reset! @(resolve 'mutacio.fixtures.target/settings) (dissoc settings :loop-at :dependent?))
      (let [test-nss '[mutacio.fixtures.setup-test mutacio.fixtures.checks-test mutacio.fixtures.target-test]
            {:keys [covered]} (run/baseline 'mutacio.fixtures.target ["width"] test-nss 3000)
            context {:target 'mutacio.fixtures.target
                     :file "target.clj"
                     :test-nss test-nss
                     :timeout-ms 3000
                     :select? true
                     :covered (assoc covered :test-ms (zipmap '[mutacio.fixtures.checks-test/a
                                                                mutacio.fixtures.checks-test/b
                                                                mutacio.fixtures.checks-test/c
                                                                mutacio.fixtures.checks-test/d
                                                                mutacio.fixtures.checks-test/e
                                                                mutacio.fixtures.target-test/own] [10 10 10 10 10 500]))
                     :plans (atom {})
                     :plan-ms (atom {})
                     :plan-stages (atom {})}
            mutant (->> (forms/scope (fixtures/target-of "more-stages") {:defs ["width"]})
                        :selected
                        (filter #(= :number (:swap %)))
                        first)]
        (reset! @(resolve 'mutacio.fixtures.target/events) [])
        (reset! @(resolve 'mutacio.fixtures.target/ready) false)
        (reset! @(resolve 'mutacio.fixtures.target/settings) settings)
        (try
          (with-redefs [run/stage-budgets-ms [10 20 30 40]] (f context mutant))
          (finally
            (reset! @(resolve 'mutacio.fixtures.target/release) true)
            (let [^Thread thread @@(resolve 'mutacio.fixtures.target/loop-thread)]
              (when thread (.join thread 1000))
              (is (not (some-> thread .isAlive))))))))))

(deftest two-and-more-stages-agree-on-project-outcomes
  (doseq [[settings expected-stop expected-outcomes]
          [[{:kill-at :c} nil [:failed]]
           [{:dependent? true} nil [:passed]]
           [{:fail-check-at :c} nil [:passed]]
           [{:loop-at :c} :plan-stuck []]]]
    (let [run-project (fn [two?]
                        (with-more-stages settings
                          (fn [context mutant]
                            (let [run #(quietly-run (assoc context :fixed-timeout? true :timeout-ms 200) [mutant])
                                  result (if two? (with-redefs [run/stage-budgets-ms [10]] (run)) (run))]
                              (select-keys (update result :results (fn [results] (mapv #(select-keys % [:outcome :killed-by :stuck? :own-tests-passed?]) results)))
                                           [:results :stop-reason])))))
          two (run-project true)
          more (run-project false)]
      (is (= two more) (str settings))
      (is (= expected-stop (:stop-reason more)))
      (is (= expected-outcomes (mapv :outcome (:results more)))))))

(deftest a-middle-kill-starts-no-later-check
  (with-more-stages {:kill-at :c}
    (fn [context mutant]
      (let [result (first (:results (quietly-run context [mutant])))
            checks (get @(:plan-stages context) "width")]
        (is (= :failed (:outcome result)))
        (is (= 'mutacio.fixtures.checks-test/c (:killed-by result)))
        (is (= [1 2 3] (mapv :stage checks)))
        (is (= [1 2 3] (mapv (comp count :tests) checks)))
        (is (not-any? #(= :d (first %)) @@(resolve 'mutacio.fixtures.target/events)))))))

(deftest a-survivor-checks-every-stage-and-sums-every-execution
  (with-more-stages {:dependent? true}
    (fn [context mutant]
      (let [trace (atom {})
            times (atom [])
            calls (atom [])
            execute run/run-mutant-stage*
            run-tests run/run-tests
            context (assoc context :trace trace :trace-origin-ms (System/currentTimeMillis))
            results (with-redefs-fn {#'report/trace-detail-ms -1
                                     #'run/timed (fn [f] (assoc (f) :ms 1))
                                     #'run/default-timeout-ms #(+ 100 (long %))
                                     #'run/run-tests (fn [& args]
                                                       (when (and (= 4 (count args)) (= 81 ((resolve 'mutacio.fixtures.target/width))))
                                                         (swap! calls conj [(nth args 2) (second args)]))
                                                       (apply run-tests args))
                                     #'run/run-mutant-stage* (fn [& args]
                                                               (let [result (update (apply execute args) :ms + 100)]
                                                                 (swap! times conj (:ms result))
                                                                 result))}
                      #(:results (quietly-run context [mutant mutant])))
            checks (get @(:plan-stages context) "width")
            prefixes '[[mutacio.fixtures.checks-test/a]
                       [mutacio.fixtures.checks-test/a mutacio.fixtures.checks-test/b]
                       [mutacio.fixtures.checks-test/a mutacio.fixtures.checks-test/b mutacio.fixtures.checks-test/c]
                       [mutacio.fixtures.checks-test/a mutacio.fixtures.checks-test/b mutacio.fixtures.checks-test/c mutacio.fixtures.checks-test/d]
                       [mutacio.fixtures.checks-test/a mutacio.fixtures.checks-test/b mutacio.fixtures.checks-test/c mutacio.fixtures.checks-test/d mutacio.fixtures.checks-test/e mutacio.fixtures.target-test/own]]
            stages '[[mutacio.fixtures.checks-test/a]
                     [mutacio.fixtures.checks-test/b]
                     [mutacio.fixtures.checks-test/c]
                     [mutacio.fixtures.checks-test/d]
                     [mutacio.fixtures.checks-test/e mutacio.fixtures.target-test/own]]
            steps (:steps @trace)]
        (is (= [:passed :passed] (mapv :outcome results)))
        (is (not-any? :retried? results))
        (is (every? #(not (contains? % :timeout-ms)) results))
        (is (= [1 2 3 4 5] (mapv :stage checks)))
        (is (= (reduce + (map :ms checks)) (get @(:plan-ms context) "width")))
        (is (= 6 (count @times)))
        (is (= (reduce + (take 5 @times)) (:ms (first results))))
        (is (= (last @times) (:ms (second results))))
        (is (= [1 2 3 4 5] (mapv :stage (filter #(= :plan-check (:kind %)) steps))))
        (is (= [:plan-check :mutant :plan-check :mutant :plan-check :mutant :plan-check :mutant :plan-check :mutant :mutant]
               (mapv :kind steps)))
        (is (= prefixes (mapv :tests checks)))
        (is (= (into prefixes stages) (mapv first @calls)))
        (is (= [110 120 130 140 650 110 120 130 140 650] (mapv second @calls)))))))

(deftest a-timeout-retries-all-checked-stages-and-then-can-reach-a-new-stage
  (doseq [[later-retry? expected-timeout expected-limits]
          [[false 900 [100 200 900 400 3000]]
           [true 1200 [100 200 900 400 1200 3000]]]]
    (with-more-stages {:kill-at :c}
      (fn [context mutant]
        (with-redefs [run/timed (fn [f] (assoc (f) :ms 0))
                      run/default-timeout-ms #(* 10 (long %))]
          (quietly-run context [mutant])
          (reset! @(resolve 'mutacio.fixtures.target/settings) {:kill-at :d
                                                                :dependent? true})
          (let [calls (atom [])
                run-tests run/run-tests
                result (with-redefs [run/run-tests (fn [& args]
                                                     (let [mutant? (and (= 4 (count args)) (= 81 ((resolve 'mutacio.fixtures.target/width))))
                                                           tests (nth args 2 nil)
                                                           limit (second args)]
                                                       (when mutant? (swap! calls conj [tests limit]))
                                                       (if (and mutant? (or (= tests '[mutacio.fixtures.checks-test/b])
                                                                            (and later-retry? (= limit 400))))
                                                         {:outcome :timeout}
                                                         (apply run-tests args))))]
                         (first (:results (quietly-run context [mutant]))))
                prefix '[mutacio.fixtures.checks-test/a mutacio.fixtures.checks-test/b mutacio.fixtures.checks-test/c]
                next-prefix (conj prefix 'mutacio.fixtures.checks-test/d)]
            (is (= :failed (:outcome result)))
            (is (= 'mutacio.fixtures.checks-test/d (:killed-by result)))
            (is (:retried? result))
            (is (= expected-timeout (:timeout-ms result)))
            (is (= expected-limits
                   (mapv second @calls)))
            (is (= (-> '[[mutacio.fixtures.checks-test/a] [mutacio.fixtures.checks-test/b]]
                       (conj prefix next-prefix)
                       (cond-> later-retry? (conj next-prefix))
                       (conj '[mutacio.fixtures.target-test/own]))
                   (mapv first @calls)))
            (is (= [1 2 3 4] (mapv :stage (get @(:plan-stages context) "width"))))))))))

(deftest an-own-fixture-past-the-second-stage-keeps-the-baseline-limit
  (doseq [[last-checked? expected-limit expected-count expected-warmup]
          [[false 3000 3 nil] [true 650 5 :passed]]]
    (with-more-stages {:kill-at :c
                       :own-fixture-ms 300}
      (fn [context mutant]
        (with-redefs [run/timed (fn [f] (assoc (f) :ms 0))
                      run/default-timeout-ms #(+ 100 (long %))]
          (let [warmup (when last-checked?
                         (swap! @(resolve 'mutacio.fixtures.target/settings) dissoc :kill-at)
                         (let [outcome (-> (quietly-run context [mutant]) :results first :outcome)]
                           (swap! @(resolve 'mutacio.fixtures.target/settings) assoc :kill-at :c)
                           outcome))]
            (is (= expected-warmup warmup)))
          (let [limits (atom [])
                own-run run/own-tests-run
                result (with-redefs [run/own-tests-run (fn [& args]
                                                         (swap! limits conj (last args))
                                                         (apply own-run args))]
                         (first (:results (quietly-run context [mutant]))))]
            (is (= :failed (:outcome result)))
            (is (:own-tests-passed? result))
            (is (= [expected-limit] @limits))
            (is (= expected-count (:checked-count (get @(:plans context) "width"))))))))))

(deftest a-staged-retry-keeps-the-mutant-limit-for-own-tests
  (doseq [[last-checked? expected-limit expected-count]
          [[false 390 3] [true 1950 5]]]
    (with-more-stages (if last-checked? {} {:kill-at :c})
      (fn [context mutant]
        (with-redefs [run/timed (fn [f] (assoc (f) :ms 0))
                      run/default-timeout-ms #(+ 100 (long %))]
          (let [context (assoc context :timeout-ms 200)
                _ (quietly-run context [mutant])
                limits (atom [])
                run-tests run/run-tests
                _ (reset! @(resolve 'mutacio.fixtures.target/settings) {:kill-at :c})
                result (with-redefs [run/run-tests (fn [& args]
                                                     (if (and (= 4 (count args))
                                                              (= 81 ((resolve 'mutacio.fixtures.target/width)))
                                                              (= '[mutacio.fixtures.checks-test/b] (nth args 2)))
                                                       {:outcome :timeout}
                                                       (apply run-tests args)))
                                     run/own-tests-run (fn [_ _ tests limit]
                                                         (swap! limits conj [tests limit])
                                                         {:outcome :passed})]
                         (first (:results (quietly-run context [mutant]))))]
            (is (= :failed (:outcome result)))
            (is (= 'mutacio.fixtures.checks-test/c (:killed-by result)))
            (is (:retried? result))
            (is (:own-tests-passed? result))
            (is (= [expected-limit] (mapv second @limits)))
            (is (= '[[mutacio.fixtures.checks-test/a mutacio.fixtures.checks-test/b mutacio.fixtures.checks-test/c
                      mutacio.fixtures.checks-test/d mutacio.fixtures.checks-test/e mutacio.fixtures.target-test/own]]
                   (mapv first @limits)))
            (is (= expected-count (:checked-count (get @(:plans context) "width"))))))))))

(deftest a-failed-continuation-skips-later-checked-stages
  (with-more-stages {}
    (fn [context mutant]
      (quietly-run context [mutant])
      (reset! @(resolve 'mutacio.fixtures.target/settings) {:kill-at :c})
      (reset! @(resolve 'mutacio.fixtures.target/events) [])
      (let [calls (atom [])
            run-tests run/run-tests
            result (with-redefs [run/run-tests (fn [& args]
                                                 (when (= 4 (count args)) (swap! calls conj (nth args 2)))
                                                 (apply run-tests args))]
                     (first (:results (quietly-run context [mutant]))))]
        (is (= :failed (:outcome result)))
        (is (= 'mutacio.fixtures.checks-test/c (:killed-by result)))
        (is (= '[[mutacio.fixtures.checks-test/a] [mutacio.fixtures.checks-test/b] [mutacio.fixtures.checks-test/c]
                 (mutacio.fixtures.target-test/own)] @calls))
        (is (= [[:a 81] [:b 81] [:c 81] [:own 81]] @@(resolve 'mutacio.fixtures.target/events)))
        (is (= 5 (:checked-count (get @(:plans context) "width"))))
        (is (= [1 2 3 4 5] (mapv :stage (get @(:plan-stages context) "width"))))))))

(deftest a-stuck-middle-check-records-its-stage-and-stops
  (with-more-stages {:loop-at :c}
    (fn [context mutant]
      (let [result (with-redefs [run/timed (fn [f] (assoc (f) :ms 7))]
                     (quietly-run (assoc context :fixed-timeout? true :timeout-ms 100) [mutant mutant]))
            checks (get @(:plan-stages context) "width")]
        (is (= :plan-stuck (:stop-reason result)))
        (is (empty? (:results result)))
        (is (= [mutant mutant] (:unreached result)))
        (is (= {:kind :stuck} (get @(:plans context) "width")))
        (is (= [:subset :subset :stuck] (mapv :kind checks)))
        (is (= [1 2 3] (mapv :stage checks)))
        (is (= '[mutacio.fixtures.checks-test/a mutacio.fixtures.checks-test/b mutacio.fixtures.checks-test/c]
               (:tests (last checks))))
        (is (= 7 (:ms (last checks))))
        (is (= 21 (get @(:plan-ms context) "width")))
        (is (= (reduce + (map :ms checks)) (get @(:plan-ms context) "width")))))))

(deftest a-file-change-wins-over-a-stuck-later-check
  (fixtures/with-temp-dir
    (fn [root]
      (with-more-stages {:loop-at :b}
        (fn [context mutant]
          (let [check-var (resolve 'mutacio.fixtures.checks-test/check-width)
                check-width @check-var
                stage run/run-mutant-stage*
                mutant (assoc mutant :id "width/number")
                later (assoc mutant :id "later")
                recorded (atom [])
                forgotten (atom [])
                context (assoc context :fixed-timeout? true :timeout-ms 100
                               :guard (guard-on root)
                               :on-result #(swap! recorded conj %)
                               :on-forget #(swap! forgotten conj %))
                result (with-redefs-fn {#'run/run-mutant-stage* #(assoc (stage %1 %2) :ms 7)
                                        check-var (fn [stage]
                                                    (when (and (= :a stage) (= 81 ((resolve 'mutacio.fixtures.target/width))))
                                                      (spit (java.io.File. root "note.txt") "changed"))
                                                    (check-width stage))}
                         #(quietly-run context [mutant later]))]
            (is (= :files-changed (:stop-reason result)))
            (is (str/includes? (:stopped result) "the tests of the mutant width/number or the check of its next stage changed files"))
            (is (str/includes? (:stopped result) "  added note.txt\n"))
            (is (str/includes? (:stopped result)
                               "The check of the next stage ran without the mutation after the mutant's tests passed, and got stuck. Either may have changed the files."))
            (is (= [:subset :stuck] (mapv :kind (get @(:plan-stages context) "width"))))
            (is (= 7 (:unfinished-ms result)))
            (is (empty? (:results result)))
            (is (empty? @recorded))
            (is (= [mutant] @forgotten))
            (is (= [later] (:unreached result)))))))))

(deftest a-stuck-later-check-cannot-replace-the-captured-file-guard-functions
  (let [look guard/look
        stop run/files-changed-stop]
    (fixtures/with-temp-dir
      (fn [root]
        (with-more-stages {:loop-at :b}
          (fn [context mutant]
            (let [check-var (resolve 'mutacio.fixtures.checks-test/check-width)
                  check-width @check-var
                  stage run/run-mutant-stage*
                  first-mutant (assoc mutant :id "first")
                  calls (atom [])
                  fake-look (fn [_] (swap! calls conj :look) nil)
                  fake-stop (fn [& _] (swap! calls conj :stop) nil)
                  context (assoc context :fixed-timeout? true :timeout-ms 100
                                 :guard (guard-on root)
                                 :look (fn [guard] (swap! calls conj :captured-look) (look guard))
                                 :files-changed-stop (fn [& args] (swap! calls conj :captured-stop) (apply stop args)))
                  result (with-redefs-fn {#'run/run-mutant-stage* (fn [context m]
                                                                    (if (= "first" (:id m))
                                                                      (assoc m :outcome :killed :ms 1)
                                                                      (stage context m)))
                                          check-var (fn [stage]
                                                      (if (= :b stage)
                                                        (with-redefs [guard/look fake-look
                                                                      run/files-changed-stop fake-stop]
                                                          (spit (java.io.File. root "note.txt") "changed")
                                                          (check-width stage))
                                                        (check-width stage)))}
                           #(quietly-run context [first-mutant mutant]))]
              (is (identical? fake-look guard/look)
                  "the stuck check still holds its redefinition")
              (is (identical? fake-stop run/files-changed-stop)
                  "the stuck check still holds its redefinition")
              (is (= ["first"] (map :id (:results result)))
                  "the first mutant finishes before the stuck check")
              (is (= [:captured-look :captured-look :captured-stop] @calls))
              (is (= :files-changed (:stop-reason result)))
              (is (str/includes? (str (:stopped result)) "  added note.txt\n"))
              (is (= [:subset :stuck] (mapv :kind (get @(:plan-stages context) "width")))))))))
    (is (identical? look guard/look))
    (is (identical? stop run/files-changed-stop))))

(deftest a-stuck-later-check-cannot-replace-the-default-file-guard-functions
  (let [look guard/look
        stop run/files-changed-stop]
    (doseq [absent? [true false]]
      (fixtures/with-temp-dir
        (fn [root]
          (with-more-stages {:loop-at :b}
            (fn [context mutant]
              (let [check-var (resolve 'mutacio.fixtures.checks-test/check-width)
                    check-width @check-var
                    calls (atom [])
                    fake-look (fn [_] (swap! calls conj :look) nil)
                    fake-stop (fn [& _] (swap! calls conj :stop) nil)
                    context (-> (if absent?
                                  (dissoc context :look :files-changed-stop)
                                  (assoc context :look nil :files-changed-stop nil))
                                (assoc :fixed-timeout? true :timeout-ms 100 :guard (guard-on root)))
                    result (with-redefs-fn {check-var (fn [stage]
                                                        (if (= :b stage)
                                                          (with-redefs [guard/look fake-look
                                                                        run/files-changed-stop fake-stop]
                                                            (spit (java.io.File. root "note.txt") "changed")
                                                            (check-width stage))
                                                          (check-width stage)))}
                             #(quietly-run context [mutant]))]
                (is (identical? fake-look guard/look)
                    "the stuck check still holds its redefinition")
                (is (identical? fake-stop run/files-changed-stop)
                    "the stuck check still holds its redefinition")
                (is (empty? @calls))
                (is (= :files-changed (:stop-reason result)))
                (is (str/includes? (str (:stopped result)) "  added note.txt\n"))
                (is (= [:subset :stuck] (mapv :kind (get @(:plan-stages context) "width"))))))))))
    (is (identical? look guard/look))
    (is (identical? stop run/files-changed-stop))))

(deftest a-stuck-first-check-does-not-look-for-changed-files
  (with-more-stages {:loop-at :a}
    (fn [context mutant]
      (let [looks (atom [])
            result (with-redefs [guard/look #(swap! looks conj %)]
                     (quietly-run (assoc context :fixed-timeout? true :timeout-ms 100
                                         :guard ::guard) [mutant]))]
        (is (= :plan-stuck (:stop-reason result)))
        (is (empty? @looks))
        (is (empty? (:results result)))
        (is (= [mutant] (:unreached result)))))))

(deftest a-file-check-failure-after-a-stuck-later-check-forgets-the-mutant-and-stops
  (let [sh shell/sh]
    (fixtures/with-temp-dir
      (fn [root]
        (with-more-stages {:loop-at :b}
          (fn [context mutant]
            (let [check-var (resolve 'mutacio.fixtures.checks-test/check-width)
                  check-width @check-var
                  stage run/run-mutant-stage*
                  mutant (assoc mutant :id "width/number")
                  first-mutant (assoc mutant :id "first")
                  later (assoc mutant :id "later")
                  next-batch (assoc mutant :id "next" :def "next")
                  ran (atom [])
                  recorded (atom [])
                  forgotten (atom [])
                  broken-sh (fn [& _] (throw (AssertionError. "guard dependency broke")))
                  context (assoc context :fixed-timeout? true :timeout-ms 100
                                 :guard (assoc (guard-on root) :git? true)
                                 :on-result #(swap! recorded conj (:id %))
                                 :on-forget #(swap! forgotten conj %))
                  result (with-redefs-fn {#'run/run-mutant-stage* (fn [context m]
                                                                    (swap! ran conj (:id m))
                                                                    (if (= "first" (:id m))
                                                                      (assoc m :outcome :failed :ms 3)
                                                                      (assoc (stage context m) :ms 7)))
                                          check-var (fn [stage]
                                                      (if (= :b stage)
                                                        (with-redefs [shell/sh broken-sh]
                                                          (spit (java.io.File. root "note.txt") "changed")
                                                          (check-width stage))
                                                        (check-width stage)))}
                           #(quietly-run context [first-mutant mutant later next-batch]))]
              (is (identical? broken-sh shell/sh)
                  "the stuck check still holds its redefinition")
              (is (= :file-check-failed (:stop-reason result)))
              (is (str/includes? (:stopped result) (str "the file check failed after mutant " (:id mutant))))
              (is (str/includes? (:stopped result) "guard dependency broke"))
              (is (= ["first" (:id mutant)] @ran))
              (is (= ["first"] @recorded))
              (is (= ["first"] (mapv :id (:results result))))
              (is (= [mutant] @forgotten))
              (is (= 7 (:unfinished-ms result)))
              (is (= [later next-batch] (:unreached result))))))))
    (is (identical? sh shell/sh))))

(deftest a-file-check-failure-after-a-finished-mutant-also-stops
  (doseq [failure [(Exception. "file check broke") (Throwable. "file check broke")]]
    (let [mutant {:id "one"
                  :def "f"}
          later {:id "two"
                 :def "f"}
          ran (atom [])
          callbacks (atom [])]
      (with-redefs [run/run-mutant (fn [_ m]
                                     (swap! ran conj m)
                                     (assoc m :outcome :passed :ms 11))]
        (let [result (run/run-batch {:guard ::guard
                                     :look (fn [g] (is (= ::guard g)) (throw failure))
                                     :on-result #(swap! callbacks conj [:result %])
                                     :on-forget #(swap! callbacks conj [:forget %])}
                                    [mutant later])]
          (is (= :file-check-failed (:stop-reason result)))
          (is (str/includes? (:stopped result) "file check broke"))
          (is (= [mutant] @ran))
          (is (= [[:forget mutant]] @callbacks))
          (is (empty? (:results result)))
          (is (= 11 (:unfinished-ms result)))
          (is (= [later] (:unreached result))))))))

(deftest a-file-check-failure-can-stop-without-a-forget-callback
  (with-redefs [run/run-mutant (fn [_ m] (assoc m :outcome :failed))]
    (let [result (run/run-batch {:guard ::guard
                                 :look (fn [_] (throw (Error.)))}
                                [{:id "one"}])]
      (is (= :file-check-failed (:stop-reason result)))
      (is (= (str "the file check failed after mutant one: java.lang.Error"
                  "\nFiles may have changed. Check the working directory before running again.")
             (:stopped result)))
      (is (= 0 (:unfinished-ms result)))
      (is (empty? (:results result)))
      (is (empty? (:unreached result))))))

(defn- failed-file-check
  ([failure result-details] (failed-file-check failure result-details {}))
  ([failure result-details context]
   (let [incoming-interrupt? (Thread/interrupted)
         callbacks (atom [])]
     (try
       (with-redefs [run/run-mutant (fn [_ m] (merge m {:outcome :passed
                                                        :ms 11}
                                                     result-details))]
         (assoc (try
                  {:stop (run/run-batch (merge {:guard ::guard
                                                :file-check-timeout-ms 200
                                                :look (fn [_] (throw failure))
                                                :on-result #(swap! callbacks conj [:result %])
                                                :on-forget #(swap! callbacks conj [:forget %])}
                                               context)
                                        [{:id "one"
                                          :def "f"}
                                         {:id "two"
                                          :def "f"}])}
                  (catch Throwable e {:thrown e}))
                :callbacks @callbacks
                :interrupted? (.isInterrupted (Thread/currentThread))))
       (finally
         (Thread/interrupted)
         (when incoming-interrupt?
           (.interrupt (Thread/currentThread))))))))

(defn- with-file-check-threads [f]
  (let [threads (atom [])
        inspectors (atom [])
        make-thread (var-get #'run/file-check-thread)]
    (with-redefs-fn {#'run/file-check-thread (fn [work]
                                               (let [thread (make-thread work)]
                                                 (swap! inspectors conj thread)
                                                 thread))}
      (fn []
        (try
          (f threads)
          (finally
            ; Join runners first so even an inspector they create during cleanup is registered.
            (doseq [^Thread thread @threads]
              (.join thread 1000)
              (when (.isAlive thread)
                (.interrupt thread)
                (.join thread 1000)))
            ; an inspector may wait on a latch the test opens only after cleanup, so interrupt it before the join
            (doseq [^Thread thread @inspectors]
              (when (.isAlive thread)
                (.interrupt thread))
              (.join thread 1000))
            (doseq [started [threads inspectors]
                    ^Thread thread @started]
              (is (.isDaemon thread))
              (is (not (.isAlive thread))))))))))

(defn- start-file-check-run [threads f]
  (let [result (promise)
        thread (Thread. nil ^Runnable #(deliver result (f))
                        "mutacio-test-file-check" 0 false)]
    (swap! threads conj thread)
    (.setDaemon thread true)
    (.start thread)
    {:thread thread
     :result result}))

(defn- start-file-check [threads failure context]
  (start-file-check-run threads #(failed-file-check failure {} context)))

(deftest a-failed-file-check-wait-still-stops-and-forgets
  (let [result (failed-file-check (RuntimeException. "guard broke") {}
                                  {:await-file-check! (fn [_ _] (throw (java.util.concurrent.TimeoutException. "wait broke")))})]
    (is (= :file-check-failed (get-in result [:stop :stop-reason])))
    (is (= [[:forget {:id "one"
                      :def "f"}]] (:callbacks result)))
    (is (false? (:interrupted? result)))))

(deftest file-check-cleanup-joins-inspectors-before-their-first-accessor
  (let [inspector (promise)
        release (CountDownLatch. 1)]
    (try
      (with-redefs-fn {#'run/file-check-cancellation (fn [_ _]
                                                       (deliver inspector (Thread/currentThread))
                                                       (try (.await release) (catch InterruptedException _)))}
        (fn []
          (with-file-check-threads
            (fn [threads]
              (let [{:keys [result]} (start-file-check threads (RuntimeException.) {:file-check-timeout-ms 0})]
                (is (= :file-check-failed (get-in (deref result 1000 nil) [:stop :stop-reason])))
                (is (instance? Thread (deref inspector 1000 nil))))))))
      (is (false? (some-> ^Thread (deref inspector 1000 nil) .isAlive)))
      (finally
        (.countDown release)
        (when-let [^Thread thread (deref inspector 1000 nil)]
          (.join thread 1000))
        (is (false? (some-> ^Thread (deref inspector 1000 nil) .isAlive)))))))

(deftest file-check-thread-creation-failure-forgets-and-stops-with-the-class
  (with-file-check-threads
    (fn [threads]
      (let [calls (atom 0)
            inspected? (atom false)
            failure (proxy [RuntimeException] []
                      (getCause [] (reset! inspected? true) nil)
                      (getMessage [] (reset! inspected? true) "unused message"))]
        (with-redefs-fn {#'run/file-check-thread (fn [_]
                                                   (swap! calls inc)
                                                   (throw (IllegalStateException. "thread creation failed")))}
          (fn []
            (let [{:keys [result]} (start-file-check threads failure {:file-check-timeout-ms 2000})
                  {:keys [stop callbacks interrupted?]} (deref result 1000 nil)]
              (is (= :file-check-failed (:stop-reason stop)))
              (is (= (str "the file check failed after mutant one: " (.getName (class failure))
                          "\nFiles may have changed. Check the working directory before running again.")
                     (:stopped stop)))
              (is (= [[:forget {:id "one"
                                :def "f"}]] callbacks))
              (is (false? interrupted?))
              (is (= 1 @calls))
              (is (false? @inspected?)))))))))

(deftest file-check-thread-creation-is-captured-before-the-mutant-runs
  (with-file-check-threads
    (fn [_]
      (let [make-thread (var-get #'run/file-check-thread)
            replacements (atom 0)
            replacement (fn [_]
                          (swap! replacements inc)
                          (throw (IllegalStateException. "mutant replaced thread creation")))]
        (with-redefs-fn {#'run/file-check-thread make-thread}
          (fn []
            (with-redefs [run/run-mutant (fn [_ mutant]
                                           (alter-var-root #'run/file-check-thread (constantly replacement))
                                           (assoc mutant :outcome :passed))]
              (let [stop (run/run-batch {:guard ::guard
                                         :file-check-timeout-ms 200
                                         :look (fn [_] (throw (RuntimeException. "file check broke")))}
                                        [{:id "one"}])]
                (is (= :file-check-failed (:stop-reason stop)))
                (is (str/includes? (:stopped stop "") "java.lang.RuntimeException: file check broke"))
                (is (zero? @replacements))))))))))

(deftest the-file-check-wait-is-captured-before-the-mutant-runs
  (with-file-check-threads
    (fn [_]
      (let [await-check! (var-get #'run/await-file-check!)
            callbacks (atom [])
            replacements (atom 0)
            replacement (fn [& _]
                          (swap! replacements inc)
                          (throw (IllegalStateException. "mutant replaced the wait")))]
        (with-redefs-fn {#'run/await-file-check! await-check!}
          (fn []
            (with-redefs [run/run-mutant (fn [_ mutant]
                                           (alter-var-root #'run/await-file-check! (constantly replacement))
                                           (assoc mutant :outcome :passed))]
              (let [mutant {:id "one"}
                    stop (run/run-batch {:guard ::guard
                                         :file-check-timeout-ms 200
                                         :look (fn [_] (throw (RuntimeException. "file check broke")))
                                         :on-forget #(swap! callbacks conj [:forget %])}
                                        [mutant])]
                (is (= :file-check-failed (:stop-reason stop)))
                (is (str/includes? (:stopped stop "") "java.lang.RuntimeException: file check broke"))
                (is (= [[:forget mutant]] @callbacks))
                (is (zero? @replacements))))))))))

(deftest a-captured-file-check-keeps-its-thread-constructor-and-wait
  (with-file-check-threads
    (fn [_]
      (let [make-thread (var-get #'run/file-check-thread)
            await-check! (var-get #'run/await-file-check!)
            calls (atom [])
            check (with-redefs-fn {#'run/file-check-thread (fn [work]
                                                             (swap! calls conj :thread)
                                                             (make-thread work))
                                   #'run/await-file-check! (fn [done deadline]
                                                             (swap! calls conj :wait)
                                                             (await-check! done deadline))}
                    #(run/checked-look))
            failure (Exception. "check broke")
            look (fn [g] (is (= ::guard g)) (throw failure))
            broken (fn [& _] (throw (AssertionError. "a redefined inspection function ran")))]
        (with-redefs-fn {#'run/file-check-thread broken
                         #'run/await-file-check! broken
                         #'run/checked-look broken}
          (fn []
            (let [result (check look ::guard {:file-check-timeout-ms 200})]
              (is (identical? failure (:failure result)))
              (is (= "java.lang.Exception: check broke" (:description result))))))
        (is (= [:thread :wait] @calls))))))

(deftest a-batch-uses-the-captured-protected-check
  (doseq [[supplied? expected-check] [[true :supplied] [false :fallback]]]
    (let [check (run/checked-look)
          checked-look run/checked-look
          checks (atom [])
          forgotten (atom [])
          looked (atom [])
          broken (fn [& _] (throw (AssertionError. "a redefined check ran")))]
      (with-redefs [run/checked-look (fn [make-thread await-check! look guard context]
                                       (swap! checks conj :fallback)
                                       (checked-look make-thread await-check! look guard context))
                    run/run-mutant (fn [_ mutant]
                                     (alter-var-root #'run/checked-look (constantly broken))
                                     (assoc mutant :outcome :passed :ms 7))]
        (let [stop (run/run-batch (cond-> {:guard ::guard
                                           :look (fn [g] (swap! looked conj g) (throw (Exception. "check broke")))
                                           :file-check-timeout-ms 200
                                           :on-forget #(swap! forgotten conj %)}
                                    supplied? (assoc :checked-look (fn [look guard context]
                                                                     (swap! checks conj :supplied)
                                                                     (check look guard context))))
                                  [{:id "one"} {:id "two"}])]
          (is (= :file-check-failed (:stop-reason stop)))
          (is (str/includes? (:stopped stop) "java.lang.Exception: check broke"))
          (is (= [{:id "one"}] @forgotten))
          (is (= [::guard] @looked))
          (is (= [expected-check] @checks))
          (is (= [{:id "two"}] (:unreached stop))))))))

(deftest a-huge-file-check-allowance-keeps-an-immediate-description
  (with-file-check-threads
    (fn [threads]
      (let [failure (RuntimeException. "file check broke")
            {:keys [result]} (start-file-check threads failure
                                               {:file-check-timeout-ms Long/MAX_VALUE})
            {:keys [stop callbacks interrupted?]} (deref result 1000 nil)]
        (is (= :file-check-failed (:stop-reason stop)))
        (is (= (str "the file check failed after mutant one: " (.getName (class failure)) ": file check broke"
                    "\nFiles may have changed. Check the working directory before running again.")
               (:stopped stop)))
        (is (= [[:forget {:id "one"
                          :def "f"}]] callbacks))
        (is (false? interrupted?))))))

(deftest a-negative-file-check-allowance-stops-with-the-class-at-once
  (with-file-check-threads
    (fn [threads]
      (let [entered (CountDownLatch. 1)
            release (CountDownLatch. 1)
            failure (proxy [RuntimeException] []
                      (getCause [] (.countDown entered) (.await release) nil))]
        (try
          (let [{:keys [result]} (start-file-check threads failure {:file-check-timeout-ms Long/MIN_VALUE})]
            (is (.await entered 1000 TimeUnit/MILLISECONDS))
            (let [{:keys [stop callbacks interrupted?]} (deref result 1000 nil)]
              (is (= :file-check-failed (:stop-reason stop)))
              (is (= (str "the file check failed after mutant one: " (.getName (class failure))
                          "\nFiles may have changed. Check the working directory before running again.")
                     (:stopped stop)))
              (is (= [[:forget {:id "one"
                                :def "f"}]] callbacks))
              (is (false? interrupted?))))
          (finally
            (.countDown release)))))))

(deftest a-redefined-transport-daemon-cannot-break-file-check-inspection
  (doseq [replacement [:throws :synchronous]]
    (with-file-check-threads
      (fn [threads]
        (let [release (CountDownLatch. 1)
              calls (atom 0)
              failure (proxy [RuntimeException] []
                        (getMessage [] (.await release) "late message"))]
          (try
            (with-redefs [transport/daemon (fn [_ work]
                                             (swap! calls inc)
                                             (if (= :throws replacement)
                                               (throw (IllegalStateException. "redefined daemon"))
                                               (work)))]
              (let [{:keys [result]} (start-file-check threads failure {})
                    {:keys [stop callbacks interrupted?]} (deref result 1000 nil)]
                (is (= :file-check-failed (:stop-reason stop)))
                (is (= [[:forget {:id "one"
                                  :def "f"}]] callbacks))
                (is (false? interrupted?))
                (is (zero? @calls))))
            (finally (.countDown release))))))))

(deftest file-check-inspection-does-not-inherit-thread-locals
  (doseq [child-action [:throws :blocks]]
    (with-file-check-threads
      (fn [threads]
        (let [release (CountDownLatch. 1)
              calls (atom 0)
              local (proxy [InheritableThreadLocal] []
                      (childValue [value]
                        (swap! calls inc)
                        (if (= :throws child-action)
                          (throw (IllegalStateException. "childValue failed"))
                          (do (.await release) value))))
              failure (RuntimeException. "file check broke")]
          (try
            (let [{:keys [result]} (start-file-check-run threads
                                                         #(try
                                                            (.set local ::parent-value)
                                                            (failed-file-check failure {})
                                                            (finally (.remove local))))
                  {:keys [stop callbacks interrupted?]} (deref result 1000 nil)]
              (is (= :file-check-failed (:stop-reason stop)))
              (is (= [[:forget {:id "one"
                                :def "f"}]] callbacks))
              (is (false? interrupted?))
              (is (zero? @calls)))
            (finally (.countDown release))))))))

(deftest late-file-check-observations-cannot-change-the-closed-result
  (doseq [close-before-observation? [false true]
          [late-observation expected-message-calls] [[:interrupt 0] [:description 1]]]
    (with-file-check-threads
      (fn [threads]
        (let [entered (CountDownLatch. 1)
              closed (CountDownLatch. 1)
              release (CountDownLatch. 1)
              resume-waiter (CountDownLatch. 1)
              wait-ready? (promise)
              inspector (atom nil)
              state (atom nil)
              message-calls (atom 0)
              make-atom atom
              block! (fn []
                       (reset! inspector (Thread/currentThread))
                       (.countDown entered)
                       (.await release))
              failure (proxy [RuntimeException] []
                        (getCause []
                          (when (= :interrupt late-observation)
                            (block!)
                            (InterruptedException. "late interrupt")))
                        (getMessage []
                          (swap! message-calls inc)
                          (when (= :description late-observation) (block!))
                          "late message"))]
          (try
            (with-redefs-fn {#'clojure.core/atom (fn [& args]
                                                   (let [created (apply make-atom args)]
                                                     (when (and (map? (first args)) (contains? (first args) :closed?))
                                                       (reset! state created)
                                                       (add-watch created ::closed
                                                                  (fn [_ _ before after]
                                                                    (when (and (not (:closed? before)) (:closed? after))
                                                                      (.countDown closed)
                                                                      (.await resume-waiter)))))
                                                     created))}
              (fn []
                (let [{:keys [result]} (start-file-check threads failure
                                                         {:file-check-timeout-ms (if close-before-observation? 2000 100)
                                                          :await-file-check! (fn [^CountDownLatch done deadline]
                                                                               (deliver wait-ready?
                                                                                        (if close-before-observation?
                                                                                          (.await entered 1000 TimeUnit/MILLISECONDS)
                                                                                          (not (.await done (unchecked-subtract deadline (System/nanoTime))
                                                                                                       TimeUnit/NANOSECONDS))))
                                                                               (when-not close-before-observation?
                                                                                 (.countDown release)
                                                                                 (.join ^Thread @inspector 1000))
                                                                               false)})]
                  (is (.await entered 1000 TimeUnit/MILLISECONDS))
                  (is (.await closed 1000 TimeUnit/MILLISECONDS))
                  (is (true? (deref wait-ready? 1000 nil)))
                  (is (.isDaemon ^Thread @inspector))
                  (.countDown release)
                  (.join ^Thread @inspector 1000)
                  (is (not (.isAlive ^Thread @inspector)))
                  (is (= expected-message-calls @message-calls))
                  (is (= {:cancellation nil
                          :description nil
                          :closed? true}
                         (some-> @state deref)))
                  (.countDown resume-waiter)
                  (let [{:keys [stop callbacks interrupted?]} (deref result 1000 nil)]
                    (is (= :file-check-failed (:stop-reason stop)))
                    (is (= [[:forget {:id "one"
                                      :def "f"}]] callbacks))
                    (is (false? interrupted?))
                    (is (= (str "the file check failed after mutant one: " (.getName (class failure))
                                "\nFiles may have changed. Check the working directory before running again.")
                           (:stopped stop)))))))
            (finally
              (.countDown release)
              (.countDown resume-waiter))))))))

(deftest file-check-observations-recheck-the-deadline-inside-the-atomic-update
  (doseq [observation [:interrupt :description]]
    (with-file-check-threads
      (fn [threads]
        (let [updating (CountDownLatch. 1)
              expired (CountDownLatch. 1)
              resume-update (CountDownLatch. 1)
              resume-waiter (CountDownLatch. 1)
              wait-completed? (promise)
              inspector (atom nil)
              update-atom! swap!
              failure (proxy [RuntimeException] []
                        (getCause []
                          (reset! inspector (Thread/currentThread))
                          (when (= :interrupt observation) (InterruptedException.)))
                        (getMessage [] "late message"))]
          (try
            (with-redefs-fn {#'clojure.core/swap!
                             (fn [state f & args]
                               (when (and (map? @state) (contains? @state :closed?) (empty? args))
                                 (.countDown updating)
                                 (.await resume-update))
                               (apply update-atom! state f args))}
              (fn []
                (let [{:keys [result]} (start-file-check threads failure
                                                         {:await-file-check! (fn [^CountDownLatch done deadline]
                                                                               (deliver wait-completed?
                                                                                        (.await done (unchecked-subtract deadline (System/nanoTime))
                                                                                                TimeUnit/NANOSECONDS))
                                                                               (.countDown expired)
                                                                               (.await resume-waiter))})]
                  (is (.await updating 1000 TimeUnit/MILLISECONDS))
                  (is (.await expired 1000 TimeUnit/MILLISECONDS))
                  (is (false? (deref wait-completed? 1000 nil)))
                  (.countDown resume-update)
                  (.join ^Thread @inspector 1000)
                  (is (not (.isAlive ^Thread @inspector)))
                  (.countDown resume-waiter)
                  (let [{:keys [stop callbacks interrupted?]} (deref result 1000 nil)]
                    (is (= :file-check-failed (:stop-reason stop)))
                    (is (= (str "the file check failed after mutant one: " (.getName (class failure))
                                "\nFiles may have changed. Check the working directory before running again.")
                           (:stopped stop)))
                    (is (= [[:forget {:id "one"
                                      :def "f"}]] callbacks))
                    (is (false? interrupted?))))))
            (finally
              (.countDown resume-update)
              (.countDown resume-waiter))))))))

(deftest direct-file-check-interrupts-and-cancellations-propagate-without-an-inspection-allowance
  (doseq [[failure interrupted?] [[(InterruptedException. "interrupted") true]
                                  [(java.nio.channels.ClosedByInterruptException.) true]
                                  [(java.util.concurrent.CancellationException. "cancelled") false]]]
    (with-file-check-threads
      (fn [threads]
        (let [release (CountDownLatch. 1)]
          (try
            (with-redefs-fn {#'run/file-check-cancellation (fn [_ _] (.await release))}
              (fn []
                (let [{:keys [result]} (start-file-check threads failure {:file-check-timeout-ms 0})
                      result (deref result 1000 nil)]
                  (is (identical? failure (:thrown result)))
                  (is (= interrupted? (:interrupted? result)))
                  (is (empty? (:callbacks result))))))
            (finally (.countDown release))))))))

(deftest a-file-check-failure-with-a-held-monitor-forgets-and-stops-within-the-limit
  (doseq [timeout-ms [0 200]]
    (with-file-check-threads
      (fn [threads]
        (let [failure (RuntimeException. "locked failure")
              held (CountDownLatch. 1)
              release (CountDownLatch. 1)
              holder (future
                       (locking failure
                         (.countDown held)
                         (.await release)))]
          (try
            (is (.await held 1000 TimeUnit/MILLISECONDS))
            (let [{:keys [result]} (start-file-check threads failure {:file-check-timeout-ms timeout-ms})
                  {:keys [stop callbacks interrupted?]} (deref result 1500 nil)]
              (is (= :file-check-failed (:stop-reason stop)))
              (is (= (str "the file check failed after mutant one: " (.getName (class failure))
                          "\nFiles may have changed. Check the working directory before running again.")
                     (:stopped stop)))
              (is (= [[:forget {:id "one"
                                :def "f"}]] callbacks))
              (is (empty? (:results stop)))
              (is (= 11 (:unfinished-ms stop)))
              (is (= [{:id "two"
                       :def "f"}] (:unreached stop)))
              (is (false? interrupted?)))
            (finally
              (.countDown release)
              (is (nil? (deref holder 2000 :blocked))))))))))

(deftest a-blocked-file-check-message-or-its-cause-falls-back-to-the-class
  (doseq [block-at [:message :message-cause]]
    (with-file-check-threads
      (fn [threads]
        (let [entered (CountDownLatch. 1)
              release (CountDownLatch. 1)
              block! (fn [] (.countDown entered) (.await release))
              message-failure (proxy [RuntimeException] []
                                (getCause [] (block!) nil))
              failure (proxy [RuntimeException] []
                        (getMessage []
                          (if (= :message block-at)
                            (do (block!) "late message")
                            (throw message-failure))))]
          (try
            (let [{:keys [result]} (start-file-check threads failure {})]
              (is (.await entered 1000 TimeUnit/MILLISECONDS))
              (let [{:keys [stop callbacks interrupted?]} (deref result 1500 nil)]
                (is (= :file-check-failed (:stop-reason stop)))
                (is (= (str "the file check failed after mutant one: " (.getName (class failure))
                            "\nFiles may have changed. Check the working directory before running again.")
                       (:stopped stop)))
                (is (= [[:forget {:id "one"
                                  :def "f"}]] callbacks))
                (is (false? interrupted?))))
            (finally
              (.countDown release))))))))

(deftest a-file-check-cancellation-found-before-a-blocked-cause-still-propagates
  (with-file-check-threads
    (fn [threads]
      (let [entered (CountDownLatch. 1)
            release (CountDownLatch. 1)
            cancellation (proxy [java.util.concurrent.CancellationException] ["cancelled"]
                           (getCause []
                             (.countDown entered)
                             (.await release)
                             nil))
            failure (RuntimeException. "wrapped cancellation" cancellation)]
        (try
          (let [{:keys [result]} (start-file-check threads failure {})]
            (is (.await entered 1000 TimeUnit/MILLISECONDS))
            (let [result (deref result 1500 nil)]
              (is (true? (identical? failure (:thrown result))))
              (is (false? (:interrupted? result)))
              (is (empty? (:callbacks result)))))
          (finally
            (.countDown release)))))))

(deftest interrupting-the-run-while-it-waits-for-file-check-inspection-rethrows-the-original-failure
  (doseq [block-at [:cause :message]]
    (with-file-check-threads
      (fn [threads]
        (let [entered (CountDownLatch. 1)
              release (Semaphore. 0)
              ; The accessor may ignore interruption, so only the run's wait can respond to it.
              block! (fn [] (.countDown entered) (.acquireUninterruptibly release))
              failure (proxy [RuntimeException] []
                        (getCause [] (when (= :cause block-at) (block!)) nil)
                        (getMessage [] (when (= :message block-at) (block!)) "failure"))]
          (try
            (let [{:keys [^Thread thread result]} (start-file-check threads failure {:file-check-timeout-ms 1000})]
              (is (.await entered 1000 TimeUnit/MILLISECONDS))
              (.interrupt thread)
              (let [result (deref result 1500 nil)]
                (is (true? (identical? failure (:thrown result))))
                (is (true? (:interrupted? result)))
                (is (empty? (:callbacks result)))))
            (finally
              (.release release))))))))

(deftest a-file-check-interrupt-or-cancel-propagates
  (doseq [[failure interrupted?] [[(InterruptedException. "interrupted") true]
                                  [(java.nio.channels.ClosedByInterruptException.) true]
                                  [(java.util.concurrent.CancellationException. "cancelled") false]]]
    (let [result (failed-file-check failure {})]
      (is (identical? failure (:thrown result)))
      (is (= interrupted? (:interrupted? result)))
      (is (empty? (:callbacks result))))))

(deftest a-wrapped-file-check-interrupt-propagates-and-restores-the-flag
  (let [failure (java.util.concurrent.ExecutionException. (InterruptedException. "interrupted"))
        result (failed-file-check failure {})]
    (is (identical? failure (:thrown result)))
    (is (true? (:interrupted? result)))
    (is (empty? (:callbacks result)))))

(deftest a-wrapped-file-check-cancellation-propagates-without-setting-the-flag
  (let [failure (ex-info "wrapped cancellation" {} (java.util.concurrent.CancellationException. "cancelled"))
        result (failed-file-check failure {})]
    (is (identical? failure (:thrown result)))
    (is (false? (:interrupted? result)))
    (is (empty? (:callbacks result)))))

(deftest a-file-check-cancellation-skips-the-message
  (let [message-calls (atom 0)
        failure (proxy [RuntimeException] ["wrapped cancellation" (java.util.concurrent.CancellationException.)]
                  (getMessage [] (swap! message-calls inc) "unused message"))
        result (failed-file-check failure {})]
    (is (identical? failure (:thrown result)))
    (is (false? (:interrupted? result)))
    (is (empty? (:callbacks result)))
    (is (zero? @message-calls))))

(deftest a-file-check-interrupt-propagates-through-two-wrappers
  (let [failure (RuntimeException. "outer" (ex-info "inner" {} (InterruptedException. "interrupted")))
        result (failed-file-check failure {})]
    (is (identical? failure (:thrown result)))
    (is (true? (:interrupted? result)))
    (is (empty? (:callbacks result)))))

(deftest a-wrapped-closed-by-interrupt-file-check-restores-the-flag
  (let [failure (RuntimeException. "outer" (java.nio.channels.ClosedByInterruptException.))
        result (failed-file-check failure {})]
    (is (identical? failure (:thrown result)))
    (is (true? (:interrupted? result)))
    (is (empty? (:callbacks result)))))

(deftest a-cancellation-with-an-interrupt-cause-restores-the-flag
  (let [failure (doto (java.util.concurrent.CancellationException. "cancelled")
                  (.initCause (InterruptedException. "interrupted")))
        result (failed-file-check failure {})]
    (is (identical? failure (:thrown result)))
    (is (true? (:interrupted? result)))
    (is (empty? (:callbacks result)))))

(deftest a-file-check-with-an-ordinary-wrapped-failure-still-stops
  (let [result (failed-file-check (RuntimeException. "outer failure" (Exception. "inner failure")) {})]
    (is (= :file-check-failed (get-in result [:stop :stop-reason])))
    (is (str/includes? (get-in result [:stop :stopped]) "java.lang.RuntimeException: outer failure"))
    (is (= [[:forget {:id "one"
                      :def "f"}]] (:callbacks result)))
    (is (false? (:interrupted? result)))
    (is (not (contains? (:stop result) :restore-error)))))

(deftest a-file-check-cause-cycle-terminates
  (doseq [[cancel? stop-reason callbacks] [[false :file-check-failed [[:forget {:id "one"
                                                                                :def "f"}]]]
                                           [true nil []]]]
    (let [outer (atom nil)
          visits (atom 0)
          inner (proxy [RuntimeException] ["cycle"]
                  (getCause []
                    (when (> (swap! visits inc) 4)
                      (throw (AssertionError. "cause cycle was not detected")))
                    @outer))
          failure (if cancel?
                    (doto (java.util.concurrent.CancellationException. "cancelled") (.initCause inner))
                    (RuntimeException. "outer failure" inner))]
      (reset! outer failure)
      (let [result (failed-file-check failure {})]
        (is (= cancel? (identical? failure (:thrown result))))
        (is (= stop-reason (get-in result [:stop :stop-reason])))
        (is (= callbacks (:callbacks result)))
        (is (= 1 @visits))
        (is (false? (:interrupted? result)))))))

(deftest equal-file-check-wrappers-do-not-hide-an-interrupt
  (let [wrap (fn [cause]
               (proxy [RuntimeException] ["equal wrapper" cause]
                 (equals [_] true)
                 (hashCode [] 0)))
        failure (wrap (wrap (InterruptedException. "interrupted")))
        result (failed-file-check failure {})]
    (is (true? (identical? failure (:thrown result))))
    (is (true? (:interrupted? result)))
    (is (empty? (:callbacks result)))))

(deftest a-file-check-cause-with-a-throwing-hash-code-does-not-hide-an-interrupt
  (doseq [failure [(proxy [RuntimeException] ["wrapper" (InterruptedException. "interrupted")]
                     (hashCode [] (throw (AssertionError. "hashCode called"))))
                   (RuntimeException. "wrapper"
                                      (proxy [InterruptedException] ["interrupted"]
                                        (hashCode [] (throw (AssertionError. "hashCode called")))))]]
    (let [result (failed-file-check failure {})]
      (is (true? (identical? failure (:thrown result))))
      (is (true? (:interrupted? result)))
      (is (empty? (:callbacks result))))))

(deftest a-file-check-with-fresh-causes-stops-after-100-causes
  (let [visits (atom 0)]
    (letfn [(fresh-cause []
              (proxy [RuntimeException] ["fresh cause"]
                (getCause []
                  (when (> (swap! visits inc) 110)
                    (throw (AssertionError. "cause walk was not bounded")))
                  (fresh-cause))))]
      (let [result (failed-file-check (fresh-cause) {})]
        (is (= :file-check-failed (get-in result [:stop :stop-reason])))
        (is (= 100 @visits))
        (is (= [[:forget {:id "one"
                          :def "f"}]] (:callbacks result)))
        (is (false? (:interrupted? result)))))))

(deftest a-file-check-interrupt-or-cancel-after-100-wrappers-propagates
  (doseq [[cancellation interrupted?] [[(InterruptedException. "interrupted") true]
                                       [(java.util.concurrent.CancellationException. "cancelled") false]]]
    (let [failure (reduce (fn [cause _] (RuntimeException. "wrapper" cause)) cancellation (range 100))
          result (failed-file-check failure {})]
      (is (identical? failure (:thrown result)))
      (is (= interrupted? (:interrupted? result)))
      (is (empty? (:callbacks result))))))

(deftest a-cause-accessor-that-throws-an-interrupt-or-cancel-propagates-the-failure
  (doseq [[thrown interrupted?] [[(InterruptedException. "interrupted") true]
                                 [(java.nio.channels.ClosedByInterruptException.) true]
                                 [(java.util.concurrent.CancellationException. "cancelled") false]]]
    (let [failure (proxy [RuntimeException] ["ordinary failure"]
                    (getCause [] (throw thrown)))
          result (failed-file-check failure {})]
      (is (identical? failure (:thrown result)))
      (is (= interrupted? (:interrupted? result)))
      (is (empty? (:callbacks result))))))

(deftest a-file-check-cancellation-with-a-throwing-cause-still-propagates
  (let [failure (proxy [java.util.concurrent.CancellationException] ["cancelled"]
                  (getCause [] (throw (Exception. "cause broke"))))
        result (failed-file-check failure {})]
    (is (true? (identical? failure (:thrown result))))
    (is (false? (:interrupted? result)))
    (is (empty? (:callbacks result)))))

(deftest an-ordinary-file-check-failure-with-a-throwing-cause-forgets-and-stops
  (let [failure (proxy [RuntimeException] ["ordinary failure"]
                  (getCause [] (throw (Exception. "cause broke"))))
        result (failed-file-check failure {})]
    (is (= :file-check-failed (get-in result [:stop :stop-reason])))
    (is (str/includes? (get-in result [:stop :stopped] "") "ordinary failure"))
    (is (= [[:forget {:id "one"
                      :def "f"}]] (:callbacks result)))
    (is (false? (:interrupted? result)))))

(deftest a-file-check-message-that-throws-an-interrupt-propagates-the-original-failure
  (doseq [message-failure [(InterruptedException. "message interrupted")
                           (RuntimeException. "wrapped" (InterruptedException. "message interrupted"))]]
    (let [failure (proxy [RuntimeException] []
                    (getMessage [] (throw message-failure)))
          result (failed-file-check failure {})]
      (is (true? (identical? failure (:thrown result))))
      (is (true? (:interrupted? result))))))

(deftest a-file-check-description-does-not-split-an-emoji-at-the-cutoff
  (let [prefix (str "java.lang.RuntimeException: "
                    (apply str (repeat (- 499 (count "java.lang.RuntimeException: ")) "x")))
        failure (RuntimeException. (str (subs prefix (count "java.lang.RuntimeException: ")) "😀"))
        {:keys [stop interrupted?]} (failed-file-check failure {})
        stopped (:stopped stop "")]
    (is (= :file-check-failed (:stop-reason stop)))
    (is (= (str "the file check failed after mutant one: " prefix
                "\nFiles may have changed. Check the working directory before running again.")
           stopped))
    (is (= stopped (String. (.getBytes stopped java.nio.charset.StandardCharsets/UTF_8)
                            java.nio.charset.StandardCharsets/UTF_8)))
    (is (false? interrupted?))))

(deftest failed-file-check-isolates-and-restores-an-incoming-interrupt
  (let [incoming-interrupt? (Thread/interrupted)]
    (try
      (doseq [interrupted? [false true]
              failure [(RuntimeException. "ordinary failure")
                       (InterruptedException. "interrupted")]]
        (when interrupted?
          (.interrupt (Thread/currentThread)))
        (let [result (failed-file-check failure {})
              restored-interrupt? (Thread/interrupted)]
          (is (= (instance? InterruptedException failure) (:interrupted? result)))
          (is (= interrupted? restored-interrupt?))))
      (finally
        (Thread/interrupted)
        (when incoming-interrupt?
          (.interrupt (Thread/currentThread)))))))

(deftest an-unprintable-file-check-failure-still-gives-a-bounded-stop
  (let [message (apply str (repeat 1000 "x"))
        failure (ex-info message {:x (lazy-seq (throw (Exception. "boom")))})
        {:keys [stop callbacks interrupted?]} (failed-file-check failure {})
        stopped (:stopped stop "")]
    (is (false? interrupted?))
    (is (= :file-check-failed (:stop-reason stop)))
    (is (= (str "the file check failed after mutant one: clojure.lang.ExceptionInfo: "
                (apply str (repeat (- 500 (count "clojure.lang.ExceptionInfo: ")) "x"))
                "\nFiles may have changed. Check the working directory before running again.")
           stopped))
    (is (< (count stopped) 650))
    (is (= [[:forget {:id "one"
                      :def "f"}]] callbacks))))

(deftest a-file-check-failure-whose-message-throws-falls-back-to-its-class
  (doseq [message-failure [(Exception. "message broke")
                           (java.util.concurrent.CancellationException. "message cancelled")]]
    (let [failure (proxy [RuntimeException] []
                    (getMessage [] (throw message-failure)))
          {:keys [stop callbacks interrupted?]} (failed-file-check failure {})]
      (is (false? interrupted?))
      (is (= :file-check-failed (:stop-reason stop)))
      (is (= (str "the file check failed after mutant one: " (.getName (class failure))
                  "\nFiles may have changed. Check the working directory before running again.")
             (:stopped stop)))
      (is (= [[:forget {:id "one"
                        :def "f"}]] callbacks)))))

(deftest a-failed-file-check-keeps-a-restore-failure-and-its-warning
  (let [{:keys [stop callbacks interrupted?]} (failed-file-check (Exception. "file check broke") {:restore-error "restore broke"})]
    (is (false? interrupted?))
    (is (= :file-check-failed (:stop-reason stop)))
    (is (= "restore broke" (:restore-error stop)))
    (is (str/includes? (:stopped stop) "java.lang.Exception: file check broke"))
    (is (str/includes? (:stopped stop) "\nAlso, restoring f failed, so the namespace stays mutated: restore broke"))
    (is (empty? (:results stop)))
    (is (= 11 (:unfinished-ms stop)))
    (is (= [{:id "two"
             :def "f"}] (:unreached stop)))
    (is (= [[:forget {:id "one"
                      :def "f"}]] callbacks))))

(deftest a-stuck-later-check-with-no-file-change-stops-the-plan
  (fixtures/with-temp-dir
    (fn [root]
      (with-more-stages {:loop-at :b}
        (fn [context mutant]
          (let [look guard/look
                looks (atom 0)
                result (with-redefs [guard/look (fn [guard]
                                                  (swap! looks inc)
                                                  (look guard))]
                         (quietly-run (assoc context :fixed-timeout? true :timeout-ms 100
                                             :guard (guard-on root)) [mutant]))]
            (is (= :plan-stuck (:stop-reason result)))
            (is (= 1 @looks))
            (is (empty? (:results result)))
            (is (= [mutant] (:unreached result)))))))))

(deftest a-stuck-later-check-keeps-the-unfinished-mutants-stage-time
  (with-more-stages {:loop-at :c}
    (fn [context mutant]
      (let [stage run/run-mutant-stage*
            ran (atom [])
            recorded (atom [])
            forgotten (atom [])
            later (assoc mutant :id "later")
            result (with-redefs [run/run-mutant-stage* (fn [context mutant]
                                                         (let [result (assoc (stage context mutant) :ms 7)]
                                                           (swap! ran conj result)
                                                           result))]
                     (quietly-run (assoc context :fixed-timeout? true :timeout-ms 100
                                         :on-result #(swap! recorded conj %)
                                         :on-forget #(swap! forgotten conj %)) [mutant later]))]
        (is (= :plan-stuck (:stop-reason result)))
        (is (= 2 (count @ran)))
        (is (= 14 (:unfinished-ms result) (reduce + (map :ms @ran))))
        (is (empty? (:results result)))
        (is (empty? @recorded))
        (is (= [mutant] @forgotten)
            "the cache drops what it held of the mutant")
        (is (= [mutant later] (:unreached result)))))))

(deftest a-stuck-retry-stops-before-the-next-mutant
  (with-more-stages {:kill-at :c}
    (fn [context mutant]
      (with-redefs [run/timed (fn [f] (assoc (f) :ms 0))
                    run/default-timeout-ms #(* 10 (long %))]
        (quietly-run context [mutant])
        (let [calls (atom [])
              run-tests run/run-tests
              result (with-redefs [run/stuck? #(boolean (:retry-stuck? %))
                                   run/run-tests (fn [& args]
                                                   (let [mutant? (and (= 4 (count args)) (= 81 ((resolve 'mutacio.fixtures.target/width))))
                                                         tests (nth args 2 nil)
                                                         limit (second args)]
                                                     (when mutant? (swap! calls conj [tests limit]))
                                                     (cond
                                                       (and mutant? (= limit 900)) {:outcome :timeout
                                                                                    :retry-stuck? true}
                                                       (and mutant? (= tests '[mutacio.fixtures.checks-test/b])) {:outcome :timeout}
                                                       :else (apply run-tests args))))]
                       (quietly-run context [mutant mutant]))
              retried (first (:results result))]
          (is (= :stuck (:stop-reason result)))
          (is (= [mutant] (:unreached result)))
          (is (= 1 (count (:results result))))
          (is (= :timeout (:outcome retried)))
          (is (:retried? retried))
          (is (true? (:stuck? retried)))
          (is (= 900 (:timeout-ms retried)))
          (is (= '[[[mutacio.fixtures.checks-test/a] 100]
                   [[mutacio.fixtures.checks-test/b] 200]
                   [[mutacio.fixtures.checks-test/a mutacio.fixtures.checks-test/b mutacio.fixtures.checks-test/c] 900]]
                 @calls)))))))

(deftest a-middle-stage-slowdown-is-reported-as-a-timeout
  (let [run-project (fn [two?]
                      (with-more-stages {:delay-at :c
                                         :delay-ms 450}
                        (fn [context mutant]
                          (with-redefs [run/timed (fn [f] (assoc (f) :ms 0))
                                        run/default-timeout-ms #(+ 50 (long %))]
                            (let [run #(quietly-run context [mutant])
                                  result (if two? (with-redefs [run/stage-budgets-ms [10]] (run)) (run))]
                              (-> result
                                  (assoc :defs-in-scope ["width"] :plans @(:plans context))
                                  report/summarize
                                  (assoc :stages (get @(:plan-stages context) "width"))))))))
        two (run-project true)
        more (run-project false)]
    (is (= :survived (-> two :mutants first :outcome)))
    (is (= :timeout (-> more :mutants first :outcome)))
    (is (= 1 (get-in more [:totals :timeout])))
    (is (= 240 (-> more :mutants first :timeout-ms)))
    (is (= [1 2 3] (mapv :stage (:stages more))))))

(deftest a-failed-middle-check-falls-back-and-retries-every-test
  (with-more-stages {:fail-check-at :c
                     :delay-at :d
                     :delay-ms 200
                     :transient? true}
    (fn [context mutant]
      (let [calls (atom [])
            run-tests run/run-tests
            context (assoc context :timeout-ms 100)
            result (with-redefs [run/run-tests (fn [& args]
                                                 (when (and (= 4 (count args)) (= 81 ((resolve 'mutacio.fixtures.target/width))))
                                                   (swap! calls conj [(nth args 2) (second args)]))
                                                 (apply run-tests args))]
                     (:results (quietly-run context [mutant mutant])))]
        (is (= [:passed :passed] (mapv :outcome result)))
        (is (:retried? (first result)))
        (is (= [[nil 100] [nil 300] [nil 100]] (filterv #(nil? (first %)) @calls)))
        (is (= {:kind :every} (get @(:plans context) "width")))
        (is (= [:subset :subset :every] (mapv :kind (get @(:plan-stages context) "width"))))
        (is (= [1 2 3] (mapv :stage (get @(:plan-stages context) "width"))))))))

(deftest all-tests-use-one-run-in-the-usual-order
  (with-more-stages {}
    (fn [context mutant]
      (let [events @(resolve 'mutacio.fixtures.target/events)]
        (is (= :passed (:outcome (run/run-tests (:test-nss context) 1000
                                                '[mutacio.fixtures.checks-test/e mutacio.fixtures.checks-test/d
                                                  mutacio.fixtures.checks-test/c mutacio.fixtures.checks-test/b
                                                  mutacio.fixtures.checks-test/a mutacio.fixtures.target-test/own]))))
        (reset! events [])
        (is (= :passed (:outcome (run/run-tests (:test-nss context) 1000))))
        (is (nil? @@(resolve 'mutacio.fixtures.target/state)))
        (is (false? @@(resolve 'mutacio.fixtures.target/ready)))
        (let [usual-order (mapv first @events)]
          (reset! events [])
          (is (= :passed (-> (quietly-run (assoc context :select? false) [mutant]) :results first :outcome)))
          (is (empty? @(:plan-stages context)))
          (is (= usual-order (mapv first @events)))
          (is (= (repeat 6 81) (mapv second @events))))))))

(deftest a-restore-error-after-a-middle-stage-starts-no-later-check
  (with-more-stages {}
    (fn [context mutant]
      (let [restores (atom 0)
            load-text run/load-text
            result (with-redefs [run/load-text (fn [target text options]
                                                 (when (and (str/includes? text "80") (= 2 (swap! restores inc)))
                                                   (throw (ex-info "restore failed" {})))
                                                 (load-text target text options))]
                     (quietly-run context [mutant]))]
        (is (= :restore-error (:stop-reason result)))
        (is (= "restore failed" (:restore-error result)))
        (is (= [1 2] (mapv :stage (get @(:plan-stages context) "width"))))))))

(defn- run-with-restore-failure
  "Run `mutants` and fail the restore of `width` at the `n`th load of its original."
  [context mutants n]
  (let [restores (atom 0)
        recorded (atom [])
        forgotten (atom [])
        load-text run/load-text
        result (with-redefs [run/load-text (fn [target text options]
                                             (when (and (str/includes? text "80") (= n (swap! restores inc)))
                                               (throw (ex-info "restore failed" {})))
                                             (load-text target text options))]
                 (quietly-run (assoc context
                                     :on-result #(swap! recorded conj %)
                                     :on-forget #(swap! forgotten conj %))
                              mutants))]
    (assoc result :recorded @recorded :forgotten @forgotten)))

(deftest a-restore-error-before-the-killing-stage-leaves-the-mutant-unreached
  (with-more-stages {:kill-at :c}
    (fn [context mutant]
      (let [later (assoc mutant :id "later")
            result (run-with-restore-failure context [mutant later] 2)]
        (is (= :restore-error (:stop-reason result)))
        (is (= "restore failed" (:restore-error result)))
        (is (empty? (:results result))
            "a partial pass is no survivor")
        (is (empty? (:recorded result))
            "so the cache gets no outcome")
        (is (= [mutant] (:forgotten result))
            "and drops the one it held")
        (is (= [mutant later] (:unreached result))
            "and the next run runs it again")
        (is (= [1 2] (mapv :stage (get @(:plan-stages context) "width"))))))))

(deftest a-failed-restore-before-later-stages-keeps-the-unfinished-mutants-stage-time
  (with-more-stages {:kill-at :c}
    (fn [context mutant]
      (let [stage run/run-mutant-stage*
            ran (atom [])
            later (assoc mutant :id "later")
            result (with-redefs [run/run-mutant-stage* (fn [context mutant]
                                                         (let [result (assoc (stage context mutant) :ms 7)]
                                                           (swap! ran conj result)
                                                           result))]
                     (run-with-restore-failure context [mutant later] 2))]
        (is (= :restore-error (:stop-reason result)))
        (is (= 2 (count @ran)))
        (is (= 14 (:unfinished-ms result) (reduce + (map :ms @ran))))
        (is (empty? (:results result)))
        (is (empty? (:recorded result)))
        (is (= [mutant] (:forgotten result)))
        (is (= [mutant later] (:unreached result)))))))

(deftest a-restore-error-after-the-last-stage-keeps-the-survivor
  (with-more-stages {}
    (fn [context mutant]
      (let [later (assoc mutant :id "later")
            result (run-with-restore-failure context [mutant later] 5)]
        (is (= :restore-error (:stop-reason result)))
        (is (= [1 2 3 4 5] (mapv :stage (get @(:plan-stages context) "width"))))
        (is (= [:passed] (mapv :outcome (:results result))))
        (is (nat-int? (-> result :results first :ms))
            "the survivor keeps its time")
        (is (not (contains? result :unfinished-ms))
            "so it is not counted twice")
        (is (= (:results result) (:recorded result)))
        (is (empty? (:forgotten result)))
        (is (= [later] (:unreached result)))))))

(deftest a-restore-error-with-no-message-starts-no-later-check-or-mutant
  (with-more-stages {}
    (fn [context mutant]
      (let [restores (atom 0)
            load-text run/load-text
            result (with-redefs [run/load-text (fn [target text options]
                                                 (when (and (str/includes? text "80") (= 2 (swap! restores inc)))
                                                   (throw (RuntimeException.)))
                                                 (load-text target text options))]
                     (quietly-run context [mutant mutant]))]
        (is (= :restore-error (:stop-reason result)))
        (is (= "java.lang.RuntimeException" (:restore-error result)))
        (is (= [1 2] (mapv :stage (get @(:plan-stages context) "width"))))
        (is (empty? (:results result)))
        (is (= [mutant mutant] (:unreached result)))))))
