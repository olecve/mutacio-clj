(ns mutacio.socket-worker-test
  (:require [clojure.java.io :as io] [clojure.string :as str] [clojure.test :refer [deftest is use-fixtures]] [mutacio.fixtures :as fixtures] [mutacio.lock :as lock] [mutacio.main :as main] [mutacio.run :as run] [mutacio.socket-worker :as socket-worker] [mutacio.socket-worker-io-test :as worker-io] [mutacio.transport :as transport] [mutacio.worker :as worker])
  (:import (java.io Closeable File IOException) (java.util.concurrent CountDownLatch TimeUnit)))

(use-fixtures :each fixtures/with-short-baseline-waits)

(def ^:private targets {'mutacio.fixtures.target ["label" "fixture" "unused"]})
(def ^:private test-nss '[mutacio.fixtures.target-test mutacio.fixtures.job-once-test mutacio.fixtures.job-hook-test])
(def ^:private waits {:core-wait-ms 50
                      :machine-wait-ms 100
                      ::main/load-wait-ms 30000
                      ::main/job-wait-ms 3000
                      ::main/stop-wait-ms 1000
                      ::main/command-wait-ms 3000
                      ::main/dump-wait-ms 200})

(defn- child-worker-condition []
  (str "(and (System/getProperty \"mutacio.worker\") (not= "
       (.pid (java.lang.ProcessHandle/current)) " (.pid (java.lang.ProcessHandle/current))))"))

(defn- with-project
  ([project nss f] (with-project project nss identity f))
  ([project nss change f]
   (require 'clojure.spec.test.alpha)
   (fixtures/with-temp-dir
     (fn [root]
       (doseq [file (file-seq (io/file "test-projects" project)) :when (.isFile ^File file)]
         (let [relative (-> (io/file "test-projects" project) .toPath (.relativize (.toPath ^File file)) str)]
           (fixtures/write! root relative (change (slurp file)))))
       (let [jvm (main/this-jvm) resource io/resource registry @(ns-resolve 'clojure.spec.alpha 'registry-ref) specs @registry instrumented @(ns-resolve 'clojure.spec.test.alpha 'instrumented-vars) wrappers @instrumented
             processes (atom []) start-process! socket-worker/start-process!]
         (with-redefs-fn {#'run/instrument-options (atom {})}
           (fn []
             (try
               (doseq [n nss] (fixtures/sample-ns n) (run/load-text n (slurp (io/file root (fixtures/project-path n)))))
               (with-redefs-fn {#'socket-worker/start-process! (fn [builder] (let [process (start-process! builder)] (swap! processes conj process) process))
                                #'main/this-jvm #(update jvm :classpath (fn [cp] (str (io/file root "src") File/pathSeparator (io/file root "test") File/pathSeparator cp)))
                                #'lock/lock-dir (constantly (io/file root "locks"))
                                #'io/resource (fn [path] (or (some #(let [file (io/file root % path)] (when (.isFile file) (.toURL (.toURI file)))) ["src" "test"]) (resource path)))}
                 #(f root (assoc waits :jobs 1 :cache-dir (str (io/file root "cache")))))
               (finally
                 (doseq [^Process process @processes]
                   (when (.isAlive process) (.destroyForcibly process))
                   (is (.waitFor process 1000 TimeUnit/MILLISECONDS)))
                 (doseq [n (reverse nss)] (remove-ns n))
                 (reset! registry specs)
                 (reset! instrumented wrappers))))))))))

(deftest real-worker-baseline-equals-serial-calls-and-conservative-flags
  (with-project "baseline-jobs" (cons 'mutacio.fixtures.target test-nss)
    (fn [_ options]
      (let [serial (run/baseline targets test-nss 3000) snapshots (atom 0)
            result (main/socket-baseline targets test-nss options #(swap! snapshots inc) {})]
        (is (= (dissoc (:covered serial) :test-ms) (dissoc (:covered result) :test-ms)))
        (is (= 6 (get-in result [:covered :test-count])))
        (is (= 1 @snapshots))
        (is (= (:captured-functions serial) (:captured-functions result)))
        (doseq [key [:worker-start-ms :worker-load-ms :worker-shutdown-ms]]
          (is (nat-int? (get-in result [:baseline-stages key]))))
        (doseq [key [:worker-connect-ms :worker-auth-ms]]
          (is (not (contains? (:baseline-stages result) key)))
          (is (nat-int? (get-in result [:baseline-worker-times 0 key]))))
        (is (pos? (get-in result [:baseline-worker-times 0 :main-transport-times :write-bytes])))
        (is (pos? (get-in result [:baseline-worker-times 0 :transport-times :read-bytes])))
        (is (nat-int? (get-in result [:baseline-worker-times 0 :load-ms])))))))

(deftest two-real-workers-equal-serial-and-report-every-slot
  (with-project "baseline-jobs" (cons 'mutacio.fixtures.target test-nss)
    (fn [_ options]
      (let [serial (run/baseline targets test-nss 3000)
            result (main/socket-baseline targets test-nss (assoc options :jobs 2) (fn []) {})]
        (is (= (dissoc (:covered serial) :test-ms) (dissoc (:covered result) :test-ms)))
        (is (= (:captured-functions serial) (:captured-functions result)))
        (is (= 2 (:baseline-worker-count result)))
        (is (= [1 2] (mapv :worker (:baseline-worker-times result))))
        (is (= 2 (count (:baseline-job-times result))))
        (is (<= (->> result :baseline-job-times (map :accepted-ms) (reduce + 0)) (:ms result)))
        (doseq [worker (:baseline-worker-times result) k [:start-ms :load-ms :work-ms :idle-ms :stop-ms :duration-ms]]
          (is (nat-int? (get worker k))))))))

(deftest a-real-worker-dying-while-another-works-publishes-no-record
  (with-project "baseline-worker-loss" '[mutacio.fixtures.target mutacio.fixtures.target-test]
    (fn [root options]
      (let [jvm (main/this-jvm) marker (io/file root "other-working")]
        (with-redefs-fn {#'main/this-jvm #(update jvm :jvm-options conj (str "-Dloss.marker=" marker)
                                                  (str "-Dloss.parent-pid=" (.pid (java.lang.ProcessHandle/current))))}
          #(is (thrown-with-msg? clojure.lang.ExceptionInfo #"(connection|worker|job)"
                                 (with-out-str (main/shared-baseline {'mutacio.fixtures.target ["label"]}
                                                                     '[mutacio.fixtures.target-test] (assoc options :jobs 2))))))
        (is (.isFile marker))
        (is (empty? (filter #(str/starts-with? (.getName ^File %) ".baseline-") (file-seq (io/file root "cache")))))))))

(deftest real-worker-output-is-kept-out-of-the-protocol
  (with-project "baseline-jobs" (cons 'mutacio.fixtures.target test-nss)
    #(str/replace % "(deftest inner" "(deftest inner (println \"worker println\") (.println System/out \"worker stdout\") (.println System/err \"worker stderr\") (is (= \"1\" (System/getProperty \"mutacio.worker\") (System/getenv \"MUTACIO_WORKER\")))")
    (fn [root options]
      (let [result (main/socket-baseline targets test-nss (assoc options :show-test-output true) (fn []) {})
            log (slurp (io/file root "cache/workers/1.log"))]
        (is (= 6 (get-in result [:covered :test-count])))
        (doseq [text ["worker println" "worker stdout" "worker stderr"]] (is (str/includes? log text)))))))

(deftest real-worker-retry-keeps-the-accepted-job-record
  (with-project "baseline-job-retries" '[mutacio.fixtures.target mutacio.fixtures.target-test]
    #(str/replace % "(deftest unrelated" "(deftest unrelated (.println System/out \"unrelated assignment\")")
    (fn [root options]
      (let [plan-jobs run/plan-jobs result (with-redefs [run/plan-jobs (fn [nss _ hints] (plan-jobs nss 2 hints))] (main/socket-baseline {'mutacio.fixtures.target ["label" "first-attempt" "accepted-attempt"]} '[mutacio.fixtures.target-test] (assoc options :show-test-output true) (fn []) {}))]
        (is (string? (:retry-note result)))
        (is (not (contains? (get-in result [:covered :tests]) '[mutacio.fixtures.target first-attempt])))
        (is (= '#{mutacio.fixtures.target-test/labels} (get-in result [:covered :tests '[mutacio.fixtures.target accepted-attempt]])))
        (is (= 2 (get-in result [:covered :test-count])))
        (is (= 2 (count (:baseline-job-times result))))
        (is (= 1 (count (re-seq #"unrelated assignment" (slurp (io/file root "cache/workers/1.log"))))))))))

(deftest real-worker-plain-fallback-clears-incomplete-calls
  (with-project "baseline-job-retries" '[mutacio.fixtures.target mutacio.fixtures.target-test]
    #(-> % (str/replace ":fail-runs #{1}" ":fail-runs #{1 2}") (str/replace "(deftest unrelated" "(deftest unrelated (.println System/out \"unrelated assignment\")"))
    (fn [root options]
      (let [plan-jobs run/plan-jobs result (with-redefs [run/plan-jobs (fn [nss _ hints] (plan-jobs nss 2 hints))] (main/socket-baseline {'mutacio.fixtures.target ["label" "first-attempt" "accepted-attempt"]} '[mutacio.fixtures.target-test] (assoc options :show-test-output true) (fn []) {}))]
        (is (string? (:note result)))
        (is (= #{} (get-in result [:covered :recorded])))
        (is (= {} (get-in result [:covered :tests])))
        (is (= 2 (get-in result [:covered :test-count])))
        (is (= 2 (count (:baseline-job-times result))))
        (is (= 1 (count (re-seq #"unrelated assignment" (slurp (io/file root "cache/workers/1.log"))))))))))

(deftest exact-socket-baseline-reuse-starts-no-process
  (with-project "baseline-jobs" (cons 'mutacio.fixtures.target test-nss)
    (fn [_ options]
      (let [options (assoc options :jobs 1)]
        (with-out-str (main/shared-baseline targets test-nss options))
        (with-redefs [socket-worker/with-worker (fn [& _] (throw (AssertionError. "reused baseline started a worker")))]
          (let [result (atom nil)]
            (with-out-str (reset! result (main/shared-baseline targets test-nss options)))
            (is (:baseline-reused? @result))
            (is (= 6 (get-in @result [:covered :test-count])))))))))

(deftest failed-socket-job-publishes-no-baseline-record
  (with-project "baseline-jobs" (cons 'mutacio.fixtures.target test-nss)
    #(str/replace % "(is (= :up (target/label true)))" "(is false)")
    (fn [root options]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"failed" (with-out-str (main/shared-baseline targets test-nss (assoc options :jobs 1)))))
      (is (empty? (filter #(str/starts-with? (.getName ^File %) ".baseline-") (file-seq (io/file root "cache"))))))))

(defn- with-auth-connection [f]
  (let [[parent child] (transport/queue-pair)] (f parent child)))

(deftest bad-token-and-missing-hello-never-authenticate
  (with-auth-connection
    (fn [parent child]
      (let [credentials {:run-id "run"
                         :token "secret"
                         :worker 1
                         :generation 1}]
        (transport/send! child (assoc credentials :type :hello :token "bad"))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"authentication" (socket-worker/authenticate! parent credentials 1000)))
        (is (nil? (transport/receive! child 0)))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"authentication" (socket-worker/authenticate! parent credentials 0)))))))

(deftest every-authenticated-message-keeps-run-and-token
  (with-auth-connection
    (fn [parent child]
      (let [credentials {:run-id "run"
                         :token "secret"
                         :worker 1
                         :generation 1}]
        (transport/send! child (assoc credentials :type :hello))
        (let [authenticated (socket-worker/authenticate! parent credentials 1000)]
          (is (= (assoc credentials :type :authenticated) (transport/receive! child 1000)))
          (doseq [message [(assoc credentials :type :loaded :token "bad") (assoc credentials :type :loaded :run-id "other")]]
            (transport/send! child message)
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"authentication" (transport/receive! authenticated 1000))))
          (transport/send! authenticated {:type :stop
                                          :worker 1
                                          :generation 1})
          (is (= (assoc credentials :type :stop) (transport/receive! child 1000))))))))

(defn- session [root options f]
  (lock/with-folder (lock/project-folder) nil
    (fn [{:keys [identity]}]
      (socket-worker/with-worker (assoc (main/this-jvm) :folder-lock identity)
        {:run-id "test-run"
         :worker 1
         :generation 1
         :input-fingerprint (worker/input-fingerprint [] [] {:timeout nil
                                                             :all-tests false
                                                             :show-test-output false})}
        {:cache-dir (str (io/file root "cache"))
         :load-wait-ms (::main/load-wait-ms options)
         :stop-wait-ms 1000
         :command-wait-ms 3000
         :dump-wait-ms 200}
        (fn [w _] (f w))))))

(deftest worker-halts-on-parent-connection-loss-without-an-idle-poll
  (with-project "baseline-jobs" []
    #(str/replace % "(ns mutacio.fixtures.target)" "(ns mutacio.fixtures.target) (println \"load waits\") (flush) (Thread/sleep 60000)")
    (fn [root options]
      ;; the worker that lost its parent exits with code 2, which the coordinator reports as a setup failure
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo #"exited with code 2"
           (session root options
                    (fn [{:keys [connection process identity]}]
                      (transport/send! connection (transport/message identity :init {:targets [['mutacio.fixtures.target ["label"]]]
                                                                                     :test-nss []
                                                                                     :options {:timeout nil
                                                                                               :all-tests false
                                                                                               :show-test-output false}}))
                      (let [until (socket-worker/deadline 30000) log (io/file root "cache/workers/1.log")]
                        (while (and (not (str/includes? (slurp log) "load waits")) (pos? (socket-worker/remaining-ms until))) (Thread/sleep 10))
                        (is (str/includes? (slurp log) "load waits")))
                      (.close ^Closeable (:connection connection))
                      (is (.waitFor ^Process process 2000 TimeUnit/MILLISECONDS))
                      (is (not (.isAlive ^Process process)))
                      {:baseline-stages {}})))))))

(defn- sleeper [root]
  (let [{:keys [java classpath]} (main/this-jvm)]
    (-> (ProcessBuilder. ^java.util.List [java "-cp" classpath "clojure.main" "-e" "(Thread/sleep 60000)"])
        main/without-option-variables
        (.redirectErrorStream true)
        (.redirectOutput (io/file root "unowned.log"))
        .start)))

(deftest forced-cleanup-ends-only-the-process-given-to-it
  (fixtures/with-temp-dir
    (fn [root]
      (let [owned (sleeper root) other (sleeper root) started (System/nanoTime)]
        (try
          (socket-worker/end-process! owned 1000)
          (is (not (.isAlive ^Process owned)))
          (is (.isAlive ^Process other))
          (is (< (/ (- (System/nanoTime) started) 1e6) 2000))
          (finally
            (doseq [^Process process [owned other]]
              (when (.isAlive process) (.destroyForcibly process))
              (is (.waitFor process 1000 TimeUnit/MILLISECONDS)))))))))

(deftest a-hung-worker-is-bounded-and-leaves-other-processes-and-the-cache-alone
  ; the worker writes the marker itself, since cleanup can stop the thread that copies its output to the log
  (let [marker (doto (File/createTempFile "mutacio-hang-" ".marker") .delete)]
    (try
      (with-project "baseline-jobs" (cons 'mutacio.fixtures.target test-nss)
        #(str/replace % "(ns mutacio.fixtures.target)" (str "(ns mutacio.fixtures.target) (when " (child-worker-condition) " (spit " (pr-str (str marker)) " \"hung\") (println \"worker hangs in load\") (flush) (Thread/sleep 60000))"))
        (fn [root options]
          (let [start socket-worker/start-process! baseline-loop main/baseline-loop
                owned (atom nil) other (sleeper root) started (atom nil) given-deadline (atom nil)]
            (try
              (with-redefs [socket-worker/start-process! (fn [builder] (let [process (start builder)] (compare-and-set! owned nil process) process))
                            main/baseline-loop (fn [targets test-nss options workers snapshot! hints]
                                                 (reset! started (System/nanoTime))
                                                 (reset! given-deadline (::main/load-deadline-ns options))
                                                 (baseline-loop targets test-nss
                                                                (assoc options ::main/load-wait-ms 6000
                                                                       ::main/load-deadline-ns (socket-worker/deadline 6000))
                                                                workers snapshot! hints))]
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"missing.*worker-load-ms" (with-out-str (main/shared-baseline targets test-nss (assoc options :jobs 1))))))
              (is (some? @owned))
              (is (not (.isAlive ^Process @owned)))
              (is (.isAlive ^Process other))
              (is (some? @started))
              (is (some? @given-deadline))
              (is (<= @given-deadline (+ @started 30000000000))
                  "the workers' load deadline comes from the load wait option")
              (is (< (/ (- (System/nanoTime) @started) 1e6) 10000))
              (is (.exists marker)
                  "the worker reached its hang")
              (is (empty? (filter #(str/starts-with? (.getName ^File %) ".baseline-") (file-seq (io/file root "cache")))))
              (finally
                (when (.isAlive ^Process other) (.destroyForcibly ^Process other))
                (is (.waitFor ^Process other 1000 TimeUnit/MILLISECONDS)))))))
      (finally (.delete marker)))))

(deftest child-exit-before-connect-stops-setup-and-reports-the-exit
  (with-project "baseline-jobs" []
    (fn [root options]
      (let [start socket-worker/start-process! owned (atom nil) started (System/nanoTime)]
        (with-redefs [socket-worker/start-process! (fn [^ProcessBuilder builder] (.command builder ^java.util.List [(str (io/file (System/getProperty "java.home") "bin/java")) "-version"]) (reset! owned (start builder)))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Exit code 0" (session root options (fn [_] (throw (AssertionError. "dead worker authenticated")))))))
        (is (not (.isAlive ^Process @owned)))
        (is (< (/ (- (System/nanoTime) started) 1e6) 3000))))))

(deftest real-worker-preserves-target-load-order-and-spec-registration
  (let [nss '[mutacio.fixtures.target mutacio.fixtures.other mutacio.fixtures.target-test mutacio.fixtures.other-test]]
    (with-project "handoff-load-order" nss
      (fn [_ options]
        (let [result (main/socket-baseline '[[mutacio.fixtures.target ["before" "after"]] [mutacio.fixtures.other ["later"]]] (vec (drop 2 nss)) options (fn []) {})]
          (is (= 2 (get-in result [:covered :test-count])))
          (is (= '#{mutacio.fixtures.other-test/later} (get-in result [:covered :tests '[mutacio.fixtures.other later]]))))))))

(deftest real-worker-preserves-spec-instrumentation-during-load
  (with-project "instrumented-function" '[mutacio.fixtures.target mutacio.fixtures.target-test]
    (fn [_ options]
      (try
        (let [result (main/socket-baseline {'mutacio.fixtures.target ["f"]} '[mutacio.fixtures.target-test] options (fn []) {})]
          (is (= 1 (get-in result [:covered :test-count])))
          (is (nil? (:note result))))
        (finally ((requiring-resolve 'clojure.spec.test.alpha/unstrument) 'mutacio.fixtures.target/f))))))

(defn- with-replies [change f]
  (let [authenticate! socket-worker/authenticate!]
    (with-redefs [socket-worker/authenticate!
                  (fn [& args]
                    (let [connection (apply authenticate! args) pending (atom [])]
                      (reify transport/Transport
                        (send! [_ message] (transport/send! connection message))
                        (receive! [_ wait-ms]
                          (if (seq @pending)
                            (let [message (first @pending)] (swap! pending subvec 1) message)
                            (when-let [message (transport/receive! connection wait-ms)]
                              (let [messages (vec (change message))] (reset! pending (subvec messages 1)) (first messages))))))))]
      (f))))

(deftest stale-and-duplicate-socket-replies-do-not-add-records
  (with-project "baseline-jobs" (cons 'mutacio.fixtures.target test-nss)
    (fn [_ options]
      (with-replies #(if (= :job-completed (:type %)) [(assoc % :generation 2) % %] [%])
        (fn []
          (let [result (main/socket-baseline targets test-nss options (fn []) {})]
            (is (= 1 (count (:baseline-job-times result))))
            (is (= 6 (get-in result [:covered :test-count])))))))))

(deftest wrong-socket-input-fingerprint-publishes-no-record
  (with-project "baseline-jobs" (cons 'mutacio.fixtures.target test-nss)
    (fn [root options]
      (with-replies #(if (= :job-completed (:type %)) [(assoc % :input-fingerprint "wrong")] [%])
        (fn []
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"fingerprint" (with-out-str (main/shared-baseline targets test-nss (assoc options :jobs 1)))))
          (is (empty? (filter #(str/starts-with? (.getName ^File %) ".baseline-") (file-seq (io/file root "cache"))))))))))

(defn- await-file [file wait-ms]
  (let [until (socket-worker/deadline wait-ms)]
    (loop []
      (cond (.isFile ^File file) true
            (zero? (socket-worker/remaining-ms until)) false
            :else (do (Thread/sleep 10) (recur))))))

(defn- signal! [signal child]
  (let [process (.start (ProcessBuilder. ^java.util.List ["/bin/kill" signal (str (.pid ^java.lang.ProcessHandle child))]))]
    (try
      (is (.waitFor process 1000 TimeUnit/MILLISECONDS))
      (is (zero? (.exitValue process)))
      (finally
        (when (.isAlive process) (.destroyForcibly process))
        (is (.waitFor process 1000 TimeUnit/MILLISECONDS))))))

(defn- coordinator-death [force? & [suspend?]]
  (fixtures/with-temp-dir
    (fn [root]
      (let [{:keys [java classpath]} (main/this-jvm)
            parent (-> (ProcessBuilder. ^java.util.List [java (str "-Dmutacio.lock-dir=" (io/file root "locks")) "-cp" classpath "clojure.main" "-m" "mutacio.socket-worker-process" (str root)]) main/without-option-variables (.redirectErrorStream true) (.redirectOutput (io/file root "parent.log")) .start)
            worker (atom nil)]
        (try
          (is (await-file (io/file root "worker.pid") 30000) (slurp (io/file root "parent.log")))
          (reset! worker (-> (slurp (io/file root "worker.pid")) parse-long java.lang.ProcessHandle/of (.orElse nil)))
          (is (some? @worker))
          (when suspend? (signal! "-STOP" @worker))
          (if force? (.destroyForcibly parent) (.destroy parent))
          (is (.waitFor parent 2000 TimeUnit/MILLISECONDS))
          (let [failure (when suspend?
                          (with-redefs [lock/lock-dir (constantly (io/file root "locks"))]
                            (try (lock/with-folder (lock/project-folder) nil identity)
                                 nil
                                 (catch clojure.lang.ExceptionInfo e e))))]
            (is (= (boolean suspend?) (instance? clojure.lang.ExceptionInfo failure)))
            (is (= (boolean suspend?)
                   (boolean (some-> failure ex-message (str/includes? "Another mutacio run uses this folder"))))))
          (when suspend? (signal! "-CONT" @worker))
          (let [until (socket-worker/deadline 2000)]
            (while (and (.isAlive ^java.lang.ProcessHandle @worker) (pos? (socket-worker/remaining-ms until))) (Thread/sleep 10)))
          (is (not (.isAlive ^java.lang.ProcessHandle @worker)))
          (with-redefs [lock/lock-dir (constantly (io/file root "locks"))]
            (is (= :available (lock/with-folder (lock/project-folder) nil (constantly :available)))))
          (finally
            (when (.isAlive parent) (.destroyForcibly parent))
            (is (.waitFor parent 1000 TimeUnit/MILLISECONDS))
            (when (and @worker (.isAlive ^java.lang.ProcessHandle @worker))
              (when suspend? (signal! "-CONT" @worker))
              (.destroyForcibly ^java.lang.ProcessHandle @worker)
              (.get (.onExit ^java.lang.ProcessHandle @worker) 1000 TimeUnit/MILLISECONDS))))))))

(deftest coordinator-shutdown-hook-ends-its-worker
  (coordinator-death false))

(deftest worker-halts-when-coordinator-dies-without-shutdown-hooks
  (coordinator-death true))

(deftest a-worker-that-acknowledges-stop-but-hangs-in-shutdown-publishes-nothing
  (with-project "baseline-jobs" (cons 'mutacio.fixtures.target test-nss)
    #(str/replace % "(ns mutacio.fixtures.target)" (str "(ns mutacio.fixtures.target) (when " (child-worker-condition) " (.addShutdownHook (Runtime/getRuntime) (Thread. (fn [] (Thread/sleep 60000)))))"))
    (fn [root options]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"during shutdown" (with-out-str (main/shared-baseline targets test-nss (assoc options :jobs 1)))))
      (is (empty? (filter #(str/starts-with? (.getName ^File %) ".baseline-") (file-seq (io/file root "cache"))))))))

(deftest rejected-bootstrap-connections-do-not-prevent-a-correct-worker-from-connecting
  (with-open [server (java.net.ServerSocket. 0 4 (java.net.InetAddress/getByName "127.0.0.1"))]
    (let [credentials {:run-id "run"
                       :token "secret"
                       :worker 1
                       :generation 1}
          accepted (promise) stages (atom {}) socket (atom nil) connection (atom nil)
          accepting (transport/daemon "test-accept-worker"
                                      #(deliver accepted (try (socket-worker/accept-worker! server credentials (socket-worker/deadline 3000) 100 stages socket connection)
                                                              (catch Exception e e))))]
      (try
        (doseq [text [(str (transport/encode (assoc credentials :type :hello :token "wrong")) "\n")
                      (apply str (repeat (inc transport/bootstrap-line-limit) "x"))]]
          (with-open [client (java.net.Socket. "127.0.0.1" (.getLocalPort server))]
            (.setSoTimeout client 1000)
            (.write (.getOutputStream client) (.getBytes text "UTF-8"))
            (.flush (.getOutputStream client))
            (is (= -1 (.read (.getInputStream client))))))
        (with-open [client (java.net.Socket. "127.0.0.1" (.getLocalPort server))
                    worker (transport/socket-transport client (fn []) 100)]
          (transport/send! worker (assoc credentials :type :hello))
          (is (= (assoc credentials :type :authenticated) (transport/receive! worker 1000)))
          (let [authenticated (deref accepted 1000 nil)]
            (is (instance? mutacio.socket_worker.AuthenticatedTransport authenticated))
            (when (instance? mutacio.socket_worker.AuthenticatedTransport authenticated)
              (transport/send! worker (assoc credentials :type :loaded))
              (is (= (assoc credentials :type :loaded) (transport/receive! authenticated 1000))))))
        (is (pos? (:worker-auth-ms @stages)))
        (finally
          (.close server)
          (when-let [c @connection] (.close ^Closeable c))
          (.join accepting 1000))))))

(deftest a-thread-dump-leaves-no-attach-file-in-the-worker-folder
  (fixtures/with-temp-dir
    (fn [root]
      (let [process (sleeper root)
            attach (io/file root (str ".attach_pid" (.pid ^Process process)))
            log (io/file root "worker.log")]
        (try
          (spit attach "")
          (socket-worker/dump-threads! (str (io/file root "no-jdk" "bin" "java")) process (str root) log 2000)
          (is (not (.exists attach)))
          (finally (.destroyForcibly ^Process process)
                   (.waitFor ^Process process 1000 TimeUnit/MILLISECONDS)))))))

(deftest suspended-baseline-child-keeps-the-folder-after-its-parent-is-killed
  (coordinator-death true true))

(defn- with-fake-pool* [cache-dir failure-phase f]
  (let [threads (atom []) events (atom []) stops (atom []) entered (CountDownLatch. 2)
        released (CountDownLatch. 1)
        identities (mapv #(hash-map :run-id "run" :worker % :generation 1 :input-fingerprint "hash") [1 2])
        description {:folder-lock :owned
                     :core-paths (if (vector? failure-phase) failure-phase ["core"])
                     :resource-locks {:core-count 1}}
        limits {:cache-dir cache-dir
                :load-wait-ms 500
                :stop-wait-ms 500
                :dump-wait-ms 50}]
    (try
      (with-redefs [socket-worker/with-worker
                    (fn [description identity received callback]
                      (let [slot (:worker identity)]
                        (swap! threads conj (Thread/currentThread))
                        (swap! events conj [:start slot (:core-paths description)])
                        ((:register-stop! description) #(do (swap! stops conj slot) (.countDown released)))
                        (try
                          (is (= limits received))
                          (.countDown entered)
                          (when-not (.await entered 400 TimeUnit/MILLISECONDS) (throw (ex-info "workers started serially" {})))
                          (when (and (= slot 2) (= failure-phase :start)) (throw (ex-info "start failed" {})))
                          (when (= failure-phase :missing) (.await released 1000 TimeUnit/MILLISECONDS))
                          (let [result (callback {:identity identity
                                                  :load-deadline-ns (+ 100 slot)}
                                                 100)]
                            (when (and (= slot 2) (= failure-phase :stop)) (throw (ex-info "stop failed" {})))
                            (assoc-in result [:baseline-stages :worker-shutdown-ms] 0))
                          (catch Exception e
                            (is (or (not= failure-phase :work) (empty? @stops))
                                "A work failure reaches the dump before any worker is stopped.")
                            (when (= failure-phase :work)
                              (swap! events conj [:dump slot]))
                            (throw e))
                          (finally (swap! events conj [:ended slot])))))]
        (f #(socket-worker/with-workers description identities limits %)
           {:events events
            :stops stops
            :threads threads}))
      (finally
        (.countDown released)
        (doseq [^Thread thread @threads]
          (.join thread 1000)
          (is (not (.isAlive thread))))))))

(defn- with-fake-pool [failure-phase f]
  (fixtures/with-temp-dir #(with-fake-pool* (str %) failure-phase f)))

(deftest pool-starts-together-assigns-private-cores-and-joins-every-scope
  (with-fake-pool nil
    (fn [invoke! {:keys [events stops threads]}]
      (let [result (invoke! (fn [workers]
                              (is (= [1 2] (mapv (comp :worker :identity) workers)))
                              (is (= [101 102] (mapv :load-deadline-ns workers)))
                              (is (= 2 (count (filter #(= :start (first %)) @events))))
                              {:baseline-stages {:jobs-ms 9}
                               :baseline-worker-times [{:worker 1
                                                        :load-ms 0}
                                                       {:worker 2
                                                        :load-ms 0}]
                               :baseline-job-times [{:worker 1
                                                     :work-ms 0}
                                                    {:worker 2
                                                     :work-ms 0}]}))]
        (is (= #{[:start 1 ["core"]] [:start 2 []] [:ended 1] [:ended 2]} (set @events)))
        (is (empty? @stops))
        (is (= 2 (count @threads)))
        (is (not-any? #(.isAlive ^Thread %) @threads))
        (is (= {:core-count 1} (:baseline-resource-locks result)))
        (is (= [1 2] (mapv :worker (:baseline-worker-times result))))
        (doseq [times (:baseline-worker-times result) k [:start-ms :load-ms :work-ms :idle-ms :stop-ms :duration-ms]]
          (is (nat-int? (get times k))))
        (is (= 9 (get-in result [:baseline-stages :jobs-ms])))
        (is (nat-int? (get-in result [:baseline-stages :worker-start-ms])))
        (is (nat-int? (get-in result [:baseline-stages :worker-shutdown-ms])))))))

(deftest pool-start-work-and-stop-failures-end-every-owned-scope
  (doseq [[phase expected-stops] [[:start #{1 2}] [:work #{}] [:stop #{}]]]
    (with-fake-pool phase
      (fn [invoke! {:keys [events stops threads]}]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo (re-pattern (str (name phase) " failed"))
                              (invoke! (fn [_]
                                         (when (= phase :work) (throw (ex-info "work failed" {})))
                                         {:baseline-stages {}}))))
        (is (= #{[:ended 1] [:ended 2]} (set (filter #(= :ended (first %)) @events))))
        (is (= expected-stops (set @stops)))
        (is (not-any? #(.isAlive ^Thread %) @threads))))))

(deftest pool-starts-every-slot-with-no-cores-or-with-one-core-per-slot
  (doseq [[paths expected-starts]
          [[[] #{[:start 1 []] [:start 2 []]}]
           [["a" "b"] #{[:start 1 ["a"]] [:start 2 ["b"]]}]]]
    (with-fake-pool paths
      (fn [invoke! {:keys [events]}]
        (invoke! (constantly {:baseline-stages {}}))
        (is (= expected-starts
               (set (filter #(= :start (first %)) @events))))))))

(deftest pool-startup-wait-is-bounded-and-cancels-pending-starts
  (with-fake-pool :missing
    (fn [invoke! {:keys [stops threads]}]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"pool wait timed out" (invoke! (constantly {}))))
      (is (= #{1 2} (set @stops)))
      (is (not-any? #(.isAlive ^Thread %) @threads)))))

(deftest pool-registration-after-cancellation-stops-the-late-worker
  (let [control (atom {:stops []}) calls (atom [])]
    (socket-worker/register-pool-stop! control #(swap! calls conj :first))
    (socket-worker/register-pool-stop! control #(throw (IOException. "already closed")))
    (socket-worker/register-pool-stop! control #(swap! calls conj :last))
    (socket-worker/stop-pool! control)
    (is (= [:first :last] @calls))
    (socket-worker/register-pool-stop! control #(swap! calls conj :late))
    (is (= [:first :last :late] @calls))
    (is (= 3 (count (:stops @control))))))

(deftest worker-work-and-idle-times-stay-apart-from-main-wall-time
  (let [identity {:run-id "run"
                  :worker 2
                  :generation 1
                  :input-fingerprint "hash"}
        result {:baseline-stages {:worker-shutdown-ms 7}
                :baseline-transport-times {:write-ms 9}
                :baseline-worker-times [{:worker 1
                                         :load-ms 999}
                                        {:worker 2
                                         :load-ms 11
                                         :stop-ms 3}]
                :baseline-job-times [{:worker 1
                                      :work-ms 999}
                                     {:worker 2
                                      :work-ms 13}
                                     {:worker 2
                                      :work-ms 17}]}
        times (socket-worker/worker-times identity result 100 19)]
    (is (= (merge identity {:start-ms 19
                            :load-ms 11
                            :work-ms 30
                            :stop-ms 10
                            :duration-ms 100
                            :idle-ms 30
                            :worker-connect-ms 0
                            :worker-auth-ms 0
                            :main-transport-times {:write-ms 9}}) times))
    (is (zero? (:idle-ms (socket-worker/worker-times identity result 1 19))))
    (is (= {:worker 3
            :start-ms 0
            :load-ms 0
            :work-ms 0
            :stop-ms 0
            :duration-ms 100
            :idle-ms 100
            :worker-connect-ms 0
            :worker-auth-ms 0
            :main-transport-times nil}
           (socket-worker/worker-times {:worker 3} {} 100 0)))))

(deftest pool-process-cancellation-is-registered-before-launch
  (worker-io/with-fake-worker {}
    (fn [{:keys [invoke! alive? server-closed?]}]
      (let [scope socket-worker/with-worker-process stop (atom nil)]
        (with-redefs-fn {#'socket-worker/with-worker-process
                         (fn [description identity limits f stages]
                           (scope (assoc description :register-stop! #(reset! stop %)) identity limits f stages))}
          #(is (thrown-with-msg? clojure.lang.ExceptionInfo #"cancelled"
                                 (invoke! (fn [& _]
                                            (is (fn? @stop)) (@stop)
                                            (is (false? @alive?)) (is @server-closed?)
                                            (throw (ex-info "cancelled" {})))))))))))

(deftest fixture-worker-conditions-exclude-the-test-jvm-even-with-worker-properties
  (let [previous (System/getProperty "mutacio.worker")]
    (try
      (System/setProperty "mutacio.worker" "9")
      (is (false? (eval (read-string (child-worker-condition)))))
      (is (true? (eval (read-string (str/replace (child-worker-condition)
                                                 (str (.pid (java.lang.ProcessHandle/current))) "-1")))))
      (finally (if previous (System/setProperty "mutacio.worker" previous) (System/clearProperty "mutacio.worker"))))))

(deftest connected-pool-scopes-clean-up-before-cancellation-with-one-shared-budget
  (with-fake-pool :work
    (fn [invoke! {:keys [stops events]}]
      (let [waits (atom []) deadline socket-worker/deadline]
        (with-redefs [socket-worker/deadline (fn [ms] (swap! waits conj ms) (deadline ms))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"work failed"
                                (invoke! (fn [_] (throw (ex-info "work failed" {})))))))
        (is (empty? @stops))
        (is (= [500 550] @waits))
        (is (= #{[:dump 1] [:dump 2]} (set (filter #(= :dump (first %)) @events))))))))

(deftest a-pool-startup-timeout-diagnoses-the-missing-slot-and-cancels-other-starts
  (fixtures/with-temp-dir
    (fn [root]
      (let [aborted (CountDownLatch. 1) events (atom []) threads (atom [])]
        (try
          (with-redefs [socket-worker/with-worker
                        (fn [description identity _ callback]
                          (let [slot (:worker identity)]
                            (swap! threads conj (Thread/currentThread))
                            ((:register-stop! description) #(swap! events conj [:kill slot]))
                            ((:register-context! description)
                             #(hash-map :identity identity :log (str slot ".log")
                                        :diagnostics (atom {:phase :start
                                                            :limit-ms 200
                                                            :since-ns (System/nanoTime)})
                                        :abort-start! (fn [] (swap! events conj [:abort slot]) (.countDown aborted))))
                            (try
                              (if (= slot 1)
                                (callback {:identity identity
                                           :load-deadline-ns 1}
                                          1)
                                (do (.await aborted 1000 TimeUnit/MILLISECONDS)
                                    (swap! events conj [:dump slot])
                                    (swap! events conj [:kill slot])
                                    (throw (ex-info "accept closed" {}))))
                              (finally (swap! events conj [:ended slot])))))]
            (let [failure (try (socket-worker/with-workers {:resource-locks {}
                                                            :core-paths []}
                                 [{:worker 1} {:worker 2}]
                                 {:cache-dir (str root)
                                  :load-wait-ms 200
                                  :dump-wait-ms 100
                                  :stop-wait-ms 100}
                                 (fn [_] (throw (AssertionError. "incomplete pool ran work"))))
                               nil (catch clojure.lang.ExceptionInfo e e))]
              (is (= 2 (get-in (ex-data failure) [:baseline-worker-failure :worker])))
              (is (= :start (get-in (ex-data failure) [:baseline-worker-failure :phase])))
              (is (str/includes? (ex-message failure) "did not start or authenticate"))
              (is (< (.indexOf @events [:dump 2]) (.indexOf @events [:kill 2])))
              (is (= 1 (count (filter #{[:kill 2]} @events))))
              (is (some #{[:kill 1]} @events))))
          (finally
            (.countDown aborted)
            (doseq [^Thread thread @threads] (.join thread 1000) (is (not (.isAlive thread))))))))))

(deftest worker-loss-fixture-can-only-halt-a-worker-started-by-its-test
  (let [properties {"mutacio.worker" "9"
                    "loss.marker" "unused"
                    "loss.parent-pid" (str (.pid (java.lang.ProcessHandle/current)))}
        previous (into {} (map (fn [[k _]] [k (System/getProperty k)])) properties)]
    (try
      (doseq [[k v] properties] (System/setProperty k v))
      (fixtures/with-namespaces "baseline-worker-loss" '[mutacio.fixtures.target mutacio.fixtures.target-test]
        (fn []
          (let [started? (ns-resolve 'mutacio.fixtures.target-test 'started-by-test?)]
            (is (false? (started?)))
            (System/setProperty "loss.parent-pid" "-1")
            (is (true? (started?)))
            (doseq [k (keys properties)]
              (System/clearProperty k)
              (is (false? (started?)))
              (System/setProperty k (get (assoc properties "loss.parent-pid" "-1") k))))))
      (finally (doseq [[k v] previous] (if v (System/setProperty k v) (System/clearProperty k)))))))

(deftest pool-failure-waits-for-the-log-tail-before-returning-the-original-phase
  (fixtures/with-temp-dir
    (fn [root]
      (let [diagnostics (atom {:phase :job
                               :job-id 0
                               :since-ns (System/nanoTime)
                               :limit-ms 20})
            w {:identity {:worker 1}
               :diagnostics diagnostics
               :tail (atom "")
               :log "1.log"
               :load-deadline-ns 1}
            thread (atom nil)]
        (try
          (with-redefs [socket-worker/with-worker
                        (fn [description _ _ callback]
                          (reset! thread (Thread/currentThread))
                          ((:register-context! description) (constantly w))
                          (try (callback w 1)
                               (catch Throwable e
                                 (reset! (:tail w) "last line copied during cleanup")
                                 (swap! diagnostics assoc :phase :exit :last-test 'app-test/final)
                                 (throw e))))]
            (let [failure (try (socket-worker/with-workers {:core-paths []
                                                            :resource-locks {}}
                                 [{:worker 1}]
                                 {:cache-dir (str root)
                                  :load-wait-ms 500
                                  :dump-wait-ms 100
                                  :stop-wait-ms 100}
                                 (fn [_] (throw (socket-worker/worker-failure w (ex-info "job missing" {})))))
                               nil (catch clojure.lang.ExceptionInfo e e))]
              (is (str/includes? (ex-message failure) "last line copied during cleanup"))
              (is (str/includes? (ex-message failure) "job missing"))
              (is (= :job (get-in (ex-data failure) [:baseline-worker-failure :phase])))
              (is (= 'app-test/final (get-in (ex-data failure) [:baseline-worker-failure :last-test])))))
          (finally
            (let [^Thread scope @thread]
              (is (some? scope))
              (when scope (.join scope 500))
              (is (not (some-> scope .isAlive))))))))))

(deftest fake-pool-logs-use-a-private-directory-and-leave-no-files
  (let [directories (atom [])]
    (with-redefs-fn {#'socket-worker/reset-logs! (fn [limits]
                                                   (let [dir (:cache-dir limits)]
                                                     (is (string? dir))
                                                     (is (.isAbsolute (io/file dir)))
                                                     (swap! directories conj dir)))}
      #(with-fake-pool nil (fn [invoke! _] (invoke! (constantly {:baseline-stages {}})))))
    (is (= 1 (count @directories)))
    (is (not-any? #(.exists (io/file %)) @directories))))

(deftest pool-worker-times-preserve-connect-and-authentication-as-worker-work
  (let [times (socket-worker/worker-times {:worker 2}
                                          {:baseline-stages {:worker-connect-ms 17
                                                             :worker-auth-ms 3}}
                                          100 20)]
    (is (= 17 (:worker-connect-ms times)))
    (is (= 3 (:worker-auth-ms times)))
    (is (= 80 (:idle-ms times)))))

(deftest startup-failure-forwarded-to-another-scope-keeps-each-slots-own-times-once
  (fixtures/with-temp-dir
    (fn [root]
      (let [ready (CountDownLatch. 1) threads (atom [])]
        (try
          (with-redefs-fn {#'socket-worker/with-worker-process
                           (fn [description identity _ callback stages]
                             (let [slot (:worker identity)]
                               (swap! threads conj (Thread/currentThread))
                               ((:register-stop! description) (fn []))
                               (reset! stages {:worker-connect-ms (* 3 slot)
                                               :worker-auth-ms slot})
                               (if (= 1 slot)
                                 (do (.await ready 1000 TimeUnit/MILLISECONDS) (throw (ex-info "startup failed" {})))
                                 (do (.countDown ready) (callback {:identity identity
                                                                   :load-deadline-ns 1}
                                                                  1)))))}
            #(let [failure (try (socket-worker/with-workers {:folder-lock :held
                                                             :resource-locks {}
                                                             :core-paths []}
                                  [{:worker 1} {:worker 2}]
                                  {:cache-dir (str root)
                                   :load-wait-ms 2000
                                   :dump-wait-ms 100
                                   :stop-wait-ms 500}
                                  (fn [_] (throw (AssertionError. "an incomplete pool cannot run work"))))
                                nil (catch Exception e e))
                   times (:baseline-worker-times (ex-data failure))]
               (is (str/includes? (ex-message failure) "startup failed"))
               (is (= [{:worker 1
                        :worker-connect-ms 3
                        :worker-auth-ms 1}
                       {:worker 2
                        :worker-connect-ms 6
                        :worker-auth-ms 2}] times))))
          (finally
            (.countDown ready)
            (doseq [^Thread thread @threads] (.join thread 1000) (is (not (.isAlive thread))))))))))
