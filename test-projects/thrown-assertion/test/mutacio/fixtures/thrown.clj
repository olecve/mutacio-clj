(ns mutacio.fixtures.thrown
  "A test namespace whose only assertion catches every exception, as `(thrown? Throwable …)` does."
  (:require
   [clojure.test :refer [deftest is]]))

(def validate (fn [x] (when-not (pos? x) (throw (ex-info "no" {})))))

(deftest rejects-zero (is (thrown? Throwable (validate 0))))
