(ns mutacio.worker-test
  (:require [clojure.java.io :as io] [clojure.string :as str] [clojure.test :refer [deftest is]] [mutacio.fixtures :as fixtures] [mutacio.report :as report] [mutacio.run :as run] [mutacio.transport :as transport] [mutacio.worker :as worker]))

(def ^:private options {:timeout nil
                        :all-tests false
                        :show-test-output false})
(defn- identity-fields [] {:run-id "run"
                           :worker 1
                           :generation 1
                           :input-fingerprint (worker/input-fingerprint [] [] options)})
(defn- record [] {:ms 1
                  :covered {:tests {}
                            :recorded #{}
                            :reached-outside #{}
                            :hooked? false
                            :test-ms {}
                            :test-count 0}})
(defn- command [identity type payload] (transport/message identity type payload))

(deftest worker-loop-loads-waits-runs-assigned-work-and-stops
  (let [[main connection] (transport/queue-pair) identity (identity-fields) assigned (assoc (run/namespace-job []) :id 0) calls (atom []) recording (atom 0)]
    (doseq [[type payload] [[:init {:targets []
                                    :test-nss []
                                    :options options}] [:snapshot {}] [:baseline-job {:job-id 0
                                                                                      :job assigned}] [:stop {}]]]
      (transport/send! main (command identity type payload)))
    (with-redefs [run/with-instrument-recording (fn [f] (swap! recording inc) (f)) run/baseline (fn [& args] (swap! calls conj args) (record))]
      (worker/loop! identity connection 1))
    (let [replies (repeatedly 4 #(transport/receive! main 1))]
      (is (= [:loaded :job-started :job-completed :stopped] (mapv :type replies)))
      (is (every? #(= identity (select-keys % transport/identity-keys)) replies))
      (is (= (record) (-> replies (nth 2) :record (dissoc :baseline-trace)))))
    (is (= 2 @recording))
    (is (= [[{} assigned options]] @calls))))

(deftest worker-waits-are-bounded
  (let [[_ connection] (transport/queue-pair)]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Missing" (worker/loop! (identity-fields) connection 1)))))

(deftest worker-rejects-work-before-the-snapshot
  (let [[_ connection] (transport/queue-pair) identity (identity-fields) job (assoc (run/namespace-job []) :id 0)]
    (doseq [phase [:new :loaded :failed :stopped]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"before the snapshot" (worker/step {:phase phase
                                                                                            :identity identity}
                                                                                           connection (command identity :baseline-job {:job-id 0
                                                                                                                                       :job job})))))))

(deftest worker-rejects-a-wrong-connection-identity
  (let [[_ connection] (transport/queue-pair) identity (identity-fields)]
    (doseq [[key value] [[:run-id "other"] [:worker 2] [:generation 2] [:input-fingerprint "other"]]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"identity" (worker/step {:phase :loaded
                                                                                 :identity identity}
                                                                                connection (command (assoc identity key value) :snapshot {})))))))

(deftest loading-failure-is-setup-data
  (let [[main connection] (transport/queue-pair) identity (identity-fields)]
    (with-redefs [run/with-instrument-recording (fn [_] (throw (ex-info "load failed" {})))]
      (is (= :failed (:phase (worker/step {:phase :new
                                           :identity identity}
                                          connection (command identity :init {:targets []
                                                                              :test-nss []
                                                                              :options options}))))))
    (is (= "load failed" (:failure (transport/receive! main 1))))))

(deftest worker-checks-inputs-after-loading
  (let [[main connection] (transport/queue-pair) identity (assoc (identity-fields) :input-fingerprint "wrong")]
    (with-redefs [run/with-instrument-recording (fn [f] (f))]
      (is (= :failed (:phase (worker/step {:phase :new
                                           :identity identity}
                                          connection (command identity :init {:targets []
                                                                              :test-nss []
                                                                              :options options}))))))
    (is (re-find #"inputs changed" (:failure (transport/receive! main 1))))))

(deftest worker-rejects-a-repeated-job-and-a-different-inventory
  (let [[_ connection] (transport/queue-pair) identity (identity-fields) job (assoc (run/namespace-job []) :id 0)]
    (doseq [state [{:test-nss []
                    :completed #{0}}
                   {:test-nss '[other]}]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"before the snapshot" (worker/step (merge {:phase :ready-for-baseline-job
                                                                                                   :identity identity}
                                                                                                  state) connection (command identity :baseline-job {:job-id 0
                                                                                                                                                     :job job})))))))

(deftest fingerprint-checks-source-bytes-load-order-and-result-options
  (fixtures/with-temp-dir
    (fn [root]
      (let [file (io/file root "source.cljc") targets '[[app.core ["f"]] [app.other ["g"]]] nss '[app.core-test app.other-test]]
        (spit file "first")
        (with-redefs [io/resource #(when (= "app/core.cljc" %) file)]
          (let [first-hash (worker/input-fingerprint targets nss options)]
            (is (not= first-hash (worker/input-fingerprint (vec (reverse targets)) nss options)))
            (is (not= first-hash (worker/input-fingerprint targets (vec (reverse nss)) options)))
            (is (not= first-hash (worker/input-fingerprint targets nss (assoc options :all-tests true))))
            (spit file "second")
            (is (not= first-hash (worker/input-fingerprint targets nss options)))))))))

(deftest failed-job-sends-setup-failure-and-waits-for-stop
  (let [[main connection] (transport/queue-pair) identity (identity-fields) job (assoc (run/namespace-job []) :id 0)]
    (with-redefs [run/with-instrument-recording (fn [f] (f)) run/baseline (fn [& _] (throw (ex-info "plain failed" {})))]
      (let [state (worker/step {:phase :ready-for-baseline-job
                                :identity identity
                                :targets []
                                :test-nss []
                                :options options}
                               connection (command identity :baseline-job {:job-id 0
                                                                           :job job}))]
        (is (= :failed (:phase state)))
        (is (= :job-started (:type (transport/receive! main 1))))
        (let [reply (transport/receive! main 1)] (is (= "plain failed" (:failure reply))) (is (not (contains? reply :record))))
        (is (= :stopped (:phase (worker/step state connection (command identity :stop {})))))))))

(deftest fingerprint-ignores-ambient-printing-settings
  (fixtures/with-temp-dir
    (fn [root]
      (let [file (io/file root "source.clj") targets (with-meta '[[app.core ["f"]]] {:extra true})]
        (spit file "first")
        (with-redefs [io/resource #(when (= "app/core.clj" %) file)]
          (let [expected (worker/input-fingerprint targets [] options)]
            (doseq [settings [{#'*print-length* 1} {#'*print-level* 1} {#'*print-meta* true}
                              {#'*print-dup* true} {#'*print-readably* false} {#'*print-namespace-maps* true}]]
              (with-bindings settings
                (is (= expected (worker/input-fingerprint targets [] options)))))
            (binding [*print-length* 1 *print-level* 1]
              (let [before (worker/input-fingerprint targets [] options)]
                (spit file "second")
                (is (not= before (worker/input-fingerprint targets [] options)))))))))))

(deftest fingerprint-normalizes-ordered-collections
  (with-redefs [io/resource (constantly nil)]
    (is (= (worker/input-fingerprint '((app.core ("f" "g"))) '(app.test) options)
           (worker/input-fingerprint '[[app.core ["f" "g"]]] '[app.test] options)))))

(deftest worker-announces-both-permitted-retries-before-the-next-work
  (let [[main connection] (transport/queue-pair) identity (identity-fields) job (assoc (run/namespace-job []) :id 0)]
    (with-redefs [run/coverage (fn [& _] {:outcome :failed
                                          :output "recording failed"
                                          :test-count 0})]
      (worker/step {:phase :ready-for-baseline-job
                    :identity identity
                    :targets []
                    :test-nss []
                    :options options}
                   connection (command identity :baseline-job {:job-id 0
                                                               :job job})))
    (let [replies (repeatedly 4 #(transport/receive! main 1))]
      (is (= [:job-started :job-retrying :job-retrying :job-completed] (mapv :type replies)))
      (is (= [2 3] (->> replies rest (take 2) (mapv :attempt))))
      (is (every? #(= 0 (:job-id %)) replies))
      (is (string? (get-in (last replies) [:record :note]))))))

(deftest fingerprint-ignores-namespace-metadata
  (with-redefs [io/resource (constantly nil)]
    (is (= (worker/input-fingerprint '[[app ["f"]]] '[app-test] options)
           (worker/input-fingerprint [[(with-meta 'app {:origin :target}) ["f"]]]
                                     [(with-meta 'app-test {:origin :test})] options)))))

(deftest fingerprint-distinguishes-structured-string-inputs
  (with-redefs [io/resource (constantly nil)]
    (is (not= (worker/input-fingerprint '[[app ["a b"]]] [] options)
              (worker/input-fingerprint '[[app ["a" "b"]]] [] options)))))

(deftest worker-projects-the-record-instead-of-sending-runtime-state
  (let [[main connection] (transport/queue-pair) identity (identity-fields) job (assoc (run/namespace-job []) :id 0)]
    (with-redefs [run/with-instrument-recording (fn [f] (f)) run/baseline (fn [& _] (-> (record) (assoc :snapshot (atom {}) :thread (Thread.)) (assoc-in [:covered :runtime] (Object.))))]
      (worker/step {:phase :ready-for-baseline-job
                    :identity identity
                    :targets []
                    :test-nss []
                    :options options}
                   connection (command identity :baseline-job {:job-id 0
                                                               :job job})))
    (is (= :job-started (:type (transport/receive! main 1))))
    (let [reply (transport/receive! main 1)]
      (is (= (record) (dissoc (:record reply) :baseline-trace)))
      (is (= :baseline (get-in reply [:record :baseline-trace :trace :steps 0 :kind])))
      (is (integer? (get-in reply [:record :baseline-trace :origin-ms])))
      (is (transport/plain? reply))
      (is (= reply (transport/validate! reply))))))

(deftest worker-reports-load-time-and-keeps-all-portable-record-fields
  (let [[main connection] (transport/queue-pair) identity (identity-fields)
        job (assoc (run/namespace-job []) :id 0)
        portable (assoc (record) :note "plain" :retry-note "retry" :captured-functions [['app/f 'other/g]]
                        :baseline-stages {:tests-ms 2} :baseline-recording-stages {:wrap-ms 1})]
    (with-redefs [run/with-instrument-recording (fn [f] (f))
                  run/baseline (fn [& _] (assoc portable :thread (Thread.)))]
      (let [before (System/currentTimeMillis)
            loaded (worker/step {:phase :new
                                 :identity identity}
                                connection
                                (command identity :init {:targets []
                                                         :test-nss []
                                                         :options options}))
            reply (transport/receive! main 20)]
        (is (= :loaded (:phase loaded)))
        (is (= :loaded (:type reply)))
        (is (nat-int? (:load-ms reply)))
        (is (= (.getStartTime (java.lang.management.ManagementFactory/getRuntimeMXBean)) (:started-at-ms reply)))
        (is (<= before (:ready-at-ms reply) (System/currentTimeMillis)))
        (worker/step (assoc loaded :phase :ready-for-baseline-job) connection (command identity :baseline-job {:job-id 0
                                                                                                               :job job}))
        (is (= :job-started (:type (transport/receive! main 20))))
        (let [completed (transport/receive! main 20)]
          (is (= portable (dissoc (:record completed) :baseline-trace)))
          (is (nat-int? (:work-ms completed)))
          (is (= completed (transport/validate! completed))))))))

(deftest failed-jobs-send-work-and-phase-times-without-a-record
  (let [[main connection] (transport/queue-pair) identity (identity-fields) job (assoc (run/namespace-job []) :id 0)]
    (with-redefs [run/with-instrument-recording (fn [f] (f))
                  run/baseline (fn [& _] (throw (ex-info "failed" {:baseline-stages {:failed-work-ms 9}})))]
      (worker/step {:phase :ready-for-baseline-job
                    :identity identity
                    :targets []
                    :test-nss []
                    :options options}
                   connection (command identity :baseline-job {:job-id 0
                                                               :job job})))
    (is (= :job-started (:type (transport/receive! main 10))))
    (let [reply (transport/validate! (transport/receive! main 10))]
      (is (= :baseline (get-in reply [:baseline-trace :trace :steps 0 :kind])))
      (is (= {:failed-work-ms 9} (:baseline-stages reply)))
      (is (nat-int? (:work-ms reply)))
      (is (not (contains? reply :record)))
      (doseq [fields [{:work-ms -1} {:work-ms "9"} {:baseline-stages []} {:baseline-stages {:failed-work-ms -1}} {:baseline-stages {:failed-work-ms 1.5}}]]
        (is (thrown? clojure.lang.ExceptionInfo (transport/validate! (merge reply fields))))))))

(deftest accepted-records-and-stop-replies-validate-separate-work-times
  (let [identity (identity-fields)
        completed (command identity :job-completed {:job-id 0
                                                    :work-ms 9
                                                    :record (assoc (record) :baseline-failed-work-ms 7)})
        stopped (command identity :stopped {:resource-waits {:core-wait-ms 1
                                                             :machine-wait-ms 2}})]
    (is (= completed (transport/validate! completed)))
    (is (= stopped (transport/validate! stopped)))
    (doseq [bad [-1 "7"]]
      (is (thrown? clojure.lang.ExceptionInfo (transport/validate! (assoc-in completed [:record :baseline-failed-work-ms] bad)))))
    (doseq [bad [[] {:core-wait-ms -1} {:machine-wait-ms 0.5}]]
      (is (thrown? clojure.lang.ExceptionInfo (transport/validate! (assoc stopped :resource-waits bad)))))))

(deftest lifecycle-log-records-job-size-tests-retries-and-completion-without-protocol-noise
  (let [lines (atom []) [main connection] (transport/queue-pair) identity (identity-fields)
        job {:id 0
             :type :batch
             :test-nss '[app-test]
             :jobs [(run/test-job '[app-test] '[app-test/first app-test/second])
                    (run/namespace-job '[app-test] [])]}]
    (binding [worker/*log-line!* #(swap! lines conj %)]
      (doseq [[type payload] [[:init {:targets []
                                      :test-nss '[app-test]
                                      :options options}] [:snapshot {}]
                              [:baseline-job {:job-id 0
                                              :job job}] [:stop {}]]]
        (transport/send! main (command identity type payload)))
      (with-redefs [run/with-instrument-recording (fn [f] (f))
                    worker/load! (fn [& _])
                    worker/input-fingerprint (constantly (:input-fingerprint identity))
                    run/baseline (fn [& _]
                                   (run/*test-start!* 'app-test/first)
                                   (binding [run/*baseline-retry-reason* "an assertion failed"] (run/*baseline-retry!* 2))
                                   (run/*test-start!* 'app-test/second)
                                   (binding [run/*baseline-retry-reason* "recording still failed"] (run/*baseline-retry!* 3))
                                   (record))]
        (worker/loop! identity connection 20)))
    (let [events (mapv #(last (str/split % #"Z " 2)) @lines)]
      (is (re-find #"loaded \d+ ms" (first events)))
      (is (= ["job started 0 tests 2" "test started app-test/first"
              "retry for job 0: an assertion failed; attempt 2" "test started app-test/second"
              "plain fallback for job 0: recording still failed; attempt 3"] (subvec events 1 6)))
      (is (re-find #"job completed 0 \d+ ms" (nth events 6)))
      (is (= "stop received" (last events))))
    (is (= [:loaded :job-started :job-retrying :job-retrying :job-completed :stopped]
           (mapv :type (repeatedly 6 #(transport/receive! main 20)))))))

(deftest lifecycle-log-observes-tests-on-the-test-thread-through-output-capture
  (fixtures/with-project "labels"
    (fn []
      (let [lines (atom []) [_ connection] (transport/queue-pair) identity (identity-fields)
            job (assoc (run/namespace-job '[mutacio.fixtures.target-test]) :id 0)]
        (binding [worker/*log-line!* #(swap! lines conj %)]
          (with-redefs [run/with-instrument-recording (fn [f] (f))
                        run/baseline (fn [& _]
                                       (let [result (run/run-tests '[mutacio.fixtures.target-test] 1000)]
                                         (try (is (= :passed (:outcome result)))
                                              (finally
                                                (let [^Thread thread (:thread result)]
                                                  (when thread
                                                    (.interrupt thread)
                                                    (.join thread 1000))
                                                  (is (not (some-> thread .isAlive)))))))
                                       (record))]
            (worker/step {:phase :ready-for-baseline-job
                          :identity identity
                          :targets []
                          :test-nss '[mutacio.fixtures.target-test]
                          :options options}
                         connection (command identity :baseline-job {:job-id 0
                                                                     :job job}))))
        (is (some #(str/includes? % "test started mutacio.fixtures.target-test/") @lines))
        (is (some #(str/includes? % "test started mutacio.fixtures.target-test") @lines))))))

(deftest lifecycle-lines-escape-newlines-and-name-load-and-job-failures
  (let [lines (atom []) [_ connection] (transport/queue-pair) identity (identity-fields)]
    (binding [worker/*log-line!* #(swap! lines conj %)]
      (worker/log! 1 "first\nsecond\r\nthird")
      (with-redefs [worker/load! (fn [& _] (throw (ex-info "load reason" {})))]
        (worker/step {:phase :new
                      :identity identity}
                     connection
                     (command identity :init {:targets []
                                              :test-nss []
                                              :options options})))
      (with-redefs [run/with-instrument-recording (fn [f] (f))
                    run/baseline (fn [& _] (throw (ex-info "job reason" {})))]
        (worker/step {:phase :ready-for-baseline-job
                      :identity identity
                      :test-nss []
                      :targets []
                      :options options}
                     connection (command identity :baseline-job {:job-id 0
                                                                 :job (assoc (run/namespace-job []) :id 0)}))))
    (is (str/ends-with? (first @lines) "first | second | third"))
    (is (some #(str/ends-with? % "load failed: load reason") @lines))
    (is (some #(str/ends-with? % "job failed 0: job reason") @lines))))

(deftest lifecycle-prefix-includes-the-slot-and-a-parseable-time
  (let [lines (atom [])]
    (binding [worker/*log-line!* #(swap! lines conj %)] (worker/log! 7 "hello"))
    (let [[_ timestamp] (re-find #"^\[mutacio worker 7\] (\S+) hello$" (first @lines))]
      (is (string? timestamp))
      (is (instance? java.time.Instant (java.time.Instant/parse timestamp))))))

(deftest job-log-counts-tests-through-batches-and-whole-namespaces
  (with-redefs [run/test-vars-of (fn [nss] (is (= '[app-test] nss)) ['a 'b 'c])]
    (is (= 5 (worker/job-test-count {:type :batch
                                     :jobs [(run/test-job '[app-test] '[app-test/one app-test/two])
                                            (run/namespace-job '[app-test])]})))))

(defn- fake-job-failure [baseline]
  (let [[parent connection] (transport/queue-pair) identity (identity-fields) lines (atom [])]
    (binding [worker/*log-line!* #(swap! lines conj %)]
      (with-redefs [run/with-instrument-recording (fn [f] (f)) run/baseline baseline]
        (worker/step {:phase :ready-for-baseline-job
                      :identity identity
                      :targets []
                      :test-nss []
                      :options options}
                     connection (command identity :baseline-job {:job-id 0
                                                                 :job (assoc (run/namespace-job []) :id 0)}))))
    {:lines @lines
     :replies (loop [replies []]
                (if-let [reply (transport/receive! parent 0)] (recur (conj replies reply)) replies))}))

(deftest failure-and-retry-logs-put-output-below-a-single-lifecycle-line
  (let [{:keys [lines replies]}
        (fake-job-failure (fn [& _]
                            (doseq [attempt [2 3]]
                              (binding [run/*baseline-retry-reason* (str "retry summary " attempt "\nretry output " attempt "\nat retry.frame")]
                                (run/*baseline-retry!* attempt)))
                            (throw (ex-info "failure summary\nfailure output\nat failure.frame"
                                            {:baseline-failure-kind :test
                                             :baseline-failed-test 'app-test/fails}))))]
    (doseq [text ["retry output 2" "retry output 3" "failure output" "at failure.frame"]]
      (is (= 1 (count (filter #{text} lines)))))
    (doseq [line (filter #(str/starts-with? % "[mutacio worker ") lines)]
      (is (not (str/includes? line " | ")))
      (is (not (str/includes? line "output"))))
    (is (some #(str/ends-with? % "retry for job 0: retry summary 2; attempt 2") lines))
    (is (some #(str/ends-with? % "plain fallback for job 0: retry summary 3; attempt 3") lines))
    (is (some #(str/ends-with? % "job failed 0: failure summary") lines))
    (is (= :job-started (:type (first replies))))
    (is (= :test (:baseline-failure-kind (last replies))))
    (is (= 'app-test/fails (:baseline-failed-test (last replies))))))

(deftest timeout-logs-keep-forty-frames-per-attempt-and-send-the-first-project-frame
  (let [frame (fn [class method line] (StackTraceElement. class method "core.clj" line))
        frames (vec (concat [(frame "java.util.concurrent.LinkedBlockingQueue" "take" 1)
                             (frame "jdk.internal.misc.Unsafe" "park" 2)
                             (frame "clojure.lang.AFn" "invoke" 3)
                             (frame "my.app_test$hangs" "invokeStatic" 4)]
                            (repeat 50 (frame "my.app_test$caller" "invoke" 5))))
        {:keys [lines replies]}
        (fake-job-failure (fn [& _]
                            (run/*test-timeout!* frames)
                            (binding [run/*baseline-retry-reason* "first timeout"] (run/*baseline-retry!* 2))
                            (run/*test-timeout!* frames)
                            (throw (ex-info "test deadline" {:baseline-failure-kind :timeout}))))
        failure (last replies)]
    (is (= 2 (count (filter #(str/includes? % "test timed out at my.app_test$hangs.invokeStatic(core.clj:4)") lines))))
    (is (= 80 (count (filter #(str/starts-with? % "\tat ") lines))))
    (is (= :job-completed (:type failure)))
    (is (= :timeout (:baseline-failure-kind failure)))
    (is (= "my.app_test$hangs.invokeStatic(core.clj:4)" (:baseline-timeout-frame failure)))))

(deftest timeout-with-only-runtime-frames-does-not-invent-a-project-location
  (let [{:keys [lines replies]}
        (fake-job-failure (fn [& _]
                            (run/*test-timeout!* [(StackTraceElement. "java.lang.Thread" "sleep" "Thread.java" 1)])
                            (throw (ex-info "timeout" {:baseline-failure-kind :timeout}))))]
    (is (some #(str/ends-with? % "test timed out") lines))
    (is (not (contains? (last replies) :baseline-timeout-frame)))
    (is (= :timeout (:baseline-failure-kind (last replies))))))

(deftest baseline-recording-traces-tests-on-success-and-failure
  (let [calls (atom 0)]
    (with-redefs [run/with-instrument-recording (fn [f] (swap! calls inc) (f))]
      (let [result (worker/with-baseline-trace-recording
                     #(do (report/observe-tests! {:test-ms {'a-test/check 7}}) {:ms 2}))
            trace (:baseline-trace result)]
        (is (= 2 (:ms result)))
        (is (integer? (:origin-ms trace)))
        (is (= {:test 'a-test/check
                :ms 7}
               (get-in trace [:trace :steps 0 :slowest-test])))
        (is (= 1 (get-in trace [:trace :steps 0 :test-count]))))
      (let [failure (try (worker/with-baseline-trace-recording
                           #(do (report/observe-tests! {:test-ms {'b-test/check 9}})
                                (throw (ex-info "stopped" {:reason :stopped}))))
                         (catch Exception e e))]
        (is (= :stopped (:reason (ex-data failure))))
        (is (= {:test 'b-test/check
                :ms 9}
               (get-in (ex-data failure) [:baseline-trace :trace :steps 0 :slowest-test]))))
      (is (= 2 @calls)))))

(deftest worker-start-time-is-the-current-jvms-epoch-time
  (let [[parent connection] (transport/queue-pair) identity (identity-fields)]
    (worker/step {:phase :new
                  :identity identity}
                 connection (command identity :init {:targets []
                                                     :test-nss []
                                                     :options options}))
    (is (= (.getStartTime (java.lang.management.ManagementFactory/getRuntimeMXBean))
           (:started-at-ms (transport/receive! parent 1))))))
