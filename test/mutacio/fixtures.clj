(ns mutacio.fixtures
  "A target namespace and its tests loaded from the test projects, and a temporary directory, for the runner's tests."
  (:require
   [clojure.java.io :as io]
   [clojure.java.shell :as shell]
   [clojure.string :as str]
   [mutacio.git :as git]
   [mutacio.main :as main]
   [mutacio.run :as run]
   [mutacio.temp-dir :as temp-dir]))

(defn sample-ns
  "Create a namespace that refers `clojure.core`, as a file's `ns` form would."
  [ns-sym]
  (binding [*ns* (create-ns ns-sym)]
    (refer-clojure))
  ns-sym)

(defn project-file
  "Return the text of the file at `path` in the test project `project`, under `test-projects/`.

  Each key of `values` names a placeholder, a string literal such as `\"{{root}}\"`, so the file
  stays valid Clojure. The value takes its place, printed as a string literal."
  ([project path] (project-file project path {}))
  ([project path values]
   (reduce-kv (fn [text placeholder value]
                (str/replace text (str "\"{{" (name placeholder) "}}\"") (pr-str (str value))))
              (slurp (io/file "test-projects" project path))
              values)))

(defn target-of
  "Return the text of the target namespace `mutacio.fixtures.target` of the test project `project`."
  [project]
  (project-file project "src/mutacio/fixtures/target.clj"))

(defn tests-of
  "Return the text of the test namespace `mutacio.fixtures.target-test` of the test project `project`.

  `values` fills the placeholders, as [[project-file]] does."
  ([project] (tests-of project {}))
  ([project values] (project-file project "test/mutacio/fixtures/target_test.clj" values)))

(def target-source (target-of "labels"))

(def target-tests (tests-of "labels"))

(defn with-target
  "Load the target namespace from `source` and its tests from `tests`, call `f`, and remove both namespaces.

  With no `source`, the target is the one of the `labels` test project."
  ([tests f] (with-target target-source tests f))
  ([source tests f]
   (sample-ns 'mutacio.fixtures.target)
   (sample-ns 'mutacio.fixtures.target-test)
   (try
     (run/load-text 'mutacio.fixtures.target source)
     (run/load-text 'mutacio.fixtures.target-test tests)
     (f)
     (finally
       (remove-ns 'mutacio.fixtures.target)
       (remove-ns 'mutacio.fixtures.target-test)))))

(defn with-project
  "Load the target and the tests of the test project `project`, call `f`, and remove both namespaces.

  `values` fills the placeholders of the tests, as [[project-file]] does."
  ([project f] (with-project project {} f))
  ([project values f] (with-target (target-of project) (tests-of project values) f)))

(defn capture-console
  "Call `f` while the console and the process streams write to buffers, and return its result and output."
  [f]
  (let [stdout (java.io.ByteArrayOutputStream.)
        stderr (java.io.ByteArrayOutputStream.)
        out-stream (java.io.PrintStream. stdout true "UTF-8")
        err-stream (java.io.PrintStream. stderr true "UTF-8")
        out-writer (java.io.OutputStreamWriter. out-stream "UTF-8")
        err-writer (java.io.OutputStreamWriter. err-stream "UTF-8")]
    (run/with-process-streams out-stream err-stream
      #(binding [*out* out-writer
                 *err* err-writer]
         (let [result (f)]
           (.flush out-writer)
           (.flush err-writer)
           {:result result
            :out (.toString stdout "UTF-8")
            :err (.toString stderr "UTF-8")})))))

(defn after-run
  "Call `f`, wait for its returned test thread to end, and probe both process streams."
  [f]
  (let [result (f)]
    (when-let [^Thread thread (:thread result)]
      (.join thread 10000)
      (assert (not (.isAlive thread)) "The test thread did not end."))
    (.println System/out "after run System.out")
    (.println System/err "after run System.err")
    result))

(defn project-path
  "Return the path of the namespace `ns-sym` in a test project: under `test/` when its name ends in `-test`, else under `src/`."
  [ns-sym]
  (str (if (str/ends-with? (str ns-sym) "-test") "test/" "src/")
       (-> (str ns-sym) (str/replace "-" "_") (str/replace "." "/"))
       ".clj"))

(defn with-namespaces
  "Load the namespaces `nss` of the test project `project` in order, from their files, call `f`, and remove them."
  [project nss f]
  (try
    (doseq [n nss]
      (sample-ns n)
      (run/load-text n (project-file project (project-path n))))
    (f)
    (finally
      (doseq [n nss]
        (remove-ns n)))))

(defn with-temp-dir
  "Call `f` with a new temporary directory, and delete the directory after."
  [f]
  (temp-dir/with-dir "mutate" f))

(defn git-repo!
  "Make `dir` a git work tree whose `.gitignore` holds `ignore-lines`, and no ignore file of the person counts."
  [dir & ignore-lines]
  (let [{:keys [exit err]} (shell/sh "git" "-C" (str dir) "init" "-q")]
    (assert (zero? exit) err))
  (let [{:keys [exit err]} (shell/sh "git" "-C" (str dir) "config" "core.excludesFile"
                                     (str (io/file dir "no-such-ignore-file")))]
    (assert (zero? exit) err))
  (spit (io/file dir ".gitignore") (apply str (map #(str % "\n") ignore-lines))))

(defn write!
  "Write `text` to the file at relative `path` under `dir`, and make its folders."
  [dir path text]
  (let [file (io/file dir path)]
    (io/make-parents file)
    (spit file text)))

(defn outside-git
  "Call `f` while git looks for no repository above `dir`, so `dir` is outside git wherever the OS temporary folder is."
  [dir f]
  (let [env (assoc (into {} (System/getenv))
                   "GIT_CEILING_DIRECTORIES" (-> (io/file dir) .getCanonicalFile .getParentFile str))
        run-git git/git]
    (with-redefs [git/git (fn [dir & args] (apply run-git dir (concat args [:env env])))]
      (f))))

(defn with-unreadable
  "Make `file` unreadable, call `f` when the JVM then cannot read it, and make it readable again.

  A JVM that runs as root can still read the file, so `f` does not run there."
  [^java.io.File file f]
  (.setReadable file false false)
  (try
    (when-not (.canRead file)
      (f))
    (finally (.setReadable file true false))))

(defn with-unsearchable
  "Make the folder `dir` one that cannot be entered, call `f` when the JVM then cannot enter it, and undo that.

  A JVM that runs as root can still enter the folder, so `f` does not run there."
  [^java.io.File dir f]
  (.setExecutable dir false false)
  (try
    (when-not (.canExecute dir)
      (f))
    (finally (.setExecutable dir true false))))

(defn- bounded-job [job]
  (let [calls (atom 0)
        lookup (fn [k fallback]
                 (when (> (swap! calls inc) 256)
                   (throw (AssertionError. "baseline job lookup budget exhausted")))
                 (get job k fallback))]
    (proxy [clojure.lang.APersistentMap] []
      (valAt ([k] (lookup k nil)) ([k fallback] (lookup k fallback)))
      (containsKey [k] (contains? job k))
      (entryAt [k] (find job k))
      (assoc [k v] (assoc job k v))
      (without [k] (dissoc job k))
      (count [] (count job))
      (seq [] (seq job))
      (empty [] {}))))

(defn with-short-baseline-waits
  "Bound baseline waits and progress so broken coordinators cannot keep test threads running."
  [f]
  (let [baseline-loop main/baseline-loop]
    (with-redefs [main/baseline-loop
                  (fn [targets tests options workers snapshot! hints]
                    (let [calls (atom 0)
                          plan-jobs run/plan-jobs
                          now (get options ::main/nano-time #(System/nanoTime))
                          options (merge (when-not (or (::main/nano-time options)
                                                       (::main/transport-wait-ms options))
                                           {::main/load-wait-ms 2000
                                            ::main/job-wait-ms 2500
                                            ::main/stop-wait-ms 500}) options)]
                      (with-redefs [run/plan-jobs (fn [& args]
                                                    (update (apply plan-jobs args) :jobs #(mapv bounded-job %)))]
                        (baseline-loop targets tests
                                       (assoc options ::main/nano-time
                                              #(do (when (> (swap! calls inc) 256)
                                                     (throw (AssertionError. "baseline clock call budget exhausted")))
                                                   (now)))
                                       workers snapshot! hints))))]
      (f))))
