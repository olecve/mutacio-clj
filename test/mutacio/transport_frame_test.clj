(ns mutacio.transport-frame-test
  (:require [clojure.java.io :as io] [clojure.test :refer [deftest is]] [mutacio.transport :as transport])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream) (java.net Socket)))

(deftest oversized-bootstrap-without-a-newline-stops-after-one-excess-byte
  (let [limit transport/bootstrap-line-limit bytes (byte-array (* 10 limit) (byte 120))]
    (with-open [input (ByteArrayInputStream. bytes)]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"protocol line exceeds 4096 bytes" (transport/read-frame! input limit)))
      (is (= (- (alength bytes) (inc limit)) (.available input))))))

(deftest frame-reader-counts-bytes-and-accepts-the-exact-limit
  (with-open [input (ByteArrayInputStream. (.getBytes "雪\n{}\n\nlast" "UTF-8"))]
    (is (= "雪" (transport/read-frame! input 3)))
    (is (= "{}" (transport/read-frame! input 2)))
    (is (= "" (transport/read-frame! input 0)))
    (is (= "last" (transport/read-frame! input 4)))
    (is (nil? (transport/read-frame! input 4))))
  (with-open [input (ByteArrayInputStream. (.getBytes "雪\n" "UTF-8"))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"exceeds 2 bytes" (transport/read-frame! input 2)))))

(defn- stream-socket [source closed?]
  (let [input (if (string? source) (ByteArrayInputStream. (.getBytes source "UTF-8")) source) output (ByteArrayOutputStream.)]
    (proxy [Socket] []
      (getInputStream [] input)
      (getOutputStream [] output)
      (close [] (deliver closed? true) (.close input) (.close output)))))

(deftest bootstrap-limit-applies-before-decoding-or-authenticating
  (let [closed? (promise) checked? (atom false) input (ByteArrayInputStream. (byte-array 10000 (byte 120))) socket (stream-socket input closed?)]
    (with-open [connection (transport/socket-transport socket (fn []) 100 #(reset! checked? %))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"exceeds 4096 bytes" (transport/receive! connection 1000)))
      (is (true? (deref closed? 1000 false)))
      (is (false? @checked?))
      (is (= (- 10000 (inc transport/bootstrap-line-limit)) (.available input))))))

(deftest ordinary-message-over-the-line-limit-is-a-protocol-error
  (let [closed? (promise) socket (stream-socket (str "{:text \"" (apply str (repeat 64 "x")) "\"}\n") closed?)]
    (with-redefs [transport/message-line-limit 32]
      (with-open [connection (transport/socket-transport socket (fn []) 100)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"protocol line exceeds 32 bytes" (transport/receive! connection 1000)))
        (is (true? (deref closed? 1000 false)))))))

(deftest authentication-is-checked-before-the-next-frame
  (let [closed? (promise) checked (atom [])
        socket (stream-socket "{:token \"wrong\"}\n{:ordinary true}\n" closed?)]
    (with-open [connection (transport/socket-transport socket (fn []) 100
                                                       #(do (swap! checked conj %) (throw (ex-info "Bad token" {}))))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"connection failed" (transport/receive! connection 1000)))
      (is (= [{:token "wrong"}] @checked))
      (is (true? (deref closed? 1000 false))))))

(deftest authenticated-messages-use-the-larger-limit
  (let [closed? (promise) checked (atom []) message {:text (apply str (repeat 5000 "x"))}
        socket (stream-socket (str "{:token \"right\"}\n" (transport/encode message) "\n") closed?)]
    (with-open [connection (transport/socket-transport socket (fn []) 100 #(swap! checked conj %))]
      (is (= {:token "right"} (transport/receive! connection 1000)))
      (is (= message (transport/receive! connection 1000)))
      (is (= [{:token "right"}] @checked)))))

(deftest socket-send-writes-one-flushed-line-and-counts-utf8-bytes
  (let [input (java.io.PipedInputStream.) peer (java.io.PipedOutputStream. input)
        output (ByteArrayOutputStream.) flushes (atom 0)
        writer (proxy [java.io.OutputStreamWriter] [output "UTF-8"]
                 (flush [] (swap! flushes inc) (proxy-super flush)))
        socket (proxy [Socket] [] (getInputStream [] input) (getOutputStream [] output)
                      (close [] (.close peer) (.close input)))
        lost (atom 0)]
    (with-redefs [io/writer (fn [& _] writer)]
      (let [connection (transport/socket-transport socket #(swap! lost inc) 100)]
        (try
          (transport/send! connection {:snow "雪"})
          (is (= "{:snow \"雪\"}\n" (.toString output "UTF-8")))
          (is (= 1 @flushes))
          (is (= (alength (.getBytes "{:snow \"雪\"}\n" "UTF-8")) (:write-bytes (transport/socket-times connection))))
          (finally (.close connection)))
        (is (true? @(:closed? connection)))
        (is (not (.isAlive ^Thread @(:reader-thread connection))))
        (is (zero? @lost))))))

(deftest eof-wakes-the-inbox-after-delivering-queued-messages
  (let [lost (promise) closed (promise) socket (stream-socket "{:first true}\n{:second true}\n" closed)]
    (with-open [connection (transport/socket-transport socket #(deliver lost true) 100)]
      (is (true? (deref lost 500 false)))
      (is (= {:first true} (transport/receive! connection 0)))
      (is (= {:second true} (transport/receive! connection 0)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"connection closed" (transport/receive! connection 500)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"connection closed" (transport/receive! connection 0)))
      (is (= (alength (.getBytes "{:first true}\n{:second true}\n" "UTF-8")) (:read-bytes (transport/socket-times connection)))))))

(deftest empty-open-inbox-bounds-zero-and-negative-receive-waits
  (let [input (java.io.PipedInputStream.) peer (java.io.PipedOutputStream. input)
        socket (proxy [Socket] [] (getInputStream [] input) (getOutputStream [] (ByteArrayOutputStream.))
                      (close [] (.close peer) (.close input)))]
    (with-open [connection (transport/socket-transport socket (fn []) 100)]
      (doseq [wait-ms [-1 0 10]]
        (let [started (System/nanoTime)]
          (is (nil? (transport/receive! connection wait-ms)))
          (is (< (/ (- (System/nanoTime) started) 1e6) 500)))))))

(deftest failed-writes-become-setup-errors
  (let [input (java.io.PipedInputStream.) peer (java.io.PipedOutputStream. input)
        output (proxy [java.io.OutputStream] [] (write ([_] (throw (java.io.IOException. "broken"))) ([_ _ _] (throw (java.io.IOException. "broken")))))
        socket (proxy [Socket] [] (getInputStream [] input) (getOutputStream [] output)
                      (close [] (.close peer) (.close input)))]
    (with-open [connection (transport/socket-transport socket (fn []) 100)]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Could not write" (transport/send! connection {:message true})))
      (is (zero? (:write-bytes (transport/socket-times connection)))))))

(deftest socket-writes-use-the-shorter-phase-or-connection-allowance
  (doseq [[phase-ms connection-ms] [[20 5000] [5000 20] [0 5000]]]
    (let [release (java.util.concurrent.CountDownLatch. 1) threads (atom []) daemon transport/daemon
          closed? (atom false) outcome (promise)
          writer (proxy [java.io.Writer] []
                   (write ([_] (.await release 2000 java.util.concurrent.TimeUnit/MILLISECONDS))
                     ([_ _ _] (.await release 2000 java.util.concurrent.TimeUnit/MILLISECONDS)))
                   (flush []) (close []))
          socket (proxy [Socket] [] (close [] (reset! closed? true) (.countDown release)))
          connection (transport/->SocketTransport socket writer nil nil nil nil (atom {:write-ns 0
                                                                                       :write-bytes 0}) connection-ms)]
      (try
        (with-redefs [transport/daemon (fn [name f] (let [t (daemon name f)] (swap! threads conj t) t))]
          (transport/daemon "test-phase-write"
                            #(deliver outcome (try
                                                (binding [transport/*send-deadline-ns* (+ (System/nanoTime) (* phase-ms 1000000))]
                                                  (transport/send! connection {:message true}))
                                                :sent (catch clojure.lang.ExceptionInfo e (ex-message e)))))
          (is (= "The baseline worker message write timed out." (deref outcome 1000 :still-waiting)))
          (is @closed?))
        (finally
          (.countDown release)
          (doseq [^Thread t @threads] (.interrupt t) (.join t 500) (is (not (.isAlive t))))
          (.close socket))))))

(deftest write-waits-clamp-expiry-truncate-milliseconds-and-keep-the-connection-bound
  (is (= 7 (transport/send-wait-ms 7 nil 0)))
  (is (= 2 (transport/send-wait-ms 7 3999999 1000000)))
  (is (= 3 (transport/send-wait-ms 7 4000000 1000000)))
  (is (= 7 (transport/send-wait-ms 7 9000000 1000000)))
  (is (= 0 (transport/send-wait-ms 7 1000000 1000000)))
  (is (= 0 (transport/send-wait-ms 7 0 1000000))))
