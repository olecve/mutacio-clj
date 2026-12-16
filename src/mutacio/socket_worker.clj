(ns mutacio.socket-worker
  "Own one authenticated baseline worker process and its private socket."
  (:require [clojure.edn :as edn] [clojure.java.io :as io] [clojure.string :as str] [mutacio.cache :as cache] [mutacio.error :as error] [mutacio.lock :as lock] [mutacio.run :as run] [mutacio.transport :as transport] [mutacio.worker :as worker])
  (:import (java.io ByteArrayOutputStream Closeable IOException)
           (java.net InetAddress InetSocketAddress ServerSocket Socket)
           (java.util UUID)
           (java.util.concurrent FutureTask TimeUnit TimeoutException))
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
  (send! [_ message]
    (transport/send! connection (merge message (select-keys credentials [:run-id :token]) (when (and worker? (= :stopped (:type message))) {:transport-times (transport/socket-times connection)
                                                                                                                                            :lock-ms lock-ms}))))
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

(defn- accept-worker! [^ServerSocket server credentials until stop-wait-ms stages socket connection]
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
               (catch Exception _ (.close ^Closeable @connection) nil))]
      authenticated
      (recur))))

(defn- drain-output! [^Process process file tail open?]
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

(defn- stop-output! [^Thread copying open? wait-ms]
  (try
    ;; Let bytes already in the pipe reach the log before stopping the copier.
    (when (pos? wait-ms) (.join copying (long wait-ms)))
    (finally
      (reset! open? false)
      (.interrupt copying)
      (.join copying
             ; mutate: skip 1000: one more millisecond does not change the final copier cleanup allowance
             1000))))

(defn end-process!
  "End only the owned process, with one bounded wait after forced termination."
  [^Process process wait-ms]
  (when (.isAlive process) (.destroyForcibly process))
  (when-not (.waitFor process (long wait-ms) TimeUnit/MILLISECONDS) (throw (error/setup-error "The baseline worker did not exit after forced termination."))))

(defn start-process!
  "Start the worker with the prepared command and environment."
  [^ProcessBuilder builder]
  (.start builder))

(defn- dump-threads!
  "Append a thread dump of `worker` to `log`, within `wait-ms`.

  jcmd attaches to the worker, and the JVM writes `.attach_pid<pid>` in the worker's folder for that. An attach cut short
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

(defn- server-socket [] (ServerSocket.))
(defn- worker-socket [] (Socket.))
(defn- add-shutdown-hook! [hook] (.addShutdownHook (Runtime/getRuntime) hook))
(defn- remove-shutdown-hook! [hook] (.removeShutdownHook (Runtime/getRuntime) hook))

(defn with-worker
  "Start one worker from the parent's JVM description and call `f` with its transport.

  Keep startup and loading within `load-wait-ms` from launch. Always clean up this Process,
  including when authentication, loading, a job or shutdown fails."
  [{:keys [java jvm-options classpath dir folder-lock]} identity {:keys [cache-dir load-wait-ms stop-wait-ms command-wait-ms dump-wait-ms]
                                                                  :or {load-wait-ms 300000 ; mutate: skip 300000: one more millisecond does not change the default startup allowance
                                                                       ; mutate: skip 10000: one more millisecond does not change the default shutdown allowance
                                                                       stop-wait-ms 10000
                                                                       ; mutate: skip 700000: one more millisecond does not change the default command allowance
                                                                       command-wait-ms 700000
                                                                       ; mutate: skip 10000: one more millisecond does not change the default dump allowance
                                                                       dump-wait-ms 10000}} f]
  (when-not folder-lock (throw (error/setup-error "A socket worker requires the run's folder lock identity.")))
  (let [stages (atom {}) socket (atom nil) process (atom nil) connection (atom nil) tail (atom "") output-open? (atom true) copying (atom nil)
        credentials (assoc (select-keys identity [:run-id :worker :generation]) :token (str (UUID/randomUUID)))
        log (io/file (or cache-dir cache/default-dir) "workers" (str (:worker identity) ".log"))
        hook (Thread. ^Runnable #(when-let [p @process] (.destroyForcibly ^Process p)))
        result (atom nil) exit-failure (atom nil) until (deadline load-wait-ms)]
    (io/make-parents log)
    (spit log "")
    (add-shutdown-hook! hook)
    (try
      (with-open [server (server-socket)]
        (.bind server (InetSocketAddress. (InetAddress/getByName "127.0.0.1") 0) 1)
        (let [command (vec (concat [java] jvm-options ["-Dstdout.encoding=UTF-8" "-Dstderr.encoding=UTF-8" "-XX:+ExitOnOutOfMemoryError" (str "-Dmutacio.worker=" (:worker identity)) (str "-Dmutacio.folder-lock=" (transport/encode folder-lock)) (str "-Dmutacio.worker-wait-ms=" load-wait-ms)] ["-cp" classpath "clojure.main" "-m" "mutacio.socket-worker"]))
              builder (doto (ProcessBuilder. ^java.util.List command) (.directory (io/file dir)) (.redirectErrorStream true))]
          (run! #(.remove (.environment builder) %) ["JAVA_TOOL_OPTIONS" "JDK_JAVA_OPTIONS" "_JAVA_OPTIONS"])
          (.put (.environment builder) "MUTACIO_WORKER" (str (:worker identity)))
          (run/time-stage! stages :worker-start-ms #(reset! process (start-process! builder)))
          (transport/daemon "mutacio-worker-exit"
                            #(do (.waitFor ^Process @process)
                                 (.close server)))
          (reset! copying (transport/daemon "mutacio-worker-output" #(drain-output! @process log tail output-open?)))
          (run/time-stage! stages :worker-connect-ms
                           #(do
                              (with-open [stdin (io/writer (.getOutputStream ^Process @process) :encoding "UTF-8")]
                                (.write stdin (str (transport/encode {:port (.getLocalPort server)
                                                                      :identity identity
                                                                      :credentials credentials
                                                                      :command-wait-ms command-wait-ms}) "\n")) (.flush stdin))))
          (let [authenticated (accept-worker! server credentials until stop-wait-ms stages socket connection)]
            (reset! result (f {:identity identity
                               :connection authenticated
                               :process @process
                               :load-deadline-ns until} (remaining-ms until))))))
      (catch Exception e
        (when-let [line (::transport/line (ex-data e))] (spit log (str "\nMalformed worker protocol: " line "\n") :append true))
        (when-let [p @process] (run/time-stage! stages :worker-dump-ms #(dump-threads! java p dir log dump-wait-ms)))
        (throw (error/setup-error (str (ex-message e) "\nWorker " (:worker identity) " log: " log (when (and @process (not (.isAlive ^Process @process))) (str " (exit " (.exitValue ^Process @process) ")")) (when-not (str/blank? @tail) (str "\n" @tail))))))
      (finally
        (try
          (run/time-stage! stages :worker-shutdown-ms
                           #(do
                              (try
                                (when (and @result @process)
                                  (if (.waitFor ^Process @process (long stop-wait-ms) TimeUnit/MILLISECONDS)
                                    (when-not (zero? (.exitValue ^Process @process)) (reset! exit-failure (str "The baseline worker exited with code " (.exitValue ^Process @process) ".")))
                                    (reset! exit-failure "The baseline worker did not exit during shutdown.")))
                                (when-let [c @connection] (.close ^Closeable c))
                                (finally
                                  (try
                                    (when-let [p @process] (end-process! p stop-wait-ms))
                                    (finally
                                      (when-let [t @copying] (stop-output! t output-open? stop-wait-ms))))))))
          (finally
            (when-let [s @socket] (.close ^Socket s))
            (try (remove-shutdown-hook! hook) (catch IllegalStateException _ nil))))))
    (when-let [failure @exit-failure] (throw (error/setup-error (str failure "\nWorker log: " log (when-not (str/blank? @tail) (str "\n" @tail))))))
    (-> @result
        (update :baseline-stages #(into {} (map (fn [[k v]] [k (long v)])) (merge-with + % @stages)))
        (assoc :baseline-transport-times (transport/socket-times @connection)))))

(defn worker-main
  "Read the private bootstrap, join folder liveness and serve until stop or parent loss."
  [read-input! properties parent-lost!]
  (let [wait-ms (Long/parseLong (get properties :wait-ms "300000"))
        input (FutureTask. ^java.util.concurrent.Callable #(transport/decode (or (read-input!) "")))
        _ (transport/daemon "mutacio-worker-bootstrap" #(.run input))
        {:keys [port identity credentials command-wait-ms]} (try (.get input wait-ms TimeUnit/MILLISECONDS) (catch TimeoutException _ (throw (error/setup-error "Missing worker bootstrap."))))
        until (deadline wait-ms)]
    (lock/with-folder (lock/project-folder) (some-> (:folder-lock properties) edn/read-string) true
      (fn [{:keys [ms]}]
        (with-open [socket (worker-socket)]
          (.connect socket (InetSocketAddress. "127.0.0.1" (int port)) (int (max 1 (remaining-ms until))))
          (with-open [connection (transport/socket-transport socket parent-lost!)]
            (transport/send! connection (assoc credentials :type :hello))
            (let [reply (credentials! credentials (transport/receive! connection (remaining-ms until)))]
              (when-not (= :authenticated (:type reply)) (throw (error/setup-error "Missing authentication acknowledgment."))))
            (worker/loop! identity (->AuthenticatedTransport connection credentials true ms) command-wait-ms)))))))

(defn -main
  "Run the hidden worker entry and exit even if test code leaves threads behind."
  {:mutate/skip "it halts the worker JVM; worker-main and real-process tests cover the lifecycle"}
  [& _]
  (try (worker-main read-line
                    {:wait-ms (System/getProperty "mutacio.worker-wait-ms" "300000")
                     :folder-lock (System/getProperty "mutacio.folder-lock")}
                    #(.halt (Runtime/getRuntime) 2)) (System/exit 0)
       (catch Throwable e (binding [*out* *err*] (println (ex-message e))) (System/exit 2))))
