(ns mutacio.socket-worker
  "Own one authenticated baseline worker process and its private socket."
  (:require [clojure.edn :as edn] [clojure.java.io :as io] [clojure.string :as str] [mutacio.cache :as cache] [mutacio.error :as error] [mutacio.lock :as lock] [mutacio.run :as run] [mutacio.transport :as transport] [mutacio.worker :as worker])
  (:import (java.io Closeable IOException)
           (java.net InetAddress InetSocketAddress ServerSocket Socket)
           (java.util UUID)
           (java.util.concurrent FutureTask TimeUnit TimeoutException))
  (:gen-class))

(defn remaining-ms
  "Return the whole milliseconds remaining on a monotonic deadline."
  [until]
  (max 0 (long (/ (- until (System/nanoTime)) 1e6))))

(defn deadline [wait-ms] (+ (System/nanoTime) (* 1000000 (long wait-ms))))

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

(defn authenticate!
  "Accept only the hello for this run and token before allowing baseline messages."
  [connection credentials wait-ms]
  (let [hello (credentials! credentials (transport/receive! connection wait-ms))]
    (when-not (= :hello (:type hello)) (throw (error/setup-error "Missing baseline worker hello.")))
    (transport/send! connection (assoc credentials :type :authenticated))
    (->AuthenticatedTransport connection credentials false nil)))

(defn- drain-output! [^Process process file tail open?]
  (try
    (with-open [input (io/reader (.getInputStream process) :encoding "UTF-8") output (io/writer file :encoding "UTF-8" :append true)]
      (let [buffer (char-array 2048)]
        (loop []
          (when @open?
            (if (.ready ^java.io.BufferedReader input)
              (let [n (.read input buffer)]
                (when (pos? n)
                  (.write output buffer 0 n) (.flush output)
                  (swap! tail (fn [previous] (let [text (str previous (String. buffer 0 n))] (subs text (max 0 (- (count text) 8192))))))
                  (recur)))
              (when (.isAlive process) (Thread/sleep 10) (recur)))))))
    (catch IOException _ nil)))

(defn end-process!
  "End only the owned process, with one bounded wait after forced termination."
  [^Process process wait-ms]
  (when (.isAlive process) (.destroyForcibly process))
  (when-not (.waitFor process (long wait-ms) TimeUnit/MILLISECONDS) (throw (error/setup-error "The baseline worker did not exit after forced termination."))))

(defn start-process!
  "Start the worker with the prepared command and environment."
  [^ProcessBuilder builder]
  (.start builder))

(defn- dump-threads! [java ^Process worker log wait-ms]
  (when (.isAlive worker)
    (try
      (let [command [(str (io/file (.getParentFile (io/file java)) "jcmd")) (str (.pid worker)) "Thread.print"]
            until (deadline wait-ms)
            process (-> (ProcessBuilder. ^java.util.List command) (.redirectErrorStream true) (.redirectOutput (java.lang.ProcessBuilder$Redirect/appendTo log)) .start)]
        (try (.waitFor process (remaining-ms until) TimeUnit/MILLISECONDS)
             (finally
               (when (.isAlive process) (.destroyForcibly process))
               (.waitFor process (remaining-ms until) TimeUnit/MILLISECONDS))))
      (catch IOException _ (spit log "\nCould not collect the worker thread dump.\n" :append true)))))

(defn with-worker
  "Start one worker from the parent's JVM description and call `f` with its transport.

  Keep startup and loading within `load-wait-ms` from launch. Always clean up this Process,
  including when authentication, loading, a job or shutdown fails."
  [{:keys [java jvm-options classpath dir folder-lock]} identity {:keys [cache-dir load-wait-ms stop-wait-ms command-wait-ms dump-wait-ms]
                                                                  :or {load-wait-ms 300000
                                                                       stop-wait-ms 10000
                                                                       command-wait-ms 700000
                                                                       dump-wait-ms 10000}} f]
  (when-not folder-lock (throw (error/setup-error "A socket worker requires the run's folder lock identity.")))
  (let [stages (atom {}) socket (atom nil) process (atom nil) connection (atom nil) tail (atom "") output-open? (atom true) copying (atom nil)
        credentials (assoc (select-keys identity [:run-id :worker :generation]) :token (str (UUID/randomUUID)))
        log (io/file (or cache-dir cache/default-dir) "workers" (str (:worker identity) ".log"))
        hook (Thread. ^Runnable #(when-let [p @process] (.destroyForcibly ^Process p)))
        result (atom nil) exit-failure (atom nil) until (deadline load-wait-ms)]
    (io/make-parents log)
    (spit log "")
    (.addShutdownHook (Runtime/getRuntime) hook)
    (try
      (with-open [server (ServerSocket. 0 1 (InetAddress/getByName "127.0.0.1"))]
        (let [command (vec (concat [java] jvm-options ["-Dstdout.encoding=UTF-8" "-Dstderr.encoding=UTF-8" "-XX:+ExitOnOutOfMemoryError" (str "-Dmutacio.worker=" (:worker identity)) (str "-Dmutacio.folder-lock=" (transport/encode folder-lock)) (str "-Dmutacio.worker-wait-ms=" load-wait-ms)] ["-cp" classpath "clojure.main" "-m" "mutacio.socket-worker"]))
              builder (doto (ProcessBuilder. ^java.util.List command) (.directory (io/file dir)) (.redirectErrorStream true))]
          (run! #(.remove (.environment builder) %) ["JAVA_TOOL_OPTIONS" "JDK_JAVA_OPTIONS" "_JAVA_OPTIONS"])
          (.put (.environment builder) "MUTACIO_WORKER" (str (:worker identity)))
          (run/time-stage! stages :worker-start-ms #(reset! process (start-process! builder)))
          (transport/daemon "mutacio-worker-exit"
                            #(do (.waitFor ^Process @process)
                                 (when-not @socket (.close server))))
          (reset! copying (transport/daemon "mutacio-worker-output" #(drain-output! @process log tail output-open?)))
          (run/time-stage! stages :worker-connect-ms
                           #(do
                              (with-open [stdin (io/writer (.getOutputStream ^Process @process) :encoding "UTF-8")]
                                (.write stdin (str (transport/encode {:port (.getLocalPort server)
                                                                      :identity identity
                                                                      :credentials credentials
                                                                      :command-wait-ms command-wait-ms}) "\n")) (.flush stdin))
                              (.setSoTimeout server (int (max 1 (remaining-ms until))))
                              (reset! socket (.accept server))
                              (reset! connection (transport/socket-transport @socket (fn []) stop-wait-ms))))
          (let [authenticated (run/time-stage! stages :worker-auth-ms #(authenticate! @connection credentials (remaining-ms until)))]
            (reset! result (f {:identity identity
                               :connection authenticated
                               :process @process
                               :load-deadline-ns until} (remaining-ms until))))))
      (catch Exception e
        (when-let [line (::transport/line (ex-data e))] (spit log (str "\nMalformed worker protocol: " line "\n") :append true))
        (when-let [p @process] (run/time-stage! stages :worker-dump-ms #(dump-threads! java p log dump-wait-ms)))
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
                                  (when-let [p @process] (end-process! p stop-wait-ms))
                                  (when-let [t @copying] (.join ^Thread t (long stop-wait-ms)))
                                  (reset! output-open? false)))))
          (finally
            (when-let [s @socket] (.close ^Socket s))
            (try (.removeShutdownHook (Runtime/getRuntime) hook) (catch IllegalStateException _ nil))))))
    (when-let [failure @exit-failure] (throw (error/setup-error (str failure "\nWorker log: " log (when-not (str/blank? @tail) (str "\n" @tail))))))
    (-> @result
        (update :baseline-stages #(into {} (map (fn [[k v]] [k (long v)])) (merge-with + % @stages)))
        (assoc :baseline-transport-times (transport/socket-times @connection)))))

(defn worker-main
  "Read the private bootstrap, join folder liveness and serve until stop or parent loss."
  []
  (let [wait-ms (Long/parseLong (System/getProperty "mutacio.worker-wait-ms" "300000"))
        input (FutureTask. ^java.util.concurrent.Callable #(transport/decode (or (read-line) "")))
        _ (transport/daemon "mutacio-worker-bootstrap" #(.run input))
        {:keys [port identity credentials command-wait-ms]} (try (.get input wait-ms TimeUnit/MILLISECONDS) (catch TimeoutException _ (throw (error/setup-error "Missing worker bootstrap."))))
        until (deadline wait-ms)]
    (lock/with-folder (lock/project-folder) (some-> (System/getProperty "mutacio.folder-lock") edn/read-string) true
      (fn [{:keys [ms]}]
        (with-open [socket (Socket.)]
          (.connect socket (InetSocketAddress. "127.0.0.1" (int port)) (int (max 1 (remaining-ms until))))
          (with-open [connection (transport/socket-transport socket #(.halt (Runtime/getRuntime) 2))]
            (transport/send! connection (assoc credentials :type :hello))
            (let [reply (credentials! credentials (transport/receive! connection (remaining-ms until)))]
              (when-not (= :authenticated (:type reply)) (throw (error/setup-error "Missing authentication acknowledgment."))))
            (worker/loop! identity (->AuthenticatedTransport connection credentials true ms) command-wait-ms)))))))

(defn -main
  "Run the hidden worker entry and exit even if test code leaves threads behind."
  {:mutate/skip "it halts the worker JVM; worker-main and real-process tests cover the lifecycle"}
  [& _]
  (try (worker-main) (System/exit 0)
       (catch Throwable e (binding [*out* *err*] (println (ex-message e))) (System/exit 2))))
