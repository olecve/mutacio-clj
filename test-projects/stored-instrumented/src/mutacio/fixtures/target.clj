(ns mutacio.fixtures.target
  (:require
   [clojure.spec.alpha :as s]
   [clojure.spec.test.alpha :as stest]))

(defn label [x] (if (pos? x) :up :down))

(s/fdef label :args (s/cat :x number?))

(stest/instrument `label)

(def handlers {:label label})
