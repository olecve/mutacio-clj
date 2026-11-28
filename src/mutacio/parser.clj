(ns mutacio.parser
  "Helpers over rewrite-clj zippers that the runner reads forms with."
  (:require
   [rewrite-clj.zip :as z]))

(defn sym-name
  "Return the name string of a symbol token, or nil."
  [zloc]
  (when (and zloc (= :token (z/tag zloc)))
    (let [sexpr-value (try (z/sexpr zloc) (catch Exception _ nil))]
      (when (symbol? sexpr-value) (name sexpr-value)))))

(defn child-locs
  "Return the locs of loc's children, in order, or nil when it has none."
  [loc]
  (when-let [first-child (some-> loc z/down)]
    (take-while some? (iterate #(some-> % z/right) first-child))))

(defn written-child-locs
  "Return the locs of loc's children, in order, the `#_` forms dropped."
  [loc]
  (remove #(= :uneval (z/tag %)) (child-locs loc)))

(defn written-child
  "Return the loc of loc's `n`th child, from 0, as the reader sees the children: the `#_` forms dropped. Nil when none."
  [loc n]
  (nth (written-child-locs loc) n nil))

(defn last-written-child
  "Return the loc of loc's last child that is not a `#_` form, or nil."
  [loc]
  (last (written-child-locs loc)))

(defn declared-name-loc
  "Return the zloc of the symbol a `def`-like form names, or nil, past any metadata such as `^:private ^:const`."
  [list-loc]
  (->> (some-> list-loc (written-child 1))
       (iterate #(when (= :meta (z/tag %)) (last-written-child %)))
       (take-while some?)
       last))

(defn position
  "Return the [row col] where `zloc`'s node starts, or [0 1] for a node the parser gave no position.

  The parser records positions as node metadata. The reader-conditional marker (`?`, `?@`) and
  a namespaced map's qualifier carry none."
  [zloc]
  (let [{:keys [row col]} (meta (z/node zloc))]
    (if row [row col] [0 1])))

(defn position-span
  "Return [[row col] [end-row end-col]] of zloc's node, or nil for a node the parser gave no position."
  [zloc]
  (let [{:keys [row col end-row end-col]} (meta (z/node zloc))]
    (when row [[row col] [end-row end-col]])))
