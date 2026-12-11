(ns mutacio.lock-test
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is use-fixtures]]
   [clojure.tools.cli :as cli]
   [mutacio.apply :as apply]
   [mutacio.cache :as cache]
   [mutacio.fixtures :as fixtures]
   [mutacio.lock :as lock]
   [mutacio.main :as main]
   [mutacio.temp-dir :as temp-dir])
  (:import
   (java.lang ProcessHandle)
   (java.net InetAddress)
   (java.nio.file Files LinkOption)
   (java.nio.file.attribute FileAttribute PosixFilePermissions)
   (java.util.concurrent TimeUnit)))

(def ^:dynamic *root* nil)
(def ^:dynamic *project* nil)
(def ^:dynamic *processes* nil)

(use-fixtures :each
  (fn [f]
    (temp-dir/with-dir "mutacio-lock-"
      (fn [root]
        (let [project (doto (io/file root "project") .mkdir)
              previous (System/getProperty "mutacio.lock-dir")
              processes (atom [])]
          (System/setProperty "mutacio.lock-dir" (str (io/file root "locks")))
          (try
            (binding [*root* root *project* project *processes* processes]
              (with-redefs [lock/project-folder #(.getCanonicalPath project)] (f)))
            (finally
              (doseq [^Process process @processes]
                (.destroyForcibly process)
                (.waitFor process 10 TimeUnit/SECONDS))
              (if previous
                (System/setProperty "mutacio.lock-dir" previous)
                (System/clearProperty "mutacio.lock-dir")))))))))

(defn- command [args]
  (let [exit (atom nil)
        out (with-out-str (reset! exit (main/run-cli args (str (io/file *project* "applied.edn")) (str (io/file *project* "cache")))))]
    {:exit @exit
     :out out}))

(defn- expected-message []
  (str "Another mutacio run uses this folder: " (.getCanonicalPath *project*) ". Wait for it, or run in another worktree.\n"))

(defn- spawn [mode control]
  (let [command [(str (io/file (System/getProperty "java.home") "bin" "java"))
                 (str "-Dmutacio.lock-dir=" (System/getProperty "mutacio.lock-dir"))
                 "-cp" (main/absolute-classpath (System/getProperty "java.class.path"))
                 "clojure.main" "-m" "mutacio.lock-process" mode (str control)]
        process (-> (ProcessBuilder. ^java.util.List command)
                    main/without-option-variables
                    (.directory *project*)
                    (#(do (.put (.environment ^ProcessBuilder %) "MUTACIO_LOCK_DIR" (str (io/file *root* "environment-locks"))) %))
                    (.redirectErrorStream true)
                    (.redirectOutput (io/file *root* (str mode ".out")))
                    .start)]
    (swap! *processes* conj process)
    process))

(defn- await-file [file]
  (let [deadline (+ (System/nanoTime) 60000000000)]
    (loop []
      (cond
        (.exists (io/file file)) true
        (> (System/nanoTime) deadline) (throw (ex-info (str "No signal at " file) {}))
        :else (do (Thread/sleep 20) (recur))))))

(defn- process-result [^Process process mode]
  (is (.waitFor process 60 TimeUnit/SECONDS) "the command ended")
  {:exit (.exitValue process)
   :out (slurp (io/file *root* (str mode ".out")))})

(deftest same-folder-stops-before-project-cache-or-argument-work
  (lock/with-folder *project* nil
    (fn [_]
      (with-redefs [cli/parse-opts (fn [& _] (throw (AssertionError. "parsed arguments")))
                    apply/applied-mutant (fn [& _] (throw (AssertionError. "read project")))
                    main/load-namespaces (fn [& _] (throw (AssertionError. "loaded project")))
                    cache/project-cache (fn [& _] (throw (AssertionError. "opened cache")))]
        (is (= {:exit 2
                :out (expected-message)} (command ["missing"]))))))
  (is (empty? (seq (.listFiles *project*)))))

(deftest apply-takes-the-lock-before-reading-or-writing
  (lock/with-folder *project* nil
    (fn [_]
      (with-redefs [apply/apply-mutant (fn [& _] (throw (AssertionError. "applied mutant")))]
        (is (= {:exit 2
                :out (expected-message)} (command ["missing" "--apply" "1:1:inc"])))))))

(deftest restore-takes-the-lock-before-reading-or-writing
  (lock/with-folder *project* nil
    (fn [_]
      (with-redefs [apply/restore-mutant (fn [& _] (throw (AssertionError. "restored mutant")))]
        (is (= {:exit 2
                :out (expected-message)} (command ["--restore"])))))))

(deftest separate-folders-can-run-at-the-same-time
  (let [other (doto (io/file *root* "other-worktree") .mkdir)]
    (lock/with-folder *project* nil
      (fn [_]
        (with-redefs [lock/project-folder #(.getCanonicalPath other)]
          (is (= 0 (:exit (command ["--help"])))))
        (lock/with-folder other nil
          (fn [_]
            (is (= 2 (:exit (command ["--help"]))))))))
    (is (= 0 (:exit (command ["--help"]))))))

(deftest canonical-folder-aliases-share-the-lock
  (let [alias (.toPath (io/file *root* "alias"))]
    (Files/createSymbolicLink alias (.toPath *project*) (make-array FileAttribute 0))
    (is (= (lock/folder-files *project*) (lock/folder-files (str alias))))
    (lock/with-folder (str alias) nil
      (fn [_] (is (= 2 (:exit (command ["--help"]))))))))

(deftest read-only-project-needs-no-lock-files-in-the-project
  (let [path (.toPath *project*)
        source (io/file *project* "target.clj")
        report (str (io/file *root* "run.edn"))
        permissions (Files/getPosixFilePermissions path (make-array LinkOption 0))]
    (spit source fixtures/target-source)
    (try
      (Files/setPosixFilePermissions path (PosixFilePermissions/fromString "r-x------"))
      (fixtures/with-project "labels"
        (fn []
          (with-redefs [main/source-file (constantly source)
                        main/load-namespaces (fn [& _] {})]
            (doseq [cache-dir [nil (str (io/file *root* "cache"))]]
              (with-out-str (main/mutate '[mutacio.fixtures.target] '[mutacio.fixtures.target-test]
                                         {:report report
                                          :guard-root *project*
                                          :cache-dir cache-dir}))
              (is (nil? (:stopped (edn/read-string (slurp report)))))))))
      (is (= ["target.clj"] (vec (.list *project*))))
      (is (= fixtures/target-source (slurp source)))
      (is (= 2 (count (.listFiles (lock/lock-dir)))))
      (finally (Files/setPosixFilePermissions path permissions)))))

(deftest same-jvm-contention-never-opens-another-channel
  (let [open @#'lock/open-channel
        opened (atom [])]
    (with-redefs [lock/open-channel (fn [path] (swap! opened conj path) (open path))]
      (lock/with-folder *project* nil
        (fn [_]
          (let [before @opened]
            (dotimes [_ 2] (is (= 2 (:exit (command ["--help"])))))
            (is (= 2 (count before)))
            (is (= before @opened))
            (is (= 2 (:exit (process-result (spawn "command" *root*) "command"))))))))))

(deftest normal-end-releases-the-lock-between-commands
  (dotimes [_ 3] (is (= 0 (:exit (command ["--help"]))))))

(deftest exception-releases-the-lock
  (is (thrown-with-msg? Exception #"broken" (lock/with-folder *project* nil (fn [_] (throw (Exception. "broken"))))))
  (is (= 0 (:exit (command ["--help"])))))

(deftest acquisition-exception-releases-both-files
  (with-redefs [lock/write-token! (fn [& _] (throw (Exception. "broken token write")))]
    (is (thrown-with-msg? Exception #"broken token write" (lock/with-folder *project* nil identity))))
  (is (= 0 (:exit (command ["--help"])))))

(deftest liveness-open-exception-releases-the-owner-file
  (let [open @#'lock/open-channel]
    (with-redefs [lock/open-channel (fn [path]
                                      (if (str/ends-with? path ".live")
                                        (throw (Exception. "broken liveness open"))
                                        (open path)))]
      (is (thrown-with-msg? Exception #"broken liveness open" (lock/with-folder *project* nil identity)))))
  (is (= 0 (:exit (command ["--help"])))))

(deftest command-exception-releases-the-lock
  (with-redefs [apply/restore-mutant (fn [& _] (throw (Exception. "broken")))]
    (is (= 2 (:exit (command ["--restore"])))))
  (is (= 0 (:exit (command ["--help"])))))

(deftest successive-direct-mutate-calls-release-the-lock-and-report-time
  (let [report (str (io/file *root* "run.edn"))
        source (io/file *project* "target.clj")]
    (spit source fixtures/target-source)
    (fixtures/with-project "labels"
      (fn []
        (with-redefs [main/source-file (constantly source)
                      main/load-namespaces (fn [& _] {})]
          (dotimes [_ 2]
            (with-out-str (main/mutate '[mutacio.fixtures.target] '[mutacio.fixtures.target-test]
                                       {:report report
                                        :guard-root *project*
                                        :cache-dir (str (io/file *root* "cache"))}))
            (is (nat-int? (:lock-ms (edn/read-string (slurp report)))))))))
    (is (= 0 (:exit (command ["--help"]))))))

(deftest direct-mutate-exception-releases-the-lock
  (is (thrown? Exception (main/mutate '[missing] [] {})))
  (is (= 0 (:exit (command ["--help"])))))

(deftest direct-mutate-takes-the-lock-before-finding-source
  (lock/with-folder *project* nil
    (fn [_]
      (is (thrown-with-msg? Exception #"Another mutacio run" (main/mutate '[missing] [] {}))))))

(deftest direct-children-takes-the-lock-before-cache-work
  (lock/with-folder *project* nil
    (fn [_]
      (is (thrown-with-msg? Exception #"Another mutacio run" (main/mutate-in-children {} '[missing] [] {}))))))

(deftest default-lock-folder-separates-hosts
  (let [previous (System/getProperty "user.home")]
    (System/clearProperty "mutacio.lock-dir")
    (System/setProperty "user.home" (str *root*))
    (try
      (when-not (System/getenv "MUTACIO_LOCK_DIR")
        (is (= (io/file *root* ".cache" "mutacio" "locks" (.getHostName (InetAddress/getLocalHost))) (lock/lock-dir))))
      (finally (System/setProperty "user.home" previous)))))

(deftest property-selects-the-complete-lock-folder
  (is (= (io/file *root* "locks") (lock/lock-dir)))
  (is (re-matches #"[a-f0-9]{64}\.lock" (.getName (io/file (:owner (lock/folder-files *project*)))))))

(deftest environment-selects-the-complete-lock-folder
  (let [result (process-result (spawn "environment" *root*) "environment")]
    (is (= 0 (:exit result)))
    (is (= (str (io/file *root* "environment-locks") "\n") (:out result)))))

(deftest property-takes-priority-over-the-environment
  (let [result (process-result (spawn "configured" *root*) "configured")]
    (is (= 0 (:exit result)))
    (is (= (str (io/file *root* "locks") "\n") (:out result)))))

(deftest child-identity-is-explicit-and-not-read-by-run-cli
  (let [previous (System/getProperty "mutacio.folder-lock")]
    (System/setProperty "mutacio.folder-lock" "invalid EDN")
    (try
      (is (= 0 (:exit (command ["--help"]))))
      (finally
        (if previous (System/setProperty "mutacio.folder-lock" previous) (System/clearProperty "mutacio.folder-lock"))))))

(deftest child-with-a-wrong-token-does-not-join-the-run
  (lock/with-folder *project* nil
    (fn [{:keys [identity]}]
      (is (thrown-with-msg? Exception #"ended or changed" (lock/with-folder *project* (assoc identity :token "wrong") identity)))
      (is (= 2 (:exit (command ["--help"])))))))

(deftest child-with-an-invalid-identity-does-no-command-work
  (let [exit (atom nil)
        out (with-out-str (reset! exit (main/run-cli ["--help"] "unused" "unused" {:folder-lock {}})))]
    (is (= 2 @exit))
    (is (str/includes? out "no valid folder lock identity"))
    (is (= 0 (:exit (command ["--help"]))))))

(deftest child-cannot-rejoin-an-ended-run
  (let [identity (lock/with-folder *project* nil :identity)]
    (is (thrown-with-msg? Exception #"ended or changed" (lock/with-folder *project* identity identity)))
    (is (= 0 (:exit (command ["--help"]))))))

(deftest same-jvm-child-keeps-liveness-after-the-parent-returns
  (let [ready (promise)
        release (promise)
        child (atom nil)]
    (try
      (lock/with-folder *project* nil
        (fn [{:keys [identity]}]
          (reset! child (future (lock/with-folder *project* identity
                                  (fn [_] (deliver ready true) @release))))
          (is (true? (deref ready 10000 :timeout)))))
      (is (= 2 (:exit (command ["--help"]))))
      (deliver release true)
      (is (true? (deref @child 10000 :timeout)))
      (is (= 0 (:exit (command ["--help"]))))
      (finally
        (deliver release true)
        (when @child (deref @child 10000 :timeout))))))

(deftest stale-child-identity-cannot-join-a-new-run
  (let [old-identity (lock/with-folder *project* nil :identity)]
    (lock/with-folder *project* nil
      (fn [_]
        (is (thrown-with-msg? Exception #"ended or changed" (lock/with-folder *project* old-identity identity)))
        (is (= 2 (:exit (command ["--help"]))))))))

(deftest held-folder-blocks-a-real-child-jvm
  (lock/with-folder *project* nil
    (fn [_]
      (let [result (process-result (spawn "command" *root*) "command")]
        (is (= {:exit 2
                :out (expected-message)} result)))))
  (is (= 0 (:exit (process-result (spawn "command" *root*) "command")))))

(deftest shutdown-releases-the-folder
  (let [process (spawn "hold" *root*)]
    (await-file (io/file *root* "ready"))
    (is (= 2 (:exit (command ["--help"]))))
    (.destroy process)
    (is (.waitFor process 20 TimeUnit/SECONDS))
    (is (= 0 (:exit (command ["--help"]))))))

(deftest a-command-line-run-keeps-the-folder-until-its-jvm-ends
  (let [control (doto (io/file *root* "linger") .mkdir)
        process (spawn "linger" control)]
    (await-file (io/file control "returned"))
    (is (= {:exit 2
            :out (expected-message)} (command ["--help"])))
    (spit (io/file control "release") "release")
    (is (.waitFor process 20 TimeUnit/SECONDS))
    (is (= 0 (:exit (command ["--help"]))))))

(deftest a-child-joins-a-run-whose-owner-is-another-process
  (let [process (spawn "hold" *root*)
        files (@#'lock/folder-files (.getCanonicalPath *project*))]
    (await-file (io/file *root* "ready"))
    (let [identity (assoc files :token (slurp (:owner files)))]
      (is (= :joined (lock/with-folder *project* identity (constantly :joined)))))
    (spit (io/file *root* "release") "release")
    (is (.waitFor process 20 TimeUnit/SECONDS))))

(deftest a-child-cannot-join-with-the-identity-of-another-folder
  (let [other (doto (io/file *root* "other") .mkdir)]
    (lock/with-folder other nil
      (fn [{:keys [identity]}]
        (is (thrown-with-msg? Exception #"no valid folder lock identity"
                              (lock/with-folder *project* identity (constantly :joined))))))))

(deftest child-keeps-folder-taken-after-parent-is-killed
  (let [control (doto (io/file *root* "control") .mkdir)
        _ (.mkdir (io/file control "parent"))
        parent (spawn "parent" control)]
    (try
      (await-file (io/file control "ready"))
      (let [child (.get (ProcessHandle/of (parse-long (slurp (io/file control "child.pid")))))]
        (try
          (.destroyForcibly parent)
          (is (.waitFor parent 20 TimeUnit/SECONDS))
          (is (.isAlive child))
          (is (= {:exit 2
                  :out (expected-message)} (command ["--help"])))
          (spit (io/file control "release") "release")
          (.get (.onExit child) 30 TimeUnit/SECONDS)
          (is (= 0 (:exit (command ["--help"]))))
          (finally (.destroyForcibly child))))
      (finally (.destroyForcibly parent)))))
