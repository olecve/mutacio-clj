(ns mutacio.transport-frame-test
  (:require [clojure.test :refer [deftest is]] [mutacio.transport :as transport])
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
