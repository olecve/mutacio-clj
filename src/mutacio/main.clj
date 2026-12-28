(ns mutacio.main
  "Run mutation testing from the command line: plant one bug in a namespace at a time, and check its tests notice.

  docs/mutation-testing.md explains how it works, and docs/reference.md lists every option and outcome."
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.pprint :as pprint]
   [clojure.string :as str]
   [clojure.tools.cli :as cli]
   [mutacio.apply :as apply]
   [mutacio.cache :as cache]
   [mutacio.error :as error]
   [mutacio.forms :as forms]
   [mutacio.git :as git]
   [mutacio.guard :as guard]
   [mutacio.lock :as lock]
   [mutacio.output :as output]
   [mutacio.progress :as progress]
   [mutacio.report :as report]
   [mutacio.run :as run]
   [mutacio.socket-worker :as socket-worker]
   [mutacio.transport :as transport]
   [mutacio.worker :as worker])
  (:import
   (java.io File IOException)
   (java.lang ProcessBuilder$Redirect)
   (java.lang.management ManagementFactory)
   (java.nio.file LinkOption)
   (java.time Instant)
   (java.util Locale)
   (java.util.concurrent TimeUnit))
  (:gen-class))

(defn- source-file [ns-sym]
  (let [path (-> (name ns-sym) (str/replace "-" "_") (str/replace "." "/"))]
    (or (some #(some-> (io/resource (str path %)) io/file) [".clj" ".cljc"])
        (throw (error/setup-error (str "No source for " ns-sym " on the classpath."))))))

(defn- counted
  "Return `n` and `noun`, with an s for any number but 1, such as \"3 mutants\"."
  [n noun]
  (str n " " noun (when (not= 1 n) "s")))

(defn mutants-of
  "Return the mutants of the text `source` that have the `ids`, in the order of `ids`, as [[cache/with-ids]] names them.

  Another JVM that reads the same source finds the same mutants by their ids, since an id holds
  the definition, the line, the column and the swap. An id that no mutant of `source` has stops
  the run with a setup error."
  [source ids]
  (let [by-id (->> (forms/scope source {}) :selected cache/with-ids (into {} (map (juxt :id identity))))]
    (mapv #(or (by-id %)
               (throw (error/setup-error (str "No mutant " % " in the source."))))
          ids)))

(defn prepare-source
  "Read the scope and cache of `source`, and decide whether its target needs a baseline."
  [file source {:keys [defs since cache fresh baseline-command iterate]}]
  (let [started (System/nanoTime)
        lines (when since (git/lines-since file since))
        {:keys [selected ignored unused-markers]
         top-forms :forms
         :as scope}
        (forms/scope source {:defs defs
                             :lines lines})
        selected (cache/with-ids selected)
        ignored (cache/with-ids ignored)
        _ (doseq [marker unused-markers]
            (println (str "Warning: the skip marker on " marker " matches no mutant; remove it or fix its operator.")))
        store (cache/open! (assoc (when (seq selected) cache)
                                  :current-places #(->> top-forms
                                                        forms/mutants
                                                        cache/with-ids
                                                        (into {} (map (juxt :place :id))))
                                  :fresh fresh
                                  :baseline-command baseline-command
                                  :iterate iterate))
        plan (cache/plan-run store selected)
        to-run (:to-run plan)
        def-names (distinct (map :def selected))
        baseline? (and (seq selected) (or (seq to-run) (= :iterate (:mode store))))]
    (merge scope plan {:prepare-ms (Math/round (/ (- (System/nanoTime) started) 1e6))
                       :selected selected
                       :ignored ignored
                       :store store
                       :def-names def-names
                       :baseline? baseline?})))

(defn- reusable-baseline [targets test-nss {:keys [cache-root root]} options]
  (when cache-root
    (try
      (let [inputs (assoc-in (cache/baseline-inputs root test-nss options) [:key :targets] (vec targets))
            file (cache/baseline-file cache-root (:key inputs))
            old (cache/read-baseline file)]
        {:inputs inputs
         :file file
         :old (when (= (:key inputs) (:key old)) old)})
      (catch Exception e
        (println (str "Warning: the baseline key could not be made, so the run uses a full baseline: " (ex-message e)))))))

(defn baseline-job-traces
  "Collect the worker identity and test trace from each baseline reply."
  [replies]
  (mapv (fn [reply]
          (assoc (select-keys reply [:worker :generation :job-id])
                 :baseline-trace (or (:baseline-trace reply) (get-in reply [:record :baseline-trace])))) replies))

(defn baseline-state
  "Accept one validated worker reply, keeping assignment and generation ownership in main."
  [state reply]
  (let [{:keys [type worker generation run-id input-fingerprint job-id failure]} (transport/validate! reply)
        identity (get-in state [:workers worker])
        assigned (get-in state [:assignments job-id])]
    (cond
      (or (not= run-id (:run-id state)) (nil? identity) (not= generation (:generation identity))) state
      (not= input-fingerprint (:input-fingerprint identity)) (throw (error/setup-error "Wrong baseline input fingerprint."))
      (= :loaded type) (if (contains? (:loaded state) worker)
                         state
                         (do (when-not (= :loading (:phase state)) (throw (error/setup-error "Unexpected baseline load reply.")))
                             (when failure (throw (error/setup-error (str "Baseline worker " worker " failed to load: " failure))))
                             (let [state (-> state (update :loaded conj worker) (update-in [:worker-times worker] merge (select-keys reply [:load-ms :started-at-ms :ready-at-ms])))]
                               (cond-> state (= (-> state :workers keys set) (:loaded state)) (assoc :phase :loaded)))))
      (= :stopped type) (if (= :stopping (:phase state)) (-> state (update :stopped conj worker) (update-in [:worker-times worker] merge (select-keys reply [:transport-times :lock-ms :resource-waits]))) (throw (error/setup-error "Unexpected baseline stop reply.")))
      (contains? #{:job-started :job-retrying :job-completed} type)
      (cond
        (or (not= identity assigned) (not (contains? (:dispatched state) job-id)) (contains? (:records state) job-id)) state
        (not= :running (:phase state)) (throw (error/setup-error "Baseline job reply arrived before dispatch."))
        (= :job-started type) (update state :started conj job-id)
        (= :job-retrying type) (if (and (contains? (:started state) job-id) (= (:attempt reply) (inc (get-in state [:attempts job-id]))))
                                 (assoc-in state [:attempts job-id] (:attempt reply))
                                 state)
        :else (do
                (when-not (contains? (:started state) job-id) (throw (error/setup-error "Baseline job completed without starting.")))
                (when failure (throw (ex-info (str "Baseline job " job-id " failed: " failure
                                                   " (worker " worker ", generation " generation ")")
                                              (merge (select-keys reply [:baseline-failure-kind :baseline-failed-test :baseline-timeout-frame])
                                                     {::error/setup true
                                                      :baseline-job-times (-> state :records vals vec (conj reply) baseline-job-traces)
                                                      :baseline-stages (:baseline-stages reply)
                                                      :baseline-failed-work-ms (:work-ms reply)}))))
                (let [state (assoc-in state [:records job-id] reply)]
                  (cond-> state (= (->> state :jobs (map :id) set) (-> state :records keys set)) (assoc :phase :ready-to-merge)))))
      :else (throw (error/setup-error "Unexpected reply in baseline coordinator.")))))

(defn- baseline-options [options]
  (cond-> {:timeout (:timeout options)
           :all-tests (boolean (:all-tests options))
           :show-test-output (boolean (:show-test-output options))}
    (:baseline-timeout options) (assoc :baseline-timeout (:baseline-timeout options))))

(defn merge-baseline-replies
  "Merge accepted baseline replies within the total time limit."
  [inventory jobs replies options]
  (let [records (mapv (fn [reply] {:id (:job-id reply)
                                   :baseline (:record reply)}) replies)
        accepted-ms (reduce + 0 (map (comp :ms :record) replies))]
    (when (<= (run/baseline-timeout-ms options) accepted-ms)
      (throw (error/setup-error (run/baseline-timeout-message options))))
    (run/merge-baselines inventory jobs records {:timeout-ms (:timeout options)
                                                 :baseline-timeout (:baseline-timeout options)})))

(defn worker-operation
  "Call `f` and add worker details to any failure when available."
  [w f]
  (try (f)
       (catch Exception e
         (throw (if (:diagnostics w) (socket-worker/worker-failure w e) e)))))

(defn- diagnosed-sender [send! load-ms job-ms stop-ms]
  (fn [w type payload stage until]
    (case type
      :init (socket-worker/phase! w :load load-ms nil)
      :baseline-job (socket-worker/phase! w :job job-ms (:job-id payload))
      :stop (socket-worker/phase! w :stop stop-ms (some-> w :diagnostics deref :job-id))
      nil)
    (worker-operation w #(send! w type payload stage until))))

(defn diagnosed-receiver
  "Wrap a receiver to track worker failures and changes to the job deadline."
  [receive!]
  (fn [w stage until wait-ms job-id poll-ms]
    (worker-operation w
                      #(let [next-until (receive! w stage until wait-ms job-id poll-ms)]
                         (when (not= until next-until) (socket-worker/phase! w :job wait-ms job-id))
                         next-until))))

(defn baseline-work-failure
  "Keep completed baseline times and worker details with the original failure."
  ([e result]
   (ex-info (ex-message e)
            (merge (select-keys result [:baseline-job-times :baseline-worker-times])
                   (ex-data e)) e))
  ([e result state identities]
   (baseline-work-failure e (assoc result :baseline-worker-times
                                   (mapv (fn [identity] (merge identity (get-in state [:worker-times (:worker identity)]))) identities)))))

(defn- baseline-loop*
  "Coordinate baseline workers through transports, returning only a complete merged baseline.

  Each worker is {:identity plain-identity :connection transport}. A queue driver also supplies
  :advance!, which handles exactly one command synchronously. Socket workers need no driver.
  `snapshot!` runs after every load reply and before any snapshot permission or job is sent.
  Main supplies ::baseline-guard-check! to approve the handoff after merge and worker stop."
  [targets test-nss options workers snapshot! hints stages]
  (let [targets (mapv (fn [[n defs]] [n (vec defs)]) targets)
        test-nss (vec test-nss)
        result (atom nil)
        failed? (atom false)
        stop-failure (atom nil)
        stop-deadlines (atom {})
        identities (mapv :identity workers)
        state (atom {:phase :loading
                     ; mutate: skip first: all worker identities name the same run
                     :run-id (:run-id (first identities))
                     :workers (into {} (map (juxt :worker identity)) identities)
                     :loaded #{}
                     :stopped #{}
                     :attempts {}
                     :assignments {}
                     :dispatched #{}
                     :started #{}
                     :records {}})
        load-wait-ms (get options ::load-wait-ms (get options ::transport-wait-ms 300000))
        job-wait-ms (get options ::job-wait-ms (get options ::transport-wait-ms (+ (run/baseline-timeout-ms options) 10000)))
        stop-wait-ms (get options ::stop-wait-ms (get options ::transport-wait-ms 10000))
        now (get options ::nano-time #(System/nanoTime))
        deadline (fn [wait-ms] (+ (now) (.toNanos TimeUnit/MILLISECONDS wait-ms)))
        send! (fn [{:keys [identity connection advance!]} type payload stage until]
                (run/time-stage! stages :dispatch-ms #(binding [transport/*send-deadline-ns* until]
                                                        (transport/send! connection (transport/message identity type payload))))
                (when advance! (run/time-stage! stages stage advance!)))
        receive! (fn [{:keys [connection identity]} stage until wait-ms job-id poll-ms]
                   ; mutate: skip 0: clamping expired nanoseconds to zero or one gives zero whole milliseconds
                   (let [left (.toMillis TimeUnit/NANOSECONDS (max 0 (- until (now))))
                         allowance (min left poll-ms)
                         reply (when (pos? allowance) (run/time-stage! stages stage #(transport/receive! connection allowance)))
                         attempt (get-in @state [:attempts job-id])]
                     (when (or (>= (now) until) (and (nil? reply) (= allowance left)))
                       (throw (error/setup-error (str "A baseline worker or job is missing during " (name stage) "."))))
                     (when reply
                       (run/time-stage! stages :state-ms #(swap! state (fn [current] (when-not (= (:worker identity) (:worker reply)) (throw (error/setup-error "Wrong baseline worker slot on this transport."))) (baseline-state current reply)))))
                     (if (= attempt (get-in @state [:attempts job-id])) until (deadline wait-ms))))
        send! (diagnosed-sender send! load-wait-ms job-wait-ms stop-wait-ms)
        receive! (diagnosed-receiver receive!)
        await! (fn [w done? stage until wait-ms job-id]
                 (loop [until until]
                   (when-not (done? @state)
                     (recur (receive! w stage until wait-ms job-id Long/MAX_VALUE)))))]
    (try
      (let [until (get options ::load-deadline-ns (deadline load-wait-ms))]
        (doseq [w workers]
          (send! w :init {:targets targets
                          :test-nss test-nss
                          :options (baseline-options options)}
                 :worker-load-ms until)
          (when (:advance! w)
            (await! w #(contains? (:loaded %) (get-in w [:identity :worker])) :worker-load-ms (deadline load-wait-ms) load-wait-ms nil)))
        (doseq [w workers :when (not (:advance! w))]
          (await! w #(contains? (:loaded %) (get-in w [:identity :worker])) :worker-load-ms until load-wait-ms nil)))
      (when-not (= :loaded (:phase @state)) (throw (error/setup-error "The baseline load barrier is incomplete.")))
      (snapshot!)
      (doseq [w workers] (send! w :snapshot {} :state-ms (deadline stop-wait-ms)))
      (let [plan (or (::baseline-plan options) (run/plan-jobs test-nss (count workers) hints))
            jobs (:jobs plan)
            _ (swap! stages #(merge-with + % (:baseline-stages plan)))
            inventory (run/time-stage! stages :inventory-ms #(run/test-inventory test-nss))]
        (run/time-stage! stages :state-ms #(swap! state assoc :phase :ready-for-baseline-job :jobs jobs :assignments (into {} (map (fn [job w] [(:id job) (:identity w)]) jobs (cycle workers)))))
        (let [pending (group-by #(get-in @state [:assignments (:id %) :worker]) jobs)
              active (atom {})
              dispatch! (fn [w remaining]
                          (when-let [job (first remaining)]
                            (run/time-stage! stages :state-ms #(swap! state (fn [s] (-> s (assoc :phase :running) (update :dispatched conj (:id job)) (assoc-in [:attempts (:id job)] 1)))))
                            (let [until (deadline job-wait-ms)]
                              (send! w :baseline-job {:job-id (:id job)
                                                      :job job}
                                     :jobs-ms until)
                              (when (:advance! w)
                                (await! w #(contains? (:records %) (:id job)) :jobs-ms (deadline job-wait-ms) job-wait-ms (:id job)))
                              (swap! active assoc (get-in w [:identity :worker]) {:job job
                                                                                  :later (next remaining)
                                                                                  :until until}))))]
          (doseq [w workers] (dispatch! w (get pending (get-in w [:identity :worker]))))
          (while (seq @active)
            (doseq [w workers
                    :let [slot (get-in w [:identity :worker])]
                    :when (contains? @active slot)]
              (let [{:keys [job later until]} (get @active slot)
                    until (if (contains? (:records @state) (:id job)) until
                              (receive! w :jobs-ms until job-wait-ms (:id job)
                                        (if (= 1 (count @active)) Long/MAX_VALUE (get options ::event-wait-ms
                                                                                      ; mutate: skip 20: the poll interval changes only how soon main sees another worker's reply
                                                                                      20))))]
                (if (contains? (:records @state) (:id job))
                  (do (swap! active dissoc slot) (dispatch! w later))
                  (swap! active assoc-in [slot :until] until))))))
        (when-not (= :ready-to-merge (:phase @state)) (throw (error/setup-error "The baseline assignment manifest is incomplete.")))
        (let [replies (mapv #(get-in @state [:records (:id %)]) jobs)
              merged (run/time-stage! stages :merge-ms #(merge-baseline-replies inventory jobs replies options))
              provenance (fn [reply] (select-keys reply [:run-id :worker :generation :job-id :input-fingerprint]))]
          (run/time-stage! stages :state-ms #(swap! state assoc :phase :merged))
          (reset! result (assoc merged :baseline-stages @stages
                                :baseline-timing-hints? (:baseline-timing-hints? plan)
                                :capture-provenance (mapv #(assoc (provenance %) :id (:job-id %) :captured-functions (get-in % [:record :captured-functions])) replies)
                                :baseline-job-times (mapv (fn [{:keys [job-id record work-ms]
                                                                :as reply}]
                                                            (merge (provenance reply) {:id job-id
                                                                                       :work-ms work-ms
                                                                                       :accepted-ms (long (:ms record))
                                                                                       :failed-work-ms (:baseline-failed-work-ms record 0)
                                                                                       :baseline-trace (:baseline-trace record)
                                                                                       :stages (into {} (map (fn [[k v]] [k (long v)])) (:baseline-stages record))
                                                                                       :recording-stages (into {} (map (fn [[k v]] [k (long v)])) (:baseline-recording-stages record))})) replies)))))
      (catch Exception e
        (reset! failed? true)
        (throw (ex-info (str (ex-message e) " Baseline phase: " (name (:phase @state))
                             "; pending jobs: " (pr-str (remove (-> @state :records keys set) (:dispatched @state))) ".")
                        (assoc (ex-data e)
                               :baseline-job-times (or (:baseline-job-times (ex-data e)) (-> @state :records vals baseline-job-traces))
                               :baseline-worker-times (mapv (fn [identity] (merge identity (get-in @state [:worker-times (:worker identity)]))) identities)
                               :baseline-failed-work-ms (long (get @stages :jobs-ms 0))) e)))
      (finally
        (run/time-stage! stages :state-ms #(swap! state assoc :phase :stopping))
        (doseq [w workers]
          (run/time-stage! stages :state-ms #(swap! stop-deadlines assoc (get-in w [:identity :worker]) (deadline stop-wait-ms)))
          ;; The process scope handles failures without another protocol write wait.
          (when-not (and @failed? (:process w))
            (try (send! w :stop {} :worker-stop-ms (get @stop-deadlines (get-in w [:identity :worker])))
                 (when (:advance! w)
                   (swap! stop-deadlines assoc (get-in w [:identity :worker]) (deadline stop-wait-ms))
                   (await! w #(contains? (:stopped %) (get-in w [:identity :worker])) :worker-stop-ms (get @stop-deadlines (get-in w [:identity :worker])) stop-wait-ms nil))
                 (catch Exception e (when-not @failed? (compare-and-set! stop-failure nil e))))))
        (when-let [e (some-> @stop-failure (baseline-work-failure @result @state identities))]
          (throw (ex-info (ex-message e) (assoc (ex-data e) ::error/setup true
                                                :baseline-failed-work-ms (long (get @stages :jobs-ms 0))) e)))))
    (try
      (doseq [w workers]
        (let [slot (get-in w [:identity :worker])]
          (await! w #(contains? (:stopped %) slot) :worker-stop-ms (get @stop-deadlines slot) stop-wait-ms nil)
          (when (:process w)
            (swap! state assoc-in [:worker-times slot :stop-ms]
                   (long (/ (- (now) (- (get @stop-deadlines slot) (.toNanos TimeUnit/MILLISECONDS stop-wait-ms))) 1e6))))))
      (when-let [check! (::baseline-guard-check! options)]
        (check!)
        (run/time-stage! stages :state-ms #(swap! state assoc :phase :ready-for-mutants)))
      (catch Exception e (throw (baseline-work-failure e @result @state identities))))
    (cond-> (assoc @result :baseline-stages @stages)
      (some :transport-times (vals (:worker-times @state))) (assoc :baseline-worker-times (mapv (fn [identity] (merge identity (get-in @state [:worker-times (:worker identity)]))) identities)))))

(defn baseline-loop
  "Coordinate baseline workers through transports, returning only a complete merged baseline.

  Each worker is {:identity plain-identity :connection transport}. A queue driver also supplies
  :advance!, which handles exactly one command synchronously. Socket workers need no driver.
  `snapshot!` runs after every load reply and before any snapshot permission or job is sent.
  Main supplies ::baseline-guard-check! to approve the handoff after merge and worker stop."
  [targets test-nss options workers snapshot! hints]
  (let [stages (atom {})]
    (run/with-failure-times stages
      #(baseline-loop* targets test-nss options workers snapshot! hints stages))))

(def ^:private in-jvm-wait-ms
  "Bound the reply wait after an in-JVM driver finishes its synchronous command.

  The driver queues every reply before this wait starts. Loads and jobs do not use this allowance."
  1000)

(defn in-jvm-baseline
  "Run the hidden baseline loop with `n` sequential queue workers.

  All loads and job commands are pumped one at a time on the caller, without worker threads.
  The socket transport can call [[baseline-loop]] with connections and no :advance! functions."
  [targets test-nss options n snapshot! hints]
  (when-not (pos-int? n) (throw (error/setup-error "The baseline worker count must be positive.")))
  (let [setup-start (System/nanoTime)
        targets (mapv (fn [[n defs]] [n (vec defs)]) targets)
        test-nss (vec test-nss)
        result-options (baseline-options options)
        fingerprint (worker/input-fingerprint targets test-nss result-options)
        run-id (str (java.util.UUID/randomUUID))
        workers (mapv (fn [slot]
                        (let [[main worker-connection] (transport/queue-pair)
                              identity {:run-id run-id
                                        :worker slot
                                        :generation 1
                                        :input-fingerprint fingerprint}
                              state (atom {:phase :new
                                           :identity identity})]
                          {:identity identity
                           :connection main
                           ; mutate: skip 0: the driver queues a command before it polls, so either wait returns it
                           :advance! #(let [command (transport/receive! worker-connection 0)] (when-not command (throw (error/setup-error "Missing queued baseline command."))) (swap! state worker/step worker-connection command))})) (range 1 (inc n)))
        start-ms (long (/ (- (System/nanoTime) setup-start) 1e6))
        result (baseline-loop targets test-nss (merge {::load-wait-ms in-jvm-wait-ms
                                                       ::job-wait-ms in-jvm-wait-ms
                                                       ::stop-wait-ms in-jvm-wait-ms}
                                                      options) workers snapshot! hints)]
    (assoc result :baseline-stages (into {} (map (fn [[k v]] [k (long v)])) (assoc (:baseline-stages result) :worker-start-ms start-ms)))))

(declare this-jvm with-folder-lock)

(defn baseline-worker-count
  "Limit workers to the number of fixture-aware units in the loaded inventory."
  [test-nss requested]
  (min requested (->> test-nss
                      run/test-inventory
                      (map (fn [{:keys [tests whole?]}]
                             (if whole? 1 (count tests))))
                      (reduce + 0))))

(defn worker-limits
  "Return the worker time limits and cache folder from `options`."
  [options]
  {:cache-dir (:cache-dir options)
   ; mutate: skip 300000: one extra millisecond does not change the startup allowance
   :load-wait-ms (get options ::load-wait-ms 300000)
   ; mutate: skip 10000: one extra millisecond does not change the shutdown allowance
   :stop-wait-ms (get options ::stop-wait-ms 10000)
   ; mutate: skip 700000: one extra millisecond does not change the idle command allowance
   :command-wait-ms (get options ::command-wait-ms 700000)
   ; mutate: skip 10000: one extra millisecond does not change the dump allowance
   :dump-wait-ms (get options ::dump-wait-ms 10000)})

(defn with-baseline-resources
  "Call `f` with worker resources and keep their wait times on failure."
  [options n f]
  (try
    (lock/with-resources (assoc (select-keys options [:cores :core-wait-ms :machine-wait-ms]) :shares n) f)
    (catch Exception e
      (throw (ex-info (ex-message e) (assoc (ex-data e) :baseline-resource-locks (:resource-locks (ex-data e))) e)))))

(defn- parallel-baseline [targets test-nss options snapshot! hints]
  (let [n (or (::worker-count options) (baseline-worker-count test-nss (:jobs options)))
        targets (mapv (fn [[n defs]] [n (vec defs)]) targets)
        test-nss (vec test-nss)
        run-id (str (java.util.UUID/randomUUID))
        fingerprint (worker/input-fingerprint targets test-nss (baseline-options options))
        identities (mapv #(hash-map :run-id run-id :worker % :generation 1 :input-fingerprint fingerprint) (range 1 (inc n)))
        plan (run/plan-jobs test-nss (max 1 n) hints)
        stages (atom {})
        completed (atom nil)]
    (try
      (let [result (if (zero? n)
                     (do (snapshot!) (run/baseline (into {} targets) test-nss options))
                     (run/with-failure-times stages
                       #(with-baseline-resources options n
                          (fn [resources]
                            (swap! stages assoc :worker-lock-ms (reduce + 0 (keep (:resource-locks resources) [:core-wait-ms :machine-wait-ms])))
                            (socket-worker/with-workers (merge (this-jvm) resources {:folder-lock (:folder-lock options)}) identities (worker-limits options)
                              (fn [workers]
                                (reset! completed (baseline-loop targets test-nss
                                                                 (-> options
                                                                     (assoc ::baseline-plan plan ::load-deadline-ns (apply min (map :load-deadline-ns workers)))
                                                                     (dissoc ::baseline-guard-check!))
                                                                 workers snapshot! hints))))))))]
        (reset! completed result)
        (when-let [check! (::baseline-guard-check! options)] (check!))
        (-> result
            (assoc :baseline-worker-count n)
            (update :baseline-stages #(merge-with + % @stages))))
      (catch Exception e
        (throw (baseline-work-failure e @completed))))))

(defn socket-baseline
  "Run a baseline in real worker JVMs, acquiring folder ownership for a direct call."
  [targets test-nss options snapshot! hints]
  (if (:folder-lock options)
    (parallel-baseline targets test-nss options snapshot! hints)
    (with-folder-lock options #(parallel-baseline targets test-nss % snapshot! hints))))

(defn worker-baseline
  "Run the baseline with [[socket-baseline]] when `:jobs` is set, or with [[in-jvm-baseline]] otherwise."
  [targets test-nss options n snapshot! hints]
  (if (:jobs options)
    (socket-baseline targets test-nss options snapshot! hints)
    (in-jvm-baseline targets test-nss options n snapshot! hints)))

(defn- baseline-guard [root skipped ignored before old reused? jobs?]
  (let [skipped (guard/with-ignored skipped ignored)
        after (guard/snapshot root skipped)
        changed (when (and jobs? (not reused?)) (guard/changes root before after {}))
        _ (when (seq changed) (throw (error/setup-error (str "The baseline changed files in the project folder. If a test changed them, use private temporary folders or omit --jobs. If an editor or another program did, keep the changes and run again.\n" (guard/describe changed {})))))
        current (guard/start root skipped (if jobs? after before) after (some? ignored))]
    (cond-> (update current :created-folders into (filter #(= :folder (get @(:files current) %)) (:created-folders old)))
      reused? (update :hashes merge (:write-hashes old)))))

(defn- shared-baseline*
  "Reuse an exact baseline record, or run every test and store the calls, times and write allowances."
  [targets test-nss {:keys [timeout guard-root cache cache-dir fresh baseline-targets baseline-command]
                     :as options} stages]
  (let [baseline-start (System/nanoTime)
        loop? (and (or (:jobs options) (::baseline-workers options)) (not (:all-tests options)) (nil? timeout))
        options (assoc options :baseline-mode (if loop? :jobs :serial))
        worker-before (atom nil)
        worker-guard (atom nil)
        cache-root (or cache-dir (some-> cache :file io/file .getParentFile))
        state (when (or cache-dir (:root cache))
                (run/time-stage! stages :cache-key-ms #(reusable-baseline (or baseline-targets (keys targets)) test-nss {:cache-root cache-root
                                                                                                                         :root (or (:root cache) guard-root ".")}
                                                                          options)))
        write-check (when-let [old (:old state)]
                      (run/time-stage! stages :write-check-ms #(let [started (System/nanoTime)]
                                                                 {:matches? (and (or (and (not fresh) (nil? baseline-command))
                                                                                     (and baseline-command (= baseline-command (:baseline-command old))))
                                                                                 (or (not guard-root) (:guarded? old))
                                                                                 (guard/write-hashes-match? (or guard-root (:root cache) ".") (:write-hashes old))
                                                                                 (guard/created-folders-exist? (or guard-root (:root cache) ".") (:created-folders old)))
                                                                  :ms (Math/round (/ (- (System/nanoTime) started) 1e6))})))
        old (when (:matches? write-check) (:old state))
        reused? (some? old)
        worker-count (when (and (:jobs options) loop? (not reused?)) (baseline-worker-count test-nss (:jobs options)))
        options (cond-> options (some? worker-count) (assoc ::worker-count worker-count))
        never-entered (when guard-root (guard/skipped-dirs guard-root cache-root))
        loop-git-ignored (when (and loop? guard-root (not reused?)) (run/time-stage! stages :git-ignored-ms #(git/ignored-paths guard-root)))
        before-baseline (when (and guard-root (or reused? (not loop?))) (run/time-stage! stages :guard-snapshot-ms #(guard/snapshot guard-root (into never-entered (:folders guard/editor-files)))))
        _ (when (and (:jobs options) (not loop?))
            (println "Baseline: --jobs uses the serial baseline with -a or an explicit --timeout."))
        _ (if reused?
            (println (str "Baseline: reused the record of " (counted (get-in old [:covered :test-count]) "test") "."))
            (println (str "Baseline: " (counted (count (run/test-vars-of test-nss)) "test") " in "
                          (counted (count test-nss) "namespace")
                          (when (some? worker-count) (str ", using " (counted worker-count "worker")))
                          (when (< 1 (count targets)) (str ", for " (str/join ", " (keys targets))))
                          ", to record which tests call each function …")))
        _ (flush)
        record-targets (when-not reused? (run/time-stage! stages :record-targets-ms #(mapv (fn [n] [n (mapv str (keys (ns-interns n)))]) (or baseline-targets (keys targets)))))
        {:keys [ms retry-note]
         :as baseline} (or old (if loop?
                                 (worker-baseline record-targets test-nss (assoc options ::baseline-guard-check! #(when guard-root (reset! worker-guard (run/time-stage! stages :guard-start-ms (fn [] (baseline-guard guard-root never-entered loop-git-ignored @worker-before (:old state) false true)))))) (::baseline-workers options)
                                                  #(when guard-root (reset! worker-before (run/time-stage! stages :guard-snapshot-ms (fn [] (guard/snapshot guard-root (guard/with-ignored never-entered loop-git-ignored))))))
                                                  #(when state (cache/baseline-timing-hints cache-root (:inputs state))))
                                 (run/baseline (into {} record-targets) test-nss options)))
        before-baseline (or before-baseline @worker-before)
        git-ignored (when before-baseline (if (and loop? (not reused?)) loop-git-ignored (run/time-stage! stages :git-ignored-ms #(git/ignored-paths guard-root))))
        _ (when (and before-baseline (nil? git-ignored)) (println guard/no-git-note))
        file-guard (if (and loop? (not reused?)) @worker-guard
                       (when before-baseline (run/time-stage! stages :guard-start-ms #(baseline-guard guard-root never-entered git-ignored before-baseline (:old state) reused? false))))
        baseline (assoc baseline :write-hashes (:hashes file-guard {})
                        :created-folders (:created-folders file-guard #{})
                        :guarded? (some? file-guard)
                        :baseline-command baseline-command)
        _ (when (and state (not reused?)) (run/time-stage! stages :cache-write-ms #(cache/write-baseline! (:file state) (:inputs state) (dissoc baseline :baseline-stages :baseline-recording-stages))))
        baseline-ms (Math/round (/ (- (System/nanoTime) baseline-start) 1e6))
        _ (when retry-note (println retry-note))
        _ (when-not reused?
            (println (String/format Locale/ROOT "Baseline passed in %.1f s." (to-array [(/ baseline-ms 1000.0)])))
            (when-not (:note baseline)
              (some-> (run/capture-warning (:captured-functions baseline)) println))
            ((if loop? report/print-test-work-times report/print-test-times)
             (run/test-namespace-ms (get-in baseline [:covered :test-ms])) ms))]
    (cond-> (assoc baseline :guard (some-> file-guard (guard/with-outputs (:run-outputs options))) :baseline-ms baseline-ms :baseline-reused? reused?
                   :baseline-stages (run/stage-times (merge-with + @stages (:baseline-stages baseline)) baseline-ms))
      (seq (:baseline-recording-stages baseline)) (assoc :baseline-recording-stages (run/stage-times (:baseline-recording-stages baseline) (long (get-in baseline [:baseline-stages :recording-ms]))))
      write-check (assoc :baseline-write-check-ms (:ms write-check)))))

(defn with-baseline-trace
  "Add worker startup and job steps to the baseline trace."
  [trace result options origin]
  (let [counter (:trace-jvm-counter options (atom 1))
        numbers (atom {})
        number! (fn [worker generation]
                  (let [identity [worker generation]]
                    (or (get @numbers identity)
                        (let [number (swap! counter inc)] (swap! numbers assoc identity number) number))))
        starts (for [{:keys [worker generation started-at-ms ready-at-ms]} (:baseline-worker-times result)
                     :when (and started-at-ms ready-at-ms)]
                 {:kind :jvm-start
                  :jvm (number! worker generation)
                  :worker worker
                  :generation generation
                  :start-ms (- started-at-ms origin)
                  :ms (max 0 (- ready-at-ms started-at-ms))
                  :test-count 0
                  :work? true})
        steps (for [{:keys [worker generation job-id id baseline-trace]} (:baseline-job-times result)
                    step (get-in baseline-trace [:trace :steps])]
                (-> step
                    (assoc :jvm (number! worker generation) :worker worker :generation generation :job (or id job-id) :work? true)
                    (update :start-ms + (- (:origin-ms baseline-trace) origin))))]
    (update trace :steps #(vec (sort-by :start-ms (concat % starts steps))))))

(defn shared-baseline
  "Reuse an exact baseline record, or run every test and store the calls, times and write allowances."
  [targets test-nss options]
  (let [stages (atom {})
        trace (atom {})
        origin (:trace-origin-ms options (System/currentTimeMillis))]
    (try
      (let [result (report/trace-step! trace origin {:kind :baseline}
                                       #(run/with-failure-times stages (fn [] (shared-baseline* targets test-nss options stages))))]
        (assoc result :trace (with-baseline-trace @trace result options origin)))
      (catch Exception e
        (throw (ex-info (ex-message e) (assoc (ex-data e) :trace (with-baseline-trace @trace (ex-data e) options origin)) e))))))

(defn- write-target-report
  "Write the final EDN report and page of one target to the requested paths."
  [summary {:keys [report html in-child? lock-ms resource-locks report-state]}]
  (when report
    (output/write! report #(with-out-str (pprint/pprint (cond-> (output/report-data summary report-state)
                                                          (some? lock-ms) (assoc :lock-ms lock-ms)
                                                          resource-locks (assoc :resource-locks resource-locks)
                                                          in-child? (assoc :page-context (:page-context (meta summary)))))) report-state)
    (println (str "Report written to " report)))
  (when html
    (output/write! html #((requiring-resolve 'mutacio.html/page) summary
                                                                 (or (:page-context (meta summary))
                                                                     {:target (:target summary)
                                                                      :source ""
                                                                      :test-nss (:tests summary)
                                                                      :since (:since summary)})) report-state)
    (println (str "HTML report written to " html))))

(defn baseline-failure-report!
  "Write a report for a failed baseline and return its summary."
  [e target test-nss options]
  (let [summary (merge (report/summarize {:stopped (ex-message e)})
                       (select-keys options [:trace-origin-ms])
                       {:target target
                        :tests test-nss
                        :exit 2
                        :stop-reason :baseline-failed
                        :baseline-failure (ex-message e)}
                       (select-keys (ex-data e) [:trace :baseline-job-times :baseline-worker-failure :baseline-worker-times :baseline-stages :baseline-failed-work-ms :resource-locks :baseline-resource-locks]))]
    (write-target-report summary options)
    summary))

(defn- with-jvm
  [summary start]
  (assoc summary :jvms [{:ms (:duration-ms summary)
                         :baseline-ms (:baseline-ms summary 0)
                         :baseline-reused? (:baseline-reused? summary false)
                         :start start}]))

(defn print-target-summary
  "Print the final summary with its source and any console stop reason."
  [summary options]
  (let [context (:page-context (meta summary))]
    (report/print-report (assoc summary :stopped (get (meta summary) ::console-stop (:stopped summary)))
                         (merge options
                                (select-keys context [:target :since])
                                {:source-lines (str/split-lines (:source context ""))}))))

(defn- forget-failed-message [stopped mutant file]
  (str stopped "\nThe runner could not drop the cached outcome of mutant " mutant ", so delete " file
       " or run with --fresh before trusting the next run."))

(defn mutate-source
  "Mutate `target` from the text `source` against `test-nss`, print the report, and return it.

  `file` is where `source` lives: `-s` reads its changed lines from git, and the report names
  it. The tests must pass before any mutation, whether or not `timeout` is given. The report is
  also written to `report` when given. With `cache`, {:file … :make-key …}, the outcomes go
  to that file as the run goes, and the outcomes it already holds are reused as
  [[cache/open!]] decides, with `fresh` and `iterate`. A definition with no test plan from this
  run or the cache shows the tests the baseline saw call it. When a run with the same key
  reuses every mutant, no test runs, the baseline included. After the report, the cache
  records what the run reported as the last run. With `guard-root`, the run stops when a
  mutant that loaded, while it loads or in its tests, adds, changes or deletes a file or folder
  under that folder. Its `.git`, the cache folder, what git ignores, the folders of editors and
  IDEs, and the swap, lock and backup files of editors do not count.

  [[mutate]] supplies `prepared` scope and cache data and a `baseline-result` shared by the
  targets, and `more-mutants?` says whether a later target has mutants left to run. A direct
  call prepares its own scope and runs a baseline when needed."
  [target file source test-nss {:keys [defs since timeout all-tests cache fresh baseline-command iterate prepared
                                       baseline-result more-mutants? defer-output? load-ms test-load-ms setup-ms]
                                :as options}]
  (let [started (Instant/now)
        options (update options :trace-origin-ms #(or % (System/currentTimeMillis)))
        forget! (get-in options [::handoff-functions :forget!] cache/forget!)
        {:keys [defs-in-scope loaded-once const-defs other-forms selected ignored store def-names baseline?
                reused to-run message prepare-ms]}
        (or prepared (prepare-source file source {:defs defs
                                                  :since since
                                                  :cache cache
                                                  :fresh fresh
                                                  :baseline-command baseline-command
                                                  :iterate iterate}))
        _ (when-not prepared (some-> message println))
        {:keys [ms covered note]
         :as baseline}
        (when baseline?
          (or baseline-result
              (try (shared-baseline {target def-names} test-nss options)
                   (catch Exception e
                     (baseline-failure-report! e target test-nss options)
                     (throw e)))))
        covered (when covered (run/target-coverage covered target))
        file-guard (some-> (:guard baseline) guard/reference)
        timeout-ms (when ms (or timeout (run/default-timeout-ms ms)))
        _ (println (format "%s of %s in %s against %s%s%s%s"
                           (counted (count selected) "mutant") target (counted (count def-names) "definition")
                           (counted (count test-nss) "test namespace")
                           (if (seq ignored) (str ", " (count ignored) " ignored") "")
                           (if since (str ", lines changed since " since) "")
                           (cond
                             timeout (str ", timeout " timeout " ms")
                             timeout-ms (str ", timeout " timeout-ms " ms for every test, less for selected tests")
                             :else "")))
        forgotten (atom nil)
        plans (atom {})
        plan-ms (atom {})
        plan-stages (atom {})
        trace (atom (:trace (or baseline baseline-result) {}))
        progress (progress/start to-run (keep #(some->> (get reused (:id %)) (merge %)) selected))
        context {:target target
                 :file (str file)
                 :test-nss test-nss
                 :timeout-ms timeout-ms
                 :fixed-timeout? (some? timeout)
                 :select? (not all-tests)
                 :trust-coverage (:trust-coverage options)
                 :covered covered
                 :plans plans
                 :plan-ms plan-ms
                 :plan-stages plan-stages
                 :trace trace
                 :trace-origin-ms (:trace-origin-ms options)
                 :guard file-guard
                 :look (get-in options [::handoff-functions :look] guard/look)
                 :checked-look (get-in options [::handoff-functions :checked-look])
                 :files-changed-stop (get-in options [::handoff-functions :files-changed-stop] run/files-changed-stop)
                 :more-mutants? more-mutants?
                 :on-result (fn [result]
                              (cache/record! store result @plans note)
                              (progress/record! progress result))
                 :on-forget (fn [mutant]
                              (reset! forgotten {:status (forget! store mutant)
                                                 :id (:id mutant)}))}
        {:keys [results unreached stopped stop-reason stuck-mutant restore-error unfinished-ms]} (run/run-all context to-run)
        _ (progress/finish! progress)
        fresh-results (into {} (map (juxt :id identity)) results)
        reported (keep #(or (get fresh-results (:id %))
                            (some->> (get reused (:id %)) (merge %)))
                       selected)
        places (into {} (map (juxt :id :place)) selected)
        report-plans (select-keys (merge (run/recorded-plans covered def-names (not all-tests))
                                         (cache/cached-plans store)
                                         @plans)
                                  def-names)
        summary (cache/with-progress
                  (report/summarize {:defs-in-scope defs-in-scope
                                     :loaded-once loaded-once
                                     :const-defs const-defs
                                     :other-forms other-forms
                                     :unreached unreached
                                     :results reported
                                     :ignored ignored
                                     :stopped (when stopped
                                                (if (= :failed (:status @forgotten))
                                                  (forget-failed-message stopped (:id @forgotten) (:path store))
                                                  (str stopped (when @(:file store)
                                                                 (cache/stop-note stop-reason @(:recorded? store))))))
                                     :note (cache/run-note store note def-names)
                                     :plans report-plans})
                  store
                  places)
        summary (-> (cond-> summary
                      stop-reason (assoc :stop-reason stop-reason :stuck-mutant stuck-mutant)
                      restore-error (assoc :restore-error restore-error)
                      (pos? (or unfinished-ms 0)) (assoc :unfinished-ms unfinished-ms)
                      (seq @plan-ms) (assoc :plan-ms @plan-ms :plan-stages @plan-stages)
                      (some? load-ms) (assoc :load-ms load-ms)
                      (some? test-load-ms) (assoc :test-load-ms test-load-ms)
                      ; a target whose outcomes all come from the cache still ran beside the shared baseline
                      (or baseline baseline-result) (merge (select-keys (or baseline baseline-result) [:baseline-ms :baseline-reused? :baseline-write-check-ms :baseline-stages :baseline-recording-stages :baseline-failed-work-ms :baseline-job-times :baseline-worker-times :baseline-worker-count :baseline-resource-locks :baseline-transport-times :baseline-timing-hints? :capture-provenance :captured-functions])))
                    (assoc :trace @trace :trace-origin-ms (:trace-origin-ms options)
                           :target target :tests test-nss :since since :exit (report/exit-code summary) :restarts []
                           :test-namespace-ms (run/test-namespace-ms (:test-ms covered))
                           :prepare-ms prepare-ms))
        summary (with-meta summary {:page-context {:target target
                                                   :file (apply/relative-path file)
                                                   :source source
                                                   :test-nss test-nss
                                                   :test-names (->> (run/test-vars-of test-nss)
                                                                    (map report/test-name)
                                                                    sort)
                                                   :since since}})]
    (when-not defer-output?
      (print-target-summary summary (assoc options :defer-coverage-note? (:in-child? options))))
    (cache/finish! store (into {} (map (juxt (comp places :id) :outcome)) (:mutants summary)) report-plans)
    (let [summary (-> summary
                      (report/with-duration started)
                      (cond-> setup-ms (update :duration-ms + setup-ms))
                      (with-jvm :first))]
      (when-not defer-output?
        (write-target-report summary options))
      summary)))

(defn load-namespaces
  "Load `targets`, then `test-nss`, and return whole milliseconds per target and :test-load-ms for the tests.

  A namespace that does not load stops the run with a setup error."
  [targets test-nss]
  (try
    ; a target given twice loads once, so its first load time is the one to keep
    (let [load-ms (into {} (map (fn [target]
                                  (let [started (System/nanoTime)]
                                    (require target)
                                    [target (Math/round (/ (- (System/nanoTime) started) 1e6))])))
                        (distinct targets))
          started (System/nanoTime)]
      (run! require test-nss)
      (assoc load-ms :test-load-ms (Math/round (/ (- (System/nanoTime) started) 1e6))))
    (catch Exception e
      (throw (error/setup-error (str "Could not load the namespaces: " (ex-message e)))))))

(defn- output-file
  "Return where the report of `target` goes: `path` itself for a run of one target, or `<target><ext>` in the folder `path`."
  [path target ext one-target?]
  (some-> path
          (cond-> (not one-target?) (-> (io/file (str target ext)) str))))

(defn- print-totals
  "Print a line for the totals of each target in `summaries`, and the totals of all of them."
  [summaries]
  (println (str "\nTotals of " (counted (count summaries) "target") ":"))
  (doseq [[target {:keys [totals stopped]}] summaries]
    (println (str "  " target ": " (report/totals-sentence totals) (when stopped " Stopped early."))))
  (println (report/totals-sentence (apply merge-with + (map (comp :totals second) summaries)))))

(defn- combined-report-path
  "Return `path` when several targets share one EDN file.

  An earlier version wrote a folder there, so a folder at `path` stops the run before it starts,
  not after the targets ran."
  [path one-target?]
  (when (and path (not one-target?) (str/ends-with? path ".edn"))
    (when (.isDirectory (io/file path))
      (throw (error/setup-error (str path " is a folder, from a run of an earlier version. With several targets, a path"
                                     " that ends in .edn is one file now. Remove the folder or give another path."))))
    path))

(defn with-folder-lock
  "Call `f` with folder ownership and machine resources held for the run."
  [options f]
  (if (::folder-lock options)
    (f options)
    (lock/with-folder (or (::folder options) (lock/project-folder)) (:folder-lock options) (boolean (:until-exit? options))
      (fn [folder]
        (lock/with-resources (cond-> (select-keys options [:cores :core-wait-ms :machine-wait-ms :until-exit?])
                               (:folder-lock options) (assoc :inherited (or (:core-paths options) [])))
          #(f (assoc options ::folder-lock folder :folder-lock (:identity folder) :lock-ms (:ms folder)
                     :core-paths (:core-paths %) :resource-locks (:resource-locks %))))))))

(defn- combined-summary [summaries started lock-ms resource-locks state]
  (output/report-data (assoc (report/run-summary summaries started)
                             :lock-ms lock-ms :resource-locks resource-locks) state))

(defn write-partial!
  "Write completed targets to the combined report while more targets remain.

  A report path that the cache key depends on is deferred: it is written only when the run ends."
  [summaries targets path started options]
  (when (and path (< (count summaries) (count targets))
             (not (contains? (get-in options [:report-state :deferred]) (output/resolved path (:report-state options)))))
    (output/write! path
                   #(with-out-str (pprint/pprint
                                   (output/partial-summary
                                    (combined-summary summaries started (:lock-ms options) (:resource-locks options) (:report-state options))
                                    targets (count summaries))))
                   (:report-state options))))

(defn finish-run
  "Write the combined report when requested, print the totals, and return the run's exit code."
  [summaries report started one-target? lock-ms resource-locks & [state in-child?]]
  (let [summary (combined-summary summaries started lock-ms resource-locks state)]
    (when report
      (output/write! report #(with-out-str (pprint/pprint summary)) state)
      (println (str "Report written to " report)))
    (doseq [[target {:keys [restarts]}] summaries
            :when (seq restarts)]
      (println (str target ": started " (counted (count restarts) "new JVM")
                    " after stuck mutants: " (str/join ", " restarts) ".")))
    (when-not in-child?
      (some-> (report/coverage-note (mapcat (comp :mutants second) summaries)) println))
    (when-not one-target?
      (print-totals summaries))
    (:exit summary)))

(declare resume-target mutate-in-child run-child handoff-stop guard-findings stuck-stop?)

(defn mutate
  "Mutate each of `targets`, found on the classpath, against `test-nss`, as [[mutate-source]] does, and return the exit code.

  The targets and the tests load once, and the targets run one after the other in this JVM, each
  cached in `cache-dir` under its own name. One baseline records the calls of all targets. A
  stuck target hands the remaining work to child JVMs, unless this JVM is itself a child. Other
  early stops end the run. With more than one target, a `report` path ending in `.edn` gets one
  file for the run. Other report paths and `html` name folders with a file for each target. The run ends
  with the totals.

  The cache key hashes the files of `cache/source-roots` and the classpath directories under the
  directory the command runs from, and the runner's own sources. The run stops
  when a test changes a file in the directory the command runs from. The spec instrument options
  are recorded from before the test namespaces load to the end of the run, as
  [[run/with-instrument-recording]] does."
  [targets test-nss {:keys [cache-dir report html]
                     :as options}]
  (with-folder-lock options
    (fn [options]
      (let [started (Instant/now)
            options (assoc options :trace-origin-ms (System/currentTimeMillis) :trace-jvm-counter (atom 1))
        ; A stuck test can leave with-redefs active in this JVM while the handoff runs.
            handoff-functions {:resume-target resume-target
                               :this-jvm this-jvm
                               :mutate-in-child mutate-in-child
                               :run-child run-child
                               :handoff-stop handoff-stop
                               :look guard/look
                               :checked-look (run/checked-look)
                               :files-changed-stop run/files-changed-stop
                               :guard-findings guard-findings
                               :forget! cache/forget!
                               :write-whole apply/write-whole}
            resume-target (:resume-target handoff-functions)
            this-jvm (:this-jvm handoff-functions)
            options (assoc options :baseline-command (or (:baseline-command options) (when (:fresh options) (str (java.util.UUID/randomUUID)))) ::handoff-functions handoff-functions :baseline-targets (or (:baseline-targets options) (vec (distinct targets))))
            files (mapv source-file targets)
            one-target? (= 1 (count targets))
            combined-report (combined-report-path report one-target?)
            state (output/prepare! targets options)
            options (assoc options :report-state state :run-outputs (into (vec (:run-outputs options)) (:ignored state)))
            guard-root (get options :guard-root ".")]
        (run/with-instrument-recording
          (fn []
            (let [load-ms (load-namespaces (distinct (concat (:baseline-targets options) targets)) test-nss)
                  jobs (mapv (fn [target file]
                               (let [read-start (System/nanoTime)
                                     source (slurp file)
                                     read-ms (Math/round (/ (- (System/nanoTime) read-start) 1e6))
                                     options (assoc options
                                                    :defs (concat (:defs options) (get (:defs-by-target options) target))
                                                    :load-ms (get load-ms target)
                                                    :test-load-ms (:test-load-ms load-ms)
                                                    :report (when-not combined-report (output-file report target ".edn" one-target?))
                                                    :html (output-file html target ".html" one-target?)
                                                    :cache (cache/project-cache cache-dir "." target test-nss options)
                                                    :guard-root guard-root)
                                     prepared (update (prepare-source file source options) :prepare-ms (fnil + 0) read-ms)]
                                 {:target target
                                  :file file
                                  :source source
                                  :options options
                                  :prepared prepared}))
                             targets files)
                  _ (doseq [job jobs] (some-> job :prepared :message println))
                  baseline-result (when (some (comp :baseline? :prepared) jobs)
                                    (try
                                      (shared-baseline (into (array-map) (map (fn [{:keys [target prepared]}]
                                                                                [target (:def-names prepared)])) jobs)
                                                       test-nss (assoc options :guard-root guard-root))
                                      (catch Exception e
                                        (let [summaries (mapv (fn [{:keys [target options]}]
                                                                [target (baseline-failure-report! e target test-nss options)]) jobs)]
                                          (when combined-report
                                            (output/write! combined-report #(with-out-str (pprint/pprint (assoc (combined-summary summaries started (:lock-ms options) (:resource-locks options) state) :exit 2))) state)))
                                        (throw e))))
                  setup-ms (:duration-ms (report/with-duration {} started))
                  handoff-guard (atom (:guard baseline-result))
                  summaries (loop [[{:keys [target file source prepared]
                                     job-options :options} & later] jobs
                                   done []
                                   handoff-mutant nil
                                   handoff-target nil]
                              (if-not target
                                done
                                (let [_ (when-not handoff-mutant
                                          (reset! handoff-guard (some-> (:guard baseline-result) guard/reference)))
                                      in-children? (some? handoff-mutant)
                                      child-options (cond-> (assoc options
                                                                   :defs (:defs job-options)
                                                                   :report (:report job-options)
                                                                   :html (:html job-options)
                                                                   :handoff-guard @handoff-guard
                                                                   :handoff-mutant handoff-mutant
                                                                   :handoff-target handoff-target)
                                                      in-children? (assoc :prior-trace (:trace baseline-result)
                                                                          :prior-jvms (:jvms (with-jvm (merge {:duration-ms setup-ms} (select-keys baseline-result [:baseline-ms :baseline-reused?])) :first))))
                                      summary (if in-children?
                                                (resume-target (this-jvm) target test-nss child-options true nil)
                                                (mutate-source target file source test-nss
                                                               (assoc job-options
                                                                      :prepared prepared
                                                                      :setup-ms setup-ms
                                                                      :defer-output? true
                                                                      :baseline-result baseline-result
                                                                      :more-mutants? (some (comp seq :to-run :prepared) later))))
                                      handoff? (and (not in-children?) (not (:in-child? options)) (stuck-stop? summary))
                                      handoff-mutant (or handoff-mutant (when handoff? (:stuck-mutant summary)))
                                      handoff-target (or handoff-target (when handoff? target))
                                      summary (if handoff?
                                                (resume-target (this-jvm) target test-nss
                                                               (assoc child-options
                                                                      :handoff-mutant handoff-mutant
                                                                      :handoff-target handoff-target)
                                                               true summary)
                                                summary)
                                      summary (with-meta summary
                                                (assoc (meta summary)
                                                       :output-options job-options
                                                       :page-context (or (:page-context (meta summary))
                                                                         {:target target
                                                                          :file (apply/relative-path file)
                                                                          :source source
                                                                          :test-nss test-nss
                                                                          :test-names (map report/test-name
                                                                                           (run/test-vars-of test-nss))
                                                                          :since (:since options)})))
                                      _ (when-not (:in-child? options)
                                          (print-target-summary summary (assoc job-options :defer-coverage-note? true)))
                                      done (conj done [target summary])
                                      _ (when-not one-target?
                                          (write-target-report summary (output/ready-options job-options false))
                                          (write-partial! done targets combined-report started options))]
                                  (if (and (= 2 (report/exit-code summary))
                                           (or (not handoff-mutant) (#{:files-changed :file-check-failed} (:stop-reason summary))))
                                    done
                                    (recur later done handoff-mutant handoff-target)))))]
              (doseq [[_ summary] summaries]
                (write-target-report summary (cond-> (:output-options (meta summary))
                                               (not one-target?) (output/ready-options true))))
              (finish-run summaries combined-report started one-target? (:lock-ms options) (:resource-locks options) (:report-state options) (:in-child? options)))))))))

;; One JVM for each target

(defn jvm-options
  "Return the JVM options of `input-arguments` that a child JVM can take.

  It leaves out the options that start a debugger or JMX: such an option, or the management config file it names, can
  hold a port that the parent JVM already holds. It also leaves out the runner's own `mutacio.*` properties: the runner
  sets them for each child, so a parent's value must not reach it."
  [input-arguments]
  (vec (remove #(re-find #"^-(agentlib:jdwp|agentpath:[^=]*jdwp|Xrunjdwp|Xdebug|Dcom\.sun\.management\.|Dmutacio\.)" %) input-arguments)))

(defn absolute-classpath
  "Return `classpath` with each of its entries as an absolute path, so it works in any folder.

  An empty entry stands for the current folder, as java reads it."
  [classpath]
  (->> (str/split classpath (re-pattern File/pathSeparator) -1)
       (map #(.getAbsolutePath (io/file (if (empty? %) "." %))))
       (str/join File/pathSeparator)))

(defn this-jvm
  "Return how to start a JVM like this one: its `java` command, JVM options and classpath, and the folder it runs in."
  []
  {:java (str (io/file (System/getProperty "java.home") "bin" "java"))
   :jvm-options (jvm-options (.getInputArguments (ManagementFactory/getRuntimeMXBean)))
   :classpath (absolute-classpath (System/getProperty "java.class.path"))
   :dir "."})

(defn child-args
  "Return the command-line arguments that run `target` alone against `test-nss`, as a run with `options` would, with its EDN report in `report`."
  [target test-nss {:keys [defs since timeout baseline-timeout jobs trust-coverage all-tests fresh iterate show-test-output]} report]
  (vec (concat [(str target)]
               (mapcat #(vector "-t" (str %)) test-nss)
               (mapcat #(vector "-d" %) defs)
               (when since ["-s" since])
               (when timeout ["--timeout" (str timeout)])
               (when baseline-timeout ["--baseline-timeout" (str baseline-timeout)])
               (when jobs ["--jobs" (str jobs)])
               (when trust-coverage ["--trust-coverage"])
               ["-r" report]
               (when all-tests ["-a"])
               (when fresh ["--fresh"])
               (when iterate ["--iterate"])
               (when show-test-output ["--show-test-output"]))))

(def ^:private option-variables
  "The environment variables that add JVM options, which a child gets from [[jvm-options]] instead.

  So it does not get them twice, nor a debugger they start."
  ["JAVA_TOOL_OPTIONS" "JDK_JAVA_OPTIONS" "_JAVA_OPTIONS"])

(defn without-option-variables
  "Remove [[option-variables]] from the environment that `builder` gives a process, and return `builder`."
  ^ProcessBuilder [^ProcessBuilder builder]
  (let [environment (.environment builder)]
    (run! #(.remove environment %) option-variables))
  builder)

(def ^:private exit-wait-ms
  "How long a child JVM may run after it wrote its report, before the run ends it."
  30000)

(def ^:private encoding-options
  "The JVM options that make a child write its standard output and error in UTF-8, whatever options come before.

  The writers of Clojure follow `stdout.encoding` too, so [[copy-output]] reads it all as UTF-8."
  ["-Dstdout.encoding=UTF-8" "-Dstderr.encoding=UTF-8"])

(def ^:private child-options
  "Tell a child to leave restarts to its parent, which also chose the tests, so it need not warn about `-t`."
  ["-Dmutacio.tests-selected=true" "-Dmutacio.child=true"])

(defn copy-output
  "Copy what `process` writes in UTF-8 to [[clojure.core/*out*]] as it comes, while `open?` holds true.

  Once `open?` is false, under the lock of `open?`, no more output comes through, though the read goes on until the
  output closes. The copy ends without an error when the output closes while it reads, as when the run ends the child."
  [^Process process open?]
  (try
    (with-open [output (io/reader (.getInputStream process) :encoding "UTF-8")]
      ; mutate: skip 4096: the buffer size changes only how many characters each read copies
      (let [buffer (char-array 4096)]
        (loop []
          (let [n (.read output buffer)]
            (when (pos? n)
              (locking open?
                (when @open?
                  (.write *out* buffer 0 n)
                  (flush)))
              (recur))))))
    (catch IOException _ nil)))

(defn run-child
  "Run `args` in a new JVM started as `jvm` describes, copy its output, and return a map with `:exit` and `:ended?`.

  `:exit` is the child's exit code. `:ended?` is `true` when the child still ran [[exit-wait-ms]] after `report` appeared,
  and the run ended it; otherwise it is `false`. When a process that the child started still holds its output
  [[exit-wait-ms]] after the child ended, the run goes on without the rest of it. A JVM that
  cannot start stops the run with a setup error. When this JVM ends first, such as on Ctrl-C, the
  child ends with it."
  [{:keys [java jvm-options classpath dir cache-dir baseline-targets baseline-command folder-lock core-paths run-outputs]} args ^File report]
  (let [command (concat [java] jvm-options encoding-options child-options
                        (when cache-dir [(str "-Dmutacio.cache-dir=" (.getCanonicalPath (io/file cache-dir)))])
                        (when baseline-targets [(str "-Dmutacio.baseline-targets=" (pr-str baseline-targets))])
                        (when baseline-command [(str "-Dmutacio.baseline-command=" baseline-command)])
                        (when (seq run-outputs) [(str "-Dmutacio.run-outputs=" (pr-str run-outputs))])
                        [(str "-Dmutacio.lock-dir=" (.getCanonicalPath (lock/lock-dir)))]
                        (when folder-lock [(str "-Dmutacio.folder-lock=" (pr-str folder-lock))
                                           (str "-Dmutacio.core-paths=" (pr-str (or core-paths [])))])
                        ["-cp" classpath "clojure.main" "-m" "mutacio.main"]
                        args)
        process (try
                  (-> (ProcessBuilder. ^java.util.List command)
                      without-option-variables
                      (.directory (io/file dir))
                      (.redirectErrorStream true)
                      (.redirectInput ProcessBuilder$Redirect/INHERIT)
                      .start)
                  (catch IOException e
                    (throw (error/setup-error (str "Could not start a JVM with " java ": " (ex-message e))))))
        stop-child (Thread. #(.destroyForcibly process))]
    (.addShutdownHook (Runtime/getRuntime) stop-child)
    (try
      (let [open? (atom true)
            copying (future (copy-output process open?))
            ended? (loop [report-seen nil]
                     (cond
                       ; mutate: skip 100: how often it checks changes only how soon it sees the end
                       (.waitFor process 100 TimeUnit/MILLISECONDS) false
                       ; mutate: skip <: one millisecond more or less of a wait in seconds changes nothing
                       (and report-seen (< exit-wait-ms (- (System/currentTimeMillis) report-seen)))
                       (do (.destroyForcibly process)
                           (.waitFor process)
                           true)
                       :else (recur (or report-seen (when (.isFile report) (System/currentTimeMillis))))))]
        (when (= ::still-copying (deref copying exit-wait-ms ::still-copying))
          (locking open?
            (reset! open? false))
          (println "A process that the child JVM started still holds its output, so the run goes on without the rest of it."))
        {:exit (.exitValue process)
         :ended? ended?})
      (finally
        (.removeShutdownHook (Runtime/getRuntime) stop-child)))))

(defn- read-report
  "Return the summary in the EDN report `file`, or nil when there is none or it cannot be read."
  [^File file]
  (when (.isFile file)
    (try
      (edn/read-string (slurp file))
      (catch Exception _ nil))))

(def ^:private no-totals
  {:mutants 0
   :killed 0
   :survived 0
   :no-coverage 0
   :unviable 0
   :timeout 0})

(defn- child-stop
  "Say why the run of a child stopped, from its `exit` code, whether the run `ended?` it, and its `summary`, or nil when it did not."
  [exit ended? summary]
  (cond
    ended? (String/format Locale/ROOT "its JVM still ran %.1f s after it wrote its report, so the run ended it"
                          (to-array [(/ exit-wait-ms 1e3)]))
    (nil? summary) (str "its JVM ended with exit code " exit " and wrote no report")
    (not= exit (report/exit-code summary)) (str "its JVM ended with exit code " exit " after it wrote its report")))

(defn with-child-trace
  "Add a child trace with distinct JVM numbers and times relative to the parent."
  [summary options launch-ms ended-ms]
  (let [origin (:trace-origin-ms options launch-ms)
        child-origin (:trace-origin-ms summary ended-ms)
        local-jvms (concat (map :jvm (get-in summary [:trace :steps]))
                           (map first (keys (get-in summary [:trace :small-steps]))))
        width (reduce max 1 local-jvms)
        last-jvm (swap! (:trace-jvm-counter options (atom 1)) + width)
        jvm (inc (- last-jvm width))]
    (assoc summary :trace-origin-ms origin
           :trace (report/child-trace (:trace summary) jvm (- child-origin origin)
                                      (- launch-ms origin) (max 0 (- child-origin launch-ms))))))

(defn mutate-in-child
  "Run `target` in a JVM of its own, as [[child-args]] and [[run-child]] do, and return the summary of its report.

  The EDN report goes to `reports/<target>.edn` in `cache-dir`, or the default cache folder.
  If that folder cannot be written, the report goes to a temporary file instead.
  The report carries the source and test names for the parent's page.
  A child that writes no report, such as one that crashed or could not load the target, one whose
  exit code does not match its report, and one the run had to end get a summary that stopped early."
  [jvm target test-nss {:keys [cache-dir]
                        :as options} _one-target?]
  (let [started (Instant/now)
        launch-ms (System/currentTimeMillis)
        run-child (get-in options [::handoff-functions :run-child] run-child)
        cache-dir (or cache-dir cache/default-dir)
        in-cache (io/file cache-dir "reports" (str target ".edn"))
        ; a cache folder that cannot be written only turns the cache off, so the report goes elsewhere then
        report-file (if (try (io/make-parents in-cache) (.canWrite (.getParentFile in-cache)) (catch Exception _ false))
                      in-cache
                      (doto (File/createTempFile "mutacio-" ".edn") .deleteOnExit))]
    ; a report left from an earlier run would hide a child that wrote none
    (when (and (.exists report-file) (not (.delete report-file)))
      (throw (error/setup-error (str "Could not delete the report of an earlier run, " report-file "."))))
    (let [{:keys [exit ended?]} (run-child (assoc jvm :run-outputs (:run-outputs options) :cache-dir cache-dir :baseline-targets (:baseline-targets options)
                                                  :baseline-command (:baseline-command options) :folder-lock (:folder-lock options)
                                                  :core-paths (:core-paths options))
                                           (child-args target test-nss options (.getAbsolutePath report-file))
                                           report-file)
          result (read-report report-file)
          summary (when result
                    (with-meta (dissoc result :page-context) {:page-context (:page-context result)}))]
      (-> (if-let [stopped (child-stop exit ended? summary)]
            (do (println (str "The run of " target " stopped: " stopped "."))
                (-> (update (dissoc (or summary {:totals no-totals}) :stuck-mutant) :stopped #(or % stopped))
                    (assoc :target target :tests test-nss :since (:since options) :exit 2)))
            summary)
          (report/with-duration started)
          (with-child-trace options launch-ms (System/currentTimeMillis))
          (with-jvm (if (:handoff-mutant options) :stuck-mutant :jvm-per-target))))))

(def ^:private max-target-restarts
  "The most new JVMs a target may start after stuck mutants."
  5)

(defn- stuck-stop?
  "Return whether `summary` stopped at a stuck mutant, which a new JVM can go on after.

  Not a stuck plan: its tests loop with no mutation, so they loop again in a new JVM."
  [summary]
  (and (:stuck-mutant summary) (= :stuck (:stop-reason summary)) (not (:restore-error summary))))

(defn guard-findings
  "Describe the `changed` files that the command's `guard` found, without naming the mutant that changed them."
  [{:keys [root hashes]} changed]
  (str "The command's own file check then found changed files in " (guard/folder-name root)
       ", and the runner did not undo them:\n" (guard/describe changed hashes)))

(defn handoff-stop
  "Return a stop when the command's file check finds changes or fails, or `nil` otherwise.

  The handoff mutant's thread may still change files. Drop its cached outcome when `cache-dir` is given,
  so the next run tries it again, or say when the outcome could not be dropped. Mark the stop in its
  metadata so the caller does not check it twice."
  [summary target {:keys [handoff-guard handoff-mutant handoff-target cache-dir]
                   :as options}]
  (let [look (get-in options [::handoff-functions :look] #'guard/look)
        checked-look (or (get-in options [::handoff-functions :checked-look]) (run/checked-look))
        files-changed-stop (get-in options [::handoff-functions :files-changed-stop] #'run/files-changed-stop)
        guard-findings (get-in options [::handoff-functions :guard-findings] #'guard-findings)]
    (when handoff-guard
      (let [{:keys [changed failure description]} (checked-look look handoff-guard options)]
        (when (or changed failure)
          (let [stop (if failure
                       {:stop-reason :file-check-failed
                        :stopped (str "The command's file check failed after the handoff of mutant " handoff-mutant ": "
                                      description
                                      "\nFiles may have changed. Check the working directory before running again.")}
                       (files-changed-stop handoff-guard {:id handoff-mutant
                                                          :stuck? true}
                                           changed))
                cache-path (when cache-dir (cache/cache-file cache-dir (or handoff-target target)))
                forget-status (when cache-path
                                (let [forget! (get-in options [::handoff-functions :forget!] cache/forget!)]
                                  (forget! {:entry (atom {})
                                            :write-whole (get-in options [::handoff-functions :write-whole] apply/write-whole)
                                            :file (atom cache-path)}
                                           {:id handoff-mutant})))]
            ;; A child's file stop keeps its facts; the command cannot tell which mutant changed files.
            (vary-meta (cond-> (merge summary
                                      (if (#{:files-changed :file-check-failed} (:stop-reason summary))
                                        {:stopped (str (:stopped summary) "\n" (if failure
                                                                                 (:stopped stop)
                                                                                 (guard-findings handoff-guard changed)))}
                                        stop)
                                      {:exit 2})
                         (= :failed forget-status) (update :stopped forget-failed-message handoff-mutant cache-path))
                       assoc ::guard-stop true)))))))

(defn resume-target
  "Run `target` in children until it finishes, stops for another reason, or reaches [[max-target-restarts]].

  Start from `summary` when this JVM already ran the target. Keep `:fresh` and `:baseline-command`
  for each replacement. [[cache/open!]] reuses outcomes only when the entry it reads has the same
  command UUID and cache key. Without `:fresh`, cache reuse follows the usual rules.
  The last child supplies outcomes; earlier attempts keep their times. `:prior-jvms` in
  `options` keeps shared setup already done for a target handed off before its mutations began."
  [jvm target test-nss options one-target? summary]
  (let [options (cond-> options
                  (and (:fresh options) (nil? (:baseline-command options)))
                  (assoc :baseline-command (str (java.util.UUID/randomUUID))))
        mutate-in-child (get-in options [::handoff-functions :mutate-in-child] mutate-in-child)
        handoff-stop (get-in options [::handoff-functions :handoff-stop] handoff-stop)
        handoff-ms (atom 0)
        check-handoff (fn [summary]
                        (let [started (Instant/now)
                              stopped (handoff-stop summary target options)]
                          (swap! handoff-ms + (:duration-ms (report/with-duration {} started)))
                          stopped))]
    (loop [summary (or summary
                       (some-> (check-handoff {:totals no-totals
                                               :target target
                                               :tests test-nss
                                               :since (:since options)})
                               (report/with-duration (Instant/now)))
                       (mutate-in-child jvm target test-nss options one-target?))
           restarts []
           jvms (:prior-jvms options [])
           earlier (when-let [trace (:prior-trace options)] {:trace trace})]
      (let [summary (if (::guard-stop (meta summary))
                      summary
                      (or (check-handoff summary) summary))
            jvms (into jvms (:jvms summary))
            no-progress? (and (stuck-stop? summary) (= (:stuck-mutant summary) (peek restarts)))]
        (if (and (stuck-stop? summary) (not no-progress?) (< (count restarts) max-target-restarts))
          (do
            (println (str "The mutant at " (:stuck-mutant summary) " is stuck. Its loop counts as caught."
                          " Going on in a new JVM with "
                          (counted (->> summary :unreached (map :mutants) (reduce + 0)) "mutant") " left."))
            (recur (update (mutate-in-child jvm target test-nss options one-target?) :jvms (fn [entries] (mapv #(assoc % :start :stuck-mutant) entries)))
                   (conj restarts (:stuck-mutant summary))
                   jvms
                   (report/merge-run-times earlier summary)))
          (let [summary (report/merge-run-times earlier summary)
                ; Parent checks belong to the first JVM; child wall times already include the wait.
                jvms (cond-> jvms (seq jvms) (update-in [0 :ms] + @handoff-ms))
                summary (cond-> (assoc summary :restarts restarts :jvms jvms :duration-ms (reduce + 0 (map :ms jvms)))
                          no-progress? (assoc :exit 2
                                              :stopped (str "the run made no progress: two JVMs in a row stopped at stuck"
                                                            " mutant " (:stuck-mutant summary) ". The cache could not be"
                                                            " written, or its outcomes could not be reused.")))]
            (cond-> summary
              (and (stuck-stop? summary) (not no-progress?))
              (vary-meta assoc ::console-stop
                         (str (:stopped summary) " The run reached the limit of "
                              max-target-restarts " new JVMs for this target.")))))))))

(defn mutate-in-children
  "Mutate each of `targets` against `test-nss` in a JVM of its own, one after the other, and return the exit code.

  Each child JVM starts as `jvm` describes, with the options of the run, and the run ends with the
  totals as [[mutate]] does. A stuck target resumes in a new child, up to [[max-target-restarts]]
  times. Other early stops end only that target, and the next target runs. A target that stops
  because a test changed a file, or its file check failed, stops the run, since every child works in the same folder."
  [jvm targets test-nss options]
  (with-folder-lock (assoc options ::folder (:dir jvm))
    (fn [options]
      (let [started (Instant/now)
            options (assoc options :trace-origin-ms (System/currentTimeMillis) :trace-jvm-counter (atom 1))
            one-target? (= 1 (count targets))
            combined-report (combined-report-path (:report options) one-target?)
            state (output/prepare! targets (assoc options :report-root (or (:dir jvm) ".")
                                                  :report-classpath (:classpath jvm)))
            options (assoc options :report-state state :run-outputs (into (vec (:run-outputs options)) (:ignored state)))
            options (cond-> (assoc options :baseline-command (or (:baseline-command options) (when (:fresh options) (str (java.util.UUID/randomUUID)))) :baseline-targets (or (:baseline-targets options) (vec (distinct targets))))
                      combined-report (dissoc :report))
            summaries (reduce (fn [done target]
                                (let [summary (resume-target jvm target test-nss
                                                             (assoc options :defs (concat (:defs options)
                                                                                          (get (:defs-by-target options) target)))
                                                             one-target? nil)
                                      done (conj done [target summary])
                                      _ (print-target-summary summary (assoc options :defer-coverage-note? true))
                                      target-options (assoc options
                                                            :report (output-file (:report options) target ".edn" one-target?)
                                                            :html (output-file (:html options) target ".html" one-target?))
                                      _ (when-not one-target?
                                          (write-target-report summary (output/ready-options target-options false))
                                          (write-partial! done targets combined-report started options))]
                                  (if (#{:files-changed :file-check-failed} (:stop-reason summary))
                                    (reduced done)
                                    done)))
                              []
                              targets)]
        (doseq [[target summary] summaries]
          (write-target-report summary (cond-> (assoc options
                                                      :report (output-file (:report options) target ".edn" one-target?)
                                                      :html (output-file (:html options) target ".html" one-target?))
                                         (not one-target?) (output/ready-options true))))
        (finish-run summaries combined-report started one-target? (:lock-ms options) (:resource-locks options) (:report-state options) (:in-child? options))))))

(def ^:private default-test-dirs ["test"])

(def ^:private default-test-regex "-test$")

(defn- real-path
  "Return the path of `file` with every link resolved, on every system."
  [^File file]
  (.toRealPath (.toPath file) (make-array LinkOption 0)))

(defn- clojure-file-paths
  "Find the `.clj` and `.cljc` files under the folder `root`, each as the vector of its path parts below `root`.

  Hidden files and folders are skipped. A link to a folder is followed, but not one to a folder
  inside `root`, whose files have their own path there, nor one to a folder the walk is already
  in, so a loop of links ends. A folder that cannot be read or entered stops the run, so it does
  not run part of the tests."
  [root]
  (let [root-file (io/file root)]
    (if-not (.isDirectory root-file)
      []
      (let [root-real (real-path root-file)]
        (letfn [(walk [^File dir parts entered]
                  (let [dir-real (real-path dir)
                        files (or (when (and (.canRead dir) (.canExecute dir)) (.listFiles dir))
                                  (throw (error/setup-error (str "Could not read the folder " dir "."))))]
                    (->> (sort files)
                         (remove #(str/starts-with? (.getName ^File %) "."))
                         (mapcat (fn [^File file]
                                   (let [file-parts (conj parts (.getName file))]
                                     (cond
                                       (.isDirectory file)
                                       (let [real (real-path file)
                                             linked? (not= real (.resolve dir-real (.getName file)))]
                                         (if (or (contains? entered real) (and linked? (.startsWith real root-real)))
                                           []
                                           (walk file file-parts (conj entered real))))

                                       (and (.isFile file) (re-find #"\.cljc?$" (.getName file)))
                                       [file-parts]

                                       :else
                                       [])))))))]
          (vec (walk root-file [] #{root-real})))))))

(defn namespaces-in
  "Find the namespaces of the `.clj` and `.cljc` files under `dirs`, sorted.

  The name comes from the file's path, as `require` finds it: `test/my/app_test.clj` holds
  `my.app-test`. A folder that is not there gives none. A `data_readers` file at the root of a
  folder maps reader tags, so it is no namespace."
  [dirs]
  (->> dirs
       (mapcat clojure-file-paths)
       (remove #{["data_readers.clj"] ["data_readers.cljc"]})
       (map #(-> (str/join "." %)
                 (str/replace #"\.cljc?$" "")
                 (str/replace "_" "-")
                 symbol))
       distinct
       sort
       vec))

(defn test-namespaces
  "Find the namespaces under `dirs` whose names match `regex`, sorted, as [[namespaces-in]] finds them."
  [dirs regex]
  (let [pattern (re-pattern regex)]
    (filterv #(re-find pattern (str %)) (namespaces-in dirs))))

(defn- regex? [text]
  (try
    (some? (re-pattern text))
    (catch Exception _ false)))

(def ^:private cli-options
  [["-h" "--help" "Print the usage and options, and exit 0"]
   ["-t" "--test NS" "A test namespace to run, given once per namespace; by default every one --test-dir holds"
    :multi true
    :default []
    :update-fn conj
    :parse-fn symbol]
   [nil "--test-dir DIR" "With no -t, the folder that holds the test namespaces, given once per folder; test by default"
    :multi true
    :default []
    :update-fn conj]
   [nil "--test-regex REGEX" "With no -t, run only the test namespaces whose names match; -test$ by default"
    :validate [#(regex? %) "Must be a regular expression"]]
   [nil "--src-dir DIR" "With no target, a folder that holds the target namespaces, given once per folder; src by default"
    :multi true
    :default []
    :update-fn conj]
   ["-d" "--def NAME" "Mutate only this definition of the one target namespace; with several, use ns/name targets"
    :multi true
    :default []
    :update-fn conj]
   ["-s" "--since REF" "Mutate only lines the branch changed since it left this git ref, such as main"]
   [nil "--timeout MS" "Milliseconds one test run may take; by default 1.5 times the first run plus 2 s"
    :parse-fn parse-long
    :validate [pos-int? "Must be a positive whole number of milliseconds"]]
   [nil "--baseline-timeout MS" "Milliseconds the baseline may take; by default --timeout or 10 minutes"
    :parse-fn parse-long
    :validate [pos-int? "Must be a positive whole number of milliseconds"]]
   [nil "--jobs N" "Baseline worker JVMs; mutants stay serial; -a and explicit --timeout keep a serial baseline"
    :parse-fn parse-long
    :validate [pos-int? "Must be a whole number of at least 1"]]
   ["-r" "--report PATH" "Write EDN; with several targets, one file for a path ending in .edn, else a folder"]
   [nil "--html FILE" "Write the report as an HTML page that leads with the test gaps and how to close them"]
   ["-a" "--all-tests" "Run every test for each mutant, as for a test that only reads state another test wrote"]
   [nil "--trust-coverage" "Report uncovered mutants without running tests; test selection can miss calls"]
   [nil "--show-test-output" "Print what the tests write to the console as they run, not only when the baseline fails"]
   [nil "--jvm-per-target" "Run each target in a JVM of its own, one after the other, so one cannot change the next"]
   [nil "--fresh" "Run every mutant again, and replace the outcomes the last run cached"]
   [nil "--iterate" "Reuse the last run's caught mutants though the code changed, and run only the rest"]
   [nil "--apply 'ROW:COL:OPERATOR'" "Write the mutant at this place into the file, and run nothing; needs no -t"]
   [nil "--restore" "Put back the code that --apply replaced; needs no target"]])

(def ^:private usage
  (str "Usage: clojure -M:test:mutate [TARGET … | --src-dir DIR …] [-t TEST-NS … | --test-dir DIR … --test-regex REGEX]"
       " [-d DEF …]"
       " [-s REF] [--timeout MS] [--baseline-timeout MS] [--jobs N] [--trust-coverage]"
       " [-r PATH] [--html FILE] [-a] [--show-test-output] [--jvm-per-target] [--fresh | --iterate] [-h]\n"
       "       clojure -M:test:mutate TARGET-NS --apply 'ROW:COL:OPERATOR'\n"
       "       clojure -M:test:mutate --restore\n"
       "A TARGET is a namespace, or a qualified name such as my.app.core/parse-line for one definition."))

(defn- target-namespace
  "Return the namespace of a target that names a namespace or a definition."
  [target]
  (if-let [ns-name (namespace target)]
    (symbol ns-name)
    target))

(defn parse-targets
  "Group `targets` by namespace, in the order each namespace first appears.

  Return `:targets` as namespace symbols and `:defs-by-target` as their definition names.
  A plain namespace selects all its definitions, so its entry is nil."
  [targets]
  {:targets (->> targets (map target-namespace) distinct vec)
   :defs-by-target (into {} (map (fn [[target names]]
                                   [target (when (every? namespace names) (mapv name names))]))
                         (group-by target-namespace targets))})

(defn usage-errors
  "Return what is wrong with the parsed command-line `options` and `targets`, each as a sentence; none means it can run."
  [options targets]
  (let [editing? (or (:apply options) (:restore options))
        target-count (->> targets (map target-namespace) distinct count)
        test-search? (or (seq (:test-dir options)) (:test-regex options))
        run-option? (or (seq (:test options))
                        test-search?
                        (seq (:src-dir options))
                        (seq (:def options))
                        (some #(some? (get options %)) [:since :timeout :baseline-timeout :jobs :trust-coverage :report :html :all-tests :jvm-per-target
                                                        :fresh :iterate :show-test-output]))]
    (cond-> []
      (and (:apply options) (:restore options))
      (conj "Give --apply or --restore, not both.")

      (and editing? run-option?)
      (conj (str "--apply and --restore run no tests, so they take no -t, --test-dir, --test-regex, --src-dir, -d, -s,"
                 " --timeout, --baseline-timeout, --jobs, --trust-coverage, -r, --html, -a, --show-test-output, --jvm-per-target, --fresh or --iterate."))

      (and (:fresh options) (:iterate options))
      (conj "Give --fresh or --iterate, not both.")

      (and (:apply options) (not (:restore options))
           ; mutate: skip some: only one target reaches some, so every? has the same truth value
           (or (not= 1 (count targets)) (some namespace targets)))
      (conj "--apply takes one target namespace.")

      (and (seq (:def options)) (not editing?) (not= 1 target-count))
      (conj "-d takes one target namespace. Use qualified names, such as my.a/f, with several namespaces.")

      (and (seq (:src-dir options)) (not editing?) (seq targets))
      (conj "Name the target namespaces, or give --src-dir to find them, not both.")

      (and (seq (:test options)) test-search?)
      (conj "Give -t, or --test-dir and --test-regex, not both."))))

(defn- run-test-namespaces
  "Return the run's test namespaces, and warn when -t leaves out tests the default search finds."
  [options]
  (let [dirs (or (not-empty (:test-dir options)) default-test-dirs)
        regex (or (:test-regex options) default-test-regex)]
    (if (seq (:test options))
      (let [named (:test options)
            ; the warning is only a hint, so a test folder that cannot be read does not stop a run that names its tests
            found (try (test-namespaces dirs regex) (catch Exception _ []))
            left-out (remove (set named) found)]
        (when (and (seq left-out) (not (::tests-selected? options)))
          (println (str "Warning: -t leaves out " (counted (count left-out) "test namespace")
                        "; a gap may be one that a left-out test closes.")))
        named)
      (or (not-empty (test-namespaces dirs regex))
          (throw (error/setup-error (str "No test namespace under " (str/join ", " dirs) " matches " regex
                                         ". Name one with -t, or use --test-dir and --test-regex.")))))))

(def ^:private default-src-dirs ["src"])

(defn- found-targets
  "Return the namespaces under `src-dirs`, or under `src`, less those whose `ns` form has `:mutate/skip`, each printed with its reason."
  [src-dirs]
  (let [dirs (or (not-empty src-dirs) default-src-dirs)
        found (namespaces-in dirs)
        skips (into {} (keep #(some->> (forms/namespace-skip (slurp (source-file %))) (vector %))) found)]
    (doseq [target found
            :let [reason (skips target)]
            :when reason]
      (println (str "Skipped " target ": " reason)))
    (or (not-empty (vec (remove skips found)))
        (throw (error/setup-error (str "No target namespace under " (str/join ", " dirs)
                                       (when (seq skips) " but those with :mutate/skip")
                                       ". Name one, or use --src-dir."))))))

(defn run-cli
  "Run the command line `args`, print what happened, and return the exit code.

  `kept` is where --apply keeps text, and `cache-dir` where a run keeps its outcomes.

  Exit 0 when no mutant survives or lacks coverage, 1 when one does, and 2 when the run cannot
  start or stops early. --apply writes one mutant into the file and --restore puts the code back;
  each returns 0, or 2 when it cannot. A run does not start while a mutant is applied, so no
  outcome of applied code is cached. -h and --help print the usage and options and return 0
  before any other argument is checked.

  `jvm` says what [[-main]] reads from the JVM's system properties: `in-child?` for a JVM that a run
  started, `tests-selected?` when its parent chose the test namespaces, and `baseline-command`
  to identify records made by a fresh command. `folder-lock` lets a child join its parent's run. `until-exit?` keeps
  the folder lock until the JVM ends, as a command line run must. A test that calls this function in such a JVM does not
  take them on."
  ([args kept cache-dir] (run-cli args kept cache-dir {}))
  ([args kept cache-dir jvm]
   (try
     (with-folder-lock jvm
       (fn [{:keys [in-child? tests-selected? baseline-targets baseline-command]
             :as jvm}]
         (let [{:keys [options arguments errors summary]} (cli/parse-opts args cli-options)
        ;; The raw arguments also count, so help wins over an option that takes "--help" as its value.
               help? (or (:help options) (some #{"-h" "--help"} args))
               targets (mapv symbol arguments)
               errors (when-not help? (into (vec errors) (usage-errors options targets)))]
           (if (or help? (seq errors))
             (do (println (str/join "\n" (concat errors [usage summary])))
                 (if help? 0 2))
             (cond
               (:restore options) (do (println (apply/restore-mutant kept))
                                      0)
          ; mutate: skip first: --apply takes exactly one target
               (:apply options) (do (println (apply/apply-mutant (source-file (first targets)) (:apply options) kept))
                                    0)
               (apply/applied-mutant kept) (throw (error/setup-error
                                                   (str "A mutant is still applied to "
                                                        (-> kept apply/applied-mutant :file apply/relative-path)
                                                        ". Put the code back with --restore before a run. If --restore"
                                                        " cannot finish, delete " kept " once you have what you need"
                                                        " from it.")))
               :else (let [{:keys [targets defs-by-target]} (parse-targets targets)
                           targets (or (not-empty targets) (found-targets (:src-dir options)))
                           test-nss (run-test-namespaces (assoc options ::tests-selected? tests-selected?))
                           run-options {::folder-lock (::folder-lock jvm)
                                        :folder-lock (:folder-lock jvm)
                                        :core-paths (:core-paths jvm)
                                        :lock-ms (:lock-ms jvm)
                                        :resource-locks (:resource-locks jvm)
                                        :defs (:def options)
                                        :defs-by-target defs-by-target
                                        :since (:since options)
                                        :timeout (:timeout options)
                                        :baseline-timeout (:baseline-timeout options)
                                        :jobs (:jobs options)
                                        :trust-coverage (:trust-coverage options)
                                        :report (:report options)
                                        :html (:html options)
                                        :all-tests (:all-tests options)
                                        :show-test-output (:show-test-output options)
                                        :fresh (:fresh options)
                                        :iterate (:iterate options)
                                        :cache-dir cache-dir
                                        :in-child? (boolean in-child?)
                                        :baseline-command baseline-command
                                        :run-outputs (:run-outputs jvm)
                                        :baseline-targets baseline-targets}]
                       (if (:jvm-per-target options)
                         (mutate-in-children (this-jvm) targets test-nss run-options)
                         (binding [run/*show-test-output* (:show-test-output options)]
                           (mutate targets test-nss run-options)))))))))
     (catch Throwable e
       (println (cond
                  (.isInterrupted (Thread/currentThread)) (str "The run failed: " (.getName (class e)))
                  (::error/setup (ex-data e)) (ex-message e)
                  :else (str "The run failed: " e)))
       2))))

(defn command-jvm
  "Read the private child handoff and command settings from JVM properties."
  []
  (let [folder-lock (some-> (System/getProperty "mutacio.folder-lock") edn/read-string)]
    {:until-exit? true
     :folder-lock folder-lock
     :core-paths (some-> (System/getProperty "mutacio.core-paths") edn/read-string)
     :run-outputs (some-> (System/getProperty "mutacio.run-outputs") edn/read-string)
     :in-child? (Boolean/getBoolean "mutacio.child")
     :tests-selected? (Boolean/getBoolean "mutacio.tests-selected")
     :baseline-command (when (Boolean/getBoolean "mutacio.child")
                         (System/getProperty "mutacio.baseline-command"))
     :baseline-targets (some-> (System/getProperty "mutacio.baseline-targets") edn/read-string)}))

(defn -main
  "Run the command line `args` as [[run-cli]] does, and exit with its code."
  {:mutate/skip "it exits the JVM, so no test calls it, and run-cli holds what it does"}
  [& args]
  (System/exit (run-cli args apply/applied-file (System/getProperty "mutacio.cache-dir" cache/default-dir)
                        (command-jvm))))
