(ns mutacio.fixtures.target)

(def armed (atom false))
(def done? (do (when @armed (throw (ex-info "restore fails" {}))) (fn [] true)))
(defn after [] :after)
