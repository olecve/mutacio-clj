(ns mutacio.fixtures
  "A target namespace and its tests loaded from text, and a temporary directory, for the mutation runner's tests."
  (:require
   [clojure.java.io :as io]
   [clojure.java.shell :as shell]
   [mutacio.git :as git]
   [mutacio.run :as run]
   [mutacio.temp-dir :as temp-dir]))

(defn sample-ns
  "Create a namespace that refers `clojure.core`, as a file's `ns` form would."
  [ns-sym]
  (binding [*ns* (create-ns ns-sym)]
    (refer-clojure))
  ns-sym)

(def target-source
  (str "(ns mutacio.fixtures.target)\n"
       "(defn ^:checked positive? [x] (> x 0))\n"
       "(defn label [x] (if (positive? x) :up :down))\n"
       "(defn unused [x] (when x 1))\n"))

(def target-tests
  (str "(ns mutacio.fixtures.target-test (:require [clojure.test :refer [deftest is]]"
       " [mutacio.fixtures.target :as target]))\n"
       "(deftest labels (is (= :up (target/label 1))))\n"))

(defn with-target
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
