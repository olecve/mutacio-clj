(ns mutacio.socket-worker-io-test
  (:require [clojure.java.io :as io] [clojure.test :refer [deftest is]] [mutacio.socket-worker :as socket-worker] [mutacio.transport :as transport])
  (:import (java.io ByteArrayOutputStream PipedInputStream PipedOutputStream)))

(deftest incomplete-utf8-does-not-keep-the-output-copier-or-log-open
  (with-open [input (PipedInputStream.) peer (PipedOutputStream. input)]
    (let [alive? (atom true) open? (atom true) closed? (promise) tail (atom "")
          output (proxy [ByteArrayOutputStream] [] (close [] (deliver closed? true)))
          process (proxy [Process] [] (getInputStream [] input) (isAlive [] @alive?))]
      (with-redefs [io/writer (fn [& _] (java.io.OutputStreamWriter. output "UTF-8"))
                    io/output-stream (fn [& _] output)]
        (.write peer 0xe2)
        (let [copying (transport/daemon "test-output" #(@#'socket-worker/drain-output! process "unused" tail open?))]
          (try
            (let [until (socket-worker/deadline 1000)]
              (while (and (pos? (.available input)) (pos? (socket-worker/remaining-ms until))) (Thread/sleep 5)))
            (is (zero? (.available input)))
            (reset! alive? false)
            (reset! open? false)
            (.join copying 200)
            (is (not (.isAlive copying)))
            (is (true? (deref closed? 200 false)))
            (finally (.close peer) (.interrupt copying) (.join copying 1000))))))))

(deftest zero-output-stop-wait-does-not-mean-an-unbounded-join
  (let [open? (atom true) started (promise) finished (promise)
        copying (transport/daemon "test-output-stop" #(try (deliver started true) (Thread/sleep 2000) (catch InterruptedException _ nil) (finally (deliver finished true))))]
    (try
      (is (true? (deref started 1000 false)))
      (let [stopping (transport/daemon "test-stop" #(@#'socket-worker/stop-output! copying open? 0))]
        (.join stopping 500)
        (is (not (.isAlive stopping)))
        (is (false? @open?))
        (is (true? (deref finished 100 false)))
        (is (not (.isAlive copying)))
        (when (.isAlive stopping) (.interrupt stopping) (.join stopping 1000)))
      (finally (.interrupt copying) (.join copying 1000)))))

(deftest raw-output-preserves-utf8-across-polls-and-bounds-the-tail
  (with-open [input (PipedInputStream. 65536) peer (PipedOutputStream. input)]
    (let [alive? (atom true) open? (atom true) closed? (promise) tail (atom "")
          output (proxy [ByteArrayOutputStream] [] (close [] (deliver closed? true)))
          process (proxy [Process] [] (getInputStream [] input) (isAlive [] @alive?))
          text (str (apply str (repeat 9000 "a")) "雪") bytes (.getBytes text "UTF-8")]
      (with-redefs [io/output-stream (fn [& _] output)]
        (let [copying (transport/daemon "test-output" #(@#'socket-worker/drain-output! process "unused" tail open?))]
          (try
            (.write peer bytes 0 (dec (alength bytes)))
            (let [until (socket-worker/deadline 1000)]
              (while (and (pos? (.available input)) (pos? (socket-worker/remaining-ms until))) (Thread/sleep 5)))
            (.write peer bytes (dec (alength bytes)) 1)
            (let [until (socket-worker/deadline 1000)]
              (while (and (pos? (.available input)) (pos? (socket-worker/remaining-ms until))) (Thread/sleep 5)))
            (is (zero? (.available input)))
            (reset! alive? false)
            (.join copying 1000)
            (is (not (.isAlive copying)))
            (is (true? (deref closed? 100 false)))
            (is (= text (.toString output "UTF-8")))
            (is (= (subs text (- (count text) 8192)) @tail))
            (finally (reset! open? false) (.interrupt copying) (.join copying 1000))))))))

(deftest rejected-private-streams-allow-a-later-authenticated-worker
  (let [credentials {:run-id "run"
                     :token "secret"
                     :worker 1
                     :generation 1}
        make-peer (fn [text]
                    (let [pipe (java.nio.channels.Pipe/open)
                          input (java.nio.channels.Channels/newInputStream (.source pipe))
                          peer (java.nio.channels.Channels/newOutputStream (.sink pipe))
                          output (ByteArrayOutputStream.) closed? (promise)]
                      (.write peer (.getBytes text "UTF-8"))
                      {:peer peer
                       :output output
                       :closed? closed?
                       :socket (proxy [java.net.Socket] []
                                 (getInputStream [] input)
                                 (getOutputStream [] output)
                                 (close [] (deliver closed? true) (.close input) (.close output)))}))
        peers (mapv make-peer [(str (transport/encode (assoc credentials :type :hello :token "wrong")) "\n")
                               (apply str (repeat (inc transport/bootstrap-line-limit) "x"))
                               (str (transport/encode (assoc credentials :type :hello)) "\n")])
        pending (atom peers) socket (atom nil) connection (atom nil) stages (atom {})
        server (proxy [java.net.ServerSocket] []
                 (setSoTimeout [_])
                 (accept [] (let [peer (first @pending)] (swap! pending subvec 1) (:socket peer))))]
    (try
      (let [authenticated (@#'socket-worker/accept-worker! server credentials (socket-worker/deadline 2000) 100 stages socket connection)]
        (is (instance? mutacio.socket_worker.AuthenticatedTransport authenticated))
        (is (empty? @pending))
        (doseq [peer (take 2 peers)]
          (is (true? (deref (:closed? peer) 100 false)))
          (is (zero? (.size ^ByteArrayOutputStream (:output peer)))))
        (is (= (str (transport/encode (assoc credentials :type :authenticated)) "\n")
               (.toString ^ByteArrayOutputStream (:output (last peers)) "UTF-8"))))
      (finally
        (when-let [c @connection] (.close ^java.io.Closeable c))
        (doseq [{:keys [peer socket]} peers] (.close ^java.io.OutputStream peer) (.close ^java.net.Socket socket))
        (.close server)))))

(deftest an-expired-startup-deadline-does-not-accept-another-connection
  (let [accepted? (atom false)
        server (proxy [java.net.ServerSocket] [] (accept [] (reset! accepted? true) nil))]
    (try
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"authentication timed out"
                            (@#'socket-worker/accept-worker! server {} 0 100 (atom {}) (atom nil) (atom nil))))
      (is (false? @accepted?))
      (finally (.close server)))))
