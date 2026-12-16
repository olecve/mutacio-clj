(ns mutacio.socket-worker-test
  (:require [clojure.java.io :as io] [clojure.string :as str] [clojure.test :refer [deftest is use-fixtures]] [mutacio.fixtures :as fixtures] [mutacio.lock :as lock] [mutacio.main :as main] [mutacio.run :as run] [mutacio.socket-worker :as socket-worker] [mutacio.transport :as transport] [mutacio.worker :as worker])
  (:import (java.io Closeable File) (java.util.concurrent TimeUnit)))

(use-fixtures :each fixtures/with-short-baseline-waits)

(def ^:private targets {'mutacio.fixtures.target ["label" "fixture" "unused"]})
(def ^:private test-nss '[mutacio.fixtures.target-test mutacio.fixtures.job-once-test mutacio.fixtures.job-hook-test])
(def ^:private waits {:core-wait-ms 50
                      :machine-wait-ms 100
                      ::main/load-wait-ms 8000
                      ::main/job-wait-ms 3000
                      ::main/stop-wait-ms 1000
                      ::main/command-wait-ms 3000
                      ::main/dump-wait-ms 200})

(defn- with-project
  ([project nss f] (with-project project nss identity f))
  ([project nss change f]
   (require 'clojure.spec.test.alpha)
   (fixtures/with-temp-dir
     (fn [root]
       (doseq [file (file-seq (io/file "test-projects" project)) :when (.isFile ^File file)]
         (let [relative (str (.relativize (.toPath (io/file "test-projects" project)) (.toPath ^File file)))]
           (fixtures/write! root relative (change (slurp file)))))
       (let [jvm (@#'main/this-jvm) resource io/resource registry @(ns-resolve 'clojure.spec.alpha 'registry-ref) specs @registry instrumented @(ns-resolve 'clojure.spec.test.alpha 'instrumented-vars) wrappers @instrumented instrument-options @@#'run/instrument-options
             processes (atom []) start-process! socket-worker/start-process!]
         (try
           (doseq [n nss] (fixtures/sample-ns n) (run/load-text n (slurp (io/file root (fixtures/project-path n)))))
           (with-redefs-fn {#'socket-worker/start-process! (fn [builder] (let [process (start-process! builder)] (swap! processes conj process) process))
                            #'main/this-jvm #(update jvm :classpath (fn [cp] (str (io/file root "src") File/pathSeparator (io/file root "test") File/pathSeparator cp)))
                            #'lock/lock-dir (constantly (io/file root "locks"))
                            #'io/resource (fn [path] (or (some #(let [file (io/file root % path)] (when (.isFile file) (.toURL (.toURI file)))) ["src" "test"]) (resource path)))}
             #(f root (assoc waits :cache-dir (str (io/file root "cache")))))
           (finally
             (doseq [^Process process @processes]
               (when (.isAlive process) (.destroyForcibly process))
               (is (.waitFor process 1000 TimeUnit/MILLISECONDS)))
             (doseq [n (reverse nss)] (remove-ns n))
             (reset! registry specs)
             (reset! instrumented wrappers)
             (reset! @#'run/instrument-options instrument-options))))))))

(deftest real-worker-baseline-equals-serial-calls-and-conservative-flags
  (with-project "baseline-jobs" (cons 'mutacio.fixtures.target test-nss)
    (fn [_ options]
      (let [serial (run/baseline targets test-nss 3000) snapshots (atom 0)
            result (main/socket-baseline targets test-nss options #(swap! snapshots inc) {})]
        (is (= (dissoc (:covered serial) :test-ms) (dissoc (:covered result) :test-ms)))
        (is (= 6 (get-in result [:covered :test-count])))
        (is (= 1 @snapshots))
        (is (= (:captured-functions serial) (:captured-functions result)))
        (doseq [key [:worker-start-ms :worker-connect-ms :worker-auth-ms :worker-load-ms :worker-shutdown-ms]]
          (is (nat-int? (get-in result [:baseline-stages key]))))
        (is (pos? (get-in result [:baseline-transport-times :write-bytes])))
        (is (pos? (get-in result [:baseline-worker-times 0 :transport-times :read-bytes])))
        (is (nat-int? (get-in result [:baseline-worker-times 0 :load-ms])))))))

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
      (let [options (assoc options ::main/socket-baseline true)]
        (with-out-str (@#'main/shared-baseline targets test-nss options))
        (with-redefs [socket-worker/with-worker (fn [& _] (throw (AssertionError. "reused baseline started a worker")))]
          (let [result (atom nil)]
            (with-out-str (reset! result (@#'main/shared-baseline targets test-nss options)))
            (is (:baseline-reused? @result))
            (is (= 6 (get-in @result [:covered :test-count])))))))))

(deftest failed-socket-job-publishes-no-baseline-record
  (with-project "baseline-jobs" (cons 'mutacio.fixtures.target test-nss)
    #(str/replace % "(is (= :up (target/label true)))" "(is false)")
    (fn [root options]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"failed" (with-out-str (@#'main/shared-baseline targets test-nss (assoc options ::main/socket-baseline true)))))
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
      (socket-worker/with-worker (assoc (@#'main/this-jvm) :folder-lock identity)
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
                      (let [until (socket-worker/deadline 1000) log (io/file root "cache/workers/1.log")]
                        (while (and (not (str/includes? (slurp log) "load waits")) (pos? (socket-worker/remaining-ms until))) (Thread/sleep 10))
                        (is (str/includes? (slurp log) "load waits")))
                      (.close ^Closeable (:connection connection))
                      (is (.waitFor ^Process process 2000 TimeUnit/MILLISECONDS))
                      (is (not (.isAlive ^Process process)))
                      {:baseline-stages {}})))))))

(defn- sleeper [root]
  (let [{:keys [java classpath]} (@#'main/this-jvm)]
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
  (with-project "baseline-jobs" (cons 'mutacio.fixtures.target test-nss)
    #(str/replace % "(ns mutacio.fixtures.target)" "(ns mutacio.fixtures.target) (when (System/getProperty \"mutacio.worker\") (println \"worker hangs in load\") (flush) (Thread/sleep 60000))")
    (fn [root options]
      (let [start socket-worker/start-process! owned (atom nil) other (sleeper root) started (System/nanoTime)]
        (try
          (with-redefs [socket-worker/start-process! (fn [builder] (let [process (start builder)] (compare-and-set! owned nil process) process))]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"missing.*worker-load-ms" (with-out-str (@#'main/shared-baseline targets test-nss (assoc options ::main/socket-baseline true ::main/load-wait-ms 6000))))))
          (is (some? @owned))
          (is (not (.isAlive ^Process @owned)))
          (is (.isAlive ^Process other))
          (is (< (/ (- (System/nanoTime) started) 1e6) 10000))
          (is (empty? (filter #(str/starts-with? (.getName ^File %) ".baseline-") (file-seq (io/file root "cache")))))
          (finally
            (when (.isAlive ^Process other) (.destroyForcibly ^Process other))
            (is (.waitFor ^Process other 1000 TimeUnit/MILLISECONDS))))))))

(deftest child-exit-before-connect-stops-setup-and-reports-the-exit
  (with-project "baseline-jobs" []
    (fn [root options]
      (let [start socket-worker/start-process! owned (atom nil) started (System/nanoTime)]
        (with-redefs [socket-worker/start-process! (fn [^ProcessBuilder builder] (.command builder ^java.util.List [(str (io/file (System/getProperty "java.home") "bin/java")) "-version"]) (reset! owned (start builder)))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"exit 0" (session root options (fn [_] (throw (AssertionError. "dead worker authenticated")))))))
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
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"fingerprint" (with-out-str (@#'main/shared-baseline targets test-nss (assoc options ::main/socket-baseline true)))))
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
      (let [{:keys [java classpath]} (@#'main/this-jvm)
            parent (-> (ProcessBuilder. ^java.util.List [java (str "-Dmutacio.lock-dir=" (io/file root "locks")) "-cp" classpath "clojure.main" "-m" "mutacio.socket-worker-process" (str root)]) main/without-option-variables (.redirectErrorStream true) (.redirectOutput (io/file root "parent.log")) .start)
            worker (atom nil)]
        (try
          (is (await-file (io/file root "worker.pid") 10000) (slurp (io/file root "parent.log")))
          (when (.isFile (io/file root "worker.pid"))
            (reset! worker (.orElse (java.lang.ProcessHandle/of (parse-long (slurp (io/file root "worker.pid")))) nil))
            (is (some? @worker))
            (when suspend? (signal! "-STOP" @worker))
            (if force? (.destroyForcibly parent) (.destroy parent))
            (is (.waitFor parent 2000 TimeUnit/MILLISECONDS))
            (when (and suspend? @worker)
              (with-redefs [lock/lock-dir (constantly (io/file root "locks"))]
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Another mutacio run uses this folder"
                                      (lock/with-folder (lock/project-folder) nil identity))))
              (signal! "-CONT" @worker))
            (when @worker
              (let [until (socket-worker/deadline 2000)]
                (while (and (.isAlive ^java.lang.ProcessHandle @worker) (pos? (socket-worker/remaining-ms until))) (Thread/sleep 10)))
              (is (not (.isAlive ^java.lang.ProcessHandle @worker)))
              (when suspend?
                (with-redefs [lock/lock-dir (constantly (io/file root "locks"))]
                  (is (= :available (lock/with-folder (lock/project-folder) nil (constantly :available))))))))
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
    #(str/replace % "(ns mutacio.fixtures.target)" "(ns mutacio.fixtures.target) (when (System/getProperty \"mutacio.worker\") (.addShutdownHook (Runtime/getRuntime) (Thread. (fn [] (Thread/sleep 60000)))))")
    (fn [root options]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"during shutdown" (with-out-str (@#'main/shared-baseline targets test-nss (assoc options ::main/socket-baseline true)))))
      (is (empty? (filter #(str/starts-with? (.getName ^File %) ".baseline-") (file-seq (io/file root "cache"))))))))

(deftest rejected-bootstrap-connections-do-not-prevent-a-correct-worker-from-connecting
  (with-open [server (java.net.ServerSocket. 0 4 (java.net.InetAddress/getByName "127.0.0.1"))]
    (let [credentials {:run-id "run"
                       :token "secret"
                       :worker 1
                       :generation 1}
          accepted (promise) stages (atom {}) socket (atom nil) connection (atom nil)
          accepting (transport/daemon "test-accept-worker"
                                      #(deliver accepted (try (@#'socket-worker/accept-worker! server credentials (socket-worker/deadline 3000) 100 stages socket connection)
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
          (@#'socket-worker/dump-threads! (str (io/file root "no-jdk" "bin" "java")) process (str root) log 2000)
          (is (not (.exists attach)))
          (finally (.destroyForcibly ^Process process)
                   (.waitFor ^Process process 1000 TimeUnit/MILLISECONDS)))))))

(deftest suspended-baseline-child-keeps-the-folder-after-its-parent-is-killed
  (coordinator-death true true))
