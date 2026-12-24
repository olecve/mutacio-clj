(ns mutacio.socket-worker-io-test
  (:require [clojure.java.io :as io] [clojure.string :as str] [clojure.test :refer [deftest is]] [mutacio.fixtures :as fixtures] [mutacio.lock :as lock] [mutacio.socket-worker :as socket-worker] [mutacio.transport :as transport] [mutacio.worker :as worker])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream Closeable IOException PipedInputStream PipedOutputStream)
           (java.net ServerSocket Socket InetSocketAddress)
           (java.util.concurrent CountDownLatch TimeUnit)))

(deftest incomplete-utf8-does-not-keep-the-output-copier-or-log-open
  (with-open [input (PipedInputStream.) peer (PipedOutputStream. input)]
    (let [alive? (atom true) open? (atom true) closed? (promise) tail (atom "")
          output (proxy [ByteArrayOutputStream] [] (close [] (deliver closed? true)))
          process (proxy [Process] [] (getInputStream [] input) (isAlive [] @alive?))]
      (with-redefs [io/writer (fn [& _] (java.io.OutputStreamWriter. output "UTF-8"))
                    io/output-stream (fn [& _] output)]
        (.write peer 0xe2)
        (let [copying (transport/daemon "test-output" #(socket-worker/drain-output! process "unused" tail open?))]
          (try
            (let [until (socket-worker/deadline 1000)]
              (while (and (pos? (.available input)) (pos? (socket-worker/remaining-ms until))) (Thread/sleep 5)))
            (is (zero? (.available input)))
            (reset! alive? false)
            (reset! open? false)
            (.join copying 200)
            (is (not (.isAlive copying)))
            (is (true? (deref closed? 200 false)))
            (finally (.close peer) (.interrupt copying) (.join copying 1000))))))))

(deftest zero-output-stop-wait-does-not-mean-an-unbounded-join
  (let [open? (atom true) started (promise) finished (promise)
        copying (transport/daemon "test-output-stop" #(try (deliver started true) (Thread/sleep 2000) (catch InterruptedException _ nil) (finally (deliver finished true))))]
    (try
      (is (true? (deref started 1000 false)))
      (let [stopping (transport/daemon "test-stop" #(socket-worker/stop-output! copying open? 0))]
        (.join stopping 500)
        (is (not (.isAlive stopping)))
        (is (false? @open?))
        (is (true? (deref finished 100 false)))
        (is (not (.isAlive copying)))
        (when (.isAlive stopping) (.interrupt stopping) (.join stopping 1000)))
      (finally (.interrupt copying) (.join copying 1000)))))

(deftest raw-output-preserves-utf8-across-polls-and-bounds-the-tail
  (with-open [input (PipedInputStream. 65536) peer (PipedOutputStream. input)]
    (let [alive? (atom true) open? (atom true) closed? (promise) tail (atom "")
          output (proxy [ByteArrayOutputStream] [] (close [] (deliver closed? true)))
          process (proxy [Process] [] (getInputStream [] input) (isAlive [] @alive?))
          text (str (apply str (repeat 9000 "a")) "雪") bytes (.getBytes text "UTF-8")]
      (with-redefs [io/output-stream (fn [& _] output)]
        (let [copying (transport/daemon "test-output" #(socket-worker/drain-output! process "unused" tail open?))]
          (try
            (.write peer bytes 0 (dec (alength bytes)))
            (let [until (socket-worker/deadline 1000)]
              (while (and (pos? (.available input)) (pos? (socket-worker/remaining-ms until))) (Thread/sleep 5)))
            (.write peer bytes (dec (alength bytes)) 1)
            (let [until (socket-worker/deadline 1000)]
              (while (and (pos? (.available input)) (pos? (socket-worker/remaining-ms until))) (Thread/sleep 5)))
            (is (zero? (.available input)))
            (reset! alive? false)
            (.join copying 1000)
            (is (not (.isAlive copying)))
            (is (true? (deref closed? 100 false)))
            (is (= text (.toString output "UTF-8")))
            (is (= (subs text (- (count text) 8192)) @tail))
            (finally (reset! open? false) (.interrupt copying) (.join copying 1000))))))))

(deftest rejected-private-streams-allow-a-later-authenticated-worker
  (let [credentials {:run-id "run"
                     :token "secret"
                     :worker 1
                     :generation 1}
        make-peer (fn [text]
                    (let [pipe (java.nio.channels.Pipe/open)
                          input (java.nio.channels.Channels/newInputStream (.source pipe))
                          peer (java.nio.channels.Channels/newOutputStream (.sink pipe))
                          output (ByteArrayOutputStream.) closed? (promise)]
                      (.write peer (.getBytes text "UTF-8"))
                      {:peer peer
                       :output output
                       :closed? closed?
                       :socket (proxy [java.net.Socket] []
                                 (getInputStream [] input)
                                 (getOutputStream [] output)
                                 (close [] (deliver closed? true) (.close input) (.close output)))}))
        peers (mapv make-peer [(str (transport/encode (assoc credentials :type :hello :token "wrong")) "\n")
                               (apply str (repeat (inc transport/bootstrap-line-limit) "x"))
                               (str (transport/encode (assoc credentials :type :hello)) "\n")])
        pending (atom peers) socket (atom nil) connection (atom nil) stages (atom {})
        server (proxy [java.net.ServerSocket] []
                 (setSoTimeout [_])
                 (accept [] (let [peer (first @pending)] (swap! pending subvec 1) (:socket peer))))]
    (try
      (let [authenticated (socket-worker/accept-worker! server credentials (socket-worker/deadline 2000) 100 stages socket connection)]
        (is (instance? mutacio.socket_worker.AuthenticatedTransport authenticated))
        (is (empty? @pending))
        (doseq [peer (take 2 peers)]
          (is (true? (deref (:closed? peer) 100 false)))
          (is (zero? (.size ^ByteArrayOutputStream (:output peer)))))
        (is (= (str (transport/encode (assoc credentials :type :authenticated)) "\n")
               (.toString ^ByteArrayOutputStream (:output (last peers)) "UTF-8"))))
      (finally
        (when-let [c @connection] (.close ^java.io.Closeable c))
        (doseq [{:keys [peer socket]} peers] (.close ^java.io.OutputStream peer) (.close ^java.net.Socket socket))
        (.close server)))))

(deftest an-expired-startup-deadline-does-not-accept-another-connection
  (let [accepted? (atom false)
        server (proxy [java.net.ServerSocket] [] (accept [] (reset! accepted? true) nil))]
    (try
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"authentication timed out"
                            (socket-worker/accept-worker! server {} 0 100 (atom {}) (atom nil) (atom nil))))
      (is (false? @accepted?))
      (finally (.close server)))))

(deftest monotonic-deadlines-use-whole-milliseconds-and-clamp-expired-waits
  (with-redefs-fn {#'socket-worker/nano-time (constantly 2000000)}
    #(do
       (is (= 5000000 (socket-worker/deadline 3)))
       (is (= 2000000 (socket-worker/deadline 0)))
       (is (= 1 (socket-worker/remaining-ms 3999999)))
       (is (= 2 (socket-worker/remaining-ms 4000000)))
       (is (= 0 (socket-worker/remaining-ms 1999999)))
       (is (= 0 (socket-worker/remaining-ms 0))))))

(deftest authentication-must-return-a-transport-that-checks-replies
  (let [[parent child] (transport/queue-pair) credentials {:run-id "run"
                                                           :token "secret"
                                                           :worker 2
                                                           :generation 3}]
    (transport/send! child (assoc credentials :type :hello))
    (let [authenticated (socket-worker/authenticate! parent credentials 20)]
      (is (instance? mutacio.socket_worker.AuthenticatedTransport authenticated))
      (is (false? (:worker? authenticated)))
      (is (= (assoc credentials :type :authenticated) (transport/receive! child 20)))
      (is (nil? (transport/receive! authenticated 0)))
      (transport/send! child (assoc credentials :type :loaded :extra 1))
      (is (= (assoc credentials :type :loaded :extra 1) (transport/receive! authenticated 20))))
    (transport/send! child (assoc credentials :type :loaded))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Missing baseline worker hello" (socket-worker/authenticate! parent credentials 20)))))

(deftest accept-bounds-both-socket-and-authentication-waits
  (doseq [[remaining expected-result expected-waits connected?]
          [[0 {:failure "Baseline worker authentication timed out."} [] false]
           [1 {:value :authenticated} [[:accept 1] [:auth 1]] true]
           [17 {:value :authenticated} [[:accept 17] [:auth 17]] true]
           [2000 {:value :authenticated} [[:accept 2000] [:auth 1000]] true]]]
    (let [waits (atom []) socket (proxy [Socket] []) connection (atom nil) selected (atom nil)
          server (proxy [ServerSocket] []
                   (setSoTimeout [ms] (swap! waits conj [:accept ms]))
                   (accept [] socket))
          raw (reify Closeable (close [_]))]
      (try
        (with-redefs [socket-worker/remaining-ms (constantly remaining)
                      transport/socket-transport (fn [s lost! stop-ms check!]
                                                   (is (identical? socket s)) (is (= 23 stop-ms))
                                                   (is (nil? (lost!)))
                                                   (is (= {:type :hello} (check! {:type :hello}))) raw)
                      socket-worker/authenticate! (fn [c credentials ms]
                                                    (is (identical? raw c)) (is (= {} credentials))
                                                    (swap! waits conj [:auth ms]) :authenticated)]
          (is (= expected-result
                 (try {:value (socket-worker/accept-worker! server {} 123 23 (atom {}) selected connection)}
                      (catch clojure.lang.ExceptionInfo e {:failure (ex-message e)}))))
          (is (= connected? (identical? raw @connection)))
          (is (= connected? (identical? socket @selected))))
        (is (= expected-waits @waits))
        (finally (.close socket) (.close server))))))

(defn- fake-process [{:keys [output alive code timed-exit? clock]
                      :or {output ""
                           alive true
                           code 0}}]
  (let [alive? (atom alive) ended (CountDownLatch. (if alive 1 0)) waits (atom []) destroyed (atom 0)
        input (ByteArrayInputStream. (.getBytes output "UTF-8")) stdin (ByteArrayOutputStream.)
        finish! #(do (reset! alive? false) (.countDown ended))
        process (proxy [Process] []
                  (getInputStream [] input)
                  (getOutputStream [] stdin)
                  (isAlive [] @alive?)
                  (exitValue [] (if @alive? (throw (IllegalThreadStateException. "still running")) code))
                  (pid [] 12345)
                  (destroyForcibly [] (swap! destroyed inc) (finish!) this)
                  (waitFor
                    ([] (try (.await ended 2 TimeUnit/SECONDS) (catch InterruptedException _ nil)) code)
                    ([ms unit] (swap! waits conj [ms unit]) (when clock (swap! clock + (.toNanos ^TimeUnit unit ms))) (when timed-exit? (finish!)) (not @alive?))))]
    {:process process
     :alive? alive?
     :finish! finish!
     :stdin stdin
     :waits waits
     :destroyed destroyed}))

(defn with-fake-worker
  "Call `f` with a fake worker process and its tracked resources."
  [config f]
  (fixtures/with-temp-dir
    (fn [root]
      (let [{:keys [process finish! stdin]
             :as child} (fake-process config)
            socket-closed? (atom false) connection-closed? (atom false) server-closed? (atom false)
            hooks (atom []) threads (atom []) builders (atom []) waits (atom [])
            socket (proxy [Socket] [] (close [] (reset! socket-closed? true)))
            server (proxy [ServerSocket] []
                     (bind [address backlog]
                       (is (= "127.0.0.1" (.getHostAddress (.getAddress ^InetSocketAddress address))))
                       (is (zero? (.getPort ^InetSocketAddress address))) (is (= 1 backlog)))
                     (getLocalPort [] 4321)
                     (setSoTimeout [ms] (swap! waits conj ms))
                     (accept [] (if (:early-exit? config) (throw (IOException. "worker exited")) socket))
                     (close [] (reset! server-closed? true)))
            daemon transport/daemon
            identity {:run-id "run"
                      :worker 2
                      :generation 3
                      :input-fingerprint "hash"}
            description {:java "/jdk/bin/java"
                         :jvm-options ["-Xmx64m"]
                         :classpath "test-cp"
                         :dir (str root)
                         :folder-lock {:owner "mine"}
                         :resource-locks {}
                         :core-paths []}
            limits {:cache-dir (str root)
                    :load-wait-ms 2000
                    :stop-wait-ms 20
                    :command-wait-ms 30
                    :dump-wait-ms 10}
            dump-calls (atom [])
            invoke! (fn [callback]
                      (socket-worker/with-worker description identity limits callback))]
        (try
          (with-redefs-fn
            {#'socket-worker/server-socket (constantly server)
             #'socket-worker/add-shutdown-hook! #(swap! hooks conj [:add %])
             #'socket-worker/remove-shutdown-hook! #(swap! hooks conj [:remove %])
             #'socket-worker/start-process! (fn [builder] (swap! builders conj builder) process)
             #'socket-worker/dump-threads! (fn [& args] (swap! dump-calls conj args))
             #'transport/daemon (fn [name f] (let [thread (daemon name f)] (swap! threads conj thread) thread))
             #'transport/socket-times (constantly {:write-ms 4
                                                   :read-bytes 8})
             #'transport/socket-transport
             (fn [s lost! stop-ms check!]
               (is (identical? socket s)) (is (= 20 stop-ms)) (is (nil? (lost!)))
               (let [bootstrap (-> stdin (.toString "UTF-8") str transport/decode)
                     hello (assoc (:credentials bootstrap) :type :hello)]
                 (is (= hello (check! hello)))
                 (reify transport/Transport
                   (send! [_ message] (is (= (assoc (:credentials bootstrap) :type :authenticated) message)))
                   (receive! [_ ms] (is (<= 0 ms 2000)) hello)
                   Closeable (close [_] (reset! connection-closed? true)
                               (when (:close-error? config) (throw (IOException. "close failed")))))))}
            #(f (merge child {:invoke! invoke!
                              :root root
                              :identity identity
                              :limits limits
                              :description description
                              :hooks hooks
                              :threads threads
                              :builders builders
                              :dump-calls dump-calls
                              :socket-closed? socket-closed?
                              :connection-closed? connection-closed?
                              :server-closed? server-closed?})))
          (finally
            (finish!)
            (doseq [^Thread thread @threads] (.interrupt thread) (.join thread 500) (is (not (.isAlive thread))))))))))

(deftest successful-worker-keeps-bootstrap-command-times-and-cleans-every-resource
  (with-fake-worker {:timed-exit? true}
    (fn [{:keys [invoke! hooks builders dump-calls stdin description identity socket-closed? connection-closed? server-closed? alive? threads]}]
      (let [result (invoke! (fn [w remaining]
                              (is (= identity (:identity w)))
                              (is (instance? Process (:process w)))
                              (is (instance? mutacio.socket_worker.AuthenticatedTransport (:connection w)))
                              (is (<= 0 remaining 2000)) (is (pos-int? (:load-deadline-ns w)))
                              {:baseline-stages {:worker-start-ms 7
                                                 :custom-ms 2.9}
                               :answer 42}))
            builder ^ProcessBuilder (first @builders)
            command (vec (.command builder))
            bootstrap (transport/decode (.toString ^ByteArrayOutputStream stdin "UTF-8"))]
        (is (= 42 (:answer result)))
        (is (= 2 (get-in result [:baseline-stages :custom-ms])))
        (is (<= 7 (get-in result [:baseline-stages :worker-start-ms])))
        (doseq [stage [:worker-connect-ms :worker-auth-ms :worker-shutdown-ms]] (is (nat-int? (get-in result [:baseline-stages stage]))))
        (is (= {:write-ms 4
                :read-bytes 8}
               (:baseline-transport-times result)))
        (is (= ["/jdk/bin/java" "-Xmx64m" "-Dstdout.encoding=UTF-8" "-Dstderr.encoding=UTF-8" "-XX:+ExitOnOutOfMemoryError" (str "-Dmutacio.lock-dir=" (.getCanonicalPath (lock/lock-dir))) "-Dmutacio.worker=2"
                (str "-Dmutacio.folder-lock=" (transport/encode (:folder-lock description))) "-Dmutacio.worker-wait-ms=2000"
                "-cp" "test-cp" "clojure.main" "-m" "mutacio.socket-worker"] command))
        (is (= (io/file (:dir description)) (.directory builder)))
        (is (.redirectErrorStream builder))
        (is (= "2" (.get (.environment builder) "MUTACIO_WORKER")))
        (doseq [key ["JAVA_TOOL_OPTIONS" "JDK_JAVA_OPTIONS" "_JAVA_OPTIONS"]] (is (not (.containsKey (.environment builder) key))))
        (is (= 4321 (:port bootstrap))) (is (= identity (:identity bootstrap))) (is (= 30 (:command-wait-ms bootstrap)))
        (is (= (select-keys identity [:run-id :worker :generation]) (dissoc (:credentials bootstrap) :token)))
        (is (seq (get-in bootstrap [:credentials :token])))
        (is (empty? @dump-calls))
        (is @socket-closed?) (is @connection-closed?) (is @server-closed?) (is (false? @alive?))
        (is (= [:add :remove] (mapv first @hooks))) (is (identical? (second (first @hooks)) (second (second @hooks))))
        (is (not (.isAlive ^Thread (second @threads))))))))

(deftest worker-failures-preserve-protocol-line-exit-code-and-optional-output-tail
  (doseq [output ["" "worker diagnostic"]]
    (with-fake-worker {:output output
                       :alive false
                       :code 9}
      (fn [{:keys [invoke! root process dump-calls hooks socket-closed? connection-closed? threads]}]
        (let [message (try
                        (invoke! (fn [_ _]
                                   (.join ^Thread (second @threads) 500)
                                   (throw (ex-info "bad reply" {::transport/line "{broken"}))))
                        nil (catch clojure.lang.ExceptionInfo e (ex-message e)))]
          (is (str/includes? message "bad reply")) (is (str/includes? message "Exit code 9."))
          (is (str/includes? message (str "Worker log: " (io/file root "workers/2.log"))))
          (is (= (str output "\nMalformed worker protocol: {broken\n") (slurp (io/file root "workers/2.log"))))
          (is (= (not (empty? output)) (str/ends-with? message (str "\n" output))))
          (is (instance? Process process)) (is (empty? @dump-calls))
          (is @socket-closed?) (is @connection-closed?) (is (= [:add :remove] (mapv first @hooks))))))))

(deftest worker-refuses-missing-folder-ownership-before-any-start
  (fixtures/with-temp-dir
    (fn [root]
      (with-redefs-fn {#'socket-worker/server-socket (fn [] (throw (AssertionError. "opened a socket without ownership")))
                       #'socket-worker/start-process! (fn [& _] (throw (AssertionError. "started without ownership")))}
        #(is (thrown-with-msg? clojure.lang.ExceptionInfo #"folder lock identity"
                               (socket-worker/with-worker {} {} {:cache-dir (str root)} (fn [& _]))))))))

(deftest worker-early-exit-and-start-failure-remove-the-hook
  (with-fake-worker {:early-exit? true
                     :alive false
                     :code 7}
    (fn [{:keys [invoke! hooks dump-calls server-closed? socket-closed? connection-closed? waits]}]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"(?s)Worker 2.*Exit code 7.*worker exited" (invoke! (fn [& _] (throw (AssertionError. "dead worker accepted"))))))
      (is @server-closed?) (is (false? @socket-closed?)) (is (false? @connection-closed?))
      (is (= 1 (count @waits))) (is (<= 0 (ffirst @waits) 20))
      (is (empty? @dump-calls)) (is (= [:add :remove] (mapv first @hooks)))))
  (with-fake-worker {}
    (fn [{:keys [invoke! hooks dump-calls server-closed?]}]
      (with-redefs [socket-worker/start-process! (fn [_] (throw (IOException. "launch failed")))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"launch failed" (invoke! (fn [& _])))))
      (is @server-closed?) (is (empty? @dump-calls)) (is (= [:add :remove] (mapv first @hooks))))))

(deftest successful-reply-with-nonzero-or-hung-exit-is-still-a-failure
  (doseq [[config expected expected-cleanups]
          [[{:timed-exit? true
             :code 3} #"exited with code 3" 0]
           [{} #"did not exit during shutdown" 1]]]
    (with-fake-worker config
      (fn [{:keys [invoke! alive? hooks dump-calls socket-closed? connection-closed? destroyed]}]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo expected (invoke! (fn [& _] {:baseline-stages {}}))))
        (is (false? @alive?)) (is @socket-closed?) (is @connection-closed?)
        (is (= expected-cleanups @destroyed))
        (is (= expected-cleanups (count @dump-calls))) (is (= [:add :remove] (mapv first @hooks)))))))

(deftest shutdown-hook-ends-the-owned-process-and-cleanup-survives-process-errors
  (with-fake-worker {}
    (fn [{:keys [invoke! hooks destroyed]}]
      (invoke! (fn [& _] (.run ^Thread (second (first @hooks))) {:baseline-stages {}}))
      (is (= 1 @destroyed))))
  (with-fake-worker {:timed-exit? true}
    (fn [{:keys [invoke! hooks threads socket-closed? connection-closed?]}]
      (with-redefs [socket-worker/end-process! (fn [& _] (throw (ex-info "termination failed" {})))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"termination failed" (invoke! (fn [& _] {:baseline-stages {}})))))
      (is (not (.isAlive ^Thread (second @threads))))
      (is @socket-closed?) (is @connection-closed?) (is (= [:add :remove] (mapv first @hooks))))))

(deftest thread-dumps-bound-the-attach-process-and-remove-its-file
  (doseq [[timed-exit? expected-destroyed] [[true 0] [false 1]]]
    (fixtures/with-temp-dir
      (fn [root]
        (let [{worker :process} (fake-process {})
              {attach-process :process
               :keys [waits destroyed finish!]} (fake-process {:timed-exit? timed-exit?})
              log (io/file root "worker.log") attach-file (io/file root ".attach_pid12345") builder (atom nil)]
          (spit attach-file "stale")
          (try
            (with-redefs-fn {#'socket-worker/nano-time (constantly 1000000)
                             #'socket-worker/start-process! (fn [b] (reset! builder b) attach-process)}
              #(socket-worker/dump-threads! "/jdk/bin/java" worker root log 17))
            (is (= ["/jdk/bin/jcmd" "12345" "Thread.print"] (vec (.command ^ProcessBuilder @builder))))
            (is (.redirectErrorStream ^ProcessBuilder @builder))
            (is (= (java.lang.ProcessBuilder$Redirect/appendTo log) (.redirectOutput ^ProcessBuilder @builder)))
            (is (= [[17 TimeUnit/MILLISECONDS] [17 TimeUnit/MILLISECONDS]] @waits))
            (is (= expected-destroyed @destroyed))
            (is (not (.exists attach-file)))
            (finally (finish!)))))))
  (fixtures/with-temp-dir
    (fn [root]
      (let [{:keys [process]} (fake-process {}) log (io/file root "worker.log") attach (io/file root ".attach_pid12345")]
        (spit attach "stale")
        (spit log "before")
        (with-redefs [socket-worker/start-process! (fn [_] (throw (IOException. "no jcmd")))]
          (socket-worker/dump-threads! "/jdk/bin/java" process root log 20))
        (is (= "before\nCould not collect the worker thread dump.\n" (slurp log))) (is (not (.exists attach))))))
  (fixtures/with-temp-dir
    (fn [root]
      (let [{:keys [process]} (fake-process {:alive false}) log (io/file root "worker.log")]
        (with-redefs [socket-worker/start-process! (fn [_] (throw (AssertionError. "dumped a dead worker")))]
          (socket-worker/dump-threads! "/jdk/bin/java" process root log 20))
        (is (not (.exists log)))))))

(defn- copy-output! [process file tail open?]
  (let [failure (atom nil)
        copying (transport/daemon "test-bounded-copy" #(try (socket-worker/drain-output! process file tail open?)
                                                            (catch Throwable e (reset! failure e))))]
    (try
      (.join copying 500)
      (is (not (.isAlive copying)))
      (finally
        (reset! open? false)
        (.interrupt copying) (.join copying 500)
        (is (not (.isAlive copying)))))
    (when @failure (throw @failure))))

(deftest output-copier-closes-streams-without-reading-after-stop-or-empty-exit
  (doseq [[open alive] [[false true] [true false]]]
    (let [reads (atom 0) flushed (atom 0) closed (atom []) tail (atom "previous")
          input (proxy [ByteArrayInputStream] [(byte-array 0)]
                  (read ([_ _ _] (swap! reads inc) -1))
                  (close [] (swap! closed conj :input)))
          output (proxy [ByteArrayOutputStream] []
                   (flush [] (swap! flushed inc))
                   (close [] (swap! closed conj :output)))
          process (proxy [Process] [] (getInputStream [] input) (isAlive [] alive))]
      (with-redefs [io/output-stream (fn [& _] output)]
        (copy-output! process "unused" tail (atom open)))
      (is (= [:output :input] @closed)) (is (zero? @reads)) (is (zero? @flushed)) (is (= "previous" @tail)))))

(deftest output-copier-handles-short-reads-eof-and-io-errors
  (doseq [[n expected-flushed expected-tail]
          [[0 0 ""] [-1 0 ""] [:error 0 ""] [1 1 "x"]]]
    (let [flushed (atom 0) closed (atom []) tail (atom "") open? (atom true)
          input (proxy [ByteArrayInputStream] [(byte-array 1 (byte 120))]
                  (available [] 1)
                  (read [buffer offset _]
                    (reset! open? false)
                    (when (= n :error) (throw (IOException. "closed")))
                    (when (= n 1) (aset-byte buffer offset (byte 120)))
                    n)
                  (close [] (swap! closed conj :input)))
          output (proxy [ByteArrayOutputStream] []
                   (flush [] (swap! flushed inc)) (close [] (swap! closed conj :output)))
          process (proxy [Process] [] (getInputStream [] input))]
      (with-redefs [io/output-stream (fn [& _] output)]
        (copy-output! process "unused" tail open?))
      (is (= [:output :input] @closed))
      (is (= expected-flushed @flushed))
      (is (= expected-tail @tail)))))

(defn- run-private-worker [properties ack f]
  (let [identity {:run-id "run"
                  :worker 2
                  :generation 3
                  :input-fingerprint "hash"}
        credentials (assoc (select-keys identity [:run-id :worker :generation]) :token "secret")
        sent (atom []) closed (atom []) connects (atom []) lock-calls (atom []) lost (atom 0) waits (atom [])
        replies (atom [(merge credentials ack) (merge credentials (transport/message identity :stop {}))])
        socket (proxy [Socket] []
                 (connect [address ms] (swap! connects conj [(.getHostString ^InetSocketAddress address) (.getPort ^InetSocketAddress address) ms]))
                 (close [] (swap! closed conj :socket)))
        connection (reify transport/Transport
                     (send! [_ message] (swap! sent conj message))
                     (receive! [_ ms] (swap! waits conj ms) (is (<= 0 ms 300000)) (let [reply (first @replies)] (swap! replies #(vec (rest %))) reply))
                     Closeable (close [_] (swap! closed conj :connection)))
        boot {:port 4321
              :identity identity
              :credentials credentials
              :command-wait-ms 23}]
    (with-redefs-fn
      {#'socket-worker/nano-time (constantly 2000000)
       #'transport/daemon (fn [name f] (is (= "mutacio-worker-bootstrap" name)) (f))
       #'socket-worker/worker-socket (constantly socket)
       #'lock/with-resources (fn [options callback]
                               (is (= {:inherited []
                                       :machine-wait-ms (Long/parseLong (get properties :wait-ms "300000"))
                                       :until-exit? true}
                                      options))
                               (callback {:resource-locks {:core-wait-ms 5
                                                           :machine-wait-ms 4}}))
       #'lock/with-folder (fn [folder inherited shared? callback]
                            (swap! lock-calls conj [folder inherited shared?]) (callback {:ms 7}))
       #'transport/socket-transport (fn [s lost!]
                                      (is (identical? socket s)) (lost!) connection)
       #'transport/socket-times (constantly {:write-ms 4})}
      #(f (fn [] (socket-worker/worker-main (constantly (transport/encode boot)) properties (fn [] (swap! lost inc))))
          {:identity identity
           :credentials credentials
           :sent sent
           :closed closed
           :connects connects
           :lock-calls lock-calls
           :lost lost
           :waits waits}))))

(deftest worker-main-authenticates-joins-liveness-serves-and-closes-in-this-jvm
  (doseq [[properties expected-wait expected-lock]
          [[{} 300000 nil]
           [{:wait-ms "17"
             :folder-lock "{:owner \"inherited\"}"} 17 {:owner "inherited"}]]]
    (run-private-worker properties {:type :authenticated}
                        (fn [run! {:keys [sent credentials identity closed connects lock-calls lost waits]}]
                          (let [lines (atom [])]
                            (binding [worker/*log-line!* #(swap! lines conj %)] (run!))
                            (is (= 2 (count @lines)))
                            (is (str/starts-with? (first @lines) (str "[mutacio worker " (:worker identity) "] ")))
                            (is (str/ends-with? (first @lines) " authenticated"))
                            (is (str/ends-with? (last @lines) " stop received")))
                          (is (= [(assoc credentials :type :hello)
                                  (merge credentials (transport/message identity :stopped {:transport-times {:write-ms 4}
                                                                                           :lock-ms 7
                                                                                           :resource-waits {:core-wait-ms 5
                                                                                                            :machine-wait-ms 4}}))] @sent))
                          (is (= [:connection :socket] @closed))
                          (is (= [["127.0.0.1" 4321 expected-wait]] @connects))
                          (is (= [[(lock/project-folder) expected-lock true]] @lock-calls))
                          (is (= 1 @lost))
                          (is (= [expected-wait 23] @waits))))))

(deftest worker-main-refuses-wrong-acknowledgments-before-serving
  (doseq [[ack expected] [[{:type :loaded} #"Missing authentication acknowledgment"]
                          [{:type :authenticated
                            :token "wrong"} #"Invalid baseline worker authentication"]
                          [{:type :authenticated
                            :run-id "other"} #"Invalid baseline worker authentication"]]]
    (run-private-worker {:wait-ms "20"} ack
                        (fn [run! {:keys [sent credentials closed]}]
                          (is (thrown-with-msg? clojure.lang.ExceptionInfo expected (run!)))
                          (is (= [(assoc credentials :type :hello)] @sent))
                          (is (= [:connection :socket] @closed))))))

(deftest worker-bootstrap-has-a-short-bound-and-its-reader-is-cleaned-up
  (let [release (CountDownLatch. 1) threads (atom []) daemon transport/daemon]
    (try
      (with-redefs [transport/daemon (fn [name f] (let [thread (daemon name f)] (swap! threads conj thread) thread))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Missing worker bootstrap"
                              (socket-worker/worker-main #(.await release 500 TimeUnit/MILLISECONDS) {:wait-ms "10"} (fn []))))
        (doseq [^Thread t @threads] (.join t 100) (is (not (.isAlive t)))))
      (finally
        (.countDown release)
        (doseq [^Thread thread @threads] (.interrupt thread) (.join thread 500) (is (not (.isAlive thread))))))))

(deftest unbound-socket-factories-and-shutdown-hooks-use-their-real-resources
  (with-open [server (socket-worker/server-socket) socket (socket-worker/worker-socket)]
    (is (instance? ServerSocket server)) (is (not (.isBound ^ServerSocket server)))
    (is (instance? Socket socket)) (is (not (.isConnected ^Socket socket))))
  (let [hook (Thread. ^Runnable (fn [])) runtime (Runtime/getRuntime)]
    (try
      (socket-worker/add-shutdown-hook! hook)
      (is (.removeShutdownHook runtime hook))
      (.addShutdownHook runtime hook)
      (socket-worker/remove-shutdown-hook! hook)
      (is (false? (.removeShutdownHook runtime hook)))
      (finally (.removeShutdownHook runtime hook)))))

(deftest a-thread-dump-can-finish-without-an-attach-file
  (fixtures/with-temp-dir
    (fn [root]
      (let [{worker :process} (fake-process {}) {dump :process} (fake-process {:timed-exit? true})]
        (with-redefs [socket-worker/start-process! (constantly dump)]
          (is (true? (socket-worker/dump-threads! "/jdk/bin/java" worker root (io/file root "dump.log") 20))))))))

(deftest positive-output-stop-wait-allows-the-copier-to-finish-first
  (let [open? (atom true) release (CountDownLatch. 1) started (promise) interrupted? (atom false)
        copying (transport/daemon "test-copy-drain" #(try (deliver started true) (.await release 500 TimeUnit/MILLISECONDS)
                                                          (catch InterruptedException _ (reset! interrupted? true))))
        stopping (atom nil)]
    (try
      (is (true? (deref started 500 false)))
      (reset! stopping (transport/daemon "test-stop-drain" #(socket-worker/stop-output! copying open? 200)))
      (.join ^Thread @stopping 20)
      (is (.isAlive ^Thread @stopping)) (is @open?) (is (false? @interrupted?))
      (.countDown release)
      (.join ^Thread @stopping 500)
      (is (not (.isAlive ^Thread @stopping))) (is (false? @open?))
      (finally
        (.countDown release)
        (.interrupt copying) (.join copying 500)
        (when-let [^Thread thread @stopping] (.interrupt thread) (.join thread 500))))))

(deftest cleanup-continues-after-a-connection-close-error-or-jvm-shutdown
  (with-fake-worker {:close-error? true
                     :timed-exit? true}
    (fn [{:keys [invoke! alive? socket-closed? hooks threads]}]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"close failed" (invoke! (fn [& _] {:baseline-stages {}}))))
      (is (false? @alive?)) (is @socket-closed?) (is (not (.isAlive ^Thread (second @threads))))
      (is (= [:add :remove] (mapv first @hooks)))))
  (with-fake-worker {:timed-exit? true}
    (fn [{:keys [invoke! hooks]}]
      (with-redefs-fn {#'socket-worker/remove-shutdown-hook! (fn [hook] (swap! hooks conj [:remove hook]) (throw (IllegalStateException. "shutting down")))}
        #(is (= :ok (:answer (invoke! (fn [& _] {:baseline-stages {}
                                                 :answer :ok})))))))))

(deftest malformed-or-missing-bootstrap-cannot-connect-or-take-a-folder-lock
  (doseq [line [nil "{broken"]]
    (with-redefs [lock/with-folder (fn [& _] (throw (AssertionError. "invalid bootstrap took a lock")))]
      (is (thrown? java.util.concurrent.ExecutionException
                   (socket-worker/worker-main (constantly line) {:wait-ms "500"} (fn [])))))))

(deftest a-deadline-that-expires-after-accept-started-still-uses-a-bounded-socket-wait
  (let [remaining (atom [1 0 0]) waits (atom []) socket (Socket.)
        server (proxy [ServerSocket] [] (setSoTimeout [ms] (swap! waits conj ms)) (accept [] socket))
        raw (reify Closeable (close [_]))]
    (try
      (with-redefs [socket-worker/remaining-ms (fn [_] (let [ms (first @remaining)] (swap! remaining #(vec (rest %))) ms))
                    transport/socket-transport (fn [& _] raw)
                    socket-worker/authenticate! (fn [_ _ ms] (swap! waits conj ms) :ok)]
        (is (= :ok (socket-worker/accept-worker! server {} 123 20 (atom {}) (atom nil) (atom nil)))))
      (is (= [1 0] @waits))
      (finally (.close server) (.close socket)))))

(deftest an-expired-worker-connect-deadline-never-requests-an-unbounded-connect
  (run-private-worker {:wait-ms "500"} {:type :authenticated}
                      (fn [run! {:keys [connects waits]}]
                        (with-redefs [socket-worker/remaining-ms (constantly 0)] (run!))
                        (is (= [["127.0.0.1" 4321 1]] @connects))
                        (is (= [0 23] @waits)))))

(deftest output-appends-all-bytes-and-keeps-only-the-exact-text-tail
  (fixtures/with-temp-dir
    (fn [root]
      (let [log (io/file root "output.log") tail (atom "") text (str "snow 雪\n" (apply str (repeat 40000 "a")) "end")]
        (spit log "before\n")
        (doseq [chunk ["snow 雪\n" (subs text 7)]]
          (let [{:keys [process]} (fake-process {:alive false
                                                 :output chunk})]
            (copy-output! process log tail (atom true))
            (is (= (subs chunk (max 0 (- (count chunk) 8192))) @tail))))
        (is (= (str "before\n" text) (slurp log)))))))

(deftest exit-and-live-worker-failures-show-a-tail-only-when-there-is-output
  (doseq [output ["" "final output"]]
    (with-fake-worker {:alive false
                       :code 7
                       :output output}
      (fn [{:keys [invoke! root threads]}]
        (let [message (try (invoke! (fn [& _] (.join ^Thread (second @threads) 500) {:baseline-stages {}}))
                           nil (catch clojure.lang.ExceptionInfo e (ex-message e)))]
          (is (str/includes? message "Exit code 7."))
          (is (str/includes? message (str "Worker log: " (io/file root "workers/2.log"))))
          (is (= (boolean (seq output)) (str/includes? message "Last log lines:")))))))
  (with-fake-worker {}
    (fn [{:keys [invoke! root waits destroyed dump-calls]}]
      (let [message (try (invoke! (fn [& _] (throw (ex-info "job failed" {}))))
                         nil (catch clojure.lang.ExceptionInfo e (ex-message e)))]
        (is (str/includes? message "job failed"))
        (is (str/includes? message (str "Worker log: " (io/file root "workers/2.log"))))
        (is (= 1 (count @waits))) (is (<= 0 (ffirst @waits) 20))
        (is (= 1 @destroyed)) (is (= 1 (count @dump-calls)))))))

(deftest diagnostic-work-finishes-expires-or-fails-without-changing-the-worker-failure
  (let [release (CountDownLatch. 1) started (promise) threads (atom []) daemon transport/daemon]
    (try
      (with-redefs [transport/daemon (fn [name f] (let [t (daemon name f)] (swap! threads conj t) t))]
        (is (= :dump (socket-worker/bounded-task! 500 (constantly :dump))))
        (is (nil? (socket-worker/bounded-task! 500 #(throw (IOException. "attach failed")))))
        (is (nil? (socket-worker/bounded-task! 20 #(do (deliver started true) (.await release 1000 TimeUnit/MILLISECONDS)))))
        (is (true? (deref started 500 false)))
        (doseq [^Thread t @threads] (.join t 200) (is (not (.isAlive t)))))
      (finally
        (.countDown release)
        (doseq [^Thread t @threads] (.interrupt t) (.join t 500) (is (not (.isAlive t))))))))

(deftest bootstrap-writes-use-the-startup-bound-and-propagate-io-failures
  (let [release (CountDownLatch. 1) threads (atom []) daemon transport/daemon
        process (proxy [Process] []
                  (getOutputStream [] (proxy [ByteArrayOutputStream] []
                                        (write [_ _ _] (.await release 1000 TimeUnit/MILLISECONDS)))))]
    (try
      (with-redefs [transport/daemon (fn [name f] (let [t (daemon name f)] (swap! threads conj t) t))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"bootstrap write timed out"
                              (socket-worker/send-bootstrap! process {} 20)))
        (doseq [^Thread t @threads] (.join t 200) (is (not (.isAlive t))))
        (with-redefs [io/writer (fn [& _] (throw (IOException. "closed stdin")))]
          (is (thrown-with-msg? IOException #"closed stdin" (socket-worker/send-bootstrap! process {} 500)))))
      (finally
        (.countDown release)
        (doseq [^Thread t @threads] (.interrupt t) (.join t 500) (is (not (.isAlive t))))))))

(deftest worker-entry-has-testable-success-and-failure-exits
  (let [events (atom [])]
    (socket-worker/worker-entry! #(swap! events conj :served) #(swap! events conj %))
    (is (= [:served 0] @events)))
  (let [exits (atom []) output (java.io.StringWriter.)]
    (binding [*err* output]
      (socket-worker/worker-entry! #(throw (AssertionError. "worker failed")) #(swap! exits conj %)))
    (is (= [2] @exits)) (is (= "worker failed\n" (str output)))))

(deftest setup-failure-keeps-dump-shutdown-and-earlier-phase-times
  (with-fake-worker {}
    (fn [{:keys [invoke!]}]
      (let [error (try (invoke! (fn [& _] (throw (ex-info "job missing" {:baseline-stages {:jobs-ms 23}
                                                                         :baseline-failed-work-ms 23}))))
                       nil (catch clojure.lang.ExceptionInfo e e))]
        (is (true? (:mutacio.error/setup (ex-data error))))
        (is (= 23 (:baseline-failed-work-ms (ex-data error))))
        (is (= 23 (get-in (ex-data error) [:baseline-stages :jobs-ms])))
        (doseq [k [:worker-start-ms :worker-connect-ms :worker-auth-ms :worker-dump-ms :worker-shutdown-ms]]
          (is (nat-int? (get-in (ex-data error) [:baseline-stages k]))))))))

(deftest interrupted-output-stop-still-joins-with-its-remaining-budget
  (let [started (CountDownLatch. 1) release (CountDownLatch. 1) open? (atom true)
        caller (Thread/currentThread)
        copying (transport/daemon "test-interrupted-output"
                                  #(try
                                     (.countDown started)
                                     (.await release 5000 TimeUnit/MILLISECONDS)
                                     (catch InterruptedException _
                                       ;; A scheduler delay must not make a missing join pass.
                                       (let [until (+ (System/nanoTime) 1000000000)]
                                         (try
                                           (while (and (< (System/nanoTime) until)
                                                       (not-any? (fn [^StackTraceElement frame] (= "join" (.getMethodName frame)))
                                                                 (.getStackTrace caller))
                                                       (not (.await release 1 TimeUnit/MILLISECONDS))))
                                           (catch InterruptedException _ nil))))))]
    (try
      (is (.await started 500 TimeUnit/MILLISECONDS))
      (with-redefs-fn {#'socket-worker/nano-time (constantly 0)}
        #(do (.interrupt (Thread/currentThread))
             (is (thrown? InterruptedException (socket-worker/stop-output! copying open? 1000)))
             (is (false? @open?))
             (is (not (.isAlive copying)))))
      (finally
        (Thread/interrupted)
        (.countDown release) (.interrupt copying) (.join copying 500)
        (is (not (.isAlive copying)))))))

(deftest worker-resources-are-acquired-before-launch-or-use-an-existing-reservation
  (let [events (atom []) description {:folder-lock :folder}
        limits {:core-wait-ms 7
                :machine-wait-ms 8
                :load-wait-ms 9}]
    (with-redefs-fn {#'lock/with-resources (fn [options f] (swap! events conj [:locks options]) (f {:core-paths ["core"]
                                                                                                    :resource-locks {:core-count 1}}))
                     #'socket-worker/with-worker* (fn [jvm identity received f]
                                                    (swap! events conj [:launch jvm identity received]) (f))}
      #(do
         (is (= :done (socket-worker/with-worker description :identity limits (constantly :done))))
         (is (= [[:locks {:core-wait-ms 7
                          :machine-wait-ms 8}]
                 [:launch (assoc description :core-paths ["core"] :resource-locks {:core-count 1}) :identity limits]] @events))
         (reset! events [])
         (is (= :reuse (socket-worker/with-worker (assoc description :resource-locks {}) :identity limits (constantly :reuse))))
         (is (= [[:launch (assoc description :resource-locks {}) :identity limits]] @events))))))

(deftest shutdown-uses-one-budget-for-graceful-and-forced-exit
  (let [clock (atom 0)]
    (with-fake-worker {:clock clock}
      (fn [{:keys [invoke! waits]}]
        (with-redefs-fn {#'socket-worker/nano-time #(deref clock)}
          #(is (thrown-with-msg? clojure.lang.ExceptionInfo #"during shutdown" (invoke! (fn [& _] {:baseline-stages {}})))))
        (is (= [[10 TimeUnit/MILLISECONDS] [10 TimeUnit/MILLISECONDS]] @waits))
        (is (= 20000000 @clock))))))

(deftest socket-close-marks-intent-before-closing-and-never-joins-with-zero
  (doseq [wait-ms [0 100]]
    (let [closed? (atom false) observed (atom nil) release (CountDownLatch. 1)
          thread (transport/daemon "test-close-reader" #(try (.await release 500 TimeUnit/MILLISECONDS) (catch InterruptedException _ nil)))
          socket (proxy [Socket] [] (close [] (reset! observed @closed?) (when (pos? wait-ms) (.countDown release))))
          connection (transport/->SocketTransport socket nil nil nil closed? (atom thread) nil nil)]
      (try
        (transport/close-within! connection wait-ms)
        (is (true? @observed))
        (is (= (zero? wait-ms) (.isAlive thread)))
        (finally
          (.countDown release) (.interrupt thread) (.join thread 500)
          (is (not (.isAlive thread))) (.close socket))))))

(deftest cleanup-errors-preserve-the-primary-worker-failure-and-its-phase-data
  (with-fake-worker {}
    (fn [{:keys [invoke!]}]
      (with-redefs [socket-worker/end-process! (fn [& _] (throw (ex-info "shutdown failed" {})))]
        (let [error (try (invoke! (fn [& _] (throw (ex-info "job lost" {:baseline-failed-work-ms 7})))) nil
                         (catch clojure.lang.ExceptionInfo e e))]
          (is (str/includes? (ex-message error) "job lost"))
          (is (= 7 (:baseline-failed-work-ms (ex-data error))))
          (is (= ["shutdown failed"] (mapv ex-message (.getSuppressed ^Throwable (ex-cause error))))))))))

(deftest process-exit-closes-the-listener-and-connected-socket-before-scope-cleanup
  (with-fake-worker {}
    (fn [{:keys [invoke! finish! threads socket-closed? server-closed? connection-closed?]}]
      (invoke! (fn [& _]
                 (is (false? @socket-closed?)) (is (false? @server-closed?))
                 (finish!)
                 (.join ^Thread (first @threads) 500)
                 (is (not (.isAlive ^Thread (first @threads))))
                 (is @socket-closed?) (is @server-closed?)
                 (is (false? @connection-closed?))
                 {:baseline-stages {}})))))

(deftest rejected-authentication-closes-within-both-remaining-load-and-stop-bounds
  (doseq [[remaining stop-wait expected] [[30 20 20] [10 20 10]]]
    (let [calls (atom 0) waits (atom []) socket (Socket.) raw (reify Closeable (close [_]))
          server (proxy [ServerSocket] [] (setSoTimeout [_]) (accept [] socket))]
      (try
        (with-redefs [socket-worker/remaining-ms (constantly remaining)
                      transport/socket-transport (fn [& _] raw)
                      transport/close-within! (fn [connection ms] (is (identical? raw connection)) (swap! waits conj ms))
                      socket-worker/authenticate! (fn [& _] (if (= 1 (swap! calls inc)) (throw (ex-info "wrong hello" {})) :accepted))]
          (is (= :accepted (socket-worker/accept-worker! server {} 123 stop-wait (atom {}) (atom nil) (atom nil))))
          (is (= [expected] @waits)))
        (finally (.close socket) (.close server))))))

(deftest every-failure-phase-explains-the-worker-and-keeps-structured-progress
  (doseq [[phase hint] [[:start "did not start or authenticate"]
                        [:load "did not load"]
                        [:job "test may have hung"]
                        [:stop "did not acknowledge stop"]
                        [:exit "shutdown hook"]]
          alive [true false]]
    (let [{:keys [process]} (fake-process {:alive alive
                                           :code 17})
          w {:identity {:worker 3}
             :process process
             :log "cache/workers/3.log"
             :diagnostics (atom {:phase phase
                                 :job-id 0
                                 :last-test 'app-test/stops
                                 :since-ns 10000000
                                 :limit-ms 40})
             :tail (atom (str/join "\n" (map #(str "line " %) (range 20))))}
          failure (with-redefs-fn {#'socket-worker/nano-time (constantly 60000000)}
                    #(socket-worker/worker-failure w (ex-info "original failure" {:original true})))
          message (ex-message failure)]
      (is (= (cond-> {:worker 3
                      :phase phase
                      :job-id 0
                      :last-test 'app-test/stops
                      :waited-ms 50
                      :limit-ms 40
                      :log "cache/workers/3.log"}
               (not alive) (assoc :exit-code 17))
             (:baseline-worker-failure (ex-data failure))))
      (doseq [text ["Worker 3" "Job 0" "app-test/stops" "Waited 50 ms; limit 40 ms" "original failure"
                    "cache/workers/3.log" (if alive hint "process ended early")]]
        (is (str/includes? message text)))
      (is (str/includes? message "Last log lines:\nline 10\n"))
      (is (str/ends-with? message "line 19"))
      (is (= 10 (-> message (str/split #"Last log lines:\n") last str/split-lines count)))
      (is (true? (:original (ex-data failure)))))))

(deftest unknown-progress-is-omitted-and-an-existing-worker-failure-is-preserved
  (let [failure (socket-worker/worker-failure {:identity {:worker 1}
                                               :log "1.log"}
                                              (ex-info "launch failed" {}))]
    (is (= {:worker 1
            :phase :start
            :log "1.log"}
           (:baseline-worker-failure (ex-data failure))))
    (is (false? (::socket-worker/live? (ex-data failure))))
    (is (not (str/includes? (ex-message failure) "thread dump requested")))
    (is (identical? failure (socket-worker/worker-failure {} failure)))))

(deftest live-failures-dump-before-kill-including-a-jvm-that-acknowledged-stop
  (doseq [[phase expected-limit] [[:start 41] [:load 41] [:job 41] [:stop 41] [:exit 10]]]
    (with-fake-worker {}
      (fn [{:keys [invoke! destroyed alive? root]}]
        (let [events (atom [])
              failure (with-redefs-fn {#'socket-worker/dump-threads!
                                       (fn [_ _ _ log _]
                                         (is @alive?) (is (zero? @destroyed))
                                         (swap! events conj :dump)
                                         (spit log "THREAD DUMP SECRET\n" :append true))}
                        #(try (invoke! (fn [w _]
                                         (socket-worker/phase! w phase 41 0)
                                         (if (= phase :exit) {:baseline-stages {}}
                                             (throw (ex-info "phase failed" {})))))
                              nil (catch clojure.lang.ExceptionInfo e e)))]
          (is (= [:dump] @events)) (is (= 1 @destroyed)) (is (false? @alive?))
          (is (= phase (get-in (ex-data failure) [:baseline-worker-failure :phase])))
          (is (= expected-limit (get-in (ex-data failure) [:baseline-worker-failure :limit-ms])))
          (is (str/includes? (slurp (io/file root "workers/2.log")) "THREAD DUMP SECRET"))
          (is (not (str/includes? (ex-message failure) "THREAD DUMP SECRET"))))))))

(deftest output-progress-keeps-the-last-test-after-it-leaves-the-tail
  (with-fake-worker {:alive false
                     :code 7
                     :output (str "test print without newline[mutacio worker 2] 2026-01-01T00:00:00Z test started app-test/last-test\n"
                                  (apply str (repeat 40000 "x")) "\nend\n")}
    (fn [{:keys [invoke! threads]}]
      (let [failure (try (invoke! (fn [w _]
                                    (.join ^Thread (second @threads) 500)
                                    (socket-worker/phase! w :job 10 1)
                                    (throw (ex-info "worker ended" {}))))
                         nil (catch clojure.lang.ExceptionInfo e e))]
        (is (= 'app-test/last-test (get-in (ex-data failure) [:baseline-worker-failure :last-test])))
        (is (str/includes? (ex-message failure) "last test it ran was app-test/last-test"))))))

(deftest new-worker-start-removes-all-old-slot-logs-and-preserves-other-files
  (fixtures/with-temp-dir
    (fn [root]
      (let [limits {:cache-dir (str root)} logs (map #(io/file root "workers" %) ["1.log" "3.log"])
            keep (io/file root "workers/notes.txt")]
        (io/make-parents keep)
        (doseq [file (conj (vec logs) keep)] (spit file "old run"))
        (is (every? #(.exists ^java.io.File %) logs))
        (with-redefs [socket-worker/with-worker (fn [_ identity _ f]
                                                  (is (not-any? #(.exists ^java.io.File %) logs))
                                                  (f {:identity identity
                                                      :load-deadline-ns 1}
                                                     1))]
          (socket-worker/with-workers {:core-paths []
                                       :resource-locks {}}
            [{:worker 1}]
            (merge limits {:load-wait-ms 500
                           :stop-wait-ms 100
                           :dump-wait-ms 100})
            (constantly {:baseline-stages {}})))
        (is (not-any? #(.exists ^java.io.File %) logs))
        (is (= "old run" (slurp keep)))))))

(deftest worker-entry-flushes-each-prefixed-lifecycle-line-to-its-private-sink
  (let [text (java.io.StringWriter.) flushes (atom 0) exits (atom [])
        output (proxy [java.io.PrintWriter] [text] (flush [] (swap! flushes inc) (proxy-super flush)))
        console (fixtures/capture-console
                 #(socket-worker/logged-entry! output 4
                                               (fn [] (is (= 1 @flushes)) (worker/log! 4 "authenticated") (is (= 2 @flushes)))
                                               (fn [code] (swap! exits conj code) (is (= 3 @flushes)))))
        lines (str/split-lines (str text))]
    (is (= [0] @exits)) (is (= "" (:out console))) (is (= "" (:err console)))
    (is (= 3 (count lines)))
    (doseq [line lines] (is (re-find #"^\[mutacio worker 4\] \S+ " line)))
    (is (str/includes? (first lines) (str "JVM started pid " (.pid (java.lang.ProcessHandle/current)) " Java " (System/getProperty "java.version"))))
    (is (str/ends-with? (last lines) "exiting 0"))))

(deftest assertion-errors-dump-and-final-diagnostics-include-output-drained-during-cleanup
  (with-fake-worker {:output "[mutacio worker 2] 2026-01-01T00:00:00Z test started app-test/final\nfinal output\n"}
    (fn [{:keys [invoke! dump-calls]}]
      (let [released (CountDownLatch. 1) copy socket-worker/drain-worker-output! end socket-worker/end-process!
            failure (try
                      (with-redefs-fn {#'socket-worker/drain-worker-output! (fn [& args]
                                                                              (when-not (.await released 1000 TimeUnit/MILLISECONDS)
                                                                                (throw (AssertionError. "output was not released")))
                                                                              (apply copy args))
                                       #'socket-worker/end-process! (fn [process ms] (end process ms) (.countDown released))}
                        #(try (invoke! (fn [w _]
                                         (socket-worker/phase! w :job 41 0)
                                         (throw (AssertionError. "unexpected test error"))))
                              nil (catch Throwable e e)))
                      (finally (.countDown released)))]
        (is (= 1 (count @dump-calls)))
        (is (= 'app-test/final (get-in (ex-data failure) [:baseline-worker-failure :last-test])))
        (is (= :job (get-in (ex-data failure) [:baseline-worker-failure :phase])))
        (is (not (contains? (:baseline-worker-failure (ex-data failure)) :exit-code)))
        (is (str/includes? (ex-message failure) "unexpected test error"))
        (is (str/includes? (ex-message failure) "final output"))))))

(deftest refreshing-the-log-keeps-failure-time-progress-and-other-workers-errors
  (let [w {:identity {:worker 2}
           :log "2.log"
           :diagnostics (atom {:phase :job
                               :job-id 1
                               :since-ns 0
                               :limit-ms 40})
           :tail (atom "")}
        failure (with-redefs-fn {#'socket-worker/nano-time (constantly 50000000)}
                  #(socket-worker/worker-failure w (ex-info "first failure" {})))
        suppressed (IOException. "cleanup failed")]
    (.addSuppressed ^Throwable failure suppressed)
    (swap! (:diagnostics w) assoc :phase :exit :job-id nil :last-test 'app-test/last-test)
    (reset! (:tail w) "later output")
    (let [updated (socket-worker/refresh-failure w failure)]
      (is (= {:worker 2
              :phase :job
              :job-id 1
              :waited-ms 50
              :limit-ms 40
              :log "2.log"
              :last-test 'app-test/last-test}
             (:baseline-worker-failure (ex-data updated))))
      (is (= [suppressed] (vec (.getSuppressed ^Throwable updated))))
      (is (str/includes? (ex-message updated) "later output"))
      (is (str/includes? (ex-message updated) "first failure")))
    (is (identical? failure (socket-worker/refresh-failure (assoc w :identity {:worker 1}) failure)))
    (let [plain (ex-info "plain" {})] (is (identical? plain (socket-worker/refresh-failure {} plain))))))

(deftest startup-context-is-registered-before-launch-and-keeps-the-current-process
  (with-fake-worker {:timed-exit? true}
    (fn [{:keys [invoke! server-closed?]}]
      (let [scope socket-worker/with-worker-process context (atom nil)]
        (with-redefs-fn {#'socket-worker/with-worker-process
                         (fn [description identity limits f stages]
                           (scope (assoc description :register-context! #(reset! context %)) identity limits f stages))}
          #(invoke! (fn [w _]
                      (is (fn? @context))
                      (let [registered (@context)]
                        (is (identical? (:process w) (:process registered))))
                      (is (= (:identity w) (:identity (@context))))
                      (is (= (:diagnostics w) (:diagnostics (@context))))
                      ((:abort-start! (@context)))
                      (is @server-closed?)
                      (is (.isAlive ^Process (:process w)))
                      {:baseline-stages {}})))))))

(deftest a-failed-test-is-not-a-hang-and-its-output-appears-once-without-a-dump
  (with-fake-worker {}
    (fn [{:keys [invoke! dump-calls destroyed alive? threads]}]
      (let [reason "The tests fail before any mutation; fix them first.\nFAIL in app-test/fails\nexpected: true\nactual: false"
            failure (try (invoke! (fn [w _]
                                    (socket-worker/phase! w :job 100 0)
                                    (swap! (:diagnostics w) assoc :last-test 'app-test/after)
                                    (reset! (:tail w) (str "[mutacio worker 2] now job failed 0: " reason))
                                    (throw (ex-info reason {:baseline-failure-kind :test
                                                            :baseline-failed-test 'app-test/fails}))))
                         nil (catch Exception e e))
            message (ex-message failure)]
        (doseq [text ["Worker 2" "failed test was app-test/fails" "failed in a worker" "--jobs 1" "without --jobs"]]
          (is (str/includes? message text)))
        (doseq [text ["hung" "Waited" "limit" "thread dump"]] (is (not (str/includes? message text))))
        (is (= 1 (count (re-seq #"FAIL in app-test/fails" message))))
        (is (= :test (get-in (ex-data failure) [:baseline-worker-failure :kind])))
        (is (= 'app-test/fails (get-in (ex-data failure) [:baseline-worker-failure :failed-test])))
        (is (= 'app-test/after (get-in (ex-data failure) [:baseline-worker-failure :last-test])))
        (is (not (str/includes? message "A fixture may have failed.")))
        (is (empty? @dump-calls))
        (is (= 1 @destroyed)) (is (false? @alive?))
        (is (not-any? #(.isAlive ^Thread %) @threads))))))

(deftest job-errors-get-a-hang-hint-only-at-a-timeout-or-a-missed-deadline
  (doseq [[kind now hung?] [[nil 1000000 false] [nil 10000000 true] [:timeout 1000000 true]]]
    (let [w {:identity {:worker 2}
             :log "2.log"
             :diagnostics (atom {:phase :job
                                 :since-ns 0
                                 :limit-ms 10})}
          error (with-redefs-fn {#'socket-worker/nano-time (constantly now)}
                  #(socket-worker/worker-failure w (ex-info "job failed" (if kind {:baseline-failure-kind kind} {}))))]
      (is (= hung? (str/includes? (ex-message error) "A test may have hung"))))))

(deftest diagnostic-log-tail-limits-each-line-to-two-hundred-characters
  (let [text (str/join "\n" (map #(str % ":" (apply str (repeat 250 "x"))) (range 12)))
        failure (socket-worker/worker-failure {:identity {:worker 1}
                                               :log "1.log"
                                               :tail (atom text)}
                                              (ex-info "failure" {}))
        lines (-> (ex-message failure) (str/split #"Last log lines:\n") last str/split-lines)]
    (is (= 10 (count lines)))
    (is (str/starts-with? (first lines) "2:"))
    (is (every? #(= 200 (count %)) lines))
    (is (every? #(str/ends-with? % "...") lines)))
  (doseq [size [199 200 201]]
    (let [line (apply str (repeat size "x"))
          failure (socket-worker/worker-failure {:identity {:worker 1}
                                                 :log "1.log"
                                                 :tail (atom line)}
                                                (ex-info "failure" {}))
          result (-> (ex-message failure) (str/split #"Last log lines:\n") last)]
      (is (= (min 200 size) (count result)))
      (is (= (< 200 size) (str/ends-with? result "..."))))))

(deftest timeout-location-survives-the-worker-reply-and-the-final-output-copy
  (let [w {:identity {:worker 1}
           :log "1.log"
           :tail (atom "")
           :diagnostics (atom {:phase :job
                               :since-ns 0
                               :limit-ms 100})}
        failure (socket-worker/worker-failure w (ex-info "timeout" {:baseline-failure-kind :timeout
                                                                    :baseline-timeout-frame "app_test$hangs.invoke(core.clj:9)"}))]
    (is (str/includes? (ex-message failure) "test timed out at app_test$hangs.invoke(core.clj:9)"))
    (socket-worker/observe-output! (:diagnostics w)
                                   (str "[mutacio worker 1] now test started app-test/old\n"
                                        "[mutacio worker 1] now test started app-test/hangs\n"
                                        "[mutacio worker 1] now test timed out at app_test$hangs.invoke(core.clj:10)\n"))
    (let [updated (socket-worker/refresh-failure w failure)]
      (is (= 'app-test/hangs (get-in (ex-data updated) [:baseline-worker-failure :last-test])))
      (is (= "app_test$hangs.invoke(core.clj:9)" (get-in (ex-data updated) [:baseline-worker-failure :timeout-frame])))
      (is (str/includes? (ex-message updated) "core.clj:9")))))

(deftest a-failed-test-shows-no-timeout-location
  (let [failure (socket-worker/worker-failure {:identity {:worker 1}
                                               :diagnostics (atom {:phase :job})}
                                              (ex-info "failed" {:baseline-failure-kind :test
                                                                 :baseline-timeout-frame "app_test$old.invoke(core.clj:9)"}))]
    (is (not (contains? (:baseline-worker-failure (ex-data failure)) :timeout-frame)))
    (is (not (str/includes? (ex-message failure) "core.clj:9")))))

(deftest pool-process-failure-keeps-overlapping-times-out-of-wall-stages
  (with-fake-worker {}
    (fn [{:keys [invoke! dump-calls]}]
      (let [scope socket-worker/with-worker
            failure (with-redefs-fn {#'socket-worker/with-worker
                                     (fn [description identity limits f]
                                       (scope (assoc description :register-stop! (fn [_])) identity limits f))}
                      #(try (invoke! (fn [& _] (throw (ex-info "job failed" {:baseline-stages {:jobs-ms 7}}))))
                            nil (catch Exception e e)))
            data (ex-data failure) times (first (:baseline-worker-times data))]
        (is (= {:jobs-ms 7} (:baseline-stages data)))
        (is (= 2 (:worker times)))
        (doseq [key [:worker-start-ms :worker-connect-ms :worker-auth-ms :worker-dump-ms :worker-shutdown-ms]]
          (is (nat-int? (get times key))))
        (is (= 1 (count @dump-calls)))))))

(deftest pool-cleanup-deadline-preserves-the-first-worker-failure
  (fixtures/with-temp-dir
    (fn [root]
      (let [release (CountDownLatch. 1) threads (atom []) stops (atom [])
            process (proxy [Process] [] (isAlive [] false) (exitValue [] 7))
            w {:identity {:worker 1}
               :process process
               :log "1.log"
               :diagnostics (atom {:phase :job
                                   :job-id 0})}]
        (try
          (with-redefs [socket-worker/with-worker
                        (fn [description identity _ callback]
                          (let [slot (:worker identity)]
                            (swap! threads conj (Thread/currentThread))
                            ((:register-stop! description) #(swap! stops conj slot))
                            ((:register-context! description) (constantly w))
                            (try (callback (assoc w :identity identity) 1)
                                 (catch Exception e
                                   (throw (ex-info (ex-message e)
                                                   (assoc (ex-data e) :baseline-worker-times [{:worker slot
                                                                                               :worker-dump-ms 9}]) e)))
                                 (finally (when (= 2 slot) (.await release 2000 TimeUnit/MILLISECONDS))))))]
            (let [failure (try (socket-worker/with-workers {:core-paths []
                                                            :resource-locks {}}
                                 [{:worker 1} {:worker 2}]
                                 {:cache-dir (str root)
                                  :load-wait-ms 1000
                                  :dump-wait-ms 25
                                  :stop-wait-ms 25}
                                 (fn [_] (throw (socket-worker/worker-failure w (ex-info "worker vanished" {:original true})))))
                               nil (catch Exception e e))
                  causes (take-while some? (iterate ex-cause failure))
                  suppressed (mapcat #(seq (.getSuppressed ^Throwable %)) causes)]
              (is (str/includes? (ex-message failure) "worker vanished"))
              (is (str/includes? (ex-message failure) "A baseline worker scope did not end."))
              (is (true? (:original (ex-data failure))))
              (is (= {:worker 1
                      :phase :job
                      :job-id 0
                      :exit-code 7
                      :log "1.log"}
                     (:baseline-worker-failure (ex-data failure))))
              (is (= [{:worker 1
                       :worker-dump-ms 9}] (:baseline-worker-times (ex-data failure))))
              (is (= ["A baseline worker scope did not end."] (mapv ex-message suppressed)))
              (is (= #{1 2} (set @stops)))))
          (finally
            (.countDown release)
            (doseq [^Thread thread @threads] (.join thread 1000) (is (not (.isAlive thread))))))))))

(deftest fixture-failure-does-not-accuse-the-last-passing-test
  (doseq [last-test [nil 'app-test/passed]]
    (let [w {:identity {:worker 1}
             :diagnostics (atom (cond-> {:phase :job} last-test (assoc :last-test last-test)))}
          failure (socket-worker/worker-failure w (ex-info "once fixture teardown threw" {:baseline-failure-kind :test}))
          refreshed (socket-worker/refresh-failure w failure)]
      (doseq [error [failure refreshed]]
        (is (not (str/includes? (ex-message error) "The failed test was")))
        (is (str/includes? (ex-message error) "A fixture may have failed."))
        (is (not (contains? (:baseline-worker-failure (ex-data error)) :failed-test)))
        (is (= last-test (get-in (ex-data error) [:baseline-worker-failure :last-test])))
        (is (= (some? last-test) (str/includes? (ex-message error) "The last test it ran was app-test/passed.")))))))

(deftest unfinished-scope-without-an-earlier-failure-still-throws
  (fixtures/with-temp-dir
    (fn [root]
      (let [release (CountDownLatch. 1) thread (atom nil) polls (atom 0)
            poll! socket-worker/pool-event!]
        (try
          (with-redefs-fn {#'socket-worker/with-worker
                           (fn [_ identity _ callback]
                             (reset! thread (Thread/currentThread))
                             (try (callback {:identity identity} 1)
                                  (finally (.await release 1000 TimeUnit/MILLISECONDS))))
                           #'socket-worker/pool-event!
                           (fn [events until]
                             (if (= 1 (swap! polls inc)) (poll! events until) {:times {:worker 1}}))}
            #(let [failure (try (socket-worker/with-workers {:core-paths []
                                                             :resource-locks {}}
                                  [{:worker 1}]
                                  {:cache-dir (str root)
                                   :load-wait-ms 500
                                   :dump-wait-ms 10
                                   :stop-wait-ms 10}
                                  (constantly {}))
                                nil (catch Exception e e))]
               (is (= "A baseline worker scope did not end." (ex-message failure)))
               (is (not (contains? (ex-data failure) :baseline-worker-failure)))))
          (finally
            (.countDown release)
            (let [^Thread scope @thread]
              (is (some? scope))
              (when scope (.join scope 1000))
              (is (not (some-> scope .isAlive))))))))))

(deftest lifecycle-boundaries-discard-recovered-timeout-diagnostics
  (doseq [[event last-test] [["test started app-test/new" 'app-test/new]
                             ["retry for job 0: timeout; attempt 2" nil]
                             ["plain fallback for job 0: timeout; attempt 3" nil]
                             ["job started 1 tests 2" nil]
                             ["test timed out" 'app-test/old]
                             ["job completed 0 20 ms" 'app-test/old]
                             ["job failed 0: fixture threw" 'app-test/old]]]
    (let [diagnostics (atom {:phase :job
                             :last-test 'app-test/old
                             :timeout-frame "old.frame"})
          text (str "[mutacio worker 1] now " event "\n")]
      (socket-worker/observe-output! diagnostics text)
      (is (not (contains? @diagnostics :timeout-frame)) event)
      (is (= last-test (:last-test @diagnostics)) event))))

(deftest refreshing-a-failure-removes-a-last-test-from-a-recovered-attempt
  (let [w {:identity {:worker 1}
           :diagnostics (atom {:phase :job
                               :last-test 'app-test/old
                               :timeout-frame "old.frame"})}
        failure (socket-worker/refresh-failure w (socket-worker/worker-failure w (ex-info "worker lost" {:baseline-failure-kind :timeout})))]
    (is (= "old.frame" (get-in (ex-data failure) [:baseline-worker-failure :timeout-frame])))
    (socket-worker/observe-output! (:diagnostics w)
                                   "[mutacio worker 1] now retry for job 0: timeout; attempt 2\n")
    (let [updated (socket-worker/refresh-failure w failure)]
      (is (not (contains? (:baseline-worker-failure (ex-data updated)) :last-test)))
      (is (not (contains? (:baseline-worker-failure (ex-data updated)) :timeout-frame)))
      (is (not (str/includes? (ex-message updated) "app-test/old"))))))

(deftest refreshed-failures-use-timeout-frames-only-for-timeouts
  (doseq [kind [nil :test :timeout] reply-frame? [false true]]
    (let [w {:identity {:worker 1}
             :diagnostics (atom {:phase :job})}
          failure (socket-worker/worker-failure w (ex-info "later failure" (cond-> {}
                                                                             kind (assoc :baseline-failure-kind kind)
                                                                             reply-frame? (assoc :baseline-timeout-frame "reply.frame(core.clj:1)"))))
          frame (when (= :timeout kind) (if reply-frame? "reply.frame(core.clj:1)" "current.frame(core.clj:2)"))]
      (socket-worker/observe-output! (:diagnostics w)
                                     "[mutacio worker 1] now test timed out at current.frame(core.clj:2)\n")
      (let [refreshed (socket-worker/refresh-failure w failure)]
        (is (= frame (get-in (ex-data refreshed) [:baseline-worker-failure :timeout-frame])))
        (is (= (= :timeout kind) (contains? (:baseline-worker-failure (ex-data refreshed)) :timeout-frame)))
        (is (= (= :timeout kind) (str/includes? (ex-message refreshed) "The test timed out at")))))))

(deftest log-tails-include-nonblank-lines-among-blank-lines
  (doseq [[tail shown?] [["\nline\n\n" true] ["\n  \n" false] [nil false]]]
    (let [failure (socket-worker/worker-failure {:identity {:worker 1}
                                                 :tail (atom tail)}
                                                (ex-info "lost" {}))]
      (is (= shown? (str/includes? (ex-message failure) "Last log lines:"))))))

(deftest output-timeout-location-uses-the-last-complete-event
  (let [diagnostics (atom {:phase :job})]
    (socket-worker/observe-output! diagnostics
                                   (str "[mutacio worker 1] now test timed out at old.frame\r\n"
                                        "[mutacio worker 1] now test timed out at new.frame\n"
                                        "[mutacio worker 1] now test timed out at incomplete.frame"))
    (is (= {:phase :job
            :timeout-frame "new.frame"}
           @diagnostics))))

(deftest pool-startup-names-the-first-of-several-missing-slots
  (fixtures/with-temp-dir
    (fn [root]
      (let [registered (CountDownLatch. 3) releases (into {} (map #(vector % (CountDownLatch. 1)) [1 2 3]))
            threads (atom []) poll! socket-worker/pool-event!]
        (try
          (with-redefs-fn
            {#'socket-worker/with-worker
             (fn [description identity _ callback]
               (let [slot (:worker identity) release (get releases slot)
                     w {:identity identity
                        :log (str slot ".log")
                        :diagnostics (atom {:phase :start})}
                     end! #(.countDown ^CountDownLatch release)]
                 (swap! threads conj (Thread/currentThread))
                 ((:register-context! description) (constantly (assoc w :abort-start! end!)))
                 ((:register-stop! description) end!)
                 (.countDown registered)
                 (if (= slot 1)
                   (callback w 1)
                   (do (.await ^CountDownLatch release 1000 TimeUnit/MILLISECONDS)
                       (throw (ex-info "startup stopped" {:baseline-worker-times [{:worker slot
                                                                                   :worker-connect-ms slot}]}))))))
             #'socket-worker/pool-event!
             (fn [events until]
               (when-not (.await registered 500 TimeUnit/MILLISECONDS) (throw (AssertionError. "scopes did not start")))
               (poll! events until))}
            #(let [failure (try (socket-worker/with-workers {:core-paths []} [{:worker 3} {:worker 1} {:worker 2}]
                                  {:cache-dir (str root)
                                   :load-wait-ms 100
                                   :dump-wait-ms 50
                                   :stop-wait-ms 50}
                                  (fn [_] (throw (AssertionError. "incomplete pool accepted"))))
                                (catch Exception e e))]
               (is (= 2 (get-in (ex-data failure) [:baseline-worker-failure :worker])))
               (is (str/includes? (ex-message failure) "Worker 2 failed while starting"))
               (is (= [{:worker 2
                        :worker-connect-ms 2}
                       {:worker 3
                        :worker-connect-ms 3}]
                      (:baseline-worker-times (ex-data failure))))))
          (finally
            (doseq [^CountDownLatch release (vals releases)] (.countDown release))
            (doseq [^Thread thread @threads] (.join thread 1000) (is (not (.isAlive thread))))))))))

(deftest pool-cleanup-joins-a-finishing-scope-within-its-remaining-budget
  (fixtures/with-temp-dir
    (fn [root]
      (let [caller (Thread/currentThread) scope (atom nil) release (CountDownLatch. 1)
            polls (atom 0) poll! socket-worker/pool-event!]
        (try
          (with-redefs-fn
            {#'socket-worker/with-worker
             (fn [_ identity _ callback]
               (reset! scope (Thread/currentThread))
               (try (callback {:identity identity} 1)
                    (finally
                      (let [until (socket-worker/deadline 500)]
                        (while (and (pos? (socket-worker/remaining-ms until))
                                    (not-any? (fn [^StackTraceElement frame] (= "join" (.getMethodName frame)))
                                              (.getStackTrace caller))
                                    (not (.await release 1 TimeUnit/MILLISECONDS))))))))
             #'socket-worker/pool-event!
             (fn [events until]
               (if (= 1 (swap! polls inc)) (poll! events until) {:times {:worker 1}}))}
            #(let [result (try (socket-worker/with-workers {:core-paths []} [{:worker 1}]
                                 {:cache-dir (str root)
                                  :load-wait-ms 500
                                  :dump-wait-ms 25
                                  :stop-wait-ms 25}
                                 (constantly {:answer 42}))
                               (catch Exception e e))]
               (is (= 42 (:answer result)))
               (is (not (.isAlive ^Thread @scope)))))
          (finally
            (.countDown release)
            (let [^Thread thread @scope]
              (is (some? thread))
              (when thread (.join thread 1000))
              (is (not (some-> thread .isAlive))))))))))

(deftest worker-times-select-only-the-report-of-the-current-slot
  (let [times (socket-worker/worker-times {:worker 2}
                                          {:baseline-worker-times [{:worker 1
                                                                    :load-ms 99}
                                                                   {:worker 2
                                                                    :load-ms 7
                                                                    :stop-ms 3}
                                                                   {:worker 3
                                                                    :load-ms 88}]}
                                          100 10)]
    (is (= 2 (:worker times)))
    (is (= 7 (:load-ms times)))
    (is (= 3 (:stop-ms times)))
    (is (= 80 (:idle-ms times)))))
