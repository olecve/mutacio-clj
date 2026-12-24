(ns mutacio.lock-test
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is use-fixtures]]
   [clojure.tools.cli :as cli]
   [mutacio.apply :as apply]
   [mutacio.cache :as cache]
   [mutacio.error :as error]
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
  (is (.waitFor process 60 TimeUnit/SECONDS)
      "the command ended")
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
                :out (expected-message)}
               (command ["missing"]))))))
  (is (empty? (seq (.listFiles *project*)))))

(deftest apply-takes-the-lock-before-reading-or-writing
  (lock/with-folder *project* nil
    (fn [_]
      (with-redefs [apply/apply-mutant (fn [& _] (throw (AssertionError. "applied mutant")))]
        (is (= {:exit 2
                :out (expected-message)}
               (command ["missing" "--apply" "1:1:inc"])))))))

(deftest restore-takes-the-lock-before-reading-or-writing
  (lock/with-folder *project* nil
    (fn [_]
      (with-redefs [apply/restore-mutant (fn [& _] (throw (AssertionError. "restored mutant")))]
        (is (= {:exit 2
                :out (expected-message)}
               (command ["--restore"])))))))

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
      (is (= 5 (count (.listFiles (io/file *root* "locks")))))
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
  (let [output (io/file *root* "default-lock-dir.out")
        builder (ProcessBuilder.
                 ^java.util.List [(str (io/file (System/getProperty "java.home") "bin" "java"))
                                  (str "-Duser.home=" *root*)
                                  "-cp" (main/absolute-classpath (System/getProperty "java.class.path"))
                                  "clojure.main" "-e"
                                  "(require '[mutacio.lock :as lock]) (println (str (lock/lock-dir)))"])]
    (.remove (.environment builder) "MUTACIO_LOCK_DIR")
    (let [process (-> builder main/without-option-variables
                      (.redirectErrorStream true)
                      (.redirectOutput output)
                      .start)]
      (swap! *processes* conj process)
      (is (.waitFor process 20 TimeUnit/SECONDS) "the default lock folder check ended")
      (is (= 0 (.exitValue process)) (slurp output))
      (is (= (str (io/file *root* ".cache" "mutacio" "locks" (.getHostName (InetAddress/getLocalHost))) "\n")
             (slurp output))))))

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
                :out (expected-message)}
               result)))))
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
            :out (expected-message)}
           (command ["--help"])))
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
      (let [child (-> (slurp (io/file control "child.pid")) parse-long ProcessHandle/of .get)]
        (try
          (.destroyForcibly parent)
          (is (.waitFor parent 20 TimeUnit/SECONDS))
          (is (.isAlive child))
          (with-out-str
            (lock/with-resources {:cores 1
                                  :core-wait-ms 0
                                  :machine-wait-ms 0}
              (fn [result]
                (is (= [] (:core-paths result)))
                (is (true? (get-in result [:resource-locks :core-fallback?]))))))
          (is (= {:exit 2
                  :out (expected-message)}
                 (command ["--help"])))
          (spit (io/file control "release") "release")
          (.get (.onExit child) 30 TimeUnit/SECONDS)
          (is (= 0 (:exit (command ["--help"]))))
          (finally (.destroyForcibly child)
                   (.get (.onExit child) 1000 TimeUnit/MILLISECONDS)
                   (is (not (.isAlive child))))))
      (finally (.destroyForcibly parent)))))

(defn- resource-options [] {:cores 2
                            :core-wait-ms 0
                            :machine-wait-ms 0})

(deftest relative-lock-folder-stops-before-writing-files
  (let [folder (io/file (.getName *root*))
        opened (atom [])]
    (System/setProperty "mutacio.lock-dir" (str folder))
    (with-redefs [lock/open-channel (fn [path]
                                      (swap! opened conj path)
                                      (throw (ex-info "Unexpected lock file open." {})))]
      (is (= folder (lock/lock-dir)))
      (let [failure (try (lock/with-resources (resource-options) identity)
                         nil
                         (catch clojure.lang.ExceptionInfo e e))]
        (is (true? (::error/setup (ex-data failure))))
        (is (= (str "The lock folder must be an absolute path: " folder ".") (ex-message failure)))))
    (is (empty? @opened))))

(deftest nil-lock-folder-stops-before-writing-files
  (let [opened (atom [])]
    (with-redefs [lock/lock-dir (constantly nil)
                  lock/open-channel (fn [path]
                                      (swap! opened conj path)
                                      (throw (ex-info "Unexpected lock file open." {})))]
      (let [failure (try (lock/with-resources (assoc (resource-options) :cores 1) identity)
                         nil
                         (catch clojure.lang.ExceptionInfo e e))]
        (is (true? (::error/setup (ex-data failure))))
        (is (= "The lock folder must be an absolute path: nil." (ex-message failure)))))
    (is (empty? @opened))))

(defn- machine-file [] (.getCanonicalPath (io/file *root* "locks" "machine.lock")))

(deftest resource-locks-count-shared-holders-and-reject-exclusive-probes
  (let [opened (atom []) open @#'lock/open-channel]
    (with-redefs [lock/open-channel (fn [path] (swap! opened conj path) (open path))]
      (lock/with-resources (resource-options)
        (fn [first]
          (is (= 1 (get-in first [:resource-locks :core-count])))
          (is (false? (get-in first [:resource-locks :core-fallback?])))
          (lock/with-resources (resource-options)
            (fn [second]
              (is (not= (:core-paths first) (:core-paths second)))
              (is (nil? (@#'lock/take-file! (machine-file) false)))
              (is (= 1 (count (filter #{(machine-file)} @opened))))))
          (is (nil? (@#'lock/take-file! (machine-file) false)))
          (doseq [k [:core-wait-ms :machine-wait-ms]] (is (nat-int? (get-in first [:resource-locks k])))))))
    (is (= (machine-file) (@#'lock/take-file! (machine-file) false)))
    (@#'lock/release-file! (machine-file))))

(deftest one-core-worker-starts-without-a-core-and-still-holds-machine-access
  (lock/with-resources (assoc (resource-options) :cores 1)
    (fn [main]
      (is (= 1 (count (:core-paths main))))
      (let [seen (atom nil) output (with-out-str
                                     (lock/with-resources (assoc (resource-options) :cores 1)
                                       #(do (reset! seen %) (is (nil? (@#'lock/take-file! (machine-file) false))))))]
        (is (= [] (:core-paths @seen)))
        (is (true? (get-in @seen [:resource-locks :core-fallback?])))
        (is (str/includes? output "continuing without a core lock"))))))

(deftest worker-acquisition-takes-available-cores-without-waiting-for-a-full-request
  (lock/with-resources (resource-options)
    (fn [_]
      (with-redefs [lock/pause! (fn [_] (throw (AssertionError. "waited with a partial allocation")))]
        (lock/with-resources (assoc (resource-options) :shares 2 :core-wait-ms 50)
          #(is (= 1 (count (:core-paths %)))))))))

(deftest core-waits-retain-no-partial-allocation-and-stop-at-the-boundary
  (let [clock (atom 0) calls (atom 0) pauses (atom [])]
    (with-redefs-fn {#'lock/nano-time #(deref clock)
                     #'lock/pause! (fn [ms] (swap! pauses conj ms) (swap! clock + (* ms 1000000)))
                     #'lock/take-cores! (fn [_ _] (swap! calls inc) nil)}
      #(binding [lock/*poll-ms* 3]
         (let [seen (atom nil)]
           (with-out-str (lock/with-resources (assoc (resource-options) :core-wait-ms 5) (fn [x] (reset! seen x))))
           (is (= 3 @calls)) (is (= [3 2] @pauses))
           (is (= 5 (get-in @seen [:resource-locks :core-wait-ms])))
           (is (= 0 (get-in @seen [:resource-locks :machine-wait-ms])))
           (is (true? (get-in @seen [:resource-locks :core-fallback?]))))))))

(deftest a-core-released-during-the-wait-is-acquired
  (let [clock (atom 0) attempts (atom 0) take-cores @#'lock/take-cores!]
    (with-redefs-fn {#'lock/nano-time #(deref clock)
                     #'lock/pause! (fn [ms] (swap! clock + (* ms 1000000)))
                     #'lock/take-cores! (fn [paths n] (when (= 2 (swap! attempts inc)) (take-cores paths n)))}
      #(binding [lock/*poll-ms* 2]
         (lock/with-resources (assoc (resource-options) :core-wait-ms 3)
           (fn [x] (is (= 2 (get-in x [:resource-locks :core-wait-ms])))
             (is (= 1 (count (:core-paths x))))))))))

(deftest machine-access-is-required-before-core-acquisition-or-setup
  (let [machine (machine-file) clock (atom 0) error (atom nil)]
    (is (= machine (@#'lock/take-file! machine false)))
    (try
      (with-redefs-fn {#'lock/nano-time #(deref clock)
                       #'lock/pause! (fn [ms] (swap! clock + (* ms 1000000)))
                       #'lock/take-cores! (fn [& _] (throw (AssertionError. "took cores without machine access")))}
        #(try (lock/with-resources (assoc (resource-options) :machine-wait-ms 5) (fn [_] (throw (AssertionError. "started setup"))))
              (catch clojure.lang.ExceptionInfo e (reset! error e))))
      (is (re-find #"Shared machine access timed out" (ex-message @error)))
      (is (= {:machine-wait-ms 5} (:resource-locks (ex-data @error))))
      (finally (@#'lock/release-file! machine)))))

(deftest core-acquisition-errors-release-all-reservations-and-machine-access
  (let [share @#'lock/share-liveness! calls (atom 0)]
    (with-redefs [lock/share-liveness! (fn [path] (if (= 2 (swap! calls inc)) (throw (ex-info "sharing failed" {})) (share path)))]
      (is (thrown-with-msg? Exception #"sharing failed" (lock/with-resources (assoc (resource-options) :shares 2) identity))))
    (lock/with-resources (assoc (resource-options) :shares 2) #(is (= 2 (count (:core-paths %)))))))

(deftest resource-callback-errors-release-the-core-and-machine-locks
  (is (thrown-with-msg? Exception #"work failed" (lock/with-resources (resource-options) (fn [_] (throw (ex-info "work failed" {}))))))
  (lock/with-resources (assoc (resource-options) :shares 2) #(is (= 2 (count (:core-paths %))))))

(deftest inherited-core-reservations-stay-taken-until-the-child-returns
  (let [child-release (atom nil)]
    (try
      (lock/with-resources (resource-options)
        (fn [{:keys [core-paths]}]
          ;; Keep a counted child lease after its parent's callback returns.
          (lock/with-resources {:inherited core-paths
                                :until-exit? true
                                :machine-wait-ms 0}
            (fn [_] (reset! child-release #(do (run! @#'lock/release-file! core-paths) (@#'lock/release-file! (machine-file))))))))
      (lock/with-resources (resource-options) #(is (= [(.getCanonicalPath (io/file *root* "locks" "core-1.lock"))] (:core-paths %))))
      (is (nil? (@#'lock/take-file! (machine-file) false)))
      (finally (when @child-release (@child-release))))))

(deftest inherited-core-contention-cleans-up-earlier-child-leases
  (lock/with-resources (assoc (resource-options) :shares 2)
    (fn [{:keys [core-paths]}]
      (let [other (.getCanonicalPath (io/file *root* "locks" "other.lock"))]
        (@#'lock/take-file! other false)
        (try
          (is (thrown-with-msg? Exception #"reservation is unavailable"
                                (lock/with-resources {:inherited (conj core-paths other)
                                                      :machine-wait-ms 0}
                                  identity)))
          (finally (@#'lock/release-file! other))))))
  (lock/with-resources (assoc (resource-options) :shares 2) #(is (= 2 (count (:core-paths %))))))

(deftest a-command-without-shared-machine-access-stops-with-exit-two
  (let [machine (machine-file)]
    (@#'lock/take-file! machine false)
    (try
      (let [exit (atom nil) output (with-out-str
                                     (reset! exit (main/run-cli ["--help"] "unused" "unused" (assoc (resource-options) :machine-wait-ms 0))))]
        (is (= 2 @exit)) (is (str/includes? output "Shared machine access timed out")))
      (finally (@#'lock/release-file! machine)))
    (is (= 0 (:exit (command ["--help"]))))))

(deftest main-keeps-one-share-and-machine-access-across-its-entire-callback
  (let [events (atom []) acquire @#'lock/take-file! release @#'lock/release-file!]
    (with-redefs [lock/take-file! (fn [path shared?] (swap! events conj [:acquire path]) (acquire path shared?))
                  lock/release-file! (fn [path] (swap! events conj [:release path]) (release path))]
      (@#'main/with-folder-lock (resource-options)
                                (fn [options]
                                  (let [before @events]
            ;; Nested entry points and exact reuse must keep the original allocation.
                                    (@#'main/with-folder-lock options
                                                              (fn [nested] (is (= options nested)) (is (= before @events))))
                                    (is (= 1 (get-in options [:resource-locks :core-count])))
                                    (is (nil? (acquire (machine-file) false)))
                                    (doseq [path (@#'lock/core-files 1)] (is (nil? (acquire path false))))
                                    (is (= [(.getCanonicalPath (io/file *root* "locks" "cores.lock"))]
                                           (mapv second (filter #(= :release (first %)) @events)))))))
      (is (= 5 (count (filter #(= :release (first %)) @events)))))))

(deftest cross-process-core-contention-keeps-shared-machine-access
  (let [share @#'lock/share-liveness!]
    (with-redefs [lock/share-liveness!
                  (fn [path]
                    (.release ^java.nio.channels.FileLock (:lock (get @@#'lock/registry path)))
                    (let [process (spawn "resources" *root*)]
                      (try
                        (is (.waitFor process 30000 TimeUnit/MILLISECONDS))
                        (is (zero? (.exitValue process)))
                        (let [result (edn/read-string (last (str/split-lines (slurp (io/file *root* "resources.out")))))]
                          (is (true? (:core-fallback? result))) (is (= 0 (:core-count result)))
                          (is (nat-int? (:machine-wait-ms result))))
                        (finally
                          (when (.isAlive process) (.destroyForcibly process))
                          (is (.waitFor process 1000 TimeUnit/MILLISECONDS)))))
                    (share path))]
      (lock/with-resources (assoc (resource-options) :cores 1)
        #(is (= 1 (count (:core-paths %))))))))

(deftest default-lock-bounds-are-used-without-sleeping-in-a-test
  (let [waits (atom [])]
    (with-redefs-fn {#'lock/wait-for! (fn [_ wait-ms] (swap! waits conj wait-ms) {:held ["reserved"]
                                                                                  :ms 0})}
      #(lock/with-resources {} (fn [_] (is (= [10000 10000] @waits)))))))

(deftest default-lock-polls-stop-at-the-remaining-whole-millisecond-bound
  (let [clock (atom 0) pauses (atom [])]
    (with-redefs-fn {#'lock/nano-time #(deref clock)
                     #'lock/pause! (fn [ms] (swap! pauses conj ms) (swap! clock + (* ms 1000000)))}
      #(is (= {:ms 21} (@#'lock/wait-for! (constantly nil) 21))))
    (is (= [20 1] @pauses))))

(deftest core-gate-excludes-a-probe-during-the-switch
  (let [before @@#'lock/registry
        share @#'lock/share-liveness! opened (atom []) open @#'lock/open-channel
        paths (@#'lock/core-files 2)]
    (with-redefs [lock/open-channel (fn [path] (swap! opened conj path) (open path))
                  lock/share-liveness!
                  (fn [path]
                    (.release ^java.nio.channels.FileLock (:lock (get @@#'lock/registry path)))
                    (let [other (@#'lock/take-cores! paths 1)]
                      (try (is (nil? other))
                           (finally (run! @#'lock/release-file! other))))
                    (share path))]
      (lock/with-resources (resource-options)
        (fn [{:keys [core-paths]}]
          (is (= [(first paths)] core-paths))
          (is (= 1 (count (filter #{(first paths)} @opened)))))))
    (is (= before @@#'lock/registry))))

(deftest a-lost-core-switch-releases-the-file-and-continues-the-probe
  (let [before @@#'lock/registry
        share @#'lock/share-liveness! paths (@#'lock/core-files 2)]
    (with-redefs [lock/share-liveness! (fn [path] (when-not (= path (first paths)) (share path)))]
      (lock/with-resources (resource-options)
        (fn [{:keys [core-paths]}]
          (is (= [(second paths)] core-paths))
          (is (not (contains? @@#'lock/registry (first paths)))))))
    (is (= before @@#'lock/registry))))

(deftest a-busy-core-gate-waits-without-probing-cores-and-can-fall-back
  (let [gate (.getCanonicalPath (io/file *root* "locks" "cores.lock"))
        take @#'lock/take-file! clock (atom 0) waits (atom [])]
    (take gate false)
    (try
      (with-redefs-fn {#'lock/take-file! (fn [path shared?]
                                           (when (some #{path} (@#'lock/core-files 2))
                                             (throw (AssertionError. "probed a core without the gate")))
                                           (take path shared?))
                       #'lock/nano-time #(deref clock)
                       #'lock/pause! (fn [ms] (swap! waits conj ms) (swap! clock + (* ms 1000000)))}
        #(with-out-str
           (lock/with-resources (assoc (resource-options) :core-wait-ms 3)
             (fn [result]
               (is (= [] (:core-paths result)))
               (is (= 3 (get-in result [:resource-locks :core-wait-ms])))))))
      (is (= [3] @waits))
      (finally (@#'lock/release-file! gate)))))

(deftest main-children-join-the-serial-reservation-even-when-empty
  (doseq [cores [0 1]]
    (with-out-str
      (@#'main/with-folder-lock (assoc (resource-options) :cores cores)
                                (fn [parent]
                                  (let [paths (:core-paths parent)]
                                    (is (= cores (count paths)))
                                    (with-redefs [lock/pause! (fn [_] (throw (AssertionError. "child waited for a core")))
                                                  lock/take-cores! (fn [& _] (throw (AssertionError. "child reserved another core")))]
                                      (let [output (with-out-str
                                                     (@#'main/with-folder-lock {:folder-lock (:folder-lock parent)
                                                                                :core-paths paths
                                                                                :machine-wait-ms 0}
                                                                               (fn [child]
                                                                                 (is (= paths (:core-paths child)))
                                                                                 (is (= 2 (:holders (get @@#'lock/registry (machine-file)))))
                                                                                 (doseq [path paths]
                                                                                   (is (= 2 (:holders (get @@#'lock/registry path))))))))]
                                        (is (= "" output))))))))))

(deftest a-failed-shared-file-switch-closes-its-only-channel
  (let [path "test-switch" events (atom [])
        channel (proxy [java.nio.channels.FileChannel] []
                  (tryLock [_ _ shared?] (is shared?) (swap! events conj :share) nil)
                  (implCloseChannel [] (swap! events conj :close)))
        held (proxy [java.nio.channels.FileLock] [channel 0 Long/MAX_VALUE false]
               (release [] (swap! events conj :release)))]
    (swap! @#'lock/registry assoc path {:channel channel
                                        :lock held
                                        :shared? false
                                        :holders 1})
    (try
      (is (nil? (@#'lock/share-liveness! path)))
      (is (nil? (:lock (get @@#'lock/registry path))))
      (finally (@#'lock/release-file! path)))
    (is (= [:release :share :close] @events))
    (is (not (contains? @@#'lock/registry path)))))

(deftest folder-switch-contention-retains-its-setup-error-and-cleans-up
  (let [before @@#'lock/registry]
    (with-redefs [lock/share-liveness! (constantly nil)]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Could not take shared folder liveness"
                            (lock/with-folder *project* nil identity))))
    (is (= before @@#'lock/registry))
    (is (= :done (lock/with-folder *project* nil (constantly :done))))))

(deftest lock-deadline-does-not-round-an-extra-nanosecond-up-to-a-poll
  (let [clock (atom 0) pauses (atom [])]
    (with-redefs-fn {#'lock/nano-time #(deref clock)
                     #'lock/pause! (fn [ms]
                                     (swap! pauses conj ms)
                                     (when (< 1 (count @pauses))
                                       (throw (AssertionError. "lock polled past its deadline")))
                                     (reset! clock 1000000))}
      #(is (= {:ms 0} (@#'lock/wait-for! (fn [] (reset! clock 1) nil) 1))))
    (is (= [] @pauses))))

(deftest machine-timeout-is-a-setup-failure-with-its-wait-time
  (with-redefs-fn {#'lock/wait-for! (fn [_ wait-ms] (is (= 0 wait-ms)) {:ms 0})}
    #(let [failure (try (lock/with-resources {:machine-wait-ms 0}
                          (fn [_] (throw (AssertionError. "entered without machine access"))))
                        (catch clojure.lang.ExceptionInfo e e))]
       (is (true? (::error/setup (ex-data failure))))
       (is (= {:machine-wait-ms 0} (:resource-locks (ex-data failure)))))))

(deftest pause-observes-an-already-interrupted-caller
  (try
    (.interrupt (Thread/currentThread))
    (is (thrown? InterruptedException (@#'lock/pause! 1)))
    (finally (Thread/interrupted))))
