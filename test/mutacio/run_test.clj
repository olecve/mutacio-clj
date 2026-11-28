(ns mutacio.run-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [mutacio.cache :as cache]
   [mutacio.fixtures :as fixtures]
   [mutacio.forms :as forms]
   [mutacio.guard :as guard]
   [mutacio.run :as run]))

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

(def ^:private validation-tests
  "A test namespace whose only assertion catches every exception, as `(thrown? Throwable …)` does."
  (str "(ns mutacio.fixtures.thrown (:require [clojure.test :refer [deftest is]]))\n"
       "(def validate (fn [x] (when-not (pos? x) (throw (ex-info \"no\" {})))))\n"
       "(deftest rejects-zero (is (thrown? Throwable (validate 0))))\n"))

(deftest failure-inside-thrown-assertion-still-kills
  (fixtures/sample-ns 'mutacio.fixtures.thrown)
  (try
    (run/load-text 'mutacio.fixtures.thrown validation-tests)
    (is (= :passed (:outcome (run/run-tests ['mutacio.fixtures.thrown] 10000))))
    (run/load-text 'mutacio.fixtures.thrown "(def validate (fn [_] nil))")
    (is (= :failed (:outcome (run/run-tests ['mutacio.fixtures.thrown] 10000)))
        "thrown? assertion that fails is recorded before its catch can swallow it")
    (finally (remove-ns 'mutacio.fixtures.thrown))))

(deftest coverage-records-calls-made-on-worker-threads
  (fixtures/with-target (str fixtures/target-tests
                             "(deftest on-thread (let [p (promise)]"
                             " (.start (Thread. #(deliver p (target/label 0))))"
                             " (is (= :down @p))))\n")
    (fn []
      (let [{:keys [tests recorded]} (run/coverage 'mutacio.fixtures.target
                                                   ["positive?" "label" "unused"]
                                                   ['mutacio.fixtures.target-test]
                                                   10000)
            test-var #(ns-resolve 'mutacio.fixtures.target-test %)]
        (is (= #{"positive?" "label" "unused"} recorded))
        (is (= #{(test-var 'labels) (test-var 'on-thread)} (get tests "label"))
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

(def ^:private coverage-tests
  (str fixtures/target-tests
       "(defn setup-once [f] (target/positive? 2) (f))\n"
       "(clojure.test/use-fixtures :once setup-once)\n"
       "(deftest all-labels (labels) (is (= :up (target/label 2))))\n"))

(defn- coverage-of []
  (run/coverage 'mutacio.fixtures.target ["positive?" "label" "unused"]
                ['mutacio.fixtures.target-test] 10000))

(deftest coverage-tells-fixture-calls-and-nested-tests
  (fixtures/with-target coverage-tests
    (fn []
      (let [{:keys [tests reached-outside hooked?]} (coverage-of)
            test-var #(ns-resolve 'mutacio.fixtures.target-test %)]
        (is (contains? reached-outside "positive?")
            "call from a fixture is reached outside a test")
        (is (contains? (get tests "label") (test-var 'all-labels))
            "call after a nested test returns is still the outer test's")
        (is (= #{(test-var 'labels) (test-var 'all-labels)} (get tests "positive?"))
            "call inside a nested test also belongs to the test that called it")
        (is (false? hooked?))))))

(def ^:private state-tests
  (str fixtures/target-tests
       "(def state (atom nil))\n"
       "(deftest needs-state (is (= 1 @state)))\n"))

(deftest test-plan-runs-every-test-when-selection-is-unsafe
  (fixtures/with-target state-tests
    (fn []
      (let [test-var #(ns-resolve 'mutacio.fixtures.target-test %)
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
                  :tests #{(test-var 'labels)}}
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

(deftest coverage-notices-a-test-ns-hook
  (fixtures/with-target (str fixtures/target-tests "(defn test-ns-hook [] (labels))\n")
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
  (fixtures/with-target (str fixtures/target-tests
                             "(def release (atom false))\n"
                             "(deftest spins (while (not @release)) (is true))\n")
    (fn []
      (let [release @(ns-resolve 'mutacio.fixtures.target-test 'release)
            spins (ns-resolve 'mutacio.fixtures.target-test 'spins)]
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
  (fixtures/with-target (str fixtures/target-tests
                             "(deftest inner (is (= :down (target/label 1))))\n"
                             "(deftest outer (inner))\n")
    (fn []
      (is (= "mutacio.fixtures.target-test/inner"
             (-> (run/run-tests ['mutacio.fixtures.target-test]
                                5000
                                [(ns-resolve 'mutacio.fixtures.target-test 'outer)])
                 :killed-by
                 symbol
                 str))
          "failure inside nested test names that test"))))

(deftest run-all-stops-at-mutant-whose-tests-keep-running
  (fixtures/with-target (str "(ns mutacio.fixtures.target)\n"
                             "(defn done? [] true)\n")
    (str "(ns mutacio.fixtures.target-test (:require [clojure.test :refer [deftest is]]"
         " [mutacio.fixtures.target :as target]))\n"
         "(def release (atom false))\n"
         "(deftest waits (while (not (or (target/done?) @release))) (is true))\n")
    (fn []
      (let [release @(ns-resolve 'mutacio.fixtures.target-test 'release)
            source (str "(ns mutacio.fixtures.target)\n"
                        "(defn done? [] true)\n")]
        (try
          (let [{:keys [stopped unreached stop-reason]}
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
            (is (= ["true"] (map :from unreached))
                "later mutant at same position left unreached"))
          (finally (reset! release true)))))))

(deftest of-namespace-matches-functions-and-types-of-that-namespace-only
  (fixtures/sample-ns 'mutacio.fixtures.target.inner)
  (try
    (run/load-text 'mutacio.fixtures.target.inner "(deftype Helper [])")
    (fixtures/with-target (str "(ns mutacio.fixtures.target)\n"
                               "(import 'mutacio.fixtures.target.inner.Helper)\n"
                               "(deftype Runner [])\n"
                               "(defrecord Point [x])\n"
                               "(deftype Worker$Impl [])\n")
      "(ns mutacio.fixtures.target-test)\n"
      (fn []
        (let [code (run/namespace-code 'mutacio.fixtures.target)
              of-target? #(run/of-namespace? % code)]
          (is (of-target? "mutacio.fixtures.target$f"))
          (is (of-target? "mutacio.fixtures.target$f$fn__12"))
          (is (of-target? "mutacio.fixtures.target.Runner") "a deftype")
          (is (of-target? "mutacio.fixtures.target.Point") "a defrecord")
          (is (of-target? "mutacio.fixtures.target.Runner$fn__12") "a function in a type's method")
          (is (of-target? "mutacio.fixtures.target.Worker$Impl") "a type with a $ in its name")
          (is (not (of-target? "mutacio.fixtures.target.Point2")) "a class whose name only starts like a type's")
          (is (not (of-target? "mutacio.fixtures.target.inner$f")) "a function of a child namespace")
          (is (not (of-target? "mutacio.fixtures.target.inner.Helper")) "a type of a child namespace, imported")
          (is (not (of-target? "mutacio.fixtures.target.Other")) "a class the namespace does not define")
          (is (not (of-target? "mutacio.fixtures.target_test$f")) "a namespace whose name only starts the same")
          (is (not (of-target? "other.target$f"))))))
    (finally (remove-ns 'mutacio.fixtures.target.inner))))

(deftest run-all-stops-at-mutant-whose-future-keeps-running
  (fixtures/with-target (str "(ns mutacio.fixtures.target)\n"
                             "(defn done? [] true)\n")
    (str "(ns mutacio.fixtures.target-test (:require [clojure.test :refer [deftest is]]"
         " [mutacio.fixtures.target :as target]))\n"
         "(def release (atom false))\n"
         "(deftest waits (is (true? @(future (while (not (or (target/done?) @release))) true))))\n")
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
                               (:selected (forms/scope (str "(ns mutacio.fixtures.target)\n"
                                                            "(defn done? [] true)\n")
                                                       {}))))]
            (is (= :stuck stop-reason)
                "the interrupt ends the deref in the test thread, but the future still runs")
            (is (= [[:timeout true]] (map (juxt :outcome :stuck?) results))))
          (finally (reset! release true)))))))

(deftest test-plan-notices-a-thread-the-target-started
  (fixtures/with-target (str "(ns mutacio.fixtures.target)\n"
                             "(def release (atom false))\n"
                             "(defn spin [] (future (while (not @release))) nil)\n")
    (str "(ns mutacio.fixtures.target-test (:require [clojure.test :refer [deftest is]]"
         " [mutacio.fixtures.target :as target]))\n"
         "(deftest spins (target/spin) (Thread/sleep 10000) (is true))\n")
    (fn []
      (let [release @(ns-resolve 'mutacio.fixtures.target 'release)
            spins (ns-resolve 'mutacio.fixtures.target-test 'spins)]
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
  (fixtures/with-target (str "(ns mutacio.fixtures.target)\n"
                             "(def release (atom false))\n"
                             "(deftype Runner [] Runnable (run [_] (while (not @release))))\n"
                             "(defn spin [] (.start (Thread. (Runner.))))\n")
    (str "(ns mutacio.fixtures.target-test (:require [clojure.test :refer [deftest is]]"
         " [mutacio.fixtures.target :as target]))\n"
         "(deftest spins (target/spin) (Thread/sleep 10000) (is true))\n")
    (fn []
      (let [release @(ns-resolve 'mutacio.fixtures.target 'release)
            spins (ns-resolve 'mutacio.fixtures.target-test 'spins)]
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
  (fixtures/with-target (str fixtures/target-tests
                             "(def release (atom false))\n"
                             "(def pool (java.util.concurrent.Executors/newSingleThreadScheduledExecutor))\n"
                             "(defn spin [] (while (not @release)))\n"
                             "(deftest spins (.schedule pool ^Runnable spin 300 java.util.concurrent.TimeUnit/MILLISECONDS)"
                             " (Thread/sleep 10000) (is true))\n")
    (fn []
      (let [release @(ns-resolve 'mutacio.fixtures.target-test 'release)
            ^java.util.concurrent.ExecutorService pool @(ns-resolve 'mutacio.fixtures.target-test 'pool)
            spins (ns-resolve 'mutacio.fixtures.target-test 'spins)]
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
  (fixtures/with-target (str fixtures/target-tests
                             "(deftest waits @(future (Thread/sleep 300) (target/label 1)) (is true))\n")
    (fn []
      (is (= {:kind :every}
             (run/test-plan {:target 'mutacio.fixtures.target
                             :test-nss ['mutacio.fixtures.target-test]
                             :timeout-ms 100
                             :select? true
                             :covered {:tests {"label" #{(ns-resolve 'mutacio.fixtures.target-test 'waits)}}
                                       :recorded #{"label"}}
                             :plans (atom {})}
                            "label"))
          "the future's pool thread stays alive, but no longer runs the tests' code"))))

(deftest test-plan-notices-a-type-the-tests-define
  (fixtures/with-target (str fixtures/target-tests
                             "(def release (atom false))\n"
                             "(defn start-late [] (binding [*ns* (the-ns 'mutacio.fixtures.target-test)]"
                             " (eval '(deftype Late [] Runnable (run [_] (while (not @release)))))"
                             " (.start (Thread. ^Runnable (eval '(Late.))))))\n"
                             "(deftest spins (start-late) (Thread/sleep 10000) (is true))\n")
    (fn []
      (let [release @(ns-resolve 'mutacio.fixtures.target-test 'release)]
        (try
          (is (= {:kind :stuck}
                 (run/test-plan {:target 'mutacio.fixtures.target
                                 :test-nss ['mutacio.fixtures.target-test]
                                 :timeout-ms 200
                                 :select? true
                                 :covered {:tests {"label" #{(ns-resolve 'mutacio.fixtures.target-test 'spins)}}
                                           :recorded #{"label"}}
                                 :plans (atom {})}
                                "label"))
              "the looping thread runs only the method of a type the test defined")
          (finally (reset! release true)))))))

(deftest test-plan-ignores-an-idle-pool-thread-that-a-factory-wraps
  (fixtures/with-target (str fixtures/target-tests
                             "(def pool (java.util.concurrent.Executors/newFixedThreadPool 1"
                             " (reify java.util.concurrent.ThreadFactory"
                             " (newThread [_ r] (Thread. ^Runnable (fn [] (.run ^Runnable r)))))))\n"
                             "(deftest waits @(.submit ^java.util.concurrent.ExecutorService pool ^Callable (fn [] 1))"
                             " (Thread/sleep 10000) (is true))\n")
    (fn []
      (let [^java.util.concurrent.ExecutorService pool @(ns-resolve 'mutacio.fixtures.target-test 'pool)]
        (try
          (is (= {:kind :every}
                 (run/test-plan {:target 'mutacio.fixtures.target
                                 :test-nss ['mutacio.fixtures.target-test]
                                 :timeout-ms 200
                                 :select? true
                                 :covered {:tests {"label" #{(ns-resolve 'mutacio.fixtures.target-test 'waits)}}
                                           :recorded #{"label"}}
                                 :plans (atom {})}
                                "label"))
              "the factory's function stays below the task loop while the thread waits for a task")
          (finally (.shutdown pool)))))))

(deftest test-plan-notices-a-thread-that-waits-on-a-pool
  (fixtures/with-target (str fixtures/target-tests
                             "(def pool (java.util.concurrent.Executors/newSingleThreadExecutor))\n"
                             "(deftest waits (future (.awaitTermination ^java.util.concurrent.ExecutorService pool"
                             " 1 java.util.concurrent.TimeUnit/HOURS))"
                             " (Thread/sleep 10000) (is true))\n")
    (fn []
      (let [^java.util.concurrent.ExecutorService pool @(ns-resolve 'mutacio.fixtures.target-test 'pool)]
        (try
          (is (= {:kind :stuck}
                 (run/test-plan {:target 'mutacio.fixtures.target
                                 :test-nss ['mutacio.fixtures.target-test]
                                 :timeout-ms 200
                                 :select? true
                                 :covered {:tests {"label" #{(ns-resolve 'mutacio.fixtures.target-test 'waits)}}
                                           :recorded #{"label"}}
                                 :plans (atom {})}
                                "label"))
              "a pool's method above the test's code is no task loop")
          (finally (.shutdown pool)))))))

(deftest test-plan-ignores-threads-that-ran-before-or-stopped-running-the-code
  (fixtures/with-target (str fixtures/target-tests
                             "(def release (atom false))\n"
                             "(def started (promise))\n"
                             "(defn spin [] (deliver started true) (while (not @release)))\n"
                             "(deftest waits @(future 1) (Thread/sleep 10000) (is true))\n")
    (fn []
      (let [release @(ns-resolve 'mutacio.fixtures.target-test 'release)
            started @(ns-resolve 'mutacio.fixtures.target-test 'started)
            spin @(ns-resolve 'mutacio.fixtures.target-test 'spin)
            waits (ns-resolve 'mutacio.fixtures.target-test 'waits)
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
  (fixtures/with-target (str fixtures/target-tests
                             "(def release (atom false))\n"
                             "(deftest spins (while (not @release)) (is true))\n")
    (fn []
      (let [release @(ns-resolve 'mutacio.fixtures.target-test 'release)
            spins (ns-resolve 'mutacio.fixtures.target-test 'spins)]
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

(deftest recorded-plans-name-tests-coverage-saw-call-each-definition
  (let [covered {:tests {"a" #{#'clojure.core/inc}
                         "b" #{}
                         "c" #{#'clojure.core/inc}
                         "e" #{#'clojure.core/inc}}
                 :recorded #{"a" "b" "e" "f"}
                 :reached-outside #{"e" "f"}
                 :test-count 2}]
    (is (= {"a" {:kind :subset
                 :tests #{#'clojure.core/inc}}}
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
  (str "(ns mutacio.fixtures.target)\n"
       "(def armed (atom false))\n"
       "(def step (do (when @armed (throw (ex-info \"restore fails\" {}))) inc))\n"))

(defn- arming-tests
  "Return tests that arm the target, so restoring `step` fails, and write a file into `root` when `write?`."
  [root write?]
  (str "(ns mutacio.fixtures.target-test (:require [clojure.test :refer [deftest is]]"
       " [mutacio.fixtures.target :as target]))\n"
       "(deftest arms (reset! target/armed true)"
       (when write? (str " (spit (java.io.File. " (pr-str (str root)) " \"note.txt\") \"x\")"))
       " (is true))\n"))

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
                     (cache/with-ids (filter #(= "step" (:def %)) (:selected (forms/scope arming-source {}))))))))

(deftest run-all-stops-at-mutant-whose-tests-changed-file-and-tells-failed-restore
  (fixtures/with-temp-dir
    (fn [root]
      (fixtures/with-target arming-source (arming-tests root true)
        (fn []
          (let [recorded (atom [])
                forgotten (atom [])
                {:keys [stop-reason stopped results unreached]}
                (run-guarded root {:on-result #(swap! recorded conj (:id %))
                                   :on-forget #(swap! forgotten conj (:id %))})]
            (is (= :files-changed stop-reason))
            (is (str/starts-with? stopped (str "the tests of the mutant step/3:66/inc->dec changed files in "
                                               (guard/folder-name root)
                                               ", and the runner did not undo them:\n  added note.txt\n")))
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
      (fixtures/with-target arming-source (arming-tests root false)
        (fn []
          (let [guard (guard-on root)
                _ (spit (java.io.File. root "early.txt") "x")
                {:keys [stopped]} (run-guarded root {:guard guard})]
            (is (str/starts-with? stopped "loading the mutant step/3:16/when->when-not changed files")
                "form of mutant runs while it loads, and may write")
            (is (str/includes? stopped (str "\nLoading the mutated definition step, or putting the original back, changed"
                                            " them. Delete or restore them, and look at the top-level code of step.")))
            (is (not (str/includes? stopped "Files/createTempDirectory"))
                "no test ran, so no test folder to fix")))))))

(def ^:private unviable-source
  (str "(ns mutacio.fixtures.target)\n"
       "(defn pick [x] (case x true :yes false :no))\n"))

(deftest run-all-takes-no-snapshot-after-unviable-mutant
  (fixtures/with-temp-dir
    (fn [root]
      (fixtures/with-target unviable-source
        (str "(ns mutacio.fixtures.target-test (:require [clojure.test :refer [deftest is]]"
             " [mutacio.fixtures.target :as target]))\n"
             "(deftest picks (is (= :yes (target/pick true))))\n")
        (fn []
          (let [guard (guard-on root)
                _ (spit (java.io.File. root "early.txt") "x")
                {:keys [stopped results]}
                (run-guarded root {:guard guard
                                   :mutants (remove #(= :body (:swap %))
                                                    (cache/with-ids (:selected (forms/scope unviable-source {}))))})]
            (is (nil? stopped))
            (is (= [:unviable :unviable] (map :outcome results))
                "duplicate case constant does not compile, so no code ran")))))))

(deftest run-all-stops-at-failed-restore-when-no-file-changed
  (fixtures/with-temp-dir
    (fn [root]
      (fixtures/with-target arming-source (arming-tests root false)
        (fn []
          (let [{:keys [stop-reason stopped]} (run-guarded root {})]
            (is (= :restore-error stop-reason))
            (is (str/starts-with? stopped "restoring step failed"))))))))

(def ^:private done-source
  (str "(ns mutacio.fixtures.target)\n"
       "(defn done? [] true)\n"))

(deftest run-all-tells-changed-files-of-mutant-whose-tests-still-run
  (fixtures/with-temp-dir
    (fn [root]
      (fixtures/with-target done-source
        (str "(ns mutacio.fixtures.target-test (:require [clojure.test :refer [deftest is]]"
             " [mutacio.fixtures.target :as target]))\n"
             "(def release (atom false))\n"
             "(deftest waits (spit (java.io.File. " (pr-str (str root)) " \"note.txt\") \"x\")"
             " (while (not (or (target/done?) @release))) (is true))\n")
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
