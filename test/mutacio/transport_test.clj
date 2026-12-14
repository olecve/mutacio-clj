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
