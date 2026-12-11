(ns mutacio.fixtures.target)

(defn handle-list [form] form)

(defn parse-handlers [] {:handle-list handle-list})
