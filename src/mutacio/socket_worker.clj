(ns mutacio.socket-worker
  "Own one authenticated baseline worker process and its private socket."
  (:require [clojure.edn :as edn] [clojure.java.io :as io] [clojure.string :as str] [mutacio.cache :as cache] [mutacio.error :as error] [mutacio.lock :as lock] [mutacio.run :as run] [mutacio.transport :as transport] [mutacio.worker :as worker])
  (:import (java.io ByteArrayOutputStream IOException)
           (java.net InetAddress InetSocketAddress ServerSocket Socket)
           (java.util UUID)
           (java.util.concurrent ExecutionException FutureTask LinkedBlockingQueue TimeUnit TimeoutException))
  (:gen-class))

(defn- nano-time [] (System/nanoTime))

(defn remaining-ms
  "Return the whole milliseconds remaining on a monotonic deadline."
  [until]
  (max 0 (long (/ (- until (nano-time)) 1e6))))

(defn deadline [wait-ms] (+ (nano-time) (* 1000000 (long wait-ms))))

(defn- credentials! [expected message]
  (when-not (and message (= expected (select-keys message (keys expected)))) (throw (error/setup-error "Invalid baseline worker authentication.")))
  message)

(defrecord AuthenticatedTransport [connection credentials worker? lock-ms]
  transport/Transport
  (send! [this message]
    (transport/send! connection (merge message (select-keys credentials [:run-id :token]) (when (and worker? (= :stopped (:type message)))
                                                                                            (cond-> {:transport-times (transport/socket-times connection)
                                                                                                     :lock-ms lock-ms}
                                                                                              (seq (:resource-waits this)) (assoc :resource-waits (:resource-waits this)))))))
  (receive! [_ timeout-ms]
    (when-let [message (transport/receive! connection timeout-ms)] (credentials! (select-keys credentials [:run-id :token]) message))))

(defn- hello! [credentials message]
  (credentials! credentials message)
  (when-not (= :hello (:type message)) (throw (error/setup-error "Missing baseline worker hello.")))
  message)

(defn authenticate!
  "Accept only the hello for this run and token before allowing baseline messages."
  [connection credentials wait-ms]
  (hello! credentials (transport/receive! connection wait-ms))
  (transport/send! connection (assoc credentials :type :authenticated))
  (->AuthenticatedTransport connection credentials false nil))

(defn accept-worker!
  "Accept and authenticate a worker before the startup deadline."
  [^ServerSocket server credentials until stop-wait-ms stages socket connection]
  (loop []
    (when (zero? (remaining-ms until)) (throw (error/setup-error "Baseline worker authentication timed out.")))
    (run/time-stage! stages :worker-connect-ms
                     #(do (.setSoTimeout server (int (max 1 (remaining-ms until))))
                          (reset! socket (.accept server))))
    (reset! connection (transport/socket-transport @socket (fn []) stop-wait-ms #(hello! credentials %)))
    (if-let [authenticated
             (try
               (run/time-stage! stages :worker-auth-ms #(authenticate! @connection credentials (min
                                                                                              ; mutate: skip 1000: one more millisecond does not change the per connection authentication allowance
                                                                                                1000 (remaining-ms until))))
               (catch Exception _ (transport/close-within! @connection (min stop-wait-ms (remaining-ms until))) nil))]
      authenticated
      (recur))))

(defn phase!
  "Track a worker's current bounded phase for failure diagnostics."
  [worker phase limit-ms job-id]
  (when-let [diagnostics (:diagnostics worker)]
    (swap! diagnostics merge {:phase phase
                              :limit-ms limit-ms
                              :job-id job-id
                              :since-ns (nano-time)})))

(defn- short-log-line [line]
  (if (< 200 (count line)) (str (subs line 0 197) "...") line))

(defn- failure-message [details reason tail live?]
  (let [{:keys [phase limit-ms job-id failed-test last-test kind timeout-frame]} details
        ended? (contains? details :exit-code)
        timeout? (or (= :timeout kind) (and limit-ms (<= limit-ms (:waited-ms details))))
        test-failed? (= :test kind)
        phase-name (get {:start "starting or authenticating"
                         :load "loading namespaces"
                         :job "running tests"
                         :stop "acknowledging stop"
                         :exit "exiting after its tests had finished"}
                        phase (name phase))
        hint (cond
               test-failed? "A test failed in a worker. Check the same tests with --jobs 1, then without --jobs."
               ended? "The process ended early. Check the log for an exception, an out-of-memory error or a forced exit."
               (= :job phase) (if timeout?
                                "A test may have hung. Look for shared state, fixed ports or paths, or tests that depend on order."
                                "The job failed in a worker. Check the same tests with --jobs 1, then without --jobs.")
               :else (get {:start "The worker did not start or authenticate. Check Java, its classpath and available resources."
                           :load "The worker did not load. Look for namespace initialization that waits or starts work."
                           :stop "The worker did not acknowledge stop. Look for a test or background thread still running."
                           :exit "The worker did not exit. Look for a shutdown hook or a thread that is still running."}
                          phase))
        lines (when-not test-failed? (some-> tail str/split-lines))]
    (str "Worker " (:worker details) " failed while " phase-name "."
         (when (and limit-ms (not test-failed?)) (str " Waited " (:waited-ms details) " ms; limit " limit-ms " ms."))
         (when job-id (str " Job " (pr-str job-id) "."))
         (cond failed-test (str "\nThe failed test was " failed-test ".")
               last-test (str "\nThe last test it ran was " last-test "."))
         (when (and test-failed? (not failed-test)) "\nA fixture may have failed.")
         (when ended? (str " Exit code " (:exit-code details) "."))
         (when timeout-frame (str "\nThe test timed out at " timeout-frame "."))
         "\n" hint "\nWorker log: " (:log details)
         (when (and live? (not test-failed?)) " (thread dump requested before termination)")
         "\n" reason
         (when (some (complement str/blank?) lines)
           (str "\nLast log lines:\n" (->> lines (take-last 10) (map short-log-line) (str/join "\n")))))))

(defn worker-failure
  "Describe a failed worker with its last known progress and private output tail."
  [{:keys [identity diagnostics process log tail]} cause]
  (if (:baseline-worker-failure (ex-data cause))
    cause
    (let [{:keys [phase limit-ms since-ns job-id last-test]
           :or {phase :start}} (some-> diagnostics deref)
          data (ex-data cause)
          details (cond-> {:worker (:worker identity)
                           :phase phase
                           :log (str log)}
                    job-id (assoc :job-id job-id)
                    last-test (assoc :last-test last-test)
                    (:baseline-failure-kind data) (assoc :kind (:baseline-failure-kind data))
                    (:baseline-failed-test data) (assoc :failed-test (:baseline-failed-test data))
                    (and (= :timeout (:baseline-failure-kind data)) (:baseline-timeout-frame data)) (assoc :timeout-frame (:baseline-timeout-frame data))
                    limit-ms (assoc :limit-ms limit-ms)
                    since-ns (assoc :waited-ms (long (/ (- (nano-time) since-ns) 1e6)))
                    (and process (not (.isAlive ^Process process))) (assoc :exit-code (.exitValue ^Process process)))
          live? (and process (not (contains? details :exit-code)))
          reason (ex-message cause)]
      (ex-info (failure-message details reason (some-> tail deref) live?)
               (assoc (ex-data cause) ::error/setup true :baseline-worker-failure details ::reason reason ::live? (boolean live?)) cause))))

(defn refresh-failure
  "Update a worker failure with its final output and test progress."
  [{:keys [identity diagnostics tail]} cause]
  (let [data (ex-data cause) details (:baseline-worker-failure data)]
    (if (and details (= (:worker identity) (:worker details)))
      (let [{:keys [last-test timeout-frame]} (some-> diagnostics deref)
            frame (or (:baseline-timeout-frame data) timeout-frame)
            details (cond-> (dissoc details :last-test :timeout-frame)
                      last-test (assoc :last-test last-test)
                      (and (= :timeout (:kind details)) frame) (assoc :timeout-frame frame))
            updated (ex-info (failure-message details (::reason data) (some-> tail deref) (::live? data))
                             (assoc data :baseline-worker-failure details) cause)]
        (doseq [suppressed (.getSuppressed ^Throwable cause)] (.addSuppressed updated suppressed))
        updated)
      cause)))

(defn drain-output!
  "Copy worker output to its log and keep a bounded tail while output is open."
  [^Process process file tail open?]
  (try
    (with-open [input (.getInputStream process) output (io/output-stream file :append true)]
      (let [buffer (byte-array
                    ; mutate: skip 2048: the copy buffer size does not change the output
                    2048) recent (ByteArrayOutputStream.)]
        (loop []
          (when @open?
            (let [available (.available input)]
              (if (pos? available)
                (let [n (.read input buffer 0 (min available (alength buffer)))]
                  (when (pos? n)
                    (.write output buffer 0 n) (.flush output)
                    (.write recent buffer 0 n)
                    (let [bytes (.toByteArray recent) start (max 0 (- (alength bytes)
                                                   ; mutate: skip 32768: the byte window only bounds memory before trimming the text tail
                                                                      32768))
                          text (String. bytes start (- (alength bytes) start) "UTF-8")]
                      (.reset recent)
                      (.write recent bytes start (- (alength bytes) start))
                      (reset! tail (subs text (max 0 (- (count text) 8192)))))
                    (recur)))
                (when (.isAlive process) (Thread/sleep
                                             ; mutate: skip 10: one more millisecond between output polls does not change the copied bytes
                                          10) (recur))))))))
    (catch IOException _ nil)
    (catch InterruptedException _ nil)))

(defn observe-output!
  "Update worker test progress from complete lifecycle lines."
  [diagnostics text]
  (doseq [[_ event value] (re-seq #"(?m)\[mutacio worker \d+\] \S+ (test started|test timed out at|test timed out|retry for job|plain fallback for job|job started|job completed|job failed)(?: ([^\r\n]+))?\r?\n" text)]
    (swap! diagnostics
           #(case event
              "test started" (assoc (dissoc % :timeout-frame) :last-test (symbol value))
              "test timed out at" (assoc % :timeout-frame value)
              ("retry for job" "plain fallback for job" "job started") (dissoc % :last-test :timeout-frame)
              ("test timed out" "job completed" "job failed") (dissoc % :timeout-frame)))))

(defn drain-worker-output!
  "Copy worker output and track test progress until the copy ends."
  [process file tail open? diagnostics]
  (add-watch tail ::progress (fn [_ _ _ text] (observe-output! diagnostics text)))
  (try (drain-output! process file tail open?)
       (finally (remove-watch tail ::progress))))

(defn stop-output!
  "Wait for the output copier, then interrupt it within the remaining time."
  [^Thread copying open? wait-ms]
  (let [until (deadline wait-ms)]
    (try
      ;; Let bytes already in the pipe reach the log before stopping the copier.
      (when (pos? wait-ms) (.join copying (long wait-ms)))
      (finally
        (reset! open? false)
        (.interrupt copying)
        (let [left (remaining-ms until)]
          (when (pos? left) (.join copying left)))))))

(defn end-process!
  "End only the owned process, with one bounded wait after forced termination."
  [^Process process wait-ms]
  (when (.isAlive process) (.destroyForcibly process))
  (when-not (.waitFor process (long wait-ms) TimeUnit/MILLISECONDS) (throw (error/setup-error "The baseline worker did not exit after forced termination."))))

(defn start-process!
  "Start the worker with the prepared command and environment."
  [^ProcessBuilder builder]
  (.start builder))

(defn dump-threads!
  "Append a thread dump of `worker` to `log`, within `wait-ms`.

  `jcmd` attaches to the worker, and the JVM writes `.attach_pid<pid>` in the worker's folder for that. An attach cut short
  leaves the file behind, in the project, where the file guard would stop the run, so it is removed after the dump."
  [java ^Process worker dir log wait-ms]
  (when (.isAlive worker)
    (try
      (let [command [(str (io/file (.getParentFile (io/file java)) "jcmd")) (str (.pid worker)) "Thread.print"]
            until (deadline wait-ms)
            process (-> (ProcessBuilder. ^java.util.List command) (.redirectErrorStream true) (.redirectOutput (java.lang.ProcessBuilder$Redirect/appendTo log)) start-process!)]
        (try (.waitFor process (remaining-ms until) TimeUnit/MILLISECONDS)
             (finally
               (when (.isAlive process) (.destroyForcibly process))
               (.waitFor process (remaining-ms until) TimeUnit/MILLISECONDS))))
      (catch IOException _ (spit log "\nCould not collect the worker thread dump.\n" :append true))
      (finally (io/delete-file (io/file dir (str ".attach_pid" (.pid worker))) true)))))

(defn server-socket
  "Create an unbound server socket for a worker connection."
  [] (ServerSocket.))
(defn worker-socket
  "Create an unconnected socket for the worker."
  [] (Socket.))
(defn add-shutdown-hook!
  "Register a thread to run when the JVM shuts down."
  [hook] (.addShutdownHook (Runtime/getRuntime) hook))
(defn remove-shutdown-hook!
  "Remove a thread from the JVM shutdown hooks."
  [hook] (.removeShutdownHook (Runtime/getRuntime) hook))

(defn bounded-task!
  "Run blocking diagnostic work on a daemon, giving the caller one bounded wait."
  [wait-ms f]
  (let [task (FutureTask. ^java.util.concurrent.Callable f)
        _ (transport/daemon "mutacio-worker-diagnostic" #(.run task))]
    (try
      (.get task (long wait-ms) TimeUnit/MILLISECONDS)
      (catch TimeoutException _ nil)
      (catch ExecutionException _ nil)
      (finally (.cancel task true)))))

(defn send-bootstrap!
  "Write the private bootstrap within the worker's remaining startup allowance."
  [^Process process message wait-ms]
  (let [task (FutureTask. ^java.util.concurrent.Callable
              #(with-open [stdin (io/writer (.getOutputStream process) :encoding "UTF-8")]
                 (.write stdin (str (transport/encode message) "\n"))
                 (.flush stdin)))]
    (transport/daemon "mutacio-worker-bootstrap-write" #(.run task))
    (try
      (.get task (long wait-ms) TimeUnit/MILLISECONDS)
      (catch TimeoutException _ (throw (error/setup-error "The baseline worker bootstrap write timed out.")))
      (catch ExecutionException e (throw (.getCause e)))
      (finally (.cancel task true)))))

(defn with-worker-process
  "Start a worker and call `f` with its context and remaining load time.

  Use the parent's JVM `description`. The context includes the transport, process and diagnostics.
  Startup works toward a deadline `load-wait-ms` after launch. After the worker connects, `f` must keep loading
  within the remaining load time it receives. Always clean up this `Process`, including when
  authentication, loading, a job or shutdown fails."
  [{:keys [java jvm-options classpath dir folder-lock core-paths resource-locks]
    :as description} identity {:keys [cache-dir load-wait-ms stop-wait-ms command-wait-ms dump-wait-ms]
                               :or {load-wait-ms 300000 ; mutate: skip 300000: one more millisecond does not change the default startup allowance
                                                                       ; mutate: skip 10000: one more millisecond does not change the default shutdown allowance
                                    stop-wait-ms 10000
                                                                       ; mutate: skip 700000: one more millisecond does not change the default command allowance
                                    command-wait-ms 700000
                                                                       ; mutate: skip 10000: one more millisecond does not change the default dump allowance
                                    dump-wait-ms 10000}} f stages]
  (let [socket (atom nil) process (atom nil) connection (atom nil) tail (atom "") output-open? (atom true) copying (atom nil)
        credentials (assoc (select-keys identity [:run-id :worker :generation]) :token (str (UUID/randomUUID)))
        log (io/file (or cache-dir cache/default-dir) "workers" (str (:worker identity) ".log"))
        hook (Thread. ^Runnable #(when-let [p @process] (.destroyForcibly ^Process p)))
        result (atom nil) exit-failure (atom nil) failure (atom nil) until (atom nil)
        diagnostics (atom {:phase :start
                           :limit-ms load-wait-ms
                           :since-ns (nano-time)
                           ; mutate: skip 0: one nanosecond does not change the whole millisecond cleanup allowance
                           :dump-elapsed-ns 0})
        context #(hash-map :identity identity :diagnostics diagnostics :process @process :log log :tail tail)
        dump! #(when-let [p (when (some-> ^Process @process .isAlive) @process)]
                 (run/time-stage! stages :worker-dump-ms
                                  (fn [] (bounded-task! dump-wait-ms (fn [] (dump-threads! java p dir log dump-wait-ms))))))]
    (io/make-parents log)
    (spit log "")
    (add-shutdown-hook! hook)
    (try
      (with-open [server (server-socket)]
        (when-let [register! (:register-context! description)] (register! #(assoc (context) :abort-start! (fn [] (.close server)))))
        (when-let [register! (:register-stop! description)]
          (register! #(try (when-let [p @process] (.destroyForcibly ^Process p))
                           (finally (.close server)))))
        (.bind server (InetSocketAddress. (InetAddress/getByName "127.0.0.1") 0) 1)
        (let [command (vec (concat [java] jvm-options ["-Dstdout.encoding=UTF-8" "-Dstderr.encoding=UTF-8" "-XX:+ExitOnOutOfMemoryError" (str "-Dmutacio.lock-dir=" (.getCanonicalPath (lock/lock-dir))) (str "-Dmutacio.worker=" (:worker identity)) (str "-Dmutacio.folder-lock=" (transport/encode folder-lock)) (str "-Dmutacio.worker-wait-ms=" load-wait-ms)] ["-cp" classpath "clojure.main" "-m" "mutacio.socket-worker"]))
              builder (doto (ProcessBuilder. ^java.util.List command) (.directory (io/file dir)) (.redirectErrorStream true))]
          (run! #(.remove (.environment builder) %) ["JAVA_TOOL_OPTIONS" "JDK_JAVA_OPTIONS" "_JAVA_OPTIONS"])
          (.put (.environment builder) "MUTACIO_WORKER" (str (:worker identity)))
          (reset! until (deadline load-wait-ms))
          (run/time-stage! stages :worker-start-ms #(reset! process (start-process! builder)))
          (transport/daemon "mutacio-worker-exit"
                            #(do (.join (.onExit ^Process @process))
                                 (when-let [s @socket] (.close ^Socket s))
                                 (.close server)))
          (reset! copying (transport/daemon "mutacio-worker-output" #(drain-worker-output! @process log tail output-open? diagnostics)))
          (run/time-stage! stages :worker-connect-ms
                           #(send-bootstrap! @process {:port (.getLocalPort server)
                                                       :identity identity
                                                       :credentials credentials
                                                       :core-paths core-paths
                                                       :command-wait-ms command-wait-ms}
                                             (remaining-ms @until)))
          (let [authenticated (accept-worker! server credentials @until stop-wait-ms stages socket connection)]
            (reset! result (f (assoc (context) :connection authenticated :load-deadline-ns @until) (remaining-ms @until))))))
      (catch Throwable e
        (when-let [line (::transport/line (ex-data e))] (spit log (str "\nMalformed worker protocol: " line "\n") :append true))
        (reset! failure (worker-failure (context) e))
        (when-not (= :test (:baseline-failure-kind (ex-data e))) (dump!)))
      (finally
        (try
          (run/time-stage! stages :worker-shutdown-ms
                           #(let [until (deadline stop-wait-ms)]
                              (try
                                (when (and @result @process)
                                  (phase! (context) :exit (quot stop-wait-ms 2) (:job-id @diagnostics))
                                  (if (.waitFor ^Process @process (quot (remaining-ms until) 2) TimeUnit/MILLISECONDS)
                                    (when-not (zero? (.exitValue ^Process @process)) (reset! exit-failure (str "The baseline worker exited with code " (.exitValue ^Process @process) ".")))
                                    (reset! exit-failure "The baseline worker did not exit during shutdown.")))
                                (when @exit-failure
                                  (reset! failure (worker-failure (context) (error/setup-error @exit-failure)))
                                  (let [started (nano-time)]
                                    (dump!)
                                    (swap! diagnostics assoc :dump-elapsed-ns (- (nano-time) started))))
                                (finally
                                  (try
                                    (when-let [p @process] (end-process! p (remaining-ms (+ until (:dump-elapsed-ns @diagnostics)))))
                                    (finally
                                      (try
                                        (when-let [c @connection] (transport/close-within! c (remaining-ms (+ until (:dump-elapsed-ns @diagnostics)))))
                                        (finally
                                          (when-let [t @copying] (stop-output! t output-open? (remaining-ms (+ until (:dump-elapsed-ns @diagnostics)))))))))))))
          (catch Exception e
            (if-let [primary @failure]
              (.addSuppressed ^Throwable primary e)
              (throw e)))
          (finally
            (when-let [s @socket] (.close ^Socket s))
            (try (remove-shutdown-hook! hook) (catch IllegalStateException _ nil))))))
    (when @failure (throw (refresh-failure (context) @failure)))
    (-> @result
        (assoc :baseline-resource-locks resource-locks)
        (update :baseline-stages #(into {} (map (fn [[k v]] [k (long v)])) (merge-with + % @stages)))
        (assoc :baseline-transport-times (transport/socket-times @connection)))))

(defn- with-worker* [description identity limits f]
  (let [stages (atom {})
        invoke! #(with-worker-process description identity limits f stages)]
    (if (:register-stop! description)
      (try (invoke!)
           (catch Exception e
             (throw (ex-info (ex-message e)
                             (assoc (ex-data e) :baseline-worker-times [(merge identity @stages)]) e))))
      (run/with-failure-times stages invoke!))))

(defn with-worker
  "Reserve the worker's cores and shared machine access before starting its load deadline."
  [description identity limits f]
  (when-not (:folder-lock description) (throw (error/setup-error "A socket worker requires the run's folder lock identity.")))
  (if (contains? description :resource-locks)
    (with-worker* description identity limits f)
    (lock/with-resources (select-keys limits [:cores :core-wait-ms :machine-wait-ms])
      #(with-worker* (merge description %) identity limits f))))

(defn pool-event!
  "Wait for a worker pool event until the deadline and throw any reported failure."
  [^LinkedBlockingQueue events until]
  (let [{:keys [failure]
         :as event} (.poll events (remaining-ms until) TimeUnit/MILLISECONDS)]
    (when-not event (throw (error/setup-error "Baseline worker pool wait timed out.")))
    (when failure (throw failure))
    event))

(defn stop-pool!
  "Mark the worker pool as stopping and call every registered stop function."
  [control]
  (locking control
    (swap! control assoc :stopping? true)
    (doseq [stop! (:stops @control)]
      (try (stop!) (catch Exception _ nil)))))

(defn register-pool-stop!
  "Register a worker stop function, or call it if the pool is already stopping."
  [control stop!]
  (locking control
    (if (:stopping? @control) (stop!)
        (swap! control update :stops conj stop!))))

(defn worker-times
  "Combine one worker slot's reported times with its elapsed and startup times."
  [identity result elapsed start-ms]
  (let [stages (:baseline-stages result)
        reported (some #(when (= (:worker identity) (:worker %)) %) (:baseline-worker-times result))
        work-ms (->> result :baseline-job-times (filter #(= (:worker identity) (:worker %))) (map :work-ms) (reduce + 0))
        stop-ms (+ (:stop-ms reported 0) (:worker-shutdown-ms stages 0))
        load-ms (:load-ms reported 0)]
    (merge identity reported {:start-ms start-ms
                              :load-ms load-ms
                              :work-ms work-ms
                              :stop-ms stop-ms
                              :duration-ms elapsed
                              :idle-ms (max 0 (- elapsed start-ms load-ms work-ms stop-ms))
                              :worker-connect-ms (:worker-connect-ms stages 0)
                              :worker-auth-ms (:worker-auth-ms stages 0)
                              :main-transport-times (:baseline-transport-times result)})))

(defn- reset-logs! [limits]
  (let [folder (io/file (or (:cache-dir limits) cache/default-dir) "workers")]
    (doseq [file (.listFiles folder) :when (str/ends-with? (.getName ^java.io.File file) ".log")]
      (io/delete-file file))))

(defn- with-workers*
  "Start worker scopes together and close every scope before returning a complete result.

  Reserve cores before calling. Give each slot only its own reservation, including an empty vector.
  Keep overlapping process times apart from main's elapsed phases."
  [description identities limits f stages]
  (let [events (LinkedBlockingQueue.) release (promise) control (atom {:stops []}) threads (atom [])
        result (atom nil) connected? (atom false) cleanup-until (atom nil) pool-failure (atom nil)
        contexts (atom {}) ready-slots (atom #{}) failures (atom [])
        begin-cleanup! #(or @cleanup-until (reset! cleanup-until (deadline (+ (:dump-wait-ms limits) (:stop-wait-ms limits)))))
        until (deadline (:load-wait-ms limits))
        launch! (fn [identity path]
                  (let [thread (Thread.
                                ^Runnable
                                (bound-fn []
                                  (let [started (nano-time) ready (atom nil)]
                                    (try
                                      (let [answer (with-worker (assoc description :core-paths (if path [path] [])
                                                                       :register-context! #(swap! contexts assoc (:worker identity) %)
                                                                       :register-stop! (fn [stop!]
                                                                                         (register-pool-stop! control
                                                                                                              #(when-not (= (:diagnosing-worker @control) (:worker identity)) (stop!))))) identity limits
                                                     (fn [connection _]
                                                       (swap! ready-slots conj (:worker identity))
                                                       (reset! ready (nano-time))
                                                       (.put events {:connection connection})
                                                       (let [{:keys [failure value]} @release]
                                                         (when failure (throw failure))
                                                         value)))]
                                        (.put events {:times (worker-times identity answer
                                                                           (long (/ (- (nano-time) started) 1e6))
                                                                           (long (/ (- @ready started) 1e6)))}))
                                      (catch Throwable e (swap! failures conj e) (.put events {:failure e})))))
                                (str "mutacio-worker-scope-" (:worker identity)))]
                    (swap! threads conj thread)
                    (.start thread)))]
    (reset-logs! limits)
    (try
      (run/time-stage! stages :worker-start-ms
                       #(do
                          (doseq [[i identity] (map-indexed vector identities)]
                            (launch! identity (get (:core-paths description) i)))
                          (let [workers (mapv (fn [_] (:connection (pool-event! events until))) identities)
                                workers (vec (sort-by (comp :worker :identity) workers))]
                            (reset! connected? true)
                            (reset! result {:workers workers}))))
      (let [value (f (:workers @result))]
        (reset! result value)
        (begin-cleanup!)
        (deliver release {:value value})
        (let [times (run/time-stage! stages :worker-shutdown-ms
                                     #(let [until (begin-cleanup!)]
                                        (mapv (fn [_] (:times (pool-event! events until))) identities)))]
          (assoc value :baseline-worker-times (vec (sort-by :worker times)))))
      (catch Throwable e
        (begin-cleanup!)
        (deliver release {:failure e})
        (let [missing (->> @contexts keys (remove @ready-slots) sort first)
              slot (or (get-in (ex-data e) [:baseline-worker-failure :worker]) missing)
              context (when-let [context (get @contexts slot)] (context))
              failure (if context (worker-failure context e) e)]
          (when-not @connected?
            (swap! control assoc :diagnosing-worker slot)
            (when-let [abort! (:abort-start! context)] (abort!))
            (stop-pool! control))
          (reset! pool-failure failure)
          (throw failure)))
      (finally
        (deliver release {:failure (error/setup-error "Baseline worker pool stopped.")})
        (run/time-stage! stages :worker-shutdown-ms
                         #(let [until (begin-cleanup!)]
                            (doseq [^Thread thread @threads]
                              (let [left (remaining-ms until)] (when (pos? left) (.join thread left))))
                            (when-let [failure @pool-failure]
                              (let [slot (get-in (ex-data failure) [:baseline-worker-failure :worker])
                                    context (when-let [context (get @contexts slot)] (context))
                                    failure (if context (refresh-failure context failure) failure)
                                    times (->> @failures (mapcat (fn [failure] (:baseline-worker-times (ex-data failure)))) (sort-by :worker) vec)]
                                (reset! pool-failure (ex-info (ex-message failure) (cond-> (ex-data failure) (seq times) (assoc :baseline-worker-times times)) failure))))
                            (when (some (fn [thread] (.isAlive ^Thread thread)) @threads)
                              (swap! control dissoc :diagnosing-worker)
                              (stop-pool! control)
                              (let [cleanup (error/setup-error "A baseline worker scope did not end.")]
                                (if-let [primary @pool-failure]
                                  (do (.addSuppressed ^Throwable primary cleanup)
                                      (throw (ex-info (str (ex-message primary) "\n" (ex-message cleanup)) (ex-data primary) primary)))
                                  (throw cleanup))))
                            (when-let [failure @pool-failure] (throw failure))))))))

(defn with-workers
  "Keep pool wall phases separate from each worker's overlapping work."
  [description identities limits f]
  (let [stages (atom {})
        value (run/with-failure-times stages #(with-workers* description identities limits f stages))]
    (-> value
        (assoc :baseline-resource-locks (:resource-locks description))
        (update :baseline-stages #(merge-with + % (into {} (map (fn [[k v]] [k (long v)])) @stages))))))

(defn worker-main
  "Read the private bootstrap, join folder liveness and serve until stop or parent loss."
  [read-input! properties parent-lost!]
  (let [wait-ms (Long/parseLong (get properties :wait-ms "300000"))
        input (FutureTask. ^java.util.concurrent.Callable #(transport/decode (or (read-input!) "")))
        _ (transport/daemon "mutacio-worker-bootstrap" #(.run input))
        {:keys [port identity credentials command-wait-ms core-paths]} (try (.get input wait-ms TimeUnit/MILLISECONDS) (catch TimeoutException _ (throw (error/setup-error "Missing worker bootstrap.")))
                                                                            (finally (.cancel input true)))]
    (lock/with-folder (lock/project-folder) (some-> (:folder-lock properties) edn/read-string) true
      (fn [{:keys [ms]}]
        (lock/with-resources {:inherited (or core-paths [])
                              :machine-wait-ms wait-ms
                              :until-exit? true}
          (fn [{:keys [resource-locks]}]
            (let [until (deadline wait-ms)]
              (with-open [socket (worker-socket)]
                (.connect socket (InetSocketAddress. "127.0.0.1" (int port)) (int (max 1 (remaining-ms until))))
                (with-open [connection (transport/socket-transport socket parent-lost!)]
                  (transport/send! connection (assoc credentials :type :hello))
                  (let [reply (credentials! credentials (transport/receive! connection (remaining-ms until)))]
                    (when-not (= :authenticated (:type reply)) (throw (error/setup-error "Missing authentication acknowledgment."))))
                  (worker/log! (:worker identity) "authenticated")
                  (worker/loop! identity (assoc (->AuthenticatedTransport connection credentials true ms) :resource-waits (select-keys resource-locks [:core-wait-ms :machine-wait-ms])) command-wait-ms))))))))))

(defn worker-entry!
  "Exit through `exit!` after serving, including after an uncaught worker failure."
  [serve! exit!]
  (try (serve!) (exit! 0)
       (catch Throwable e
         (binding [*out* *err*] (println (ex-message e)))
         (exit! 2))))

(defn logged-entry!
  "Flush lifecycle lines to the original error stream even while tests capture output."
  [^java.io.PrintWriter output slot serve! exit!]
  (binding [worker/*log-line!* (fn [line] (.println output ^String line) (.flush output))]
    (worker/log! slot (str "JVM started pid " (.pid (java.lang.ProcessHandle/current)) " Java " (System/getProperty "java.version")))
    (worker-entry! serve! #(do (worker/log! slot (str "exiting " %)) (exit! %)))))

(defn -main
  "Run the hidden worker entry and exit even if test code leaves threads behind."
  {:mutate/skip "it halts the worker JVM; worker-main and real-process tests cover the lifecycle"}
  [& _]
  (logged-entry! (java.io.PrintWriter. System/err) (System/getProperty "mutacio.worker")
                 #(worker-main read-line
                               {:wait-ms (System/getProperty "mutacio.worker-wait-ms" "300000")
                                :folder-lock (System/getProperty "mutacio.folder-lock")}
                               (fn [] (.halt (Runtime/getRuntime) 2))) #(System/exit %)))
