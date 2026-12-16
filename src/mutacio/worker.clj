(ns mutacio.worker
  "Load a baseline inventory and execute assigned jobs through a transport."
  (:require [clojure.java.io :as io] [clojure.string :as str] [mutacio.cache :as cache] [mutacio.error :as error] [mutacio.run :as run] [mutacio.transport :as transport]))

(defn input-fingerprint
  "Hash ordered targets, test namespaces, source bytes and result options."
  [targets test-nss options]
  (binding [*print-length* nil *print-level* nil *print-meta* false *print-dup* false *print-readably* true
            ; mutate: skip false: either fixed way of printing namespaced maps gives both ends the same hash
            *print-namespace-maps* false]
    (let [targets (mapv (fn [[n defs]] [n (vec defs)]) targets) test-nss (vec test-nss)]
      (cache/text-hash (pr-str [targets test-nss options (mapv (fn [n] (let [path (-> (str n) (str/replace "-" "_") (str/replace "." "/")) resource (some io/resource [(str path ".clj") (str path ".cljc")])] [n (when resource (cache/text-hash (slurp resource)))])) (concat (map first targets) test-nss))])))))

(defn- load! [targets test-nss]
  (run/with-instrument-recording #(do (run! require (map first targets)) (run! require test-nss))))

(defn- record-data [record]
  (-> (select-keys record [:ms :note :retry-note :captured-functions :baseline-stages :baseline-recording-stages :baseline-failed-work-ms])
      (assoc :covered (select-keys (:covered record) [:tests :recorded :reached-outside :hooked? :test-count :test-ms]))))

(defn step
  "Handle one command and return the next worker state.

  A driver must not call this concurrently with another in-JVM worker: recording changes shared Vars."
  [state connection command]
  (let [{:keys [type targets test-nss options job job-id]} (transport/validate! command)
        identity (select-keys command transport/identity-keys)
        reply! #(transport/send! connection (transport/message identity %1 %2))]
    (when-not (= (:identity state) identity) (throw (error/setup-error "Wrong baseline worker identity or input fingerprint.")))
    (case type
      :init (do
              (when-not (= :new (:phase state)) (throw (error/setup-error "Baseline worker already initialized.")))
              (try
                (let [started (System/nanoTime)]
                  (load! targets test-nss)
                  (when-not (= (:input-fingerprint identity) (input-fingerprint targets test-nss options)) (throw (error/setup-error "Baseline worker inputs changed during loading.")))
                  (reply! :loaded {:load-ms (long (/ (- (System/nanoTime) started) 1e6))}))
                (assoc state :phase :loaded :targets targets :test-nss test-nss :options options)
                (catch Exception e (reply! :loaded {:failure (ex-message e)}) (assoc state :phase :failed))))
      :snapshot (do (when-not (= :loaded (:phase state)) (throw (error/setup-error "Baseline snapshot arrived before loading."))) (assoc state :phase :ready-for-baseline-job))
      :baseline-job (do
                      (when-not (and (= :ready-for-baseline-job (:phase state)) (= (:test-nss state) (:test-nss job)) (not (contains? (:completed state) job-id))) (throw (error/setup-error "Baseline job arrived before the snapshot, or repeated work.")))
                      (reply! :job-started {:job-id job-id})
                      (let [started (System/nanoTime)]
                        (try
                          (let [record (run/with-instrument-recording (fn [] (binding [run/*baseline-retry!* #(reply! :job-retrying {:job-id job-id
                                                                                                                                     :attempt %})
                                                                                       run/*show-test-output* (boolean (get-in state [:options :show-test-output]))] (run/baseline (into {} (:targets state)) job (:options state)))))]
                            (reply! :job-completed {:job-id job-id
                                                    :record (record-data record)
                                                    :work-ms (long (/ (- (System/nanoTime) started) 1e6))})
                            (update state :completed (fnil conj #{}) job-id))
                          (catch Exception e (reply! :job-completed {:job-id job-id
                                                                     :failure (ex-message e)
                                                                     :work-ms (long (/ (- (System/nanoTime) started) 1e6))
                                                                     :baseline-stages (:baseline-stages (ex-data e) {})}) (assoc state :phase :failed)))))
      :stop (do (reply! :stopped {}) (assoc state :phase :stopped))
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
