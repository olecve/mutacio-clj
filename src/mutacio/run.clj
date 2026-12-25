(ns mutacio.run
  "Load mutants into the target namespace and run its tests on each: coverage, test plans, timeouts and stuck threads."
  {:mutate/skip "the runner uses it to test each mutant, so a mutant here can break the run"}
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :as t]
   [mutacio.error :as error]
   [mutacio.forms :as forms]
   [mutacio.guard :as guard]
   [mutacio.parser :as parser]
   [mutacio.report :as report]
   [rewrite-clj.zip :as z])
  (:import
   (java.io ByteArrayOutputStream OutputStream PrintStream Writer)
   (java.nio ByteBuffer CharBuffer)
   (java.nio.charset CodingErrorAction StandardCharsets)
   (java.util.concurrent CountDownLatch TimeUnit)))

(def ^:dynamic *show-test-output*
  "Keep the current destinations of `*out*`, `*err*` and the process streams during test runs when true."
  false)

(defn load-text
  "Read and evaluate every form of `text` in `target`, reader conditionals read for Clojure.

  Line numbers start at `line`, so the vars keep the position of their source."
  ([target text] (load-text target text {}))
  ([target text {:keys [file line]}]
   (binding [*ns* (the-ns target)
             *file* (or file *file*)]
     (let [reader (doto (clojure.lang.LineNumberingPushbackReader. (java.io.StringReader. text))
                    (.setLineNumber (int (or line 1))))]
       (loop []
         (let [form (read {:read-cond :allow
                           :eof ::eof}
                          reader)]
           (when-not (= ::eof form)
             (eval form)
             (recur))))))))

(def ^:private unviable-phases
  "Phases of a Clojure error that come before the code runs: the mutant could not be read or compiled."
  #{:read-source :macro-syntax-check :macroexpansion :compile-syntax-check :compilation})

(defn load-outcome
  "Return nil when loading succeeds, :unviable for a read or compile error, and :failed for one the code threw."
  [load!]
  (try
    (load!)
    nil
    (catch Throwable e
      (if (or (instance? clojure.lang.LispReader$ReaderException e)
              (contains? unviable-phases (:clojure.error/phase (ex-data e))))
        :unviable
        :failed))))

(defn namespace-code
  "Return what the classes of the namespace `ns-sym` are named: {:fn-prefix … :types …}.

  A function compiles to `my.ns$f`. A `deftype` or `defrecord` compiles to `my.ns.Runner`, and
  the namespace imports it. A function of a child namespace, `my.ns.inner$f`, looks the same
  as a function in a type's method, `my.ns.Runner$fn__12`, so the imports tell them apart."
  [ns-sym]
  (let [munged (munge (name ns-sym))]
    {:fn-prefix (str munged "$")
     :types (set (for [[_ ^Class c] (ns-imports ns-sym)
                       :when (= munged (.getPackageName c))]
                   (.getName c)))}))

(defn of-namespace?
  "True when the class named `class-name` holds code of a namespace, given its [[namespace-code]]."
  [class-name {:keys [fn-prefix types]}]
  (or (str/starts-with? class-name fn-prefix)
      (some #(or (= class-name %) (str/starts-with? class-name (str % "$"))) types)))

(defn- task-loop?
  "True when `frame` is the loop of a pool thread that takes one task after another."
  [^StackTraceElement frame]
  (and (= "runWorker" (.getMethodName frame))
       (contains? #{"java.util.concurrent.ThreadPoolExecutor" "java.util.concurrent.ForkJoinPool"}
                  (.getClassName frame))))

(defn- busy-threads
  "Return the threads, other than this one, that run code of a namespace in `nss`.

  Only the frames above a pool thread's task loop count, so the function a thread factory
  wraps around the loop does not make an idle pool thread busy."
  [nss]
  (let [watched (map namespace-code nss)
        current (Thread/currentThread)]
    (set (for [[^Thread thread frames] (Thread/getAllStackTraces)
               :when (and (not= current thread)
                          (some (fn [^StackTraceElement frame]
                                  (some #(of-namespace? (.getClassName frame) %) watched))
                                (take-while (complement task-loop?) frames)))]
           thread))))

(defn- test-var
  "Return the var of the test named by the qualified symbol `test-sym`, or throw when no loaded namespace has it."
  [test-sym]
  (or (find-var test-sym)
      (throw (ex-info (str "No test " test-sym " is loaded.") {:test test-sym}))))

(defn interrupt-test-thread!
  "Interrupt the test thread, with a separate call so a test can wait for the interrupt's effects."
  [^Thread thread]
  (.interrupt thread))

(defn- output-writer
  "Write characters to `stream` at once, so Clojure and Java output keep their order."
  [^PrintStream stream]
  (proxy [Writer] []
    (write
      ([value]
       (cond
         (number? value) (.print stream (unchecked-char value))
         (string? value) (.print stream ^String value)
         :else (.print stream ^chars value)))
      ([value offset length]
       (.print stream (if (string? value)
                        (.substring ^String value offset (+ offset length))
                        (String. ^chars value offset length)))))
    (flush [] (.flush stream))
    (close [] (.flush stream))))

;; The process streams are replaced once and never put back. Each write goes to the last scope
;; still open: a capture keeps bytes, a console scope decodes them to text in its own charset.
;; Scopes only open and close their own entry, so nested runs can end in any order.
(defonce ^:private scopes
  (atom {:console nil
         :open []}))

(defn- scope [out err text?]
  {:out out
   :err err
   :text? text?
   :pending (atom {})})

(defn- current-scope []
  (let [{:keys [console open]} @scopes]
    (or (peek open) console)))

(defn- decode!
  "Return the text of the bytes that `scope` holds for `channel` and the new bytes, keeping an unfinished character.

  With `end?`, decode every byte, so an unfinished character becomes a replacement character."
  [{:keys [pending]} channel ^bytes bytes offset length end?]
  (let [^bytes held (get @pending channel (byte-array 0))
        input (doto (ByteBuffer/allocate (+ (alength held) (int length)))
                (.put held)
                (.put bytes (int offset) (int length))
                (.flip))
        output (-> input .remaining inc CharBuffer/allocate)
        decoder (doto (.newDecoder StandardCharsets/UTF_8)
                  (.onMalformedInput CodingErrorAction/REPLACE)
                  (.onUnmappableCharacter CodingErrorAction/REPLACE))]
    (.decode decoder input output (boolean end?))
    (when end?
      (.flush decoder output))
    (.flip output)
    (let [tail (byte-array (.remaining input))]
      (.get input tail)
      (swap! pending assoc channel tail))
    (.toString output)))

(defn- settle!
  "Print what `scope` still holds for `channel`, an unfinished character as a replacement character."
  [scope channel]
  (when (:text? scope)
    (let [text (locking scopes (decode! scope channel (byte-array 0) 0 0 true))]
      (when (seq text)
        (.print ^PrintStream (get scope channel) ^String text)))))

(defn- forward-bytes!
  [channel ^bytes bytes offset length]
  ;; The write itself happens outside the lock: a console that blocks must not stop a run from
  ;; opening its capture.
  (let [[^PrintStream stream text] (locking scopes
                                     (let [current (current-scope)]
                                       [(get current channel)
                                        (when (:text? current)
                                          (decode! current channel bytes offset length false))]))]
    (if text
      (.print stream ^String text)
      (.write stream bytes (int offset) (int length)))))

(defn forwarding-stream
  "Return a stream that sends bytes to the current scope's `channel`."
  [channel]
  (PrintStream.
   (proxy [OutputStream] []
     (write
       ([value] (forward-bytes! channel (byte-array [(unchecked-byte value)]) 0 1))
       ([bytes offset length] (forward-bytes! channel bytes offset length)))
     (flush []
       (.flush ^PrintStream (get (locking scopes (current-scope)) channel)))
     (close []
       (let [current (locking scopes (current-scope))]
         (settle! current channel)
         (.flush ^PrintStream (get current channel)))))
   true StandardCharsets/UTF_8))

(defn- install-streams!
  []
  (when-not (:console @scopes)
    (swap! scopes assoc :console (scope System/out System/err true))
    (System/setOut (forwarding-stream :out))
    (System/setErr (forwarding-stream :err))))

(defn- with-scope
  [scope f]
  (locking scopes
    (install-streams!)
    (swap! scopes update :open conj scope))
  (try
    (f)
    (finally
      (locking scopes
        (swap! scopes update :open #(filterv (fn [open] (not (identical? open scope))) %)))
      (settle! scope :out)
      (settle! scope :err))))

(defn with-console
  "Call `f` while the process streams print text to `out` and `err` in their own charsets.

  It is a scope like [[with-process-streams]], so a test can watch the console inside a run."
  [^PrintStream out ^PrintStream err f]
  (with-scope (scope out err true) f))

(defn with-process-streams
  "Call `f` while the process streams write to `out` and `err`, also from other threads.

  Scopes nest: when `f` ends, the streams write to the last scope still open, or to the
  console. Scopes can end in any order."
  [out err f]
  (with-scope (scope out err false) f))

(defn namespace-job
  "Describe a job that runs `test-nss` through the namespace runner in their given order."
  ([test-nss] (namespace-job test-nss test-nss))
  ([test-nss namespaces]
   {:type :namespaces
    :test-nss (vec test-nss)
    :namespaces (vec namespaces)}))

(defn test-job
  "Describe a job that runs explicit `tests` of one namespace, with the full loaded `test-nss` inventory.

  An empty test list runs nothing. Keep all loaded test namespaces in `test-nss` for nested call identity."
  [test-nss tests]
  (when (or (not-every? qualified-symbol? tests) (< 1 (->> tests (map namespace) distinct count)))
    (throw (error/setup-error "A test job must name tests of one namespace.")))
  {:type :tests
   :test-nss (vec test-nss)
   :tests (vec tests)})

(defn- as-job [job]
  (cond
    (map? job) job
    (and (seq job) (every? map? job)) {:type :batch
                                       :test-nss (->> job (mapcat :test-nss) distinct vec)
                                       :jobs (vec job)}
    :else (namespace-job job)))

(defn- execute-job! [{:keys [type namespaces tests jobs]}]
  (case type
    :namespaces (when (seq namespaces) (apply t/run-tests namespaces))
    :tests (when (seq tests) (t/test-vars (mapv test-var tests)))
    :batch (run! execute-job! jobs)
    (throw (error/setup-error "Unknown baseline job type."))))

(def ^:dynamic *test-start!*
  "Observe each outermost test start without changing test output."
  (fn [_]))

(def ^:dynamic *test-timeout!*
  "Observe the test thread before a worker baseline interrupts it.

  Leave nil for other runs."
  nil)

(defn observed-test-times
  "Add elapsed whole milliseconds for active tests to the completed test times."
  [completed starts now]
  (reduce-kv (fn [times test clocks]
               (if (seq clocks)
                 (update times test (fnil + 0) (long (/ (- now (last clocks)) 1e6)))
                 times)) completed starts))

(defn run-tests
  "Run the test namespaces quietly in a thread of their own, and return {:outcome … :killed-by … :output … :thread …}.

  Given `tests`, qualified symbols of tests, only those tests run, with their namespaces' fixtures. The outcome is
  :passed, :failed or :timeout, and :killed-by is the symbol of the test that failed first. A name
  of `tests` that no loaded namespace has makes the run fail, in the test thread, as when a mutant
  removed that test. A failure is
  recorded before the run is cut short, so an assertion that catches exceptions, such as
  `thrown?`, cannot hide it, and a run that failed before it timed out counts as failed. A
  timed-out thread is interrupted after its outcome and output are captured, so an error caused by that
  interrupt does not count as a test failure. A loop that never checks for it keeps running. A
  timed-out run also returns :watched, the test namespaces and `target`, and :busy-before, the threads that already ran their code before the tests, so
  [[stuck?]] can find a thread the tests started, such as a `future`. Given `watched-nss`, those
  namespaces are watched in place of `test-nss`.

  Keep `*out*`, `*err*`, clojure.test output and both process streams in one UTF-8 buffer.
  Forward the process streams to the last capture still open, or the console when none is open.
  With [[*show-test-output*]], leave `*out*`, `*err*` and the process streams alone, and keep only
  the clojure.test output. A logger that stored an original process stream before the first capture
  still writes straight to the console."
  ([test-nss timeout-ms] (run-tests test-nss timeout-ms nil))
  ([test-nss timeout-ms tests] (run-tests test-nss timeout-ms tests nil))
  ([test-nss timeout-ms tests target] (run-tests test-nss timeout-ms tests target test-nss))
  ([test-nss timeout-ms tests target watched-nss]
   (let [watched (cond-> (vec watched-nss) target (conj target))
         busy-before (busy-threads watched)
         failed (atom false)
         killed-by (atom nil)
         test-starts (atom {})
         test-ms (atom {})
         test-count (atom 0)
         output (ByteArrayOutputStream.)
         stream (PrintStream. output true StandardCharsets/UTF_8)
         writer (output-writer stream)
         show-test-output? *show-test-output*
         console-out (if show-test-output? *out* writer)
         console-err (if show-test-output? *err* writer)
         test-start! *test-start!*
         default-report (.getRawRoot #'t/report)
         report (fn [{:keys [type]
                      :as event}]
                  (default-report event)
                  ; a test that calls itself nests its events, so only its outermost call counts, once
                  (case type
                    :begin-test-ns (test-start! (ns-name (:ns event)))
                    :begin-test-var (let [test-sym (symbol (:var event))]
                                      (when (empty? (get @test-starts test-sym))
                                        (swap! test-count inc)
                                        (test-start! test-sym))
                                      (swap! test-starts update test-sym conj (System/nanoTime)))
                    :end-test-var (let [test-sym (symbol (:var event))
                                        starts (get @test-starts test-sym)]
                                    (swap! test-starts update test-sym pop)
                                    (when (= 1 (count starts))
                                      (swap! test-ms update test-sym (fnil + 0)
                                             (long (/ (- (System/nanoTime) (peek starts)) 1e6)))))
                    nil)
                  (when (contains? #{:fail :error} type)
                    (compare-and-set! killed-by nil (some-> (first t/*testing-vars*) symbol))
                    (reset! failed true)
                    (throw (AssertionError. "A test failed; the mutant is killed."))))
         result (promise)
         thread (Thread. ^Runnable (fn []
                                     (deliver result
                                              (try
                                                (binding [t/*test-out* writer
                                                          *out* console-out
                                                          *err* console-err
                                                          t/report report]
                                                  (if (map? tests)
                                                    (execute-job! tests)
                                                    (if (seq tests)
                                                    ;; test-vars groups by namespace in a hash map, which loses the order of more
                                                    ;; than eight namespaces, so each namespace group gets a call of its own.
                                                      (run! t/test-vars (partition-by (comp :ns meta) (mapv test-var tests)))
                                                      (apply t/run-tests test-nss))))
                                                (if @failed :failed :passed)
                                                (catch Throwable _ :failed)))))]
     (letfn [(run-thread []
               (.setDaemon thread true)
               (.start thread)
               (.join thread (long timeout-ms))
               (if (realized? result)
                 {:outcome @result
                  :killed-by @killed-by
                  :test-count @test-count
                  :test-ms (observed-test-times @test-ms @test-starts (System/nanoTime))
                  :output (.toString output StandardCharsets/UTF_8)}
                 (let [run {:outcome (if @failed :failed :timeout)
                            :killed-by @killed-by
                            :test-count @test-count
                            :test-ms (observed-test-times @test-ms @test-starts (System/nanoTime))
                            :output (.toString output StandardCharsets/UTF_8)
                            :thread thread
                            :watched watched
                            :busy-before busy-before}]
                   (when *test-timeout!* (*test-timeout!* (.getStackTrace thread)))
                   (interrupt-test-thread! thread)
                   run)))]
       (if show-test-output?
         (run-thread)
         (with-process-streams stream stream run-thread))))))

(defn- observed-tests
  [& args]
  (let [result (apply run-tests args)]
    ((or report/*test-observer* report/observe-tests!) result)
    result))

(defn- run-job [job timeout-ms watched-nss]
  (if (and (= :namespaces (:type job)) (seq (:namespaces job)))
    (observed-tests (:namespaces job) timeout-ms nil nil watched-nss)
    (observed-tests (:test-nss job) timeout-ms job nil watched-nss)))

(defonce ^:private instrument-options
  (atom {}))

(defn spec-entry
  "Return what spec keeps of the var `v` it instrumented, `{:raw … :wrapped …}`, or `nil`.

  Spec keeps it in a private atom. When the spec test namespace is not loaded, nothing is
  instrumented."
  [v]
  (some-> (find-ns 'clojure.spec.test.alpha)
          (ns-resolve 'instrumented-vars)
          deref
          deref
          (get v)))

(defn var-options
  "Return the options of `opts` that spec applies when it instruments the var `v` by the symbol `sym`.

  Spec looks up `:spec`, `:replace` and `:stub` by the exact symbol it was given, so only those
  entries count. They get the full name of `v` as their key, so a replay by that name matches
  them. Other options, such as `:gen`, stay."
  [opts sym v]
  (let [full (symbol v)
        entry (fn [m] (when-let [[_ value] (find m sym)] {full value}))]
    (cond-> (dissoc opts :spec :replace :stub)
      (entry (:spec opts)) (assoc :spec (entry (:spec opts)))
      (entry (:replace opts)) (assoc :replace (entry (:replace opts)))
      (contains? (set (:stub opts)) sym) (assoc :stub #{full}))))

(defn with-instrument-recording
  "Call `f` while `clojure.spec.test.alpha/instrument` records the options each var gets, and return what `f` returns.

  Spec does not keep the options, such as `:spec`, `:stub` or `:replace`, so the runner records
  them, and gives them again when it instruments a var after a mutant. It records them while the
  test namespaces load and while the tests and their fixtures run. Each call records, for each
  var it instrumented, the options of the symbol it was given, as [[var-options]] says, with the
  wrapper spec made. A call with no arguments records no options for the vars it reached. The
  options stay for later runs in the same JVM, whose test namespaces do not load again, but
  only while the var keeps that wrapper. Instrumentation done before the first recording is not
  known, and gets no options."
  [f]
  (require 'clojure.spec.test.alpha)
  (let [instrument-var (resolve 'clojure.spec.test.alpha/instrument)
        instrument @instrument-var
        record (fn [sym-or-syms opts instrumented]
                 (let [done (set instrumented)]
                   (doseq [sym (cond
                                 (nil? sym-or-syms) instrumented
                                 (symbol? sym-or-syms) [sym-or-syms]
                                 :else sym-or-syms)
                           :let [v (resolve sym)]
                           :when (and v (contains? done (symbol v)))]
                     (swap! instrument-options assoc v {:opts (some-> opts (var-options sym v))
                                                        :wrapped (:wrapped (spec-entry v))})))
                 instrumented)]
    (alter-var-root instrument-var (constantly (fn
                                                 ([]
                                                  (record nil nil (instrument)))
                                                 ([sym-or-syms]
                                                  (record sym-or-syms nil (instrument sym-or-syms)))
                                                 ([sym-or-syms opts]
                                                  (record sym-or-syms opts (instrument sym-or-syms opts))))))
    (try
      (f)
      (finally
        (alter-var-root instrument-var (constantly instrument))))))

(defn recorded-instrument-options
  "Return the options that [[with-instrument-recording]] recorded for the var `v`, while spec keeps the wrapper they made."
  [v]
  (let [{:keys [opts wrapped]} (get @instrument-options v)]
    (when (= wrapped (:wrapped (spec-entry v)))
      opts)))

(defn- instrumented?
  "True when `clojure.spec.test.alpha/instrument` wraps the var `v` now."
  [v]
  (let [wrapped (:wrapped (spec-entry v))]
    (and (some? wrapped) (= @v wrapped))))

(defn- instrument!
  "Instrument the var `v` again with its recorded options, so the spec check wraps the function it holds now."
  [v]
  ((ns-resolve 'clojure.spec.test.alpha 'instrument) (symbol v) (recorded-instrument-options v)))

(defn wrappable?
  "True when the var holds a plain function whose calls a wrapper can record.

  A multimethod is no plain function, and a function with a primitive type hint is called
  through an interface a wrapper does not have."
  [v]
  (and (var? v) (bound? v) (fn? @v)
       (not (some #(some (comp #{'long 'double} :tag meta) (cons % %)) (:arglists (meta v))))))

(defn- recording-vars [targets]
  (vec (for [[target def-names] targets
             def-name (distinct def-names)
             :let [v (ns-resolve target (symbol def-name))]
             :when (and v (wrappable? v))]
         [[target (symbol def-name)] v @v])))

(defn captured-functions
  "Find loaded vars whose roots hold a function that recording will wrap.

  Return sorted [holder wrapped] symbol pairs. Check map keys and values, sets and vectors
  one level deep. Read roots so a thread binding does not look like a captured function."
  [targets]
  (let [roots (java.util.IdentityHashMap.)]
    (doseq [[_ v root] (recording-vars targets)]
      (.put roots root (conj (.get roots root) v)))
    (->> (for [n (all-ns)
               holder (vals (ns-interns n))
               :when (.hasRoot ^clojure.lang.Var holder)
               :let [root (.getRawRoot ^clojure.lang.Var holder)]
               value (cond
                       (map? root) (concat (keys root) (vals root))
                       (or (set? root) (vector? root)) root
                       :else [root])
               wrapped (.get roots value)
               :when (not (identical? holder wrapped))]
           [(symbol holder) (symbol wrapped)])
         distinct
         sort
         vec)))

(defn- capture-pair [[holder wrapped]]
  (str holder " holds " wrapped))

(defn capture-warning
  "Describe captured function copies that hide calls from test selection, or return nil when there are none."
  [captures]
  (when (seq captures)
    (str "Warning: " (count captures) " captured function "
         (if (= 1 (count captures)) "copy hides" "copies hide")
         " calls from test selection: " (->> captures (take 3) (map capture-pair) (str/join "; "))
         (when (< 3 (count captures)) (str "; " (- (count captures) 3) " more"))
         ". See docs/mutation-testing.md.")))

(defn- capture-note [captures]
  (when (seq captures)
    (str "\nRecording replaces each function of the target with a wrapper."
         " These vars hold a copy of a target's function taken at load time,"
         " so code that compares the two finds them different:\n  "
         (->> captures (take 10) (map capture-pair) (str/join "\n  "))
         (when (< 10 (count captures)) (str "\n  " (- (count captures) 10) " more pairs left out"))
         "\nDo not keep a copy: read the var each time the value is needed. For a call, #(f %) does it. Where code compares functions, read the var where it collects them.")))

(defn test-vars-of [test-nss]
  (for [test-ns test-nss
        v (vals (ns-interns test-ns))
        :when (:test (meta v))]
    v))

(defn- whole-namespace? [ns-sym]
  (let [n (find-ns ns-sym)]
    (boolean (or (seq (:clojure.test/once-fixtures (meta n)))
                 (and n (contains? (ns-interns n) 'test-ns-hook))))))

(defn test-inventory
  "Describe the full loaded inventory as plain data in namespace and discovery order."
  [test-nss]
  (mapv (fn [n] {:ns n
                 :tests (mapv symbol (test-vars-of [n]))
                 :whole? (whole-namespace? n)}) test-nss))

(defn- test-units [tests whole-nss]
  (mapcat (fn [group]
            (if (contains? whole-nss (-> group first namespace symbol))
              [(vec group)]
              (mapv vector group)))
          (partition-by namespace tests)))

(defn pack-jobs
  "Pack the `inventory` into `n` jobs, placing costly units on the least loaded job first.

  Keep once fixtures and hooks whole. Use test counts when hints are absent and weight missing times by one.
  Break cost ties by inventory order, then job index. Restore inventory order within each job."
  [inventory n test-ms]
  (when-not (pos-int? n)
    (throw (error/setup-error "The job count must be positive.")))
  (let [test-nss (mapv :ns inventory)
        units (mapcat (fn [{:keys [ns tests whole?]}]
                        (if (and whole? (empty? tests))
                          [(assoc (namespace-job test-nss [ns]) :assigned [])]
                          (map (fn [group]
                                 (assoc (if whole? (namespace-job test-nss [ns]) (test-job test-nss group)) :assigned group))
                               (test-units tests (if whole? #{ns} #{}))))) inventory)
        weighted (map-indexed (fn [i unit]
                                {:order i
                                 :unit (dissoc unit :assigned)
                                 :cost (max 1 (->> unit :assigned (map #(max 1 (get test-ms % 1))) (reduce + 0)))}) units)
        packed (reduce (fn [jobs unit]
                         (let [i (->> n range (sort-by #(vector (:cost (nth jobs %)) %)) first)]
                           (-> jobs (update-in [i :cost] + (:cost unit)) (update-in [i :units] conj unit))))
                       (vec (repeat n {:cost 0
                                       :units []}))
                       (sort-by (juxt (comp - :cost) :order) weighted))]
    (mapv (fn [i {:keys [units]}]
            {:id i
             :type :batch
             :test-nss test-nss
             :jobs (mapv :unit (sort-by :order units))})
          (range n) packed)))

(defn test-namespace-ms
  "Sum the recorded test times in `test-ms` by namespace."
  [test-ms]
  (update-vals (reduce (fn [totals [test-sym ms]]
                         (update totals (symbol (namespace test-sym)) (fnil + 0) ms))
                       (sorted-map)
                       (sort-by key test-ms)) long))

(defn- ordered-tests
  "Order namespace groups by their selected tests' total time, and tests within each group by time.

  Break ties by name. A test with no recorded time goes last within its namespace and adds
  nothing to the namespace's total. Keep groups together for clojure.test's once-fixtures."
  [tests test-ms]
  (let [groups (group-by namespace tests)
        totals (test-namespace-ms (select-keys test-ms tests))]
    (->> groups
         (sort-by (fn [[ns-name _]] [(get totals (symbol ns-name) 0) ns-name]))
         (mapcat (fn [[_ tests]]
                   (sort-by #(vector (get test-ms % ##Inf) (str %)) tests)))
         vec)))

(defn target-coverage
  "Return the part of the shared `covered` record that the plans of `target` need.

  Definition names become strings, as [[test-plan]] and [[recorded-plans]] expect."
  [covered target]
  (let [names-for (fn [names] (into #{} (keep (fn [[ns-sym def-sym]]
                                                (when (= target ns-sym) (str def-sym)))) names))]
    (-> covered
        (assoc :tests (into {} (keep (fn [[[ns-sym def-sym] tests]]
                                       (when (= target ns-sym) [(str def-sym) tests]))) (:tests covered)))
        (update :recorded names-for)
        (update :reached-outside names-for))))

(defn time-stage!
  "Call `f` and add its elapsed milliseconds to `stage` in the `times` atom, also when it throws."
  [times stage f]
  (let [started (System/nanoTime)]
    (try (f)
         (finally (swap! times update stage (fnil + 0) (long (/ (- (System/nanoTime) started) 1e6)))))))

(defn stage-times
  "Return whole milliseconds for `times`, with the rest of `total-ms` under :other-ms."
  [times total-ms]
  (let [stages (into {} (map (fn [[stage ms]] [stage (long ms)])) times)]
    (assoc stages :other-ms (- total-ms (reduce + 0 (vals stages))))))

(defn with-failure-times
  "Attach measured phases to a setup failure without accepting its work as a baseline."
  [times f]
  (try (f)
       (catch Exception e
         (throw (ex-info (ex-message e)
                         (cond-> (update (ex-data e) :baseline-stages
                                         #(into {} (map (fn [[k v]] [k (long v)])) (merge-with + % (dissoc @times :failed-work-ms))))
                           (contains? @times :failed-work-ms) (assoc :baseline-failed-work-ms (long (:failed-work-ms @times)))) e)))))

(defn coverage
  "Run the tests once with the functions of `targets` wrapped, and record their calls and test times.

  `job` is a [[namespace-job]], [[test-job]], packed job, or ordered list of jobs. Its :test-nss names the full loaded inventory.
  A namespace list still describes the full serial job. `targets` maps each target symbol to its definition names. The record uses [target definition]
  symbol pairs for :tests, :recorded and :reached-outside. :test-ms maps test symbols to their
  time in milliseconds. :hooked? and :test-count keep what the plans need for selection.

  The running tests are visible to every thread. Nested calls belong to every running test.
  Calls from fixtures go to :reached-outside. Calls through stored function values are not
  seen. A background call after a test ends belongs to the test then running. Spec checks
  that a test or fixture adds are put back on the original functions after recording."
  ([target def-names test-nss timeout-ms]
   (target-coverage (coverage {target def-names} test-nss timeout-ms) target))
  ([targets job timeout-ms]
   (let [job (as-job job)
         test-nss (:test-nss job)
         started (System/nanoTime)
         stages (atom {})
         calls (atom {})
         recorders (atom {})
         reached-outside (atom #{})
         running-tests (atom [])
         vars (recording-vars targets)
         tests (mapv (fn [v] [v (:test (meta v))]) (test-vars-of test-nss))
         record (fn [def-key]
                  (let [running @running-tests]
                    (if (seq running)
                      (when-not (every? (get @calls def-key #{}) running)
                        (swap! calls update def-key (fnil into #{}) running))
                      (when-not (contains? @reached-outside def-key)
                        (swap! reached-outside conj def-key)))))]
     (swap! stages assoc :wrap-ms (long (/ (- (System/nanoTime) started) 1e6)))
     (let [result (try
                    (time-stage! stages :wrap-ms
                                 #(do
                                    (doseq [[test-var test-fn] tests]
                                      (alter-meta! test-var assoc :test (fn []
                                                                          (swap! running-tests conj (symbol test-var))
                                                                          (try (test-fn) (finally (swap! running-tests pop))))))
                                    (doseq [[def-key v original] vars
                                            :let [recorder (fn [& args]
                                                             (record def-key)
                                                             (apply original args))]]
                                      (swap! recorders assoc v recorder)
                                      (alter-var-root v (constantly recorder)))))
                    (assoc (time-stage! stages :test-run-ms #(run-job job timeout-ms (into (vec test-nss) (keys targets))))
                           :tests @calls
                           :recorded (set (map first vars))
                           :reached-outside @reached-outside
                           :hooked? (boolean (some #(contains? (ns-interns %) 'test-ns-hook) test-nss))
                           :test-count (count tests))
                    (finally
                      (time-stage! stages :unwrap-ms
                                   #(do
                                      (doseq [[_ v original] vars]
                                        (alter-var-root v (constantly original))
                                        (when (= (get @recorders v) (:raw (spec-entry v)))
                                          (instrument! v)))
                                      (doseq [[test-var test-fn] tests]
                                        (alter-meta! test-var assoc :test test-fn))))))
           tests-ms (->> result :test-ms vals (reduce + 0))
           stages (-> @stages
                      (assoc :tests-ms tests-ms
                             :fixtures-and-test-overhead-ms (max 0 (- (:test-run-ms @stages) tests-ms)))
                      (dissoc :test-run-ms))]
       (assoc result :recording-stages stages)))))

(defn default-timeout-ms
  "Return the timeout for a run that took `ms` without a mutation: 1.5 times as long, plus 2 s."
  [ms]
  (long (+ 2000 (* 1.5 ms))))

(defn timed
  "Call `run!`, which returns a test run, and add how many milliseconds it took as `:ms`."
  [run!]
  (let [started (System/nanoTime)
        run (run!)]
    (assoc run :ms (long (/ (- (System/nanoTime) started) 1e6)))))

(def ^:private stuck-grace-ms
  "How long the threads of a timed-out run may take to end before the run counts as stuck."
  500)

(defn- stuck?
  "True when a timed-out run still runs code of its tests or target after a short grace.

  That is its test thread, or a thread that did not run that code before the tests, such as a
  `future` that a test derefs. The interrupt ends the deref, but not the `future`. Such a
  thread is looked at when the grace ends, since a pool thread stays alive after its task, and
  a queued task may start late. The namespaces' imports are read again then, since a test may
  define a type."
  [{:keys [^Thread thread watched busy-before]}]
  (boolean (when thread
             (let [deadline (+ (System/currentTimeMillis) stuck-grace-ms)]
               (.join thread (long stuck-grace-ms))
               (or (.isAlive thread)
                   (let [left (- deadline (System/currentTimeMillis))]
                     (when (pos? left)
                       (Thread/sleep left))
                     (seq (remove (set busy-before) (busy-threads watched)))))))))

(def ^:private stage-budgets-ms
  "Bound stages by cumulative baseline time before the final stage."
  [1000 10000 60000 180000])

(defn test-stages
  "Split ordered tests into stages by cumulative baseline time, keeping fixture groups whole."
  [tests test-ms]
  (if (every? #(contains? test-ms %) tests)
    (loop [[unit & more :as units] (test-units tests (into #{} (comp (distinct) (filter whole-namespace?)) (map (comp symbol namespace) tests)))
           budgets stage-budgets-ms
           stages []
           stage []
           ms 0]
      (if unit
        (let [next-ms (+ ms (reduce + 0 (map test-ms unit)))
              budget (first budgets)]
          (if (and budget (seq stage) (> next-ms budget))
            (recur units (next budgets) (conj stages {:tests stage}) [] ms)
            (if (and budget (> next-ms budget))
              (recur more (drop-while #(<= % next-ms) budgets) (conj stages {:tests (vec unit)}) [] next-ms)
              (recur more budgets stages (into stage unit) next-ms))))
        (cond-> stages (seq stage) (conj {:tests stage}))))
    [{:tests tests}]))

(defn- check-stage*
  [{:keys [target test-nss timeout-ms fixed-timeout? covered plan-ms plan-stages]} def-name tests stage]
  (let [{:keys [outcome ms]
         :as run} (timed #(observed-tests test-nss timeout-ms tests target))
        baseline-ms (reduce + 0 (keep #(get-in covered [:test-ms %]) tests))
        checked (cond
                  (stuck? run) {:kind :stuck}
                  (= :passed outcome) {:kind :subset
                                       :tests tests
                                       :timeout-ms (if fixed-timeout? timeout-ms (default-timeout-ms (max ms baseline-ms)))}
                  :else {:kind :every})
        ms (Math/round (double ms))]
    (when plan-ms
      (swap! plan-ms update def-name (fnil + 0) ms))
    (when plan-stages
      (swap! plan-stages update def-name (fnil conj []) {:tests tests
                                                         :stage stage
                                                         :ms ms
                                                         :kind (:kind checked)}))
    checked))

(defn check-stage
  "Check a stage without a mutation and record its tests, time and trace."
  [{:keys [trace trace-origin-ms]
    :as context} def-name tests stage]
  (if trace
    (report/trace-step! trace trace-origin-ms {:kind :plan-check
                                               :def def-name
                                               :stage stage}
                        #(check-stage* context def-name tests stage))
    (check-stage* context def-name tests stage)))

(defn test-plan
  "Check the fast prefix of a definition's ordered tests before loading its first mutant.

  Return :subset with the full ordered :tests and a vector of :stages. Keep namespace
  groups whole for once-fixtures. Missing test times keep the plan in one stage. A failed check
  falls back to :every; a check whose threads stay busy returns :stuck. Unrecorded definitions,
  fixture calls, hooks and disabled selection use :every. No recorded calls means :uncovered.
  Keep each definition's checked stages in the context's :plans."
  [{:keys [select? covered plans]
    :as context} def-name]
  (or (get @plans def-name)
      (let [{:keys [tests recorded reached-outside hooked? test-count test-ms]} covered
            tests (ordered-tests (get tests def-name) test-ms)
            plan (cond
                   (or (not (contains? recorded def-name)) (contains? reached-outside def-name)) {:kind :every}
                   (empty? tests) {:kind :uncovered}
                   (or hooked? (not select?) (= test-count (count tests))) {:kind :every}
                   :else (let [stages (test-stages tests test-ms)
                               checked (check-stage context def-name (:tests (first stages)) 1)]
                           (if (= :subset (:kind checked))
                             (assoc checked :tests tests :stages (assoc stages 0 checked) :checked-count 1)
                             checked)))]
        (swap! plans assoc def-name plan)
        plan)))

(defn checked-test-plan
  "Return the checked prefix of a plan with the last checked stage's timeout."
  [plan]
  (let [checked (take (:checked-count plan) (:stages plan))]
    (assoc (last checked) :tests (vec (mapcat :tests checked)))))

(defn next-test-plan
  "Check the next stage's full prefix and save the expanded plan in the context."
  [{:keys [plans]
    :as context} def-name plan]
  (let [n (:checked-count plan)
        tests (->> plan :stages (take (inc n)) (mapcat :tests) vec)
        checked (check-stage context def-name tests (inc n))
        expanded (if (= :subset (:kind checked))
                   (-> plan
                       (update :checked-count inc)
                       (update-in [:stages n] merge (dissoc checked :tests)))
                   checked)]
    (swap! plans assoc def-name expanded)
    expanded))

(defn recorded-plans
  "Return, for the report, the tests that the coverage pass `covered` saw call each of `def-names`, as sorted symbols.

  It does not run the tests again, so it does not check that the tests that call a definition
  pass on their own. A definition the pass could not record, or that something called outside
  a test, gets every test. So does each one when selection is off (`select?` false), when a test
  namespace has a `test-ns-hook`, or when every test called it. One that no test called gets
  none, and so does each one when no baseline ran."
  [{:keys [tests recorded reached-outside hooked? test-count]
    :as covered}
   def-names
   select?]
  (into {}
        (keep (fn [def-name]
                (let [def-tests (-> tests (get def-name) sort vec)]
                  (when covered
                    (cond
                      (or (not (contains? recorded def-name)) (contains? reached-outside def-name))
                      [def-name {:kind :every}]

                      (empty? def-tests)
                      nil

                      (or hooked? (not select?) (= test-count (count def-tests)))
                      [def-name {:kind :every}]

                      :else
                      [def-name {:kind :subset
                                 :tests def-tests}])))))
        def-names))

(defn own-test-ns
  "Return the test namespace named after `target`, such as `app.core-test` for `app.core`, when `test-nss` has it, or nil."
  [target test-nss]
  (let [own (symbol (str target "-test"))]
    (when (some #(= own (symbol (str %))) test-nss)
      own)))

(defn- ns-of-test
  "Return the namespace of the test named by the qualified symbol `test-sym`, as a symbol."
  [test-sym]
  (symbol (namespace test-sym)))

(defn own-tests-run
  "Run the tests of `own-ns` on the loaded mutant, and return the run.

  With an explicit `tests` list, run only its tests from `own-ns`. Return a pass when none belong to `own-ns`.
  With `tests` set to `nil`, run the whole namespace, through its `test-ns-hook` when it has one.
  Every test namespace stays watched, as in the first run, since an own test may start a thread
  that runs the code of another. They run again even when `own-ns` came first, since the test
  that failed first may be one that a test of a later namespace called."
  [{:keys [target test-nss]} own-ns tests timeout-ms]
  (if tests
    (if-let [own-tests (seq (filter #(= own-ns (ns-of-test %)) tests))]
      (observed-tests test-nss timeout-ms own-tests target)
      {:outcome :passed})
    (observed-tests [own-ns] timeout-ms nil target test-nss)))

(defn run-stage
  "Run checked stages in order, retrying a default timeout when its threads end."
  [{:keys [target test-nss fixed-timeout? retry-plan]} plan continuation]
  (loop [[stage & more] (cons plan continuation)]
    (let [run (observed-tests test-nss (:timeout-ms stage) (:tests stage) target)
          stuck (stuck? run)]
      (if (and (= :passed (:outcome run)) (seq more))
        (recur more)
        (let [retry? (and (= :timeout (:outcome run)) (not fixed-timeout?) (not stuck))
              limit (if retry? (* 3 (:timeout-ms retry-plan)) (:timeout-ms stage))
              result (if retry? (observed-tests test-nss limit (:tests retry-plan) target) run)]
          (assoc result :stuck? (if retry? (stuck? result) stuck) :retried? retry? :timeout-ms limit))))))

(defn run-mutant-stage*
  "Apply a mutant, run the tests, restore the namespace, and return the mutant with its `:outcome` and `:ms`.

  The time runs from loading the mutant through restoring the original, rounded to whole milliseconds.
  The mutant runs the tests that called its definition in the coverage pass, when that is safe.
  A definition no test called runs every test, and a mutant of it that they all pass has no
  coverage, so a call the pass could not see cannot hide a test. A form that cannot be read or
  compiled is unviable. One that throws while it loads, such as a `def` whose value now fails,
  was caught by loading it, and is killed. A restore that fails is returned as `:restore-error`,
  since the namespace is then left mutated. A definition whose plan check keeps running without a
  mutation is returned as `:plan-stuck?`, with no outcome, since the mutant never ran. A definition
  that [[clojure.spec.test.alpha/instrument]] wraps is instrumented again after the mutant loads
  and after the original is back, since loading a form replaces the wrapper, with the options
  that [[with-instrument-recording]] recorded. A mutant that only a test of another namespace than
  the target's own test namespace, [[own-test-ns]], kills is returned with `:own-tests-passed?`, so
  the report can tell a far kill from a near one. A default timeout whose threads end within
  the grace gets one more run with three times the last checked limit. Mark this call's result
  with `:retried?` when it retries. A timeout or retry also keeps this call's `:timeout-ms`.
  A stuck run or an explicit timeout gets no retry."
  [{:keys [target file timeout-ms active-plan continuation own-plan]
    :as context}
   {:keys [form-loc wrapper]
    :as mutant}]
  (let [line (first (parser/position (or wrapper form-loc)))
        original (z/string form-loc)
        in-wrapper (fn [form-text]
                     (if wrapper
                       (let [wrapper-text (z/string wrapper)
                             start (str/last-index-of wrapper-text original)]
                         (str (subs wrapper-text 0 start) form-text (subs wrapper-text (+ start (count original)))))
                       form-text))
        mutated-text (in-wrapper (forms/mutated-text mutant))
        {:keys [kind]
         :as plan} (or active-plan (test-plan context (:def mutant)))
        v (ns-resolve target (symbol (:def mutant)))
        load! (let [instrumented (instrumented? v)]
                (fn [text]
                  (load-text target text {:file file
                                          :line line})
                  (when instrumented
                    (instrument! v))))]
    (if (= :stuck kind)
      (assoc mutant :plan-stuck? true)
      (let [started (System/nanoTime)
            load-result (load-outcome #(load! mutated-text))
            result (if load-result
                     (assoc mutant
                            :outcome load-result
                            :at-load? true)
                     (let [{:keys [outcome killed-by]
                            :as run} (run-stage context (assoc plan :timeout-ms (:timeout-ms plan timeout-ms)) continuation)
                           stuck (:stuck? run)
                           retry? (:retried? run)
                           limit (:timeout-ms run)
                           own-ns (own-test-ns target (:test-nss context))
                           own-plan (or own-plan plan)
                           own-timeout-ms (if (:stages own-plan)
                                            (max limit (if (= (:checked-count own-plan) (count (:stages own-plan)))
                                                         (-> own-plan :stages last :timeout-ms)
                                                         timeout-ms))
                                            limit)
                           own-run (when (and own-ns (= :failed outcome) (not stuck) killed-by
                                              (not= own-ns (ns-of-test killed-by)))
                                     (own-tests-run context own-ns (:tests own-plan) own-timeout-ms))]
                       (cond-> (assoc mutant
                                      :outcome (if (and (= :passed outcome) (= :uncovered kind)) :no-coverage outcome)
                                      :killed-by killed-by
                                      :stuck? (or stuck (stuck? own-run)))
                         (= :timeout outcome) (assoc :timeout-ms limit)
                         retry? (assoc :retried? true :timeout-ms limit)
                         (= :passed (:outcome own-run)) (assoc :own-tests-passed? true))))]
        (assoc (try
                 (load! (in-wrapper original))
                 result
                 (catch Throwable e
                   (assoc result :restore-error (or (ex-message e) (.getName (class e))))))
               :ms (Math/round (/ (- (System/nanoTime) started) 1e6)))))))

(defn- uncovered-result
  "Report an uncovered mutant without loading it when coverage is trusted."
  [context plan mutant]
  (when (and (:trust-coverage context) (= :uncovered (:kind plan)))
    (timed #(assoc mutant :outcome :no-coverage :tests-run? false))))

(defn- run-mutant-stage
  [{:keys [trace trace-origin-ms]
    :as context} mutant]
  (if (and trace (not= :stuck (get-in context [:active-plan :kind])))
    (report/trace-step! trace trace-origin-ms {:kind :mutant
                                               :def (:def mutant)
                                               :mutant (:id mutant)}
                        #(run-mutant-stage* context mutant))
    (run-mutant-stage* context mutant)))

(defn- run-mutant
  "Run a mutant through its checked plans and return its result.

  A successful retry can lead to more plan checks and retries. Add the runs' `:ms` values.
  Keep `:retried?` when any run retried. Keep `:timeout-ms` from a later timeout, or otherwise
  the latest retry's limit. If an expanded plan check stays busy, return the mutant with `:plan-stuck?` and
  the accumulated `:ms`, without an outcome, `:retried?` or `:timeout-ms`."
  [context mutant]
  (loop [plan (test-plan context (:def mutant))
         replay? false
         previous nil]
    (let [checked (when (:stages plan) (checked-test-plan plan))
          stages (take (:checked-count plan 0) (:stages plan))
          result (or (uncovered-result context plan mutant)
                     (run-mutant-stage (assoc context
                                              :active-plan (if replay? (or checked plan) (or (first stages) plan))
                                              :continuation (when-not replay? (next stages))
                                              :retry-plan (or checked (assoc plan :timeout-ms (:timeout-ms plan (:timeout-ms context))))
                                              :own-plan plan) mutant))
          result (if previous
                   (cond-> (update result :ms + (:ms previous))
                     (and (:retried? previous) (not (:retried? result)))
                     (-> (assoc :retried? true)
                         (update :timeout-ms #(or % (:timeout-ms previous)))))
                   result)]
      (if (and (:stages plan) (< (:checked-count plan) (count (:stages plan)))
               (= :passed (:outcome result)))
        (if (:restore-error result)
          (-> result (dissoc :outcome) (assoc :incomplete? true))
          (let [expanded (next-test-plan context (:def mutant) plan)]
            (if (= :stuck (:kind expanded))
              (assoc mutant :plan-stuck? true :plan-stuck-after-run? true :ms (:ms result))
              ;; A check can change test state. Replay the checked prefix on the mutant.
              (recur expanded true result))))
        result))))

(def ^:private baseline-limit-ms 600000)

(defn baseline-timeout-ms
  "Return the baseline limit, independent of mutant and plan limits."
  [{:keys [baseline-timeout timeout]}]
  (or baseline-timeout timeout baseline-limit-ms))

(defn baseline-timeout-message
  "Name the limit the baseline passed and the option that raises it."
  [options]
  (str "The tests ran past " (baseline-timeout-ms options) " ms before any mutation. Raise "
       (if (and (:timeout options) (not (:baseline-timeout options))) "--timeout" "--baseline-timeout") "."))

(def ^:private note-output-lines
  "How many of the first lines of a failed recording run's test output its note keeps.

  clojure.test names the failure in the first lines. The note goes to the console, every report, the page and the
  cache, so a test that prints a lot must not fill them."
  20)

(defn- recording-failure
  "Describe the failed recording `run`, with the start of its test output or the time limit."
  [{:keys [outcome killed-by output]} limit]
  (if (= :timeout outcome)
    (str "the tests ran past " limit " ms.")
    (let [lines (-> output str str/trim str/split-lines)
          shown (take note-output-lines lines)]
      (str (if killed-by (str "test " killed-by " failed.") "the tests failed.")
           (when (seq (str/trim (str output))) (str "\n" (str/join "\n" shown)))
           (when (< (count shown) (count lines))
             (str "\n(" (- (count lines) (count shown)) " more lines of its output left out)"))))))

(defn- retry-reason [run limit]
  (str (first (str/split-lines (recording-failure run limit)))
       (when (seq (:output run)) (str "\n" (:output run)))))

(defn- var-snapshot
  "Return the state of each var of `targets` that coverage wraps: its root, spec's entry and its recorded options."
  [targets]
  (mapv (fn [[_ v root]] [v root (spec-entry v) (get @instrument-options v)])
        (recording-vars targets)))

(defn- restore-vars!
  "Put back each var of `snapshot` as [[var-snapshot]] saw it, also an entry that did not exist then, by removing it.

  So a second recording starts from the same state as the first, whatever the first one's tests instrumented."
  [snapshot]
  (doseq [[v root entry options] snapshot]
    (alter-var-root v (constantly root))
    (when-let [instrumented-vars (some-> (find-ns 'clojure.spec.test.alpha)
                                         (ns-resolve 'instrumented-vars)
                                         deref)]
      (swap! instrumented-vars #(if entry (assoc % v entry) (dissoc % v))))
    (swap! instrument-options #(if options (assoc % v options) (dissoc % v)))))

(defn assigned-tests
  "Return the tests a job assigns from the full inventory, in job order."
  [inventory {:keys [type namespaces tests jobs]}]
  (case type
    :namespaces (mapcat (fn [n]
                          (if-let [entry (some #(when (= n (:ns %)) %) inventory)]
                            (:tests entry)
                            (throw (error/setup-error (str "Unknown job namespace: " n))))) namespaces)
    :tests (do
             (when (or (not-every? qualified-symbol? tests) (< 1 (->> tests (map namespace) distinct count)))
               (throw (error/setup-error "A test job must name tests of one namespace.")))
             tests)
    :batch (mapcat #(assigned-tests inventory %) jobs)
    (throw (error/setup-error "Unknown baseline job type."))))

(defn- namespace-runs [{:keys [type namespaces jobs]}]
  (case type
    :namespaces namespaces
    :batch (mapcat namespace-runs jobs)
    []))

(defn- accepted-baseline? [{:keys [outcome covered ms]}]
  (and (or (nil? outcome) (= :passed outcome))
       (number? ms) (<= 0 ms) (< ms Double/POSITIVE_INFINITY)
       (map? covered) (map? (:tests covered))
       (every? set? (vals (:tests covered)))
       (set? (:recorded covered)) (set? (:reached-outside covered))
       (boolean? (:hooked? covered)) (map? (:test-ms covered))
       (every? #(and (number? %) (<= 0 %) (< % Double/POSITIVE_INFINITY)) (vals (:test-ms covered)))))

(defn- validate-manifest! [inventory jobs]
  (let [tests (mapcat :tests inventory)
        assigned (mapcat #(assigned-tests inventory %) jobs)
        namespaces (frequencies (mapcat namespace-runs jobs))]
    (when (some #(not= 1 (get namespaces (:ns %))) (filter :whole? inventory))
      (throw (error/setup-error "A baseline namespace with once fixtures or a hook must run whole, exactly once.")))
    (when (or (not= (count jobs) (->> jobs (map :id) set count))
              (some #(nil? (:id %)) jobs)
              (not= (count tests) (count (set tests)))
              (not= (frequencies tests) (frequencies assigned)))
      (throw (error/setup-error "The baseline job manifest must assign every test exactly once, with distinct job IDs.")))))

(defn merge-baselines
  "Merge accepted job records in manifest order, or stop setup when any required work is absent.

  `inventory` comes from [[test-inventory]]. `jobs` is the assignment manifest with distinct :id values.
  Each record is {:id job-id :baseline successful-baseline}. Arrival order does not affect the result.
  With multiple jobs, check accepted work against the baseline limit. A single serial job keeps its test-thread limit."
  ([inventory jobs records] (merge-baselines inventory jobs records {}))
  ([inventory jobs records {:keys [timeout-ms baseline-limit baseline-timeout]
                            :or {baseline-limit baseline-limit-ms}}]
   (validate-manifest! inventory jobs)
   (let [by-id (into {} (map (juxt :id :baseline)) records)
         accepted (mapv #(get by-id (:id %)) jobs)]
     (when (or (empty? jobs)
               (not= (frequencies (map :id jobs)) (frequencies (map :id records)))
               (not-every? accepted-baseline? accepted))
       (throw (error/setup-error "A baseline job failed, is missing, or has duplicate records.")))
     (let [ms (reduce + 0 (map :ms accepted))
           plain? (some :note accepted)
           covered (mapv :covered accepted)
           captures (->> accepted (mapcat :captured-functions) set sort vec)
           count-tests (count (mapcat :tests inventory))
           notes (fn [key]
                   (seq (keep (fn [[job result]]
                                (when-let [note (get result key)]
                                  (str "Job " (:id job) ": " note)))
                              (map vector jobs accepted))))]
       (when (and (< 1 (count jobs)) (or baseline-timeout (nil? timeout-ms))
                  (<= (or baseline-timeout baseline-limit) ms))
         (throw (error/setup-error (baseline-timeout-message {:baseline-timeout (or baseline-timeout baseline-limit)}))))
       (cond-> {:ms ms
                :covered {:tests (if plain? {} (apply merge-with set/union (map :tests covered)))
                          :recorded (if plain? #{} (apply set/intersection (map :recorded covered)))
                          :reached-outside (apply set/union (map :reached-outside covered))
                          :hooked? (boolean (some :hooked? covered))
                          :test-count count-tests
                          :test-ms (reduce #(merge-with + %1 (:test-ms %2)) {} covered)}
                :captured-functions captures}
         (some :baseline-failed-work-ms accepted) (assoc :baseline-failed-work-ms (reduce + 0 (keep :baseline-failed-work-ms accepted)))
         (notes :note) (assoc :note (str (str/join "\n" (notes :note))
                                         (when (< 1 (count jobs))
                                           (str "\nEvery mutant now runs all " count-tests " tests; selection is off for every target."))))
         (notes :retry-note) (assoc :retry-note (str/join "\n" (notes :retry-note)))
         (< 1 (count jobs)) (assoc :capture-provenance (mapv (fn [job result]
                                                               {:id (:id job)
                                                                :captured-functions (:captured-functions result)})
                                                             jobs accepted)))))))

(def ^:dynamic *baseline-retry-reason*
  "Describe the failed recording before a retry or plain fallback."
  nil)

(def ^:dynamic *baseline-retry!*
  "Notify the coordinator before the next permitted baseline attempt."
  (fn [_]))

(declare baseline-jobs)

(defn- baseline*
  "Run the tests on the unmutated targets, recording which tests call each definition.

  Accept a timeout in milliseconds or options with `:timeout` and `:baseline-timeout`.
  Accept a job, an ordered job list, or the timed plan from [[plan-jobs]]. A namespace list keeps the full serial path.
  Return {:ms … :covered … :note … :retry-note …}, or throw when the baseline cannot pass.
  A failed recording, or one past a given timeout, gets one more recording run. A pass keeps
  that run's record and time, with a :retry-note for the console. The retry starts from the state
  of the vars before the first run, as [[restore-vars!]] puts it back. Two failures get a plain run.
  A plain pass turns off test selection and times mutants by that run. Its :note names both
  failures and the cost, for the reports and cache. A stuck recording or one past the default
  baseline limit stops everything, since another run could share its state."
  ([targets test-nss timeout-options stages]
   (if (or (and (seq test-nss) (sequential? test-nss) (every? map? test-nss))
           (and (map? test-nss) (nil? (:type test-nss)) (contains? test-nss :jobs)))
     (baseline-jobs targets test-nss timeout-options)
     (let [{:keys [timeout baseline-timeout]
            :as options} (if (map? timeout-options) timeout-options {:timeout timeout-options})
           job (as-job test-nss)
           inventory-nss (:test-nss job)
           recording-stages (atom {})
           limit (baseline-timeout-ms options)
           too-slow #(ex-info (baseline-timeout-message options) {::error/setup true
                                                                  :baseline-failure-kind :timeout})
           record! (fn []
                     (let [run (time-stage! stages :recording-ms #(timed (fn [] (coverage targets test-nss limit))))]
                       (swap! recording-stages #(merge-with + % (:recording-stages run)))
                       (when-not (= :passed (:outcome run))
                         (swap! stages update :failed-work-ms (fnil + 0) (or (:ms run) 0)))
                       (when (and (not= :passed (:outcome run))
                                  (or (stuck? run) (and (= :timeout (:outcome run)) (not (or timeout baseline-timeout)))))
                         (throw (too-slow)))
                       run))
           snapshot (time-stage! stages :var-snapshot-ms #(var-snapshot targets))
           captures (time-stage! stages :capture-scan-ms #(captured-functions targets))
           first-run (record!)
           retried? (not= :passed (:outcome first-run))
           recorded-run (if retried?
                          (do (binding [*baseline-retry-reason* (retry-reason first-run limit)] (*baseline-retry!* 2))
                              (time-stage! stages :retry-restore-ms #(restore-vars! snapshot))
                              (record!))
                          first-run)
           result (if (= :passed (:outcome recorded-run))
                    (cond-> {:ms (:ms recorded-run)
                             :covered (select-keys recorded-run
                                                   [:tests :recorded :reached-outside :hooked? :test-count :test-ms])}
                      retried? (assoc :retry-note (str "The first recording run failed: " (recording-failure first-run limit)
                                                       "\nThe second recording run passed; using its record.")))
                    (let [_ (binding [*baseline-retry-reason* (retry-reason recorded-run limit)] (*baseline-retry!* 3))
                          plain-run (time-stage! stages :plain-ms #(timed (fn [] (run-job job limit (into (vec inventory-nss) (keys targets))))))
                          _ (when-not (= :passed (:outcome plain-run))
                              (swap! stages update :failed-work-ms (fnil + 0) (:ms plain-run)))]
                      (case (:outcome plain-run)
                        :passed {:ms (:ms plain-run)
                                 :covered {:tests {}
                                           :recorded #{}
                                           :reached-outside #{}
                                           :hooked? false
                                           :test-count (:test-count recorded-run)
                                           :test-ms (:test-ms plain-run)}
                                 :note (str "Recording which tests call each function failed twice."
                                            (capture-note captures)
                                            "\nFirst run: " (recording-failure first-run limit)
                                            "\nSecond run: " (recording-failure recorded-run limit)
                                            "\nEvery mutant now runs all " (:test-count recorded-run)
                                            " test" (when (not= 1 (:test-count recorded-run)) "s")
                                            ", and none is reported as having no coverage.")}
                        :timeout (throw (too-slow))
                        (throw (ex-info (str "The tests fail before any mutation; fix them first.\n"
                                             (:output plain-run))
                                        (cond-> {::error/setup true
                                                 :baseline-failure-kind :test}
                                          (:killed-by plain-run) (assoc :baseline-failed-test (:killed-by plain-run))))))))]
       (cond-> (assoc result
                      :captured-functions captures
                      :baseline-stages (dissoc @stages :failed-work-ms)
                      :baseline-recording-stages @recording-stages)
         (contains? @stages :failed-work-ms) (assoc :baseline-failed-work-ms (long (:failed-work-ms @stages))))))))

(defn baseline
  "Record a complete baseline, attaching measured phases if setup fails."
  ([target def-names test-nss timeout-ms]
   (update (baseline {target def-names} test-nss timeout-ms) :covered target-coverage target))
  ([targets test-nss timeout-options]
   (let [stages (atom {})]
     (with-failure-times stages #(baseline* targets test-nss timeout-options stages)))))

(defn baseline-jobs
  "Run manifest `jobs` one at a time in this JVM, with separate attempts, then merge their accepted records.

  Every job must name the same full loaded :test-nss inventory. Keep per-job work times separate from wall phases."
  [targets jobs timeout-options]
  (let [options (if (map? timeout-options) timeout-options {:timeout timeout-options})
        plan (when (map? jobs) jobs)
        stages (atom (:baseline-stages plan {}))
        jobs (mapv (fn [i job] (if (contains? job :id) job (assoc job :id i))) (range) (if plan (:jobs plan) jobs))
        test-nss (:test-nss (first jobs))
        inventory (time-stage! stages :inventory-ms #(test-inventory test-nss))
        _ (time-stage! stages :manifest-ms
                       #(do (when-not (every? (fn [job] (= test-nss (:test-nss job))) jobs)
                              (throw (error/setup-error "Baseline jobs must use the same full inventory.")))
                            (validate-manifest! inventory jobs)))
        records (time-stage! stages :jobs-ms
                             #(mapv (fn [job]
                                      (let [started (System/nanoTime)
                                            result (baseline targets job options)]
                                        {:id (:id job)
                                         :baseline result
                                         :work-ms (long (/ (- (System/nanoTime) started) 1e6))})) jobs))
        result (time-stage! stages :merge-ms #(merge-baselines inventory jobs records {:timeout-ms (:timeout options)
                                                                                       :baseline-timeout (:baseline-timeout options)}))]
    (cond-> (assoc result :baseline-stages (into {} (map (fn [[k v]] [k (long v)])) @stages)
                   :baseline-job-times (mapv (fn [{:keys [id baseline work-ms]}]
                                               {:id id
                                                :work-ms work-ms
                                                :accepted-ms (long (:ms baseline))
                                                :failed-work-ms (:baseline-failed-work-ms baseline 0)
                                                :stages (into {} (map (fn [[k v]] [k (long v)])) (:baseline-stages baseline))
                                                :recording-stages (into {} (map (fn [[k v]] [k (long v)])) (:baseline-recording-stages baseline))}) records))
      plan (assoc :baseline-timing-hints? (:baseline-timing-hints? plan)))))

(defn plan-jobs
  "Time hint lookup, inventory grouping and packing, returning a plan for [[baseline-jobs]].

  `hints` is a test-time map or a read-only function that returns one. A missing hint uses count balancing."
  [test-nss n hints]
  (let [stages (atom {})
        test-ms (time-stage! stages :timing-hint-ms #(if (fn? hints) (hints) hints))
        inventory (time-stage! stages :inventory-ms #(test-inventory test-nss))
        jobs (time-stage! stages :grouping-ms #(pack-jobs inventory n test-ms))]
    {:jobs jobs
     :baseline-timing-hints? (boolean (seq test-ms))
     :baseline-stages (into {} (map (fn [[k v]] [k (long v)])) @stages)}))

(defn files-changed-stop
  "Return how the run stops after the mutant `result`, whose tests, or the check of its next stage, changed the `changed` files in the guard's root.

  A mutant that failed while it loaded ran no test, so the stop names its loading instead. The
  stop also tells when the tests of the mutant still run after the timeout, when a later stage
  check without the mutation got stuck, or when its restore failed."
  [{:keys [root hashes]}
   {:keys [id restore-error at-load? plan-stuck-after-run?]
    stuck :stuck?
    :as result}
   changed]
  {:stop-reason :files-changed
   :stopped (str (cond at-load? (str "loading the mutant " id)
                       plan-stuck-after-run? (str "the tests of the mutant " id " or the check of its next stage")
                       :else (str "the tests of the mutant " id))
                 " changed files in "
                 (guard/folder-name root)
                 ", and the runner did not undo them:\n" (guard/describe changed hashes)
                 (if at-load?
                   (str "\nLoading the mutated definition " (:def result) ", or putting the original back, changed"
                        " them. Delete or restore them, and look at the top-level code of " (:def result) ".")
                   (str "\nDelete or restore them, and make the test take its folder from the JDK, such as"
                        " Files/createTempDirectory, not from the code under test."))
                 "\nIf an editor or another program changed them during the run, keep the changes and run again."
                 (when plan-stuck-after-run?
                   (str "\nThe check of the next stage ran without the mutation after the mutant's tests passed, and"
                        " got stuck. Either may have changed the files."))
                 (when stuck
                   "\nIts tests also still run after the timeout, and would disturb every later run.")
                 (when restore-error
                   (str "\nAlso, restoring " (:def result) " failed, so the namespace stays mutated: " restore-error)))})

(def ^:private file-check-timeout-ms
  2000)

(defn- record-file-check-observation! [state deadline key value]
  (swap! state #(if (and (not (:closed? %))
                         (pos? (unchecked-subtract deadline (System/nanoTime))))
                  (assoc % key value)
                  %)))

(defn- file-check-cancellation [failure record-cancellation!]
  (loop [cause failure
         seen []]
    (when (and cause (not-any? #(identical? cause %) seen))
      (if (or (instance? InterruptedException cause)
              (instance? java.nio.channels.ClosedByInterruptException cause))
        (record-cancellation! :interrupted)
        (let [seen (conj seen cause)]
          (when (instance? java.util.concurrent.CancellationException cause)
            (record-cancellation! :cancelled))
          ; a cause accessor that throws goes on with what it threw, so an interrupt or a cancel from it still counts
          (recur (when (<= (count seen) 100)
                   (try (ex-cause cause) (catch Throwable e e)))
                 seen))))))

(defn- propagate-file-check-cancellation! [failure cancellation]
  (when cancellation
    (when (= :interrupted cancellation)
      (.interrupt (Thread/currentThread)))
    (throw failure)))

(defn- file-check-failure-description [^Throwable failure record-cancellation!]
  (let [message (try
                  (.getMessage failure)
                  (catch Throwable e
                    (file-check-cancellation e #(when (= :interrupted %)
                                                  (record-cancellation! %)))
                    nil))
        description (str (.getName (class failure)) (when message (str ": " message)))
        end (min 500 (count description))]
    (subs description 0 (if (and (= 500 end) (Character/isHighSurrogate (.charAt description 499)))
                          499
                          end))))

(defn- file-check-thread [work]
  ; mutate: skip 0: the JVM may ignore the stack size hint
  (Thread. nil ^Runnable work "mutacio-file-check-failure" 0 false))

(defn- await-file-check! [^CountDownLatch done deadline]
  (.await done (unchecked-subtract deadline (System/nanoTime)) TimeUnit/NANOSECONDS))

(defn- inspect-file-check-failure [failure timeout-ms make-thread await-check!]
  (when (or (instance? InterruptedException failure)
            (instance? java.nio.channels.ClosedByInterruptException failure))
    (propagate-file-check-cancellation! failure :interrupted))
  ; nanoTime can wrap, so compare elapsed time with subtraction even when the allowance saturates.
  ; mutate: skip 0: one more millisecond does not change the inspection allowance
  (let [deadline (unchecked-add (System/nanoTime) (.toNanos TimeUnit/MILLISECONDS (max 0 timeout-ms)))
        state (atom {:cancellation (when (instance? java.util.concurrent.CancellationException failure) :cancelled)
                     :description nil
                     :closed? false})
        done (CountDownLatch. 1)
        record-cancellation! #(record-file-check-observation! state deadline :cancellation %)
        work (fn []
               (try
                 (file-check-cancellation failure record-cancellation!)
                 (when (and (not (:closed? @state))
                            (pos? (unchecked-subtract deadline (System/nanoTime)))
                            (not (:cancellation @state)))
                   (record-file-check-observation! state deadline :description
                                                   (file-check-failure-description failure record-cancellation!)))
                 (finally (.countDown done))))]
    (try
      (doto ^Thread (make-thread work)
        (.setDaemon true)
        (.start))
      (catch Throwable _ (.countDown done)))
    (let [interrupted? (try
                         (await-check! done deadline)
                         false
                         (catch InterruptedException _ true)
                         ; a wait that fails otherwise counts as one that ran out, so the stop still comes
                         (catch Throwable _ false))
          {:keys [cancellation description]} (swap! state assoc :closed? true)]
      (when interrupted?
        (.interrupt (Thread/currentThread))
        (throw failure))
      (propagate-file-check-cancellation! failure cancellation)
      (or description (.getName (class failure))))))

(defn checked-look
  "Check `guard` with `look`, returning `:changed` paths or a `:failure` and safe `:description`.

  Inspect failures within the context's `:file-check-timeout-ms`, defaulting to 2000 ms.
  Rethrow interrupts and cancellations. With no arguments, capture the inspection thread
  constructor and wait and return a function of `look`, `guard` and `context`. Otherwise,
  use the supplied constructor and wait so tests still running cannot replace them."
  ([] (partial checked-look file-check-thread await-file-check!))
  ([make-thread await-check! look guard context]
   (try
     {:changed (look guard)}
     (catch Throwable e
       {:failure e
        :description (inspect-file-check-failure e (:file-check-timeout-ms context file-check-timeout-ms)
                                                 make-thread await-check!)}))))

(defn run-batch
  "Run each mutant of `batch`, the mutants of one definition, in turn, and stop at the first whose tests keep looping, whose restore fails, or that changes a file.

  The context's :on-result, when given, gets each result as soon as it is known, also the one
  the run stops at, but not one that changed a file or has unchecked stages after a failed
  restore. The latter has no outcome, goes to :on-forget, and is first in :unreached when no
  file changed.
  :unfinished-ms keeps the time of a mutant with no outcome: the stages run before a stuck
  check or failed restore, or the run of a mutant that changed a file or whose file check failed. A run
  that stops says why as :stop-reason: :plan-stuck, when the tests of a definition keep
  running without a mutation, :stuck, when those of a mutant do, :restore-error, :file-check-failed,
  when the file guard throws, or :files-changed, when the snapshot of
  the context's :guard after a mutant that loaded differs from the reference, the last
  snapshot with no change. A mutant that changed a file gets no outcome, and the context's
  :on-forget, when given, gets the mutant, so the cache drops what it held of it and the next
  run runs it again. It is not listed as unreached. A changed file takes precedence over a stuck
  later check. A stuck first check gets no snapshot, since the mutant has not run. A stuck
  final mutant does not stop the run when neither `batch` nor the context's :more-mutants?
  leaves another mutant to run. A failed file check also forgets the mutant's outcome and stops
  the whole run, since files may have changed. Interrupts and cancellations propagate.
  :file-check-timeout-ms bounds failure inspection, defaulting to 2000 ms.

  The context's :look and :files-changed-stop, or [[guard/look]] and [[files-changed-stop]]
  when it has none, are taken before the first mutant runs. Use the context's :checked-look
  when supplied, or capture [[checked-look]] with the inspection thread constructor and
  :await-file-check! function (defaulting to the built-in wait) before the first mutant runs,
  so a test that still runs after its timeout cannot replace them with `with-redefs`."
  [{:keys [guard look more-mutants?]
    stop :files-changed-stop
    :as context}
   batch]
  (loop [[mutant & more] batch
         results []
         look (or look guard/look)
         stop (or stop files-changed-stop)
         check (or (:checked-look context)
                   (partial checked-look file-check-thread (or (:await-file-check! context) await-file-check!)))]
    (if (nil? mutant)
      {:results results}
      (let [{:keys [stuck? restore-error plan-stuck? plan-stuck-after-run? incomplete? outcome]
             :as result} (run-mutant context mutant)
            {:keys [changed failure description]} (when (and guard (or (not plan-stuck?) plan-stuck-after-run?) (not= :unviable outcome))
                                                    (check look guard context))]
        (cond
          (or changed failure)
          (do (when-let [on-forget (:on-forget context)]
                (on-forget mutant))
              (assoc (if failure
                       (cond-> {:stop-reason :file-check-failed
                                :stopped (str "the file check failed after mutant " (:id mutant) ": "
                                              description
                                              "\nFiles may have changed. Check the working directory before running again."
                                              (when restore-error
                                                (str "\nAlso, restoring " (:def result)
                                                     " failed, so the namespace stays mutated: " restore-error)))}
                         restore-error (assoc :restore-error restore-error))
                       (stop guard result changed))
                     :results results
                     :unfinished-ms (:ms result 0)
                     :unreached more))

          plan-stuck?
          (do (when-let [on-forget (:on-forget context)]
                (on-forget mutant))
              {:results results
               :unfinished-ms (:ms result 0)
               :unreached (cons mutant more)
               :stop-reason :plan-stuck
               :stuck-mutant (:id mutant)
               :stopped (str "the tests that call " (:def mutant) " keep running past the timeout without any mutation,"
                             " and would disturb every later run. Fix them, or raise --timeout.")})

          :else
          (let [results (cond-> results (not incomplete?) (conj result))]
            (if incomplete?
              (when-let [on-forget (:on-forget context)]
                (on-forget mutant))
              (when-let [on-result (:on-result context)]
                (on-result result)))
            (cond
              (and stuck? (or (seq more) more-mutants?))
              {:results results
               :unreached more
               :stop-reason :stuck
               :stuck-mutant (:id result)
               :restore-error restore-error
               :stopped (str "the tests of the mutant at " (:row result) ":" (:col result) " " (:from result)
                             " still run after the timeout, and would disturb every later run."
                             " An endless loop in a mutant is expected and counts as caught."
                             " Raise --timeout only if the tests are slow."
                             (when restore-error
                               (str "\nAlso, restoring " (:def result) " failed, so the namespace stays mutated: "
                                    restore-error)))}
              restore-error (cond-> {:results results
                                     :unreached (if incomplete? (cons mutant more) more)
                                     :stop-reason :restore-error
                                     :restore-error restore-error
                                     :stopped (str "restoring " (:def result) " failed, so the namespace stays mutated: "
                                                   restore-error)}
                              incomplete? (assoc :unfinished-ms (:ms result)))
              :else (recur more results look stop check))))))))

(defn run-all
  "Run the mutants of `selected` one batch at a time, each the mutants of one definition, as [[run-batch]] does.

  The run stops where a batch stops, and the mutants of the later batches are unreached."
  [context selected]
  (loop [[batch & more] (partition-by :def selected)
         results []]
    (if (nil? batch)
      {:results results}
      (let [{:keys [stop-reason]
             :as run} (run-batch (assoc context :more-mutants? (or (:more-mutants? context) (seq more))) batch)
            results (into results (:results run))]
        (if stop-reason
          (assoc run
                 :results results
                 :unreached (concat (:unreached run) (apply concat more)))
          (recur more results))))))
