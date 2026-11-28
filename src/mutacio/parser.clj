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

(defn declared-name-loc
  "Return the zloc of the symbol a `def`-like form names, or nil.

  Metadata stacks: `(def ^:private ^:const x …)` nests one `:meta` node inside another, so the
  name is whatever is left once every layer is peeled off. Reading the slot after the operator
  directly finds a `:meta` node instead, and skips the whole form."
  [list-loc]
  (loop [loc (some-> list-loc z/down z/right)]
    (if (= :meta (some-> loc z/tag))
      (recur (some-> loc z/down z/rightmost))
      loc)))

(defn child-locs
  "Return the locs of loc's children, in order, or nil when it has none."
  [loc]
  (when-let [first-child (some-> loc z/down)]
    (take-while some? (iterate #(some-> % z/right) first-child))))

(defn written-child-locs
  "Return the locs of loc's children, in order, the `#_` forms dropped."
  [loc]
  (remove #(= :uneval (z/tag %)) (child-locs loc)))

(defn position
  "Return the [row col] where zloc's node starts, or [0 1] for a node the parser gave no position.

  The parser records each node's position as metadata, so reading it costs nothing, where a
  zipper that tracks positions pays on every move. The reader-conditional marker (`?`,
  `?@`) and a namespaced map's qualifier carry none."
  [zloc]
  (let [{:keys [row col]} (meta (z/node zloc))]
    (if row [row col] [0 1])))

(defn position-span
  "Return [[row col] [end-row end-col]] of zloc's node, or nil for a node the parser gave no position."
  [zloc]
  (let [{:keys [row col end-row end-col]} (meta (z/node zloc))]
    (when row [[row col] [end-row end-col]])))
