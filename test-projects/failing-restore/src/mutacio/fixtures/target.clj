(ns mutacio.fixtures.target)
(def armed (atom false))
(def step (do (when @armed (throw (ex-info "restore fails" {}))) inc))
