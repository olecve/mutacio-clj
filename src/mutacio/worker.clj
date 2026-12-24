(ns mutacio.worker
  "Load a baseline inventory and execute assigned jobs through a transport."
  (:require [clojure.java.io :as io] [clojure.string :as str] [mutacio.cache :as cache] [mutacio.error :as error] [mutacio.report :as report] [mutacio.run :as run] [mutacio.transport :as transport]))

(def ^:dynamic *log-line!*
  "Write one worker lifecycle line to the private log sink."
  (fn [_]))

(defn log!
  "Write a timestamped lifecycle event for a worker slot."
  [slot text]
  (*log-line!* (str "[mutacio worker " slot "] " (java.time.Instant/now) " " (str/replace (str text) #"[\r\n]+" " | "))))

(defn- log-reason! [slot prefix reason suffix]
  (let [[summary & output] (str/split-lines (str reason))]
    (log! slot (str prefix summary suffix))
    (doseq [line output] (*log-line!* line))))

(defn- log-test-timeout! [slot timed-out-frame frames]
  (let [frames (take 40 frames)
        frame (first (remove #(re-find #"^(java|jdk|clojure)\." (.getClassName ^StackTraceElement %)) frames))]
    (reset! timed-out-frame (some-> frame str))
    (log! slot (str "test timed out" (when frame (str " at " frame))))
    (doseq [frame frames] (*log-line!* (str "\tat " frame)))))

(defn input-fingerprint
  "Hash ordered targets, test namespaces, source bytes and result options."
  [targets test-nss options]
  (binding [*print-length* nil *print-level* nil *print-meta* false *print-dup* false *print-readably* true
            ; mutate: skip false: either fixed way of printing namespaced maps gives both ends the same hash
            *print-namespace-maps* false]
    (let [targets (mapv (fn [[n defs]] [n (vec defs)]) targets) test-nss (vec test-nss)]
      (cache/text-hash (pr-str [targets test-nss options (mapv (fn [n] (let [path (-> (str n) (str/replace "-" "_") (str/replace "." "/")) resource (some io/resource [(str path ".clj") (str path ".cljc")])] [n (when resource (cache/text-hash (slurp resource)))])) (concat (map first targets) test-nss))])))))

(defn- jvm-start-ms []
  (.getStartTime (java.lang.management.ManagementFactory/getRuntimeMXBean)))

(defn- load! [targets test-nss]
  (run/with-instrument-recording #(do (run! require (map first targets)) (run! require test-nss))))

(defn with-baseline-trace-recording
  "Call `f` while recording baseline test times, keeping the trace on success or failure."
  [f]
  (let [trace (atom {})
        origin (System/currentTimeMillis)]
    (try
      (assoc (report/trace-step! trace origin {:kind :baseline} #(run/with-instrument-recording f))
             :baseline-trace {:origin-ms origin
                              :trace @trace})
      (catch Exception e
        (throw (ex-info (ex-message e) (assoc (ex-data e) :baseline-trace {:origin-ms origin
                                                                           :trace @trace}) e))))))

(defn- record-data [record]
  (-> (select-keys record [:baseline-trace :ms :note :retry-note :captured-functions :baseline-stages :baseline-recording-stages :baseline-failed-work-ms])
      (assoc :covered (select-keys (:covered record) [:tests :recorded :reached-outside :hooked? :test-count :test-ms]))))

(defn job-test-count
  "Count the tests in a job, including batches and whole namespaces."
  [job]
  (case (:type job)
    :batch (->> job :jobs (map job-test-count) (reduce + 0))
    :namespaces (-> job :namespaces run/test-vars-of count)
    :tests (count (:tests job))))

(defn step
  "Handle one command and return the next worker state.

  A driver must not call this concurrently with another in-JVM worker: recording changes shared Vars."
  [state connection command]
  (let [{:keys [type targets test-nss options job job-id]} (transport/validate! command)
        identity (select-keys command transport/identity-keys)
        slot (:worker identity)
        reply! #(transport/send! connection (transport/message identity %1 %2))]
    (when-not (= (:identity state) identity) (throw (error/setup-error "Wrong baseline worker identity or input fingerprint.")))
    (case type
      :init (do
              (when-not (= :new (:phase state)) (throw (error/setup-error "Baseline worker already initialized.")))
              (try
                (let [started (System/nanoTime)]
                  (load! targets test-nss)
                  (when-not (= (:input-fingerprint identity) (input-fingerprint targets test-nss options)) (throw (error/setup-error "Baseline worker inputs changed during loading.")))
                  (let [ms (long (/ (- (System/nanoTime) started) 1e6))]
                    (log! slot (str "loaded " ms " ms"))
                    (reply! :loaded {:load-ms ms
                                     :started-at-ms (jvm-start-ms)
                                     :ready-at-ms (System/currentTimeMillis)})))
                (assoc state :phase :loaded :targets targets :test-nss test-nss :options options)
                (catch Exception e (log-reason! slot "load failed: " (ex-message e) nil) (reply! :loaded {:failure (ex-message e)}) (assoc state :phase :failed))))
      :snapshot (do (when-not (= :loaded (:phase state)) (throw (error/setup-error "Baseline snapshot arrived before loading."))) (assoc state :phase :ready-for-baseline-job))
      :baseline-job (do
                      (when-not (and (= :ready-for-baseline-job (:phase state)) (= (:test-nss state) (:test-nss job)) (not (contains? (:completed state) job-id))) (throw (error/setup-error "Baseline job arrived before the snapshot, or repeated work.")))
                      (log! slot (str "job started " (pr-str job-id) " tests " (job-test-count job)))
                      (reply! :job-started {:job-id job-id})
                      (let [started (System/nanoTime) timed-out-frame (atom nil)]
                        (try
                          (let [record (with-baseline-trace-recording (fn [] (binding [run/*baseline-retry!* #(do (log-reason! slot (str (if (= 3 %) "plain fallback" "retry") " for job " (pr-str job-id) ": ") run/*baseline-retry-reason* (str "; attempt " %))
                                                                                                                  (reset! timed-out-frame nil)
                                                                                                                  (reply! :job-retrying {:job-id job-id
                                                                                                                                         :attempt %}))
                                                                                       run/*test-timeout!* #(log-test-timeout! slot timed-out-frame %)
                                                                                       run/*test-start!* (bound-fn [test-name] (log! slot (str "test started " test-name)))
                                                                                       run/*show-test-output* (boolean (get-in state [:options :show-test-output]))] (run/baseline (into {} (:targets state)) job (:options state)))))]
                            (log! slot (str "job completed " (pr-str job-id) " " (long (/ (- (System/nanoTime) started) 1e6)) " ms"))
                            (reply! :job-completed {:job-id job-id
                                                    :record (record-data record)
                                                    :work-ms (long (/ (- (System/nanoTime) started) 1e6))})
                            (update state :completed (fnil conj #{}) job-id))
                          (catch Exception e
                            (log-reason! slot (str "job failed " (pr-str job-id) ": ") (ex-message e) nil)
                            (reply! :job-completed (cond-> (merge (select-keys (ex-data e) [:baseline-trace :baseline-failure-kind :baseline-failed-test])
                                                                  {:job-id job-id
                                                                   :failure (ex-message e)
                                                                   :work-ms (long (/ (- (System/nanoTime) started) 1e6))
                                                                   :baseline-stages (:baseline-stages (ex-data e) {})})
                                                     @timed-out-frame (assoc :baseline-timeout-frame @timed-out-frame)))
                            (assoc state :phase :failed)))))
      :stop (do (log! slot "stop received") (reply! :stopped {}) (assoc state :phase :stopped))
      (throw (error/setup-error "Unexpected command in baseline worker.")))))

(defn loop!
  "Receive worker commands until stop, using the same steps as the sequential queue driver."
  [identity connection timeout-ms]
  (loop [state {:phase :new
                :identity identity}]
    (when-not (= :stopped (:phase state))
      (if-let [command (transport/receive! connection timeout-ms)]
        (recur (step state connection command))
        (throw (error/setup-error "Missing baseline worker command."))))))
