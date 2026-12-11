(ns mutacio.fixtures.other
  (:require [mutacio.fixtures.target :as target]))

(def ^:dynamic *direct* target/handle-list)
(def in-map {:handler target/handle-list
             :again target/handle-list})
(def in-map-key {target/handle-list :handler})
(def in-set #{target/handle-list})
(def in-vector [target/handle-list target/handle-list])
(def nested {:handler [target/handle-list]})
(def in-list (list target/handle-list))
(def in-atom (atom target/handle-list))
(def primitive-copy target/primitive)
(declare unbound)
