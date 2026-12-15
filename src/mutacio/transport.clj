(ns mutacio.transport
  "Exchange plain baseline messages independently of their connection."
  (:require [mutacio.error :as error])
  (:import (java.util.concurrent LinkedBlockingQueue TimeUnit)))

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

(defn job?
  "Return true for a baseline assignment with an explicit full inventory."
  [{:keys [type test-nss namespaces tests jobs]
    :as job}]
  (and (map? job) (vector? test-nss) (every? symbol? test-nss)
       (case type
         :namespaces (and (vector? namespaces) (every? (set test-nss) namespaces))
         :tests (and (vector? tests) (every? qualified-symbol? tests) (every? (set test-nss) (map (comp symbol namespace) tests)) (<= (count (set (map namespace tests))) 1))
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
          :loaded (or (nil? failure) (string? failure))
          :snapshot true
          :baseline-job (and (some? job-id) (job? (:job message)) (= job-id (get-in message [:job :id])))
          :job-started (some? job-id)
          :job-retrying (and (some? job-id) (contains? #{2 3} (:attempt message)))
          :job-completed (and (some? job-id) (if (contains? message :failure) (and (string? failure) (not (contains? message :record))) (and (baseline-record? (:record message)) (nat-int? (:work-ms message)))))
          :stop true
          :stopped true
          false))
    (throw (error/setup-error "Invalid baseline worker message.")))
  message)

(def identity-keys [:run-id :worker :generation :input-fingerprint])

(defn message
  "Make a message with the connection's identity."
  [identity type payload]
  (merge (select-keys identity identity-keys) {:type type} payload))
