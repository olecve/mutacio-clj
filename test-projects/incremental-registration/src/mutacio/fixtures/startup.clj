(ns mutacio.fixtures.startup
  (:require [mutacio.fixtures.other :as other]
            [mutacio.fixtures.target :as target]))

(defmethod target/route :route [] ((if (= :f other/route) target/f target/g)))
