;; Use the runner's discovery rule so the nightly checks the same targets as a run with no target.

(ns nightly-targets
  (:require [clojure.string :as str]
            [mutacio.main]))

(let [targets (binding [*out* *err*] (#'mutacio.main/found-targets nil))]
  (println (str "[" (str/join "," (map #(pr-str (str %)) targets)) "]")))
