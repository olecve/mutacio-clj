(ns mutacio.apply
  "Write one mutant into its file for --apply, and put the file back for --restore."
  (:require
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [mutacio.error :as error]
   [mutacio.forms :as forms])
  (:import
   (java.nio.file CopyOption Files LinkOption StandardCopyOption)
   (java.nio.file.attribute FileAttribute PosixFileAttributeView)))

(defn relative-path
  "Return the path of `file` from the working directory, or the whole path when it lies outside it."
  [file]
  (let [path (.toPath (.getCanonicalFile (io/file file)))
        cwd (.toPath (.getCanonicalFile (io/file ".")))]
    (str (if (.startsWith path cwd) (.relativize cwd path) path))))

(def applied-file
  "Where --apply keeps the text it replaced, until --restore puts it back: outside target/, which a build deletes."
  ".mutate-applied.edn")

(defn- offset
  "Return the index in a text of `lines` where `row` and `col` start."
  [lines row col]
  (+ (->> lines (take (dec row)) (map (comp inc count)) (reduce +)) (dec col)))

(defn applied-mutant
  "Return what --apply kept in `kept`, {:file … :original … :applied …}, or nil when no mutant is applied.

  A kept file that holds anything else stops the run."
  [kept]
  (when (.exists (io/file kept))
    (let [value (try (edn/read-string (slurp kept)) (catch Exception _ nil))]
      (if (and (map? value) (every? #(string? (get value %)) [:file :original :applied]))
        value
        (throw (error/setup-error (str kept " does not hold what --apply keeps. If no mutant is applied, delete it.")))))))

(defn posix-permissions?
  "Return true when the disk that holds `path` has POSIX permissions.

  Windows has none, and neither has a FAT32 disk on macOS or Linux. Asks the disk, not the file
  system, since the JDK on macOS and Linux says every disk has them. `path` must exist."
  [path]
  (.supportsFileAttributeView (Files/getFileStore path) PosixFileAttributeView))

(defn- copy-permissions
  "Give `temp` the permissions of `path`, when `path` exists and its file system has POSIX permissions."
  [path temp]
  (let [no-options (make-array LinkOption 0)]
    (when (and (Files/exists path no-options)
               (posix-permissions? path))
      (Files/setPosixFilePermissions temp (Files/getPosixFilePermissions path no-options)))))

(defn write-whole
  "Write `text` to `file` atomically: the file holds its old text or all of the new.

  The file keeps its permissions. The temporary file that replaces it starts with only the owner's."
  [file text]
  (let [path (.toPath (.getCanonicalFile (io/file file)))
        temp (Files/createTempFile (.getParent path) ".mutate" ".tmp"
                                   (make-array FileAttribute 0))]
    (try
      (spit (.toFile temp) text)
      (copy-permissions path temp)
      (Files/move temp path (into-array CopyOption
                                        [StandardCopyOption/REPLACE_EXISTING
                                         StandardCopyOption/ATOMIC_MOVE]))
      (finally
        (Files/deleteIfExists temp)))))

(defn apply-mutant
  "Write the mutant at `position`, written ROW:COL:OPERATOR, into `file`, keep its text in `kept`, and return a message.

  Only the text of that one mutant changes, a token or a whole function body, and only when that
  operator is found at that place, so a position from an older report cannot write another
  mutant. The file is replaced whole, so a failed write leaves it as it was. A second mutant
  cannot be applied before --restore puts the first one back."
  [file position kept]
  (when-let [{applied-file :file} (applied-mutant kept)]
    (throw (error/setup-error (str "A mutant is already applied to " (relative-path applied-file)
                                   ". Put the code back with --restore first."))))
  (let [[_ row col operator] (re-find #"^(\d+):(\d+):(\S+)$" (str position))
        _ (when-not row
            (throw (error/setup-error (str "--apply takes ROW:COL:OPERATOR, such as '490:43:remove', not " position "."))))
        row (parse-long row)
        col (parse-long col)
        source (slurp file)
        on-row (->> source forms/top-level-forms forms/mutants (filter #(= row (:row %))))
        at-col (filter #(= col (:col %)) on-row)
        {:keys [from to swap end-row end-col]
         function :def
         :as mutant} (some #(when (= operator (:from %)) %) at-col)
        path (relative-path file)]
    (when (empty? at-col)
      (throw (error/setup-error (str "No mutant at " row ":" col "."
                                     (when (seq on-row)
                                       (str " Line " row " has "
                                            (str/join ", " (map #(str row ":" (:col %) " " (:from %)) on-row))
                                            "."))
                                     " Run the report again for the current positions."))))
    (when-not mutant
      (throw (error/setup-error (str "At " row ":" col " the operator is now " (str/join " or " (map :from at-col))
                                     ", not " operator ". Run the report again for the current positions."))))
    ; mutate: skip -1: offset reads only the lines before a mutant, and 0 drops only empty lines after the last text
    (let [lines (str/split source #"\n" -1)
          start (offset lines row col)
          end (offset lines end-row end-col)]
      ; mutate: skip <=: a form ends after its operator, so end never passes the last character
      (when-not (and (<= end (count source))
                     (= (forms/replaced-text mutant) (str/replace (subs source start end) "\r\n" "\n")))
        (throw (error/setup-error (str (if (= :body swap)
                                         (str "The body at " row ":" col " of " path " does not match what the runner read")
                                         (str "The text at " row ":" col " of " path " is not " from))
                                       ", so nothing was written. The file may break lines in a way the runner does"
                                       " not count."))))
      (spit kept (pr-str {:file (.getCanonicalPath (io/file file))
                          :original source
                          :applied (str (subs source 0 start) (pr-str to) (subs source end))}))
      (try
        (write-whole file (:applied (applied-mutant kept)))
        (catch Exception e
          (io/delete-file kept)
          (throw (error/setup-error (str "Could not write " path ", which is left as it was: " (ex-message e)))))))
    (str "Applied " row ":" col "  " from " -> " (pr-str to) "  in " function " to " path ".\n"
         "Run the tests and watch the new test fail, then put the code back with:\n"
         "  clojure -M:test:mutate --restore")))

(defn restore-mutant
  "Put back the text that --apply replaced, as kept in `kept`, and return a message.

  A file already back as it was only loses the kept text. A file that changed in any other way,
  or is gone, is left alone, so an edit made after the apply is never lost."
  [kept]
  (let [{:keys [file original applied]
         :as kept-text} (applied-mutant kept)
        way-out (str "The text from before the apply is in " kept "; once the file is as you want it, delete " kept ".")]
    (when-not kept-text
      (throw (error/setup-error "No mutant is applied, so there is nothing to restore.")))
    (when-not (.exists (io/file file))
      (throw (error/setup-error (str (relative-path file) " is gone, so --restore cannot put it back. " way-out))))
    (let [current (slurp file)]
      (cond
        (= applied current) (do (write-whole file original)
                                (io/delete-file kept)
                                (str "Restored " (relative-path file) "."))
        (= original current) (do (io/delete-file kept)
                                 (str (relative-path file) " was already back as before the apply."))
        :else (throw (error/setup-error (str (relative-path file) " changed since the mutant was applied, so --restore leaves"
                                             " it alone. " way-out)))))))
