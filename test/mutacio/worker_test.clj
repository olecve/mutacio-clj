(ns mutacio.worker-test
  (:require [clojure.java.io :as io] [clojure.test :refer [deftest is]] [mutacio.fixtures :as fixtures] [mutacio.run :as run] [mutacio.transport :as transport] [mutacio.worker :as worker]))

(def ^:private options {:timeout nil
                        :all-tests false
                        :show-test-output false})
(defn- identity-fields [] {:run-id "run"
                           :worker 1
                           :generation 1
                           :input-fingerprint (worker/input-fingerprint [] [] options)})
(defn- record [] {:ms 1
                  :covered {:tests {}
                            :recorded #{}
                            :reached-outside #{}
                            :hooked? false
                            :test-ms {}
                            :test-count 0}})
(defn- command [identity type payload] (transport/message identity type payload))

(deftest worker-loop-loads-waits-runs-assigned-work-and-stops
  (let [[main connection] (transport/queue-pair) identity (identity-fields) assigned (assoc (run/namespace-job []) :id 0) calls (atom []) recording (atom 0)]
    (doseq [[type payload] [[:init {:targets []
                                    :test-nss []
                                    :options options}] [:snapshot {}] [:baseline-job {:job-id 0
                                                                                      :job assigned}] [:stop {}]]]
      (transport/send! main (command identity type payload)))
    (with-redefs [run/with-instrument-recording (fn [f] (swap! recording inc) (f)) run/baseline (fn [& args] (swap! calls conj args) (record))]
      (worker/loop! identity connection 1))
    (let [replies (repeatedly 4 #(transport/receive! main 1))]
      (is (= [:loaded :job-started :job-completed :stopped] (mapv :type replies)))
      (is (every? #(= identity (select-keys % transport/identity-keys)) replies))
      (is (= (record) (:record (nth replies 2)))))
    (is (= 2 @recording))
    (is (= [[{} assigned options]] @calls))))

(deftest worker-waits-are-bounded
  (let [[_ connection] (transport/queue-pair)]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Missing" (worker/loop! (identity-fields) connection 1)))))

(deftest worker-rejects-work-before-the-snapshot
  (let [[_ connection] (transport/queue-pair) identity (identity-fields) job (assoc (run/namespace-job []) :id 0)]
    (doseq [phase [:new :loaded :failed :stopped]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"before the snapshot" (worker/step {:phase phase
                                                                                            :identity identity} connection (command identity :baseline-job {:job-id 0
                                                                                                                                                            :job job})))))))

(deftest worker-rejects-a-wrong-connection-identity
  (let [[_ connection] (transport/queue-pair) identity (identity-fields)]
    (doseq [[key value] [[:run-id "other"] [:worker 2] [:generation 2] [:input-fingerprint "other"]]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"identity" (worker/step {:phase :loaded
                                                                                 :identity identity} connection (command (assoc identity key value) :snapshot {})))))))

(deftest loading-failure-is-setup-data
  (let [[main connection] (transport/queue-pair) identity (identity-fields)]
    (with-redefs [run/with-instrument-recording (fn [_] (throw (ex-info "load failed" {})))]
      (is (= :failed (:phase (worker/step {:phase :new
                                           :identity identity} connection (command identity :init {:targets []
                                                                                                   :test-nss []
                                                                                                   :options options}))))))
    (is (= "load failed" (:failure (transport/receive! main 1))))))

(deftest worker-checks-inputs-after-loading
  (let [[main connection] (transport/queue-pair) identity (assoc (identity-fields) :input-fingerprint "wrong")]
    (with-redefs [run/with-instrument-recording (fn [f] (f))]
      (is (= :failed (:phase (worker/step {:phase :new
                                           :identity identity} connection (command identity :init {:targets []
                                                                                                   :test-nss []
                                                                                                   :options options}))))))
    (is (re-find #"inputs changed" (:failure (transport/receive! main 1))))))

(deftest worker-rejects-a-repeated-job-and-a-different-inventory
  (let [[_ connection] (transport/queue-pair) identity (identity-fields) job (assoc (run/namespace-job []) :id 0)]
    (doseq [state [{:test-nss []
                    :completed #{0}} {:test-nss '[other]}]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"before the snapshot" (worker/step (merge {:phase :ready-for-baseline-job
                                                                                                   :identity identity} state) connection (command identity :baseline-job {:job-id 0
                                                                                                                                                                          :job job})))))))

(deftest fingerprint-checks-source-bytes-load-order-and-result-options
  (fixtures/with-temp-dir
    (fn [root]
      (let [file (io/file root "source.cljc") targets '[[app.core ["f"]] [app.other ["g"]]] nss '[app.core-test app.other-test]]
        (spit file "first")
        (with-redefs [io/resource #(when (= "app/core.cljc" %) file)]
          (let [first-hash (worker/input-fingerprint targets nss options)]
            (is (not= first-hash (worker/input-fingerprint (vec (reverse targets)) nss options)))
            (is (not= first-hash (worker/input-fingerprint targets (vec (reverse nss)) options)))
            (is (not= first-hash (worker/input-fingerprint targets nss (assoc options :all-tests true))))
            (spit file "second")
            (is (not= first-hash (worker/input-fingerprint targets nss options)))))))))

(deftest failed-job-sends-setup-failure-and-waits-for-stop
  (let [[main connection] (transport/queue-pair) identity (identity-fields) job (assoc (run/namespace-job []) :id 0)]
    (with-redefs [run/with-instrument-recording (fn [f] (f)) run/baseline (fn [& _] (throw (ex-info "plain failed" {})))]
      (let [state (worker/step {:phase :ready-for-baseline-job
                                :identity identity
                                :targets []
                                :test-nss []
                                :options options} connection (command identity :baseline-job {:job-id 0
                                                                                              :job job}))]
        (is (= :failed (:phase state)))
        (is (= :job-started (:type (transport/receive! main 1))))
        (let [reply (transport/receive! main 1)] (is (= "plain failed" (:failure reply))) (is (not (contains? reply :record))))
        (is (= :stopped (:phase (worker/step state connection (command identity :stop {})))))))))

(deftest fingerprint-ignores-ambient-printing-settings
  (fixtures/with-temp-dir
    (fn [root]
      (let [file (io/file root "source.clj") targets (with-meta '[[app.core ["f"]]] {:extra true})]
        (spit file "first")
        (with-redefs [io/resource #(when (= "app/core.clj" %) file)]
          (let [expected (worker/input-fingerprint targets [] options)]
            (doseq [settings [{#'*print-length* 1} {#'*print-level* 1} {#'*print-meta* true}
                              {#'*print-dup* true} {#'*print-readably* false} {#'*print-namespace-maps* true}]]
              (with-bindings settings
                (is (= expected (worker/input-fingerprint targets [] options)))))
            (binding [*print-length* 1 *print-level* 1]
              (let [before (worker/input-fingerprint targets [] options)]
                (spit file "second")
                (is (not= before (worker/input-fingerprint targets [] options)))))))))))

(deftest fingerprint-normalizes-ordered-collections
  (with-redefs [io/resource (constantly nil)]
    (is (= (worker/input-fingerprint '((app.core ("f" "g"))) '(app.test) options)
           (worker/input-fingerprint '[[app.core ["f" "g"]]] '[app.test] options)))))

(deftest worker-announces-both-permitted-retries-before-the-next-work
  (let [[main connection] (transport/queue-pair) identity (identity-fields) job (assoc (run/namespace-job []) :id 0)]
    (with-redefs [run/coverage (fn [& _] {:outcome :failed
                                          :output "recording failed"
                                          :test-count 0})]
      (worker/step {:phase :ready-for-baseline-job
                    :identity identity
                    :targets []
                    :test-nss []
                    :options options}
                   connection (command identity :baseline-job {:job-id 0
                                                               :job job})))
    (let [replies (repeatedly 4 #(transport/receive! main 1))]
      (is (= [:job-started :job-retrying :job-retrying :job-completed] (mapv :type replies)))
      (is (= [2 3] (mapv :attempt (take 2 (rest replies)))))
      (is (every? #(= 0 (:job-id %)) replies))
      (is (string? (get-in (last replies) [:record :note]))))))

(deftest fingerprint-ignores-namespace-metadata
  (with-redefs [io/resource (constantly nil)]
    (is (= (worker/input-fingerprint '[[app ["f"]]] '[app-test] options)
           (worker/input-fingerprint [[(with-meta 'app {:origin :target}) ["f"]]]
                                     [(with-meta 'app-test {:origin :test})] options)))))

(deftest fingerprint-distinguishes-structured-string-inputs
  (with-redefs [io/resource (constantly nil)]
    (is (not= (worker/input-fingerprint '[[app ["a b"]]] [] options)
              (worker/input-fingerprint '[[app ["a" "b"]]] [] options)))))

(deftest worker-projects-the-record-instead-of-sending-runtime-state
  (let [[main connection] (transport/queue-pair) identity (identity-fields) job (assoc (run/namespace-job []) :id 0)]
    (with-redefs [run/with-instrument-recording (fn [f] (f)) run/baseline (fn [& _] (-> (record) (assoc :snapshot (atom {}) :thread (Thread.)) (assoc-in [:covered :runtime] (Object.))))]
      (worker/step {:phase :ready-for-baseline-job
                    :identity identity
                    :targets []
                    :test-nss []
                    :options options} connection (command identity :baseline-job {:job-id 0
                                                                                  :job job})))
    (is (= :job-started (:type (transport/receive! main 1))))
    (let [reply (transport/receive! main 1)]
      (is (= (record) (:record reply)))
      (is (transport/plain? reply))
      (is (= reply (transport/validate! reply))))))

(deftest worker-reports-load-time-and-keeps-all-portable-record-fields
  (let [[main connection] (transport/queue-pair) identity (identity-fields)
        job (assoc (run/namespace-job []) :id 0)
        portable (assoc (record) :note "plain" :retry-note "retry" :captured-functions [['app/f 'other/g]]
                        :baseline-stages {:tests-ms 2} :baseline-recording-stages {:wrap-ms 1})]
    (with-redefs [run/with-instrument-recording (fn [f] (f))
                  run/baseline (fn [& _] (assoc portable :thread (Thread.)))]
      (let [loaded (worker/step {:phase :new
                                 :identity identity} connection
                                (command identity :init {:targets []
                                                         :test-nss []
                                                         :options options}))
            reply (transport/receive! main 20)]
        (is (= :loaded (:phase loaded)))
        (is (= :loaded (:type reply)))
        (is (nat-int? (:load-ms reply)))
        (worker/step (assoc loaded :phase :ready-for-baseline-job) connection (command identity :baseline-job {:job-id 0
                                                                                                               :job job}))
        (is (= :job-started (:type (transport/receive! main 20))))
        (let [completed (transport/receive! main 20)]
          (is (= portable (:record completed)))
          (is (nat-int? (:work-ms completed)))
          (is (= completed (transport/validate! completed))))))))

(deftest failed-jobs-send-work-and-phase-times-without-a-record
  (let [[main connection] (transport/queue-pair) identity (identity-fields) job (assoc (run/namespace-job []) :id 0)]
    (with-redefs [run/with-instrument-recording (fn [f] (f))
                  run/baseline (fn [& _] (throw (ex-info "failed" {:baseline-stages {:failed-work-ms 9}})))]
      (worker/step {:phase :ready-for-baseline-job
                    :identity identity
                    :targets []
                    :test-nss []
                    :options options}
                   connection (command identity :baseline-job {:job-id 0
                                                               :job job})))
    (is (= :job-started (:type (transport/receive! main 10))))
    (let [reply (transport/validate! (transport/receive! main 10))]
      (is (= {:failed-work-ms 9} (:baseline-stages reply)))
      (is (nat-int? (:work-ms reply)))
      (is (not (contains? reply :record)))
      (doseq [fields [{:work-ms -1} {:work-ms "9"} {:baseline-stages []} {:baseline-stages {:failed-work-ms -1}} {:baseline-stages {:failed-work-ms 1.5}}]]
        (is (thrown? clojure.lang.ExceptionInfo (transport/validate! (merge reply fields))))))))

(deftest accepted-records-and-stop-replies-validate-separate-work-times
  (let [identity (identity-fields)
        completed (command identity :job-completed {:job-id 0
                                                    :work-ms 9
                                                    :record (assoc (record) :baseline-failed-work-ms 7)})
        stopped (command identity :stopped {:resource-waits {:core-wait-ms 1
                                                             :machine-wait-ms 2}})]
    (is (= completed (transport/validate! completed)))
    (is (= stopped (transport/validate! stopped)))
    (doseq [bad [-1 "7"]]
      (is (thrown? clojure.lang.ExceptionInfo (transport/validate! (assoc-in completed [:record :baseline-failed-work-ms] bad)))))
    (doseq [bad [[] {:core-wait-ms -1} {:machine-wait-ms 0.5}]]
      (is (thrown? clojure.lang.ExceptionInfo (transport/validate! (assoc stopped :resource-waits bad)))))))
