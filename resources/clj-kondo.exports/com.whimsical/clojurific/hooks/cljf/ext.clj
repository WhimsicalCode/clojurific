(ns hooks.cljf.ext
  (:require [clj-kondo.hooks-api :as api]))

(defn implicit
  "A call of a cljf.ext macro by its bare name, which ClojureScript resolves to
  cljf.ext's when the namespace doesn't refer, rename or define a var of the
  name, as the call of cljf.ext's."
  [{:keys [node lang]}]
  (let [[op & args] (:children node)
        sym         (:value op)]
    (when (and (= :cljs lang) (simple-symbol? sym) (nil? (api/resolve {:name sym})))
      {:node (with-meta (api/list-node (cons (with-meta (api/token-node (symbol "cljf.ext" (name sym))) (meta op))
                                             args))
               (meta node))})))
