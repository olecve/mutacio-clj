(ns mutacio.output
  "Keep finished reports without changing the inputs of later targets."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [mutacio.cache :as cache]
   [mutacio.error :as error])
  (:import
   (java.nio.file AtomicMoveNotSupportedException CopyOption Files StandardCopyOption)
   (java.util.concurrent TimeUnit)))

(defn canonical
  "Return the absolute path that follows existing links and removes relative parts."
  [file]
  (.getCanonicalPath (io/file file)))

(defn temporary
  "Return the exact sibling path reserved for a report's replacement.

  The project folder lock keeps two runs from sharing this path."
  [file]
  (str (canonical file) ".mutacio.tmp"))

(defn resolved
  "Keep the output destination fixed when clearing an old report leaves a dangling link."
  [file state]
  (get (:paths state) (str file) (canonical file)))

(defn- nano-time [] (System/nanoTime))

(defn move-options
  "Return replacement move options, including an atomic move when requested."
  [atomic?]
  (into-array CopyOption (cond-> [StandardCopyOption/REPLACE_EXISTING]
                           atomic? (conj StandardCopyOption/ATOMIC_MOVE))))

(defn move!
  "Move a file to its replacement path, using an atomic move when requested."
  [from to atomic?]
  (Files/move from to (move-options atomic?)))

(defn write!
  "Replace a report whole and record the completed write in whole milliseconds."
  [file render state]
  (let [started (nano-time)
        file (resolved file state)
        path (.toPath (io/file file))
        temp (.toPath (io/file (temporary file)))]
    (try
      (io/make-parents file)
      (spit (.toFile temp) (render))
      (try (move! temp path true)
           (catch AtomicMoveNotSupportedException _ (move! temp path false)))
      (finally
        (Files/deleteIfExists temp)
        (when state
          (swap! (:write-ms state) + (.toMillis TimeUnit/NANOSECONDS (- (nano-time) started))))))))

(defn report-data
  "Add the time of completed report writes before this report's write starts."
  [summary state]
  (if state (assoc summary :report-write-ms @(:write-ms state) :report-prepare-ms (:prepare-ms state 0)) summary))

(defn target-path
  "Return a target's file, or the given path for one target."
  [path target extension one?]
  (when path (if one? path (str (io/file path (str target extension))))))

(defn combined-path
  "Return the combined EDN path when several targets share one file."
  [path one?]
  (when (and path (not one?) (.endsWith ^String path ".edn")) path))

(defn- missing-folders [file]
  (->> (iterate #(.getParentFile ^java.io.File %) (.getParentFile (io/file (canonical file))))
       (take-while #(and % (not (.exists ^java.io.File %))))
       (map #(str % "/"))))

(defn- absolute-path ^java.nio.file.Path [file]
  (-> file io/file .getAbsoluteFile .toPath .normalize))

(defn- inside? [file tree]
  (or (.startsWith (absolute-path file) (absolute-path tree))
      (-> file canonical absolute-path (.startsWith (absolute-path (canonical tree))))))

(defn- classpath-trees
  "Include missing classpath folders because an output write can create a new cache input."
  [class-path root]
  (let [base (absolute-path (canonical root))]
    (->> (str/split class-path (re-pattern (java.util.regex.Pattern/quote java.io.File/pathSeparator)))
         (map #(-> (absolute-path root) (.resolve ^String %) .toFile .getCanonicalFile .toPath))
         (filter #(.startsWith ^java.nio.file.Path % base))
         (map #(str (.relativize base %))))))

(defn hashed?
  "Return true when the given or resolved path lies in a tree that the cache key hashes."
  [file root & [class-path]]
  (boolean (some #(inside? file (io/file root %))
                 (concat cache/source-roots
                         (classpath-trees (or class-path (System/getProperty "java.class.path")) root)))))

(defn prepare!
  "Remove old requested reports before keys and baselines are made, and plan the run's writes."
  [targets {:keys [report html report-root report-classpath]
            :or {report-root "."}}]
  (let [started (nano-time)
        one? (= 1 (count targets))
        combined (combined-path report one?)
        files (vec (distinct (concat (when combined [combined])
                                     (when-not combined (keep #(target-path report % ".edn" one?) targets))
                                     (keep #(target-path html % ".html" one?) targets))))
        paths (into {} (map #(vector (str %) (canonical %))) files)
        ignored (->> paths vals (mapcat #(concat [(canonical %) (temporary %)] (missing-folders %))) distinct vec)
        deferred (into #{} (comp (filter #(hashed? % report-root report-classpath)) (map canonical)) files)]
    (doseq [file (vals paths)
            path [file (temporary file)]]
      (let [f (io/file path)]
        (when (and (.exists f) (or (.isDirectory f) (not (.delete f))))
          (throw (error/setup-error (str "Could not delete the report of an earlier run, " path "."))))))
    {:ignored ignored
     :paths paths
     :deferred deferred
     :prepare-ms (.toMillis TimeUnit/NANOSECONDS (- (nano-time) started))
     :write-ms (atom 0)}))

(defn ready-options
  "Select output files for this target boundary or for the deferred final writes."
  [options final?]
  (reduce (fn [result key]
            (if-let [path (get result key)]
              (if (= final? (contains? (get-in options [:report-state :deferred]) (resolved path (:report-state options))))
                result
                (dissoc result key))
              result))
          options [:report :html]))

(defn partial-summary
  "Mark the report with the ordered target names that have not finished."
  [summary targets finished]
  (assoc summary :partial? true :targets-pending (vec (drop finished targets)) :exit 2))
