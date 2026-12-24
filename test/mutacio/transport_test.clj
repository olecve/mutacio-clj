(ns mutacio.transport-test
  (:require [clojure.edn :as edn] [clojure.test :refer [deftest is]] [mutacio.transport :as transport]))

(def ^:private identity-fields {:run-id "run"
                                :worker 1
                                :generation 1
                                :input-fingerprint "hash"})

(deftest two-queues-keep-both-directions-apart-and-bound-receive
  (let [[main worker] (transport/queue-pair) message (transport/message identity-fields :stop {})]
    (is (nil? (transport/receive! main 1)))
    (transport/send! main message)
    (is (= message (transport/receive! worker 1)))
    (is (nil? (transport/receive! main 1)))
    (transport/send! worker message)
    (is (= message (transport/receive! main 1)))))

(deftest protocol-values-round-trip-as-plain-edn
  (let [message (transport/message identity-fields :baseline-job {:job-id 1
                                                                  :job {:id 1
                                                                        :type :tests
                                                                        :test-nss '[app-test]
                                                                        :tests '[app-test/one]}})]
    (is (= message (edn/read-string (pr-str (transport/validate! message)))))
    (doseq [value [(atom 1) (fn []) #'identity (Thread.) ##NaN]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid" (transport/validate! (assoc message :extra value)))))))

(deftest malformed-shapes-and-identities-stop-setup
  (let [message (transport/message identity-fields :stop {})]
    (doseq [invalid [(dissoc message :run-id) (assoc message :worker 0) (assoc message :generation -1) (assoc message :input-fingerprint nil) (assoc message :type :unknown) (assoc message :type :init) (assoc message :type :job-completed :job-id 1 :record {}) (assoc message :type :baseline-job :job-id 1 :job {:id 2})]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid" (transport/validate! invalid))))))

(deftest completion-rejects-malformed-records-and-failure-fields
  (let [record {:ms 1
                :covered {:tests {}
                          :recorded #{}
                          :reached-outside #{}
                          :hooked? false
                          :test-count 0
                          :test-ms {}}}
        message (transport/message identity-fields :job-completed {:job-id 0
                                                                   :work-ms 1
                                                                   :record record})]
    (is (= message (transport/validate! message)))
    (doseq [invalid [(assoc message :failure false) (assoc message :failure nil) (assoc message :failure "failed") (assoc message :work-ms -1)
                     (assoc-in message [:record :ms] -1) (assoc-in message [:record :covered :tests] {['app 'f] #{'unqualified}})
                     (assoc-in message [:record :covered :recorded] #{'not-a-definition-pair}) (assoc-in message [:record :covered :hooked?] nil)
                     (assoc-in message [:record :covered :test-count] -1) (assoc-in message [:record :covered :test-ms] {'app-test/test -1})
                     (assoc-in message [:record :captured-functions] [['unqualified 'unqualified]]) (assoc-in message [:record :note] 1)
                     (assoc-in message [:record :baseline-stages] "bad-times") (assoc-in message [:record :outcome] :failed)]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid" (transport/validate! invalid))))
    (is (= "failed" (:failure (transport/validate! (-> message (dissoc :record) (assoc :failure "failed"))))))))

(deftest init-validates-ordered-inputs-and-result-options
  (let [message (transport/message identity-fields :init {:targets [['app.core ["f"]]]
                                                          :test-nss '[app.core-test]
                                                          :options {:timeout nil
                                                                    :all-tests false
                                                                    :show-test-output false}})]
    (is (= message (transport/validate! message)))
    (doseq [invalid [(assoc message :targets {'app.core ["f"]}) (assoc message :test-nss #{'app.core-test}) (assoc-in message [:options :timeout] 0) (assoc-in message [:options :all-tests] nil) (assoc-in message [:targets 0 1] [42])]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid" (transport/validate! invalid))))))

(deftest plain-values-reject-nonfinite-numbers-records-and-opaque-values
  (doseq [value [nil false true :key 'a "s" 0 -1 1/2 [1] '(a) #{:a} {:a 1}]]
    (is (true? (transport/plain? value))))
  (doseq [value [##Inf ##-Inf ##NaN (Object.) (transport/->QueueTransport nil nil)
                 [1 (Object.)] (list 1 (Object.)) #{1 (Object.)} {:a (Object.)} {(Object.) 1}]]
    (is (false? (transport/plain? value)))))

(deftest jobs-require-vectors-and-every-inventory-member
  (let [base {:type :namespaces
              :test-nss '[a b]
              :namespaces '[a b]}]
    (is (true? (transport/job? base)))
    (is (true? (transport/job? {:type :namespaces
                                :test-nss []
                                :namespaces []})))
    (doseq [invalid [nil [] (assoc base :type :unknown) (assoc base :test-nss '(a b))
                     (assoc base :test-nss '[a 1]) (assoc base :namespaces '(a b))
                     (assoc base :namespaces '[a outside])]]
      (is (false? (transport/job? invalid))))))

(deftest single-test-jobs-require-qualified-tests-from-one-inventory-namespace
  (let [base {:type :tests
              :test-nss '[a b]
              :tests '[a/one a/two]}]
    (is (true? (transport/job? base)))
    (is (true? (transport/job? (assoc base :tests []))))
    (doseq [tests ['(a/one) '[a/one unqualified] '[a/one outside/two] '[a/one b/two]]]
      (is (false? (transport/job? (assoc base :tests tests)))))))

(deftest batch-jobs-require-every-child-to-use-the-same-inventory
  (let [child {:type :namespaces
               :test-nss '[a b]
               :namespaces '[a]}
        base {:type :batch
              :test-nss '[a b]
              :jobs [child child]}]
    (is (true? (transport/job? base)))
    (is (true? (transport/job? (assoc base :jobs []))))
    (doseq [jobs [(list child) [child (assoc child :type :unknown)] [child (assoc child :test-nss '[a])]]]
      (is (false? (transport/job? (assoc base :jobs jobs)))))))

(defn- completed-message []
  (transport/message identity-fields :job-completed
                     {:job-id 0
                      :work-ms 0
                      :record {:ms 0
                               :covered {:tests {['app 'f] #{'app-test/one 'app-test/two}}
                                         :recorded #{['app 'f]}
                                         :reached-outside #{}
                                         :hooked? false
                                         :test-count 0
                                         :test-ms {'app-test/one 0
                                                   'app-test/two 1}}
                               :captured-functions [['app/f 'other/g]]
                               :baseline-stages {:one 0
                                                 :two 1}
                               :baseline-recording-stages {:one 0
                                                           :two 1}}}))

(deftest baseline-record-accepts-zero-work-and-test-times
  (let [message (completed-message)]
    (is (= message (transport/validate! message)))))

(deftest definition-keys-require-exactly-two-symbols-in-a-vector
  (let [message (completed-message)]
    (doseq [key ['(app f) '[app] '[app f g] '[app 1] [1 'f]]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid"
                            (transport/validate! (assoc-in message [:record :covered :tests] {key #{'app-test/one}})))))))

(deftest baseline-record-checks-every-test-identity
  (let [message (completed-message)]
    (doseq [[path value] [[[:record :covered :tests ['app 'f]] #{'app-test/one 'unqualified}]
                          [[:record :covered :test-ms] {'app-test/one 0
                                                        'unqualified 1}]
                          [[:record :captured-functions] [['app/f 'other/g] ['app/f 'unqualified]]]]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid" (transport/validate! (assoc-in message path value)))))))

(deftest baseline-record-checks-every-time-and-definition
  (let [message (completed-message)]
    (doseq [[path value] [[[:record :covered :recorded] #{['app 'f] ['app 1]}]
                          [[:record :covered :reached-outside] #{['app 'f] ['app 1]}]
                          [[:record :covered :test-ms] {'app-test/one 0
                                                        'app-test/two -1}]
                          [[:record :baseline-stages] {:one 0
                                                       :two -1}]
                          [[:record :baseline-recording-stages] {:one 0
                                                                 :two -1}]]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid" (transport/validate! (assoc-in message path value)))))))

(deftest init-checks-every-target-definition-and-test-namespace
  (let [message (transport/message identity-fields :init
                                   {:targets [['app ["f"]] ['other ["g"]]]
                                    :test-nss '[app-test other-test]
                                    :options {:timeout nil
                                              :all-tests false
                                              :show-test-output false}})]
    (doseq [invalid [(assoc message :targets [['app ["f"]] ['other ["g" 1]]])
                     (assoc message :targets [['app ["f"]] [1 ["g"]]])
                     (assoc message :test-nss '[app-test 1])]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid" (transport/validate! invalid))))))

(deftest load-replies-allow-only-absent-or-string-failures
  (doseq [failure [nil "failed"]]
    (let [message (transport/message identity-fields :loaded {:failure failure})]
      (is (= message (transport/validate! message)))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid" (transport/validate! (transport/message identity-fields :loaded {:failure false})))))

(deftest control-and-job-start-replies-have-valid-shapes
  (doseq [type [:snapshot :stop :stopped]]
    (let [message (transport/message identity-fields type {})]
      (is (= message (transport/validate! message)))))
  (let [message (transport/message identity-fields :job-started {:job-id 0})]
    (is (= message (transport/validate! message)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid" (transport/validate! (dissoc message :job-id))))))

(deftest retry-replies-name-only-the-next-two-permitted-attempts
  (doseq [attempt [2 3]]
    (let [message (transport/message identity-fields :job-retrying {:job-id 0
                                                                    :attempt attempt})]
      (is (= message (transport/validate! message)))))
  (doseq [payload [{:job-id nil
                    :attempt 2}
                   {:job-id 0
                    :attempt 1}
                   {:job-id 0
                    :attempt 4}
                   {:job-id 0}]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid" (transport/validate! (transport/message identity-fields :job-retrying payload))))))

(defn- with-sockets [f]
  (with-open [server (java.net.ServerSocket. 0 1 (java.net.InetAddress/getByName "127.0.0.1"))
              client (java.net.Socket. "127.0.0.1" (.getLocalPort server))
              accepted (.accept server)
              main (transport/socket-transport accepted)
              worker (transport/socket-transport client)]
    (f main worker)))

(deftest socket-round-trip-fixes-print-settings-and-flushes-utf8-lines
  (with-sockets
    (fn [main worker]
      (let [message {:unicode "å雪\nline"
                     :many (vec (range 50))
                     :nested {:a/b {:c/d [1 2 3]}}}]
        (binding [*print-length* 1 *print-level* 1 *print-meta* true *print-dup* true *print-readably* false *print-namespace-maps* true]
          (transport/send! main message))
        (is (= message (transport/receive! worker 1000)))
        (transport/send! worker {:reply :received})
        (is (= {:reply :received} (transport/receive! main 1000)))
        (is (pos? (:write-bytes (transport/socket-times main))))
        (is (pos? (:read-bytes (transport/socket-times main))))
        (is (every? nat-int? (vals (transport/socket-times main))))))))

(deftest socket-timeouts-include-a-nonblocking-zero
  (with-sockets
    (fn [main _]
      (doseq [wait-ms [0 20]]
        (let [started (System/nanoTime)]
          (is (nil? (transport/receive! main wait-ms)))
          (is (< (/ (- (System/nanoTime) started) 1e6) 500)))))))

(deftest socket-malformed-lines-become-bounded-setup-errors
  (with-sockets
    (fn [main worker]
      (let [writer (:writer worker)]
        (.write ^java.io.Writer writer "{:unclosed\n") (.flush ^java.io.Writer writer)
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Malformed" (transport/receive! main 1000)))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Malformed" (transport/receive! main 0)))))))

(deftest socket-lines-accept-only-one-plain-map
  (doseq [line ["" "nil" "[]" "{} {}" "{} :mutacio.transport/eof" "{:a ##NaN}" "{:a #inst \"2020-01-01\"}" "#unknown {}" "{:a #=(System/exit 0)}"]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Malformed" (transport/decode line))))
  (is (= {:a [nil 'symbol :key 1/2 #{1}]} (transport/decode "{:a [nil symbol :key 1/2 #{1}]}")))
  (doseq [message [[] {:opaque (Object.)}]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"plain EDN" (transport/encode message))))
  (with-sockets
    (fn [main _]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"plain EDN" (transport/send! main {:opaque (Object.)}))))))

(deftest connection-loss-wakes-the-inbox-and-the-loss-callback
  (with-open [server (java.net.ServerSocket. 0 1 (java.net.InetAddress/getByName "127.0.0.1"))
              client (java.net.Socket. "127.0.0.1" (.getLocalPort server))
              accepted (.accept server)]
    (let [lost (promise)]
      (with-open [main (transport/socket-transport accepted #(deliver lost true))]
        (.close client)
        (is (true? (deref lost 1000 false)))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"closed" (transport/receive! main 1000)))))))

(deftest a-blocked-socket-write-has-a-short-bound
  (let [input (java.io.PipedInputStream.) peer (java.io.PipedOutputStream. input) release (java.util.concurrent.CountDownLatch. 1)
        output (proxy [java.io.OutputStream] [] (write ([_] (.await release 1000 java.util.concurrent.TimeUnit/MILLISECONDS)) ([_ _ _] (.await release 1000 java.util.concurrent.TimeUnit/MILLISECONDS))))
        socket (proxy [java.net.Socket] [] (getInputStream [] input) (getOutputStream [] output) (close [] (.countDown release) (.close peer) (.close input)))]
    (with-open [connection (transport/socket-transport socket (fn []) 20)]
      (let [started (System/nanoTime)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"write timed out" (transport/send! connection {:a 1})))
        (is (< (/ (- (System/nanoTime) started) 1e6) 500))))))

(deftest worker-stage-work-rejects-invalid-times
  (doseq [message [(transport/message identity-fields :loaded {:load-ms -1}) (transport/message identity-fields :loaded {:load-ms "slow"}) (transport/message identity-fields :stopped {:lock-ms -1}) (transport/message identity-fields :stopped {:transport-times {:parse-ms -1}}) (transport/message identity-fields :stopped {:transport-times "slow"})]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid" (transport/validate! message)))))

(deftest socket-framing-and-inbox-work-over-private-streams
  (let [to-main (java.nio.channels.Pipe/open) to-worker (java.nio.channels.Pipe/open)
        main-input (java.nio.channels.Channels/newInputStream (.source to-main)) worker-output (java.nio.channels.Channels/newOutputStream (.sink to-main))
        worker-input (java.nio.channels.Channels/newInputStream (.source to-worker)) main-output (java.nio.channels.Channels/newOutputStream (.sink to-worker))
        socket (fn [input output] (proxy [java.net.Socket] [] (getInputStream [] input) (getOutputStream [] output) (close [] (.close ^java.io.InputStream input) (.close ^java.io.OutputStream output))))]
    (with-open [main (transport/socket-transport (socket main-input main-output) (fn []) 1000)
                worker (transport/socket-transport (socket worker-input worker-output) (fn []) 1000)]
      (let [message {:unicode "雪å\nline"
                     :items (vec (range 20))
                     :nested {:a/b {:c/d [1 2]}}}]
        (binding [*print-length* 1 *print-level* 1 *print-meta* true *print-dup* true *print-readably* false *print-namespace-maps* true]
          (transport/send! main message))
        (is (= message (transport/receive! worker 1000)))
        (transport/send! worker {:reply :received})
        (is (= {:reply :received} (transport/receive! main 1000)))
        (is (nil? (transport/receive! main 0)))
        (is (nil? (transport/receive! main 20)))
        (is (pos? (:read-bytes (transport/socket-times main))))
        (.write ^java.io.Writer (:writer worker) "{broken\n") (.flush ^java.io.Writer (:writer worker))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Malformed" (transport/receive! main 1000)))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Malformed" (transport/receive! main 0)))))))

(deftest worker-stage-work-accepts-zero-and-checks-every-field
  (doseq [[type payload] [[:loaded {:load-ms 0}] [:loaded {:load-ms 7
                                                           :failure "failed"}]
                          [:stopped {:lock-ms 0
                                     :transport-times {}}]
                          [:stopped {:lock-ms 7
                                     :transport-times {:write-ms 0
                                                       :read-bytes 2}}]]]
    (let [message (transport/message identity-fields type payload)]
      (is (= message (transport/validate! message)))))
  (doseq [[type payload] [[:loaded {:load-ms false}] [:stopped {:lock-ms "slow"}]
                          [:stopped {:transport-times {:write-ms 0
                                                       :read-bytes -1}}]
                          [:stopped {:transport-times {:write-ms 0
                                                       :read-bytes 1.5}}]]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid" (transport/validate! (transport/message identity-fields type payload))))))

(deftest socket-times-converts-nanoseconds-and-keeps-byte-counts
  (is (= {:write-ms 1
          :parse-ms 2
          :write-bytes 7
          :read-bytes 9}
         (transport/socket-times {:times (atom {:write-ns 1999999
                                                :parse-ns 2000000
                                                :write-bytes 7
                                                :read-bytes 9})}))))

(deftest daemon-starts-with-the-requested-name
  (let [seen (promise) thread (transport/daemon "test-daemon" #(deliver seen [(.getName (Thread/currentThread)) (.isDaemon (Thread/currentThread))]))]
    (try
      (is (= ["test-daemon" true] (deref seen 500 nil)))
      (finally (.interrupt thread) (.join thread 500) (is (not (.isAlive thread)))))))

(deftest encoding-fixes-each-print-setting-before-writing
  (let [message (with-meta {:a/b {:c/d [1 2 3]}
                            :text "snow\n雪"}
                  {:private true})
        expected "{:a/b {:c/d [1 2 3]}, :text \"snow\\n雪\"}"]
    (doseq [settings [{#'*print-length* 1} {#'*print-level* 1} {#'*print-meta* true}
                      {#'*print-dup* true} {#'*print-readably* false} {#'*print-namespace-maps* true}]]
      (with-bindings settings (is (= expected (transport/encode message)))))))

(deftest phase-write-allowance-is-limited-and-clamps-to-zero
  (is (= 7 (transport/send-wait-ms 7 nil 0)))
  (is (= 2 (transport/send-wait-ms 7 3999999 1000000)))
  (is (= 3 (transport/send-wait-ms 7 4000000 1000000)))
  (is (= 7 (transport/send-wait-ms 7 9000000 1000000)))
  (is (= 0 (transport/send-wait-ms 7 1000000 1000000)))
  (is (= 0 (transport/send-wait-ms 7 0 1000000))))

(deftest failed-work-and-resource-times-validate-every-optional-field
  (doseq [work [nil 0 7] stages [nil {}
                                 {:recording-ms 0
                                  :plain-ms 7}]]
    (let [message (transport/message identity-fields :job-completed
                                     {:job-id 0
                                      :failure "failed"
                                      :work-ms work
                                      :baseline-stages stages})]
      (is (= message (transport/validate! message)))))
  (doseq [fields [{:work-ms -1} {:work-ms "7"}
                  {:baseline-stages []} {:baseline-stages "slow"}
                  {:baseline-stages {:recording-ms 0
                                     :plain-ms -1}}]]
    (is (thrown? clojure.lang.ExceptionInfo
                 (transport/validate! (transport/message identity-fields :job-completed
                                                         (merge {:job-id 0
                                                                 :failure "failed"}
                                                                fields))))))
  (doseq [waits [nil {}
                 {:core-wait-ms 0
                  :machine-wait-ms 7}]]
    (let [message (transport/message identity-fields :stopped {:resource-waits waits})]
      (is (= message (transport/validate! message)))))
  (doseq [waits [[] "slow" {:core-wait-ms 0
                            :machine-wait-ms -1}]]
    (is (thrown? clojure.lang.ExceptionInfo
                 (transport/validate! (transport/message identity-fields :stopped {:resource-waits waits})))))
  (doseq [work [nil 0 7]]
    (let [message (assoc-in (completed-message) [:record :baseline-failed-work-ms] work)]
      (is (= message (transport/validate! message)))))
  (doseq [work [-1 "7"]]
    (is (thrown? clojure.lang.ExceptionInfo
                 (transport/validate! (assoc-in (completed-message) [:record :baseline-failed-work-ms] work))))))

(deftest close-within-marks-intent-and-bounds-the-reader-join
  (doseq [wait-ms [0 100]]
    (let [closed? (atom false) observed (atom nil)
          release (java.util.concurrent.CountDownLatch. 1)
          thread (transport/daemon "test-close-reader"
                                   #(try (.await release 500 java.util.concurrent.TimeUnit/MILLISECONDS)
                                         (catch InterruptedException _ nil)))
          socket (proxy [java.net.Socket] []
                   (close [] (reset! observed @closed?) (when (pos? wait-ms) (.countDown release))))
          connection (transport/->SocketTransport socket nil nil nil closed? (atom thread) nil nil)]
      (try
        (transport/close-within! connection wait-ms)
        (is (true? @observed))
        (is (= (zero? wait-ms) (.isAlive thread)))
        (finally
          (.countDown release) (.interrupt thread) (.join thread 500)
          (is (not (.isAlive thread))) (.close socket)))))
  (let [closed? (atom false)]
    (transport/close-within! (reify java.io.Closeable (close [_] (reset! closed? true))) 0)
    (is @closed?)))

(deftest job-failure-diagnostics-validate-kinds-tests-and-timeout-locations
  (doseq [fields [{}
                  {:baseline-failure-kind :test
                   :baseline-failed-test 'app-test/fails}
                  {:baseline-failure-kind :timeout
                   :baseline-timeout-frame "app_test$hangs.invoke(core.clj:9)"}]]
    (let [message (transport/message identity-fields :job-completed (merge {:job-id 0
                                                                            :failure "failed"}
                                                                           fields))]
      (is (= message (transport/validate! message)))))
  (doseq [fields [{:baseline-failure-kind :hang} {:baseline-failed-test 'unqualified}
                  {:baseline-failed-test "app-test/fails"} {:baseline-timeout-frame 9}]]
    (is (thrown? clojure.lang.ExceptionInfo
                 (transport/validate! (transport/message identity-fields :job-completed
                                                         (merge {:job-id 0
                                                                 :failure "failed"}
                                                                fields)))))))
