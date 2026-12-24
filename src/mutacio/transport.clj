(ns mutacio.transport
  "Exchange plain baseline messages independently of their connection."
  (:require [clojure.edn :as edn] [clojure.java.io :as io] [mutacio.error :as error])
  (:import (java.io BufferedInputStream ByteArrayOutputStream Closeable InputStream PushbackReader StringReader)
           (java.net Socket)
           (java.util.concurrent ExecutionException FutureTask LinkedBlockingQueue TimeUnit TimeoutException)))

(defprotocol Transport
  (send! [transport message] "Send one message.")
  (receive! [transport timeout-ms] "Receive one message, or nil after `timeout-ms`."))

(defrecord QueueTransport [^LinkedBlockingQueue inbox ^LinkedBlockingQueue outbox]
  Transport
  (send! [_ message] (.put outbox message))
  (receive! [_ timeout-ms] (.poll inbox timeout-ms TimeUnit/MILLISECONDS)))

(defn queue-pair
  "Return main and worker endpoints backed by two queues."
  []
  (let [to-main (LinkedBlockingQueue.) to-worker (LinkedBlockingQueue.)]
    [(->QueueTransport to-main to-worker) (->QueueTransport to-worker to-main)]))

(defn plain?
  "Return true for the EDN values allowed on a worker connection."
  [x]
  (cond
    (or (nil? x) (boolean? x) (keyword? x) (symbol? x) (string? x)) true
    (number? x) (and (< Double/NEGATIVE_INFINITY x) (< x Double/POSITIVE_INFINITY))
    (record? x) false
    (map? x) (and (every? plain? (keys x)) (every? plain? (vals x)))
    (or (vector? x) (list? x) (set? x)) (every? plain? x)
    :else false))

(defn encode
  "Print one plain EDN map independently of ambient printing settings."
  [message]
  (when-not (and (map? message) (plain? message)) (throw (error/setup-error "Invalid socket message: expected a plain EDN map.")))
  (binding [*print-length* nil *print-level* nil *print-meta* false *print-dup* false *print-readably* true *print-namespace-maps* false]
    (pr-str message)))

(defn decode
  "Read exactly one plain EDN map from a protocol line."
  [line]
  (try
    (with-open [reader (PushbackReader. (StringReader. line))]
      (let [eof (Object.) options {:eof eof
                                   :readers {}
                                   :default (fn [& _] (throw (error/setup-error "Tagged socket message.")))}
            message (edn/read options reader)]
        (when-not (and (map? message) (plain? message) (identical? eof (edn/read options reader))) (throw (error/setup-error "Expected one plain EDN map.")))
        message))
    (catch Exception _ (let [e (error/setup-error "Malformed socket worker message.")] (throw (ex-info (ex-message e) (assoc (ex-data e) ::line line)))))))

(defn daemon
  "Start a daemon thread for connection or process I/O and return it."
  [name f]
  (doto (Thread. ^Runnable f name) (.setDaemon true) (.start)))

(declare close-within!)

(def ^:dynamic *send-deadline-ns* nil)

(defn send-wait-ms
  "Limit a write to its connection allowance and remaining phase time."
  [limit until now]
  (min limit (if until (max 0 (long (/ (- until now) 1e6))) Long/MAX_VALUE)))

(defrecord SocketTransport [^Socket socket writer ^LinkedBlockingQueue inbox failure closed? reader-thread times write-wait-ms]
  Transport
  (send! [_ message]
    (let [started (System/nanoTime) line (str (encode message) "\n") task (FutureTask. ^java.util.concurrent.Callable #(locking writer (.write ^java.io.Writer writer line) (.flush ^java.io.Writer writer)))]
      (try
        (daemon "mutacio-socket-writer" #(.run task))
        (.get task (long (send-wait-ms write-wait-ms *send-deadline-ns* (System/nanoTime))) TimeUnit/MILLISECONDS)
        (swap! times #(-> % (update :write-ns + (- (System/nanoTime) started)) (update :write-bytes + (alength (.getBytes line "UTF-8")))))
        (catch TimeoutException _ (.close socket) (throw (error/setup-error "The baseline worker message write timed out.")))
        (catch ExecutionException _ (throw (error/setup-error "Could not write to the baseline worker connection.")))
        (catch Exception _ (throw (error/setup-error "Could not write to the baseline worker connection."))))))
  (receive! [_ timeout-ms]
    (let [item (or (.poll inbox) (when-let [e @failure] (throw e)) (.poll inbox (max 0 (long timeout-ms)) TimeUnit/MILLISECONDS))]
      (if (= ::failed item) (throw @failure) item)))
  Closeable
  (close [this] (close-within! this 1000)))

(defn close-within!
  "Close a socket transport and join its reader within the remaining shutdown allowance."
  [connection wait-ms]
  (if (instance? SocketTransport connection)
    (do
      (reset! (:closed? connection) true)
      (.close ^Socket (:socket connection))
      (when (pos? wait-ms) (.join ^Thread @(:reader-thread connection) (long wait-ms))))
    (.close ^Closeable connection)))

(def bootstrap-line-limit 4096)
(def message-line-limit (* 64 1024 1024))

(defn read-frame!
  "Read one UTF-8 line with at most `limit` bytes before its newline.

  Refuse an oversized frame after one excess byte, even without a newline."
  [^InputStream input limit]
  (let [bytes (ByteArrayOutputStream.)]
    (loop []
      (let [b (.read input)]
        (cond
          (= -1 b) (when (pos? (.size bytes)) (.toString bytes "UTF-8"))
          (= 10 b) (.toString bytes "UTF-8")
          (>= (.size bytes) limit) (throw (error/setup-error (str "Socket worker protocol line exceeds " limit " bytes.")))
          :else (do (.write bytes b) (recur)))))))

(defn socket-transport
  "Read UTF-8 protocol lines on a daemon thread so even a zero receive timeout is bounded.

  Call `lost!` on EOF or a protocol error, including while the worker is busy in test code.
  When supplied, check the first frame with `authenticate` before reading ordinary messages."
  ([socket] (socket-transport socket (fn [])
                    ; mutate: skip 10000: one more millisecond does not change the default write allowance
                              10000))
  ([socket lost!] (socket-transport socket lost!
                          ; mutate: skip 10000: one more millisecond does not change the default write allowance
                                    10000))
  ([socket lost! write-wait-ms] (socket-transport socket lost! write-wait-ms nil))
  ([^Socket socket lost! write-wait-ms authenticate]
   (let [inbox (LinkedBlockingQueue.) failure (atom nil) closed? (atom false) reader-thread (atom nil) times (atom {:write-ns 0 ; mutate: skip 0: one nanosecond does not change useful whole millisecond timings
                                                                                                                    ; mutate: skip 0: one nanosecond does not change useful whole millisecond timings
                                                                                                                    :parse-ns 0
                                                                                                                    :write-bytes 0
                                                                                                                    :read-bytes 0})
         connection (->SocketTransport socket (io/writer (.getOutputStream socket) :encoding "UTF-8") inbox failure closed? reader-thread times write-wait-ms)]
     (reset! reader-thread
             (daemon "mutacio-socket-reader"
                     #(try
                        (with-open [input (.getInputStream socket)]
                          (let [buffered (BufferedInputStream. input)]
                            (loop [first? (some? authenticate)]
                              (if-let [line (read-frame! (if first? input buffered) (if first? bootstrap-line-limit message-line-limit))]
                                (let [started (System/nanoTime) message (decode line)]
                                  (swap! times (fn [t] (-> t (update :parse-ns + (- (System/nanoTime) started)) (update :read-bytes + (alength (.getBytes (str line "\n") "UTF-8"))))))
                                  (when first? (authenticate message))
                                  (.put inbox message)
                                  (recur false))
                                (throw (error/setup-error "The baseline worker connection closed."))))))
                        (catch Exception e
                          (reset! failure (if (::error/setup (ex-data e)) e (error/setup-error "The baseline worker connection failed.")))
                          (.offer inbox ::failed)
                          (.close socket)
                          (when-not @closed? (lost!))))))
     connection)))

(defn socket-times
  "Return message work and byte counts independently of coordinator wall phases."
  [connection]
  (let [{:keys [write-ns parse-ns write-bytes read-bytes]} @(:times connection)]
    {:write-ms (long (/ write-ns 1e6))
     :parse-ms (long (/ parse-ns 1e6))
     :write-bytes write-bytes
     :read-bytes read-bytes}))

(defn job?
  "Return true for a baseline assignment with an explicit full inventory."
  [{:keys [type test-nss namespaces tests jobs]
    :as job}]
  (and (map? job) (vector? test-nss) (every? symbol? test-nss)
       (case type
         :namespaces (and (vector? namespaces) (every? (set test-nss) namespaces))
         :tests (and (vector? tests) (every? qualified-symbol? tests) (every? (set test-nss) (map (comp symbol namespace) tests)) (<= (->> tests (map namespace) set count) 1))
         :batch (and (vector? jobs) (every? #(and (job? %) (= test-nss (:test-nss %))) jobs))
         false)))

(defn- definition-key? [x]
  (and (vector? x) (= 2 (count x)) (every? symbol? x)))

(defn- times? [x]
  (and (map? x) (every? #(and (number? %) (<= 0 %)) (vals x))))

(defn- baseline-record? [{:keys [ms covered captured-functions note retry-note]
                          :as record}]
  (and (map? record) (number? ms) (<= 0 ms) (map? covered)
       (map? (:tests covered)) (every? definition-key? (keys (:tests covered))) (every? #(and (set? %) (every? qualified-symbol? %)) (vals (:tests covered)))
       (every? #(and (set? %) (every? definition-key? %)) (map covered [:recorded :reached-outside]))
       (boolean? (:hooked? covered)) (nat-int? (:test-count covered))
       (times? (:test-ms covered)) (every? qualified-symbol? (keys (:test-ms covered)))
       (or (nil? captured-functions) (and (vector? captured-functions) (every? #(and (definition-key? %) (every? qualified-symbol? %)) captured-functions)))
       (every? #(or (nil? %) (string? %)) [note retry-note])
       (or (nil? (:baseline-failed-work-ms record)) (nat-int? (:baseline-failed-work-ms record)))
       (every? #(or (nil? %) (times? %)) (map record [:baseline-stages :baseline-recording-stages]))
       (or (nil? (:outcome record)) (= :passed (:outcome record)))))

(defn- options? [{:keys [timeout baseline-timeout all-tests show-test-output]
                  :as options}]
  (and (map? options) (or (nil? timeout) (pos-int? timeout)) (or (nil? baseline-timeout) (pos-int? baseline-timeout)) (boolean? all-tests) (boolean? show-test-output)))

(defn validate!
  "Return `message`, or stop setup on an invalid shape before handling its identity."
  [{:keys [type run-id worker generation input-fingerprint job-id failure]
    :as message}]
  (when-not
   (and (map? message) (plain? message) (string? run-id) (pos-int? worker) (pos-int? generation) (string? input-fingerprint)
        (case type
          :init (and (vector? (:targets message)) (every? #(and (vector? %) (= 2 (count %)) (symbol? (first %)) (vector? (second %)) (every? string? (second %))) (:targets message)) (vector? (:test-nss message)) (every? symbol? (:test-nss message)) (options? (:options message)))
          :loaded (and (or (nil? failure) (string? failure)) (or (nil? (:load-ms message)) (nat-int? (:load-ms message))))
          :snapshot true
          :baseline-job (and (some? job-id) (job? (:job message)) (= job-id (get-in message [:job :id])))
          :job-started (some? job-id)
          :job-retrying (and (some? job-id) (contains? #{2 3} (:attempt message)))
          :job-completed (and (some? job-id) (if (contains? message :failure)
                                               (and (string? failure) (not (contains? message :record))
                                                    (contains? #{nil :test :timeout} (:baseline-failure-kind message))
                                                    (or (nil? (:baseline-failed-test message)) (qualified-symbol? (:baseline-failed-test message)))
                                                    (or (nil? (:baseline-timeout-frame message)) (string? (:baseline-timeout-frame message)))
                                                    (or (nil? (:work-ms message)) (nat-int? (:work-ms message)))
                                                    (or (nil? (:baseline-stages message)) (and (map? (:baseline-stages message)) (every? nat-int? (vals (:baseline-stages message))))))
                                               (and (baseline-record? (:record message)) (nat-int? (:work-ms message)))))
          :stop true
          :stopped (and (or (nil? (:transport-times message)) (and (map? (:transport-times message)) (every? nat-int? (vals (:transport-times message)))))
                        (or (nil? (:resource-waits message)) (and (map? (:resource-waits message)) (every? nat-int? (vals (:resource-waits message)))))
                        (or (nil? (:lock-ms message)) (nat-int? (:lock-ms message))))
          false))
    (throw (error/setup-error "Invalid baseline worker message.")))
  message)

(def identity-keys [:run-id :worker :generation :input-fingerprint])

(defn message
  "Make a message with the connection's identity."
  [identity type payload]
  (merge (select-keys identity identity-keys) {:type type} payload))
