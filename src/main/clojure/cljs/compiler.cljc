;   Copyright (c) Rich Hickey. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 1.0 (http://opensource.org/licenses/eclipse-1.0.php)
;   which can be found in the file epl-v10.html at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns cljs.compiler
  #?(:clj (:refer-clojure :exclude [ensure macroexpand-1 munge])
     :cljs (:refer-clojure :exclude [ensure js-reserved macroexpand-1 munge]))
  #?(:cljs (:require-macros [cljs.compiler.macros :refer [emit-wrap]]
                            [cljs.env.macros :refer [ensure]]))
  #?(:clj (:require [cljs.analyzer :as ana]
                    [cljs.env :as env :refer [ensure]]
                    [cljs.js-deps :as deps]
                    [cljs.source-map :as sm]
                    [cljs.tagged-literals :as tags]
                    [cljs.util :as util]
                    [clojure.java.io :as io]
                    [clojure.set :as set]
                    [clojure.string :as string]
                    [cljs.vendor.clojure.tools.reader :as reader])
     :cljs (:require [cljs.analyzer :as ana]
                     [cljs.analyzer.impl :as ana.impl]
                     [cljs.env :as env]
                     [cljs.source-map :as sm]
                     [cljs.tools.reader :as reader]
                     [clojure.set :as set]
                     [clojure.string :as string]
                     [goog.string :as gstring]))
  #?(:clj (:import [cljs.tagged_literals JSValue]
                   java.lang.StringBuilder
                   [java.io File Writer]
                   [java.time Instant]
                   [java.util.concurrent Executors ExecutorService TimeUnit]
                   [java.util.concurrent.atomic AtomicLong])
     :cljs (:import [goog.string StringBuffer])))

#?(:clj (set! *warn-on-reflection* true))

(def js-reserved ana/js-reserved)

(def ^:private es5>=
  (into #{}
    (comp
      (mapcat (fn [lang]
                [lang (keyword (string/replace (name lang) #"^ecmascript" "es"))])))
    [:ecmascript5 :ecmascript5-strict :ecmascript6 :ecmascript6-strict
     :ecmascript-2015 :ecmascript6-typed :ecmascript-2016 :ecmascript-2017
     :ecmascript-2018 :ecmascript-2019 :ecmascript-2020 :ecmascript-2021
     :ecmascript-next]))

(def ^:dynamic *source-map-data* nil)
(def ^:dynamic *source-map-data-gen-col* nil)
(def ^:dynamic *lexical-renames* {})
;; In a fn body, an atom of the locals declared at its end: a let in
;; expression position assigns them in a comma expression instead of binding
;; them in an IIFE, see emit-let.
(def ^:dynamic *hoisted-locals* nil)

;; ES module output, the only output
;;
;; Every namespace becomes an ES module. Vars of the namespace being compiled
;; are module-local bindings named my$ns$var, exported as var. Vars of other
;; namespaces are referenced through namespace imports, i.e. my$ns.var, which
;; bundlers can statically resolve, tree-shake and rename.

(def ^:dynamic *esm*
  "Per-file ESM emission state, a map of atoms (see esm-state). Bound by
  emit-source."
  nil)

(defn esm-state
  "The emission state of a module, *esm*: the namespaces it references and
  imports, its exports, the declarations it hoists. src and dest are the
  source and output files, relative imports are resolved from them."
  ([] (esm-state nil nil))
  ([src dest]
   {:src           src
    :dest          dest
    :refs          (atom #{})
    :imported      (atom #{})
    :hoist         (atom #{})
    :exports       (atom {})
    :dynamic       (atom #{})
    :self-import   (atom false)
    :goog-lib-refs (atom #{})
    :libs          (atom {})
    :export-syms   (atom {})
    ;; cljf.ext/defalias's, by name: their tags, and :ts-check's types
    :ts-aliases    (atom (sorted-map))}))

(def ^:dynamic *esm-emitting*
  "True while emitting (not analyzing) a module. Var munging only switches
  to ES module names (my$ns.var) during emission, analysis time munging
  (my.ns.var, i.e. of macros) is unaffected."
  false)

(def ^:dynamic *esm-in-fn*
  "True while emitting code nested in a JS function, where a top-level var
  declaration can't be emitted."
  false)

(def ^:dynamic *esm-repl*
  "True while emitting a form evaluated at the REPL (cljf.esm.repl), the body
  of a function the REPL runtime calls with the namespaces it references.
  The namespace being compiled is one of them: its vars are module bindings
  of a module already running, reached through the runtime's view of the
  namespace, my$ns.var, and def assigns the view."
  false)

(def esm-repl-runtime
  "The namespace evaluating REPL forms in a running build, imported first by
  the main namespaces under :esm-repl."
  'cljf.esm.repl-runtime)

(defn get-first-ns-segment
  "Gets the part up to the first `.` of a namespace.
   Returns the empty string for nil.
   Returns the entire string if no `.` in namespace"
  [ns]
  (let [ns (str ns)
        idx (.indexOf ns ".")]
    (if (== -1 idx)
      ns
      (subs ns 0 idx))))

#?(:clj
   (def ^:private ns-first-segments-cache
     "[compiler-env namespaces first-segments removals], the first segments of
     the analyzed namespaces of a compiler env: find-ns-starts-with runs for
     every local munged. Updated as namespaces are added from the ones new
     since, by one thread at a time: a parallel build adds thousands, each a
     full recomputation on every thread munging meanwhile otherwise. Valid
     while no namespace was removed (ana/namespace-removals): a removal and
     an addition leave the count unchanged."
     (atom nil)))

#?(:clj
   (defn- ns-first-segments [cenv]
     ;; the namespaces read before the removals: namespaces missing one are
     ;; seen with its first count (see ana/remove-namespace!)
     (let [nss      (::ana/namespaces @cenv)
           removals (.get ana/namespace-removals)
           [e cached segs r] @ns-first-segments-cache]
       (if (and (identical? e cenv) (== (count cached) (count nss)) (== r removals))
         segs
         (locking ns-first-segments-cache
           (let [;; here the other way round: kept with a count read before
                 ;; the namespaces, a removal they miss counts again after
                 removals (.get ana/namespace-removals)
                 nss      (::ana/namespaces @cenv)
                 [e cached segs r] @ns-first-segments-cache]
             (if (and (identical? e cenv) (== (count cached) (count nss)) (== r removals))
               segs
               (let [;; the segments of namespaces added since, and how many:
                     ;; when every cached namespace is still there (none were
                     ;; removed), the cached segments plus these are all
                     [added n] (when (identical? e cenv)
                                 (reduce-kv
                                   (fn [[segs n :as acc] ns _]
                                     (if (contains? cached ns)
                                       acc
                                       [(conj segs (get-first-ns-segment ns)) (inc n)]))
                                   [segs 0] nss))
                     segs (if (and added (== (count cached) (- (count nss) n)))
                            added
                            (into #{} (map get-first-ns-segment) (keys nss)))]
                 (reset! ns-first-segments-cache [cenv nss segs removals])
                 segs))))))))

(defn ^:dynamic find-ns-starts-with [needle]
  #?(:clj
     (when (contains? (ns-first-segments env/*compiler*) needle)
       needle)
     :cljs
     (reduce-kv
       (fn [xs ns _]
         (when (= needle (get-first-ns-segment ns))
           (reduced needle)))
       nil
       (::ana/namespaces @env/*compiler*))))

(defn shadow-depth
  "The suffix a local is renamed with (name__$depth): 1 for each local it
  shadows, and 1 for each of them and itself named as a namespace's first
  segment (whose global it would shadow). Counted at every link, a local's
  depth is always greater than its shadow's, even when the two are named
  differently, munged alike (file-meta and file_meta, ana/shadowed-local),
  and only one is a namespace's first segment."
  [s]
  (let [{:keys [name info]} s]
    (loop [d 0, name name, {:keys [shadow]} info]
      (let [d (cond-> d (find-ns-starts-with (str name)) inc)]
        (if shadow
          (recur (inc d) (:name shadow) shadow)
          d)))))

(defn hash-scope [s]
  (hash-combine #?(:clj  (hash (:name s))
                   :cljs (-hash ^not-native (:name s)))
    (shadow-depth s)))

(declare munge emits emit-ast)

(defn esm-ns-alias
  "Returns the identifier a namespace is imported as, i.e. my$ns."
  [ns]
  (if (= "goog" (str ns))
    ;; not goog, the Closure Library compatibility layer defines a global goog
    "goog$"
    (string/join "$" (map #(str (munge % #{})) (string/split (str ns) #"\.")))))

(declare esm-goog-shim-exports)

(defn esm-module-ns?
  "Whether references into namespace ns (a string) should go through an ES
  module import. Everything else, i.e. Math or unknown namespaces, keeps
  being referenced as a global."
  [ns]
  (let [cenv @env/*compiler*]
    (or (= ns (str ana/*cljs-ns*))
        (= "goog" ns)
        ;; Closure Library namespaces, i.e. goog.string but not goog.DEBUG,
        ;; and Closure style libraries with a shim, i.e. transit-js'
        (and (string/starts-with? ns "goog.")
             (contains? (:js-dependency-index cenv) ns))
        #?(:clj  (and (some? (esm-goog-shim-exports ns))
                      (some? (deps/closure-lib (:js-dependency-index cenv) ns)))
           :cljs false)
        (contains? (::ana/namespaces cenv) (symbol ns))
        ;; namespaces of the build not analyzed yet, i.e. under :parallel-build
        (contains? (:cljf.esm/namespaces cenv) (symbol ns)))))

(defn esm-var-name
  "Munges the name of a var for ESM output, reserved words are munged like
  they are for global namespace paths so that munging is idempotent."
  [nm]
  (str (munge nm js-reserved)))

(declare esm-goog-shim-exports esm-goog-class-shim esm-goog-child-shim valid-define-value?)

(defn- munge-esm-var
  ([ns nm] (munge-esm-var ns nm js-reserved))
  ([ns nm reserved]
   (if-let [[ns' nm'] #?(:clj (or (when-let [[parent class] (esm-goog-class-shim ns ana/*cljs-ns*)]
                                    ;; goog.math.Long/fromBits is goog.math's shim's Long.fromBits
                                    [parent (str class "." nm)])
                                  (esm-goog-child-shim ns nm ana/*cljs-ns*))
                        :cljs nil)]
     (if (nil? nm')
       ;; the shim's exports, i.e. goog.events.EventType's, as a plain
       ;; object like Closure Library's namespaces (js->clj converts it, not
       ;; a module namespace object), without its setter (cljf.esm/goog-shim-setter)
       (do (swap! (:refs *esm*) conj ns')
           (str "(({$$set: _, ...o}) => o)(" (esm-ns-alias ns') ")"))
       (munge-esm-var ns' nm' reserved))
     (let [local? (and (not *esm-repl*) (= ns (str ana/*cljs-ns*)))
           ;; .. (the macro) is a name, not a property path
           idx    (if (= ".." nm) -1 (.indexOf ^String nm "."))
           member (esm-var-name (if (neg? idx) nm (subs nm 0 idx)))
           ;; nm may be a property path, i.e. Foo.prototype.bar, reserved
           ;; words are valid property names, i.e. an npm module's default
           nm'    (if (neg? idx)
                    member
                    (str member "." (munge (subs nm (inc idx)) #{})))
           ;; Closure Library members are taken from ES module shims if they
           ;; provide them, otherwise from the Closure Library itself run by
           ;; the compatibility layer, see cljf.esm/install-goog-libs
           lib?   (and (or (= "goog" ns) (string/starts-with? ns "goog."))
                       (not (contains? #?(:clj (esm-goog-shim-exports ns ana/*cljs-ns*) :cljs #{}) member)))]
       (cond
         local? nil
         lib?   (swap! (:goog-lib-refs *esm*) conj ns)
         :else  (swap! (:refs *esm*) conj ns))
       (str (esm-ns-alias ns) (when lib? "$") (if local? "$" ".") nm')))))

(defn- esm-split-dotted
  "Fully qualified dotted references like cljs.core.PersistentVector.EMPTY
  resolve to namespace cljs.core.PersistentVector, returns the longest
  namespace prefix and the rest, if any."
  [ns nm]
  (let [segs (string/split ns #"\.")]
    (loop [n (dec (count segs))]
      (when (pos? n)
        (let [prefix (string/join "." (take n segs))]
          (if (esm-module-ns? prefix)
            [prefix (string/join "." (concat (drop n segs) [nm]))]
            (recur (dec n))))))))

(defn- esm-goog-shim-member?
  "Whether member (a name or a property path) of ns, a Closure Library
  namespace prefix only shims define (goog.net, whose classes Closure Library
  provides as namespaces of their own), is one its shim exports."
  [ns member]
  #?(:clj  (and (string/starts-with? ns "goog.")
                (not (contains? (:js-dependency-index @env/*compiler*) ns))
                (some? member)
                (contains? (esm-goog-shim-exports ns ana/*cljs-ns*)
                  (esm-var-name (first (string/split member #"\.")))))
     :cljs false))

(defn- esm-var-ref
  "While emitting ES modules, returns [ns name] if symbol s references a var
  of a namespace compiled to an ES module."
  [s]
  (when (and *esm-emitting* (symbol? s) (some? (namespace s)))
    (if (or (esm-module-ns? (namespace s)) (esm-goog-shim-member? (namespace s) (name s)))
      [(namespace s) (name s)]
      (esm-split-dotted (namespace s) (name s)))))

(defn fn-self-name [{:keys [name info] :as name-var}]
  (let [name (string/replace (str name) ".." "_DOT__DOT_")
        {:keys [ns fn-scope]} info
        scoped-name (apply str
                      (interpose "_$_"
                        (concat (map (comp str :name) fn-scope) [name])))]
    (symbol
      (munge
        (str (string/replace (str ns) "." "$") "$" scoped-name)))))

(defn munge-reserved [reserved]
  (fn [s]
    (if-not (nil? (get reserved s))
      (str s "$")
      s)))

(defn munge
  ([s] (munge s js-reserved))
  ([s reserved]
   (cond
     #?(:clj  (map? s)
        :cljs (ana.impl/cljs-map? s))
     (let [name-var s
           name     (:name name-var)
           field    (:field name-var)
           info     (:info name-var)]
       (if-not (nil? (:fn-self-name info))
         (fn-self-name s)
         ;; Unshadowing
         (let [depth       (shadow-depth s)
               code        (hash-scope s)
               renamed     (get *lexical-renames* code)
               name        (cond
                             (true? field) (str "self__." name)
                             (not (nil? renamed)) renamed
                             :else name)
               munged-name (munge name reserved)]
           (if (or (true? field) (zero? depth))
             munged-name
             (symbol (str munged-name "__$" depth))))))
     ;; vars of namespaces compiled to ES modules
     (some? (esm-var-ref s))
     (let [[ns nm] (esm-var-ref s)]
       (symbol (munge-esm-var ns nm reserved)))

     ;; String munging
     :else
     (let [ss (string/replace (str s) ".." "_DOT__DOT_")
           ss (string/replace ss
                #?(:clj #"\/(.)" :cljs (js/RegExp. "\\/(.)")) ".$1") ; Division is special
           rf (munge-reserved reserved)
           ss (map rf (string/split ss #"\."))
           ss (string/join "." ss)
           ms #?(:clj (clojure.lang.Compiler/munge ss)
                 :cljs (munge-str ss))]
       (if (symbol? s)
         (symbol ms)
         ms)))))

(defn esm-rewrite-core-refs
  "Under ESM, rewrite cljs.core.foo references in emitted JS strings to
  ESM references."
  [s]
  (if (and *esm-emitting* (string/includes? s "cljs.core."))
    (string/replace s #"(?<![\w$.])cljs\.core\.([A-Za-z_$][\w$]*)"
      (fn [[_ n]]
        (munge-esm-var "cljs.core" n)))
    s))

(defn- cc
  "Emitted JS that references cljs.core vars as cljs.core.foo goes through
  here to support ESM output."
  [s]
  (esm-rewrite-core-refs s))

(defn- esm-js-ns-ref
  "Under ESM, returns the reference a js/my.ns or js/my.ns.foo global
  reference of a namespace of the build is emitted as."
  [js-name]
  (when (string/includes? js-name ".")
    (let [segs (string/split js-name #"\.")]
      (loop [n (count segs)]
        (when (pos? n)
          (let [ns (string/join "." (take n segs))]
            (if (or (esm-module-ns? ns) (esm-goog-shim-member? ns (nth segs n nil)))
              ;; as in munge-esm-var, a class's namespace is its parent's
              ;; shim's (js/goog.date.UtcDateTime), a namespace that is a
              ;; class its shim's class (js/goog.Uri), and Closure Library
              ;; members without a shim come from the compatibility layer
              (let [[ns path] #?(:clj  (or (when-let [[parent class] (esm-goog-class-shim ns ana/*cljs-ns*)]
                                             [parent (cons class (drop n segs))])
                                           (let [exports (esm-goog-shim-exports ns ana/*cljs-ns*)
                                                 c       (nth segs (dec n))]
                                             (when (and (string/starts-with? ns "goog.")
                                                        (contains? exports (esm-var-name c))
                                                        (not (contains? exports (some-> (nth segs n nil) esm-var-name))))
                                               ;; js/goog.Uri.prototype.foo is the class's
                                               [ns (cons c (drop n segs))]))
                                           [ns (drop n segs)])
                                 :cljs [ns (drop n segs)])
                    lib? (and (string/starts-with? ns "goog.")
                              #?(:clj  (let [member (some-> (first path) esm-var-name)
                                             shim   (esm-goog-shim-exports ns ana/*cljs-ns*)]
                                         (if member (not (contains? shim member)) (nil? shim)))
                                 :cljs true))]
                (cond
                  (and (= ns (str ana/*cljs-ns*)) (not *esm-repl*))
                  ;; the module's own namespace object
                  (reset! (:self-import *esm*) true)
                  lib?  (swap! (:goog-lib-refs *esm*) conj ns)
                  :else (swap! (:refs *esm*) conj ns))
                (if (and (empty? path) (not lib?) (string/starts-with? ns "goog."))
                  ;; a shim as a value, as in munge-esm-var
                  (str "(({$$set: _, ...o}) => o)(" (esm-ns-alias ns) ")")
                  (string/join "." (cons (str (esm-ns-alias ns) (when lib? "$")) path))))
              (recur (dec n)))))))))

(defn- esm-def!
  "Records a var defined by the namespace being compiled as an export of the
  ES module. Returns the module-local name of the var."
  [sym]
  (let [local  (str (munge sym))
        export (esm-var-name (name sym))]
    (swap! (:exports *esm*) assoc export local)
    (swap! (:export-syms *esm*) assoc export sym)
    (when (get-in @env/*compiler*
            [::ana/namespaces (symbol (namespace sym)) :defs (symbol (name sym)) :dynamic])
      (swap! (:dynamic *esm*) conj export))
    local))

(defn- emit-esm-type-binding
  "Emits the binding a deftype / defrecord constructor is assigned to."
  [t]
  (if-not *esm-repl*
    (let [local (esm-def! t)]
      (if *esm-in-fn*
        (do (swap! (:hoist *esm*) conj local)
            (emits local))
        (emits "var " local)))
    (emits (munge t))))

(defn- comma-sep [xs]
  (interpose "," xs))

(defn- escape-char [^Character c]
  (let [cp #?(:clj (.hashCode c)
              :cljs (gstring/hashCode c))]
    (case cp
      ; Handle printable escapes before ASCII
      34 "\\\""
      92 "\\\\"
      ; Handle non-printable escapes
      8 "\\b"
      12 "\\f"
      10 "\\n"
      13 "\\r"
      9 "\\t"
      (if (< 31 cp 127)
        c ; Print simple ASCII characters
        #?(:clj (format "\\u%04X" cp)                       ; Any other character is Unicode
           :cljs (let [unpadded (.toString cp 16)
                       pad      (subs "0000" (.-length unpadded))]
                   (str "\\u" pad unpadded)))))))

(defn- escape-string [^CharSequence s]
  (let [sb #?(:clj (StringBuilder. (count s))
              :cljs (StringBuffer.))]
    (doseq [c s]
      (.append sb (escape-char c)))
    (.toString sb)))

(defn- wrap-in-double-quotes [x]
  (str \" x \"))

(defmulti emit* :op)

(defn emit
  "Emits ast as module code. Outside a module's emission (emit-source,
  emit-esm-repl), i.e. of a single form, with a module state of its own."
  [ast]
  (if (nil? *esm*)
    (binding [*esm*          (esm-state)
              *esm-emitting* true]
      (emit ast))
    (emit-ast ast)))

(defn- emit-ast [ast]
  (when *source-map-data*
    (let [{:keys [env]} ast]
      (when (:line env)
        (let [{:keys [line column]} env]
          (swap! *source-map-data*
            (fn [m]
              (let [minfo (cond-> {:gcol  #?(:clj  (.get ^AtomicLong *source-map-data-gen-col*)
                                             :cljs (:gen-col m))
                                   :gline (:gen-line m)}
                            (#{:var :local :js-var :binding} (:op ast))
                            (assoc :name (str (-> ast :info :name))))]
                ; Dec the line/column numbers for 0-indexing.
                ; tools.reader uses 1-indexed sources, chrome
                ; expects 0-indexed source maps.
                (update-in m [:source-map (dec line)]
                  (fnil (fn [line]
                          (update-in line [(if column (dec column) 0)]
                            (fnil (fn [column] (conj column minfo)) [])))
                    (sorted-map))))))))))
  (if (and (not *esm-in-fn*)
           (or (= :fn (:op ast))
               ;; these emit an IIFE in expression context
               (and (= :expr (-> ast :env :context))
                    (contains? #{:case :throw :do :try :let :loop :letfn} (:op ast)))))
    (binding [*esm-in-fn* true]
      (emit* ast))
    (emit* ast)))

(defn emits
  ([])
  ([^Object a]
   (cond
     (nil? a) nil
     #?(:clj (map? a) :cljs (ana.impl/cljs-map? a)) (emit a)
     #?(:clj (seq? a) :cljs (ana.impl/cljs-seq? a)) (apply emits a)
     #?(:clj (fn? a) :cljs (js-fn? a)) (a)
     :else (let [^String s (cond-> a (not (string? a)) .toString)]
             #?(:clj  (when-some [^AtomicLong gen-col *source-map-data-gen-col*]
                        (.addAndGet gen-col (.length s)))
                :cljs (when-some [sm-data *source-map-data*]
                        (swap! sm-data update :gen-col #(+ % (.-length s)))))
             #?(:clj  (.write ^Writer *out* s)
                :cljs (print s))))
    nil)
  ([a b]
   (emits a) (emits b))
  ([a b c]
   (emits a) (emits b) (emits c))
  ([a b c d]
   (emits a) (emits b) (emits c) (emits d))
  ([a b c d e]
   (emits a) (emits b) (emits c) (emits d) (emits e))
  ([a b c d e & xs]
   (emits a) (emits b) (emits c) (emits d) (emits e)
   (doseq [x xs] (emits x))))

(defn ^:private _emitln []
  (newline)
  (when *source-map-data*
    #?(:clj (.set ^AtomicLong *source-map-data-gen-col* 0))
    (swap! *source-map-data*
      (fn [{:keys [gen-line] :as m}]
        (assoc m
          :gen-line (inc gen-line)
          #?@(:cljs [:gen-col 0])))))
  nil)

(defn emitln
  ([] (_emitln))
  ([a]
   (emits a) (_emitln))
  ([a b]
   (emits a) (emits b) (_emitln))
  ([a b c]
   (emits a) (emits b) (emits c) (_emitln))
  ([a b c d]
   (emits a) (emits b) (emits c) (emits d) (_emitln))
  ([a b c d e]
   (emits a) (emits b) (emits c) (emits d) (emits e) (_emitln))
  ([a b c d e & xs]
   (emits a) (emits b) (emits c) (emits d) (emits e)
   (doseq [x xs] (emits x))
   (_emitln)))

(defn ^String emit-str [expr]
  (with-out-str (emit expr)))

#?(:clj
   (defmulti emit-constant* class)
   :cljs
   (defmulti emit-constant* type))

(declare emit-map emit-list emit-vector emit-set emit-js-object emit-js-array
         emit-with-meta emit-constants-comma-sep emit-constant emit-record-value)

(defn all-distinct? [xs]
  (apply distinct? xs))

#?(:clj
   (defn emit-constant-no-meta [x]
     (cond
       (seq? x) (emit-list x emit-constants-comma-sep)
       (record? x) (let [[ns name] (ana/record-ns+name x)]
                     (emit-record-value ns name #(emit-constant (into {} x))))
       (map? x) (emit-map (keys x) (vals x) emit-constants-comma-sep all-distinct?)
       (vector? x) (emit-vector x emit-constants-comma-sep)
       (set? x) (emit-set x emit-constants-comma-sep all-distinct?)
       :else (emit-constant* x)))
   :cljs
   (defn emit-constant-no-meta [x]
     (cond
       (ana.impl/cljs-seq? x) (emit-list x emit-constants-comma-sep)
       (record? x) (let [[ns name] (ana/record-ns+name x)]
                     (emit-record-value ns name #(emit-constant (into {} x))))
       (ana.impl/cljs-map? x) (emit-map (keys x) (vals x) emit-constants-comma-sep all-distinct?)
       (ana.impl/cljs-vector? x) (emit-vector x emit-constants-comma-sep)
       (ana.impl/cljs-set? x) (emit-set x emit-constants-comma-sep all-distinct?)
       :else (emit-constant* x))))

(defn emit-constant [v]
  (let [m (ana/elide-irrelevant-meta (meta v))]
    (if (some? (seq m))
      (emit-with-meta #(emit-constant-no-meta v) #(emit-constant-no-meta m))
      (emit-constant-no-meta v))))

(defmethod emit-constant* :default
  [x]
  (throw
    (ex-info (str "failed compiling constant: " x "; "
               (pr-str (type x)) " is not a valid ClojureScript constant.")
      {:constant x
       :type (type x)
       :clojure.error/phase :compilation})))

(defmethod emit-constant* nil [x] (emits "null"))

#?(:clj
   (defmethod emit-constant* Long [x] (emits "(" x ")")))

#?(:clj
   (defmethod emit-constant* Integer [x] (emits x))) ; reader puts Integers in metadata

#?(:clj
   (defmethod emit-constant* Double [x]
     (let [x (double x)]
       (cond (Double/isNaN x)
             (emits "NaN")

             (Double/isInfinite x)
             (emits (if (pos? x) "Infinity" "-Infinity"))

             :else (emits x))))
   :cljs
   (defmethod emit-constant* js/Number [x]
     (cond (js/isNaN x)
           (emits "NaN")

           (not (js/isFinite x))
           (emits (if (pos? x) "Infinity" "-Infinity"))

           (and (zero? x) (neg? (/ x)))
           (emits "(-0)")

           :else (emits "(" x ")"))))

#?(:clj
   (defmethod emit-constant* BigDecimal [x] (emits (.doubleValue ^BigDecimal x))))

#?(:clj
   (defmethod emit-constant* clojure.lang.BigInt [x] (emits (.doubleValue ^clojure.lang.BigInt x))))

(defmethod emit-constant* #?(:clj String :cljs js/String) [x]
  (emits (wrap-in-double-quotes (escape-string x))))

(defmethod emit-constant* #?(:clj Boolean :cljs js/Boolean) [x] (emits (if x "true" "false")))

#?(:clj
   (defmethod emit-constant* Character [x]
     (emits (wrap-in-double-quotes (escape-char x)))))

(defmethod emit-constant* #?(:clj java.util.regex.Pattern :cljs js/RegExp) [x]
  (if (= "" (str x))
    (emits "(new RegExp(\"\"))")
    (let [[_ flags pattern] (re-find #"^(?:\(\?([idmsux]*)\))?(.*)" (str x))]
      #?(:clj  (emits \/
                 (.replaceAll (re-matcher #"/" pattern) "\\\\/")
                 \/ flags)
         :cljs (emits pattern)))))

(defn emits-keyword [kw]
  (let [ns   (namespace kw)
        name (name kw)]
    (emits (cc "new cljs.core.Keyword("))
    (emit-constant ns)
    (emits ",")
    (emit-constant name)
    (emits ",")
    (emit-constant (if ns
                     (str ns "/" name)
                     name))
    (emits ",")
    (emit-constant (hash kw))
    ;; _idx, see cljs.core/array-map-index-of
    (emits ",-1)")))

(defn emits-symbol [sym]
  (let [ns     (namespace sym)
        name   (name sym)
        symstr (if-not (nil? ns)
                 (str ns "/" name)
                 name)]
    (emits (cc "new cljs.core.Symbol("))
    (emit-constant ns)
    (emits ",")
    (emit-constant name)
    (emits ",")
    (emit-constant symstr)
    (emits ",")
    (emit-constant (hash sym))
    (emits ",")
    (emit-constant nil)
    (emits ")")))

(defn- esm-constants?
  "Whether the module being emitted references keyword and symbol constants
  of the constants module (:emit-constants). cljs.core, which the constants
  module imports, keeps its own."
  []
  (and (-> @env/*compiler* :options :emit-constants)
       (not= 'cljs.core ana/*cljs-ns*)
       ;; the constants module has the constants of the compiled namespaces
       (not *esm-repl*)))

(defn- emit-constant-ref
  "Emits the reference to constant x of the constants table, true if it has
  one."
  [x]
  (when-let [value (and (esm-constants?)
                        (-> @env/*compiler* ::ana/constant-table x))]
    (emits (esm-ns-alias ana/constants-ns-sym) "." value)
    true))

(defmethod emit-constant* #?(:clj clojure.lang.Keyword :cljs Keyword) [x]
  (when-not (emit-constant-ref x)
    (emits-keyword x)))

(defmethod emit-constant* #?(:clj clojure.lang.Symbol :cljs Symbol) [x]
  (when-not (emit-constant-ref x)
    (emits-symbol x)))

(defn emit-constants-comma-sep [cs]
  (fn []
    (doall
      (map-indexed (fn [i m]
                     (if (even? i)
                       (emit-constant m)
                       (emits m)))
                   (comma-sep cs)))))

(def ^:private array-map-threshold 8)

;; tagged literal support

(defn- emit-inst [inst-ms]
  (emits "new Date(" inst-ms ")"))

(defmethod emit-constant* #?(:clj java.util.Date :cljs js/Date) [^java.util.Date date]
  (emit-inst (.getTime date)))

#?(:clj
   (defmethod emit-constant* java.time.Instant [^java.time.Instant inst]
     (emit-inst (.toEpochMilli inst))))

(defmethod emit-constant* #?(:clj java.util.UUID :cljs UUID) [^java.util.UUID uuid]
  (let [uuid-str (.toString uuid)]
    (emits (cc "new cljs.core.UUID(\"") uuid-str "\", " (hash uuid-str) ")")))

(defmethod emit-constant* #?(:clj JSValue :cljs cljs.tagged-literals/JSValue) [^JSValue v]
  (let [items (.-val v)]
    (if (map? items)
      (emit-js-object items #(fn [] (emit-constant %)))
      (emit-js-array items emit-constants-comma-sep))))

#?(:clj
   (defmacro emit-wrap [env & body]
     `(let [env# ~env]
        (when (= :return (:context env#)) (emits "return "))
        ~@body
        (when-not (= :expr (:context env#)) (emitln ";")))))

(defmethod emit* :no-op [m])

#?(:clj (declare esm-import-specifier esm-ns-path))

(def ^:private ts-reserved
  "TypeScript's own types and reserved words, which a type param, a typedef or
  a .d.ts type can't be named, and a tag's operators, keyword, uuid, inst, regex,
  array and collections."
  '#{any unknown never void undefined null object string number boolean bigint symbol keyword uuid inst regex array vector seq set
     or and fn ts ? opt js for if-nil tuple map ret
     break case catch class const continue debugger default delete do else enum
     export extends false finally function if implements import in instanceof
     interface let new package private protected public return static super switch
     this throw true try typeof var while with yield})


(def ^:dynamic *ts-ret-vars*
  "For :ts-check, the vars whose result types ts-type is resolving for [ret f]
  tags, of which a [ret f] in f's own result type is any."
  #{})

(defn- ts-type-param-name?
  "Whether sym can name a [for ...] tag's type param."
  [sym]
  (and (simple-symbol? sym) (re-matches #"[A-Za-z_$][\w$]*" (name sym)) (not (ts-reserved sym))))

#?(:clj
   (def ^:dynamic *ts-type-params*
     "The type params of the [for ...] tags ts-type is in: their names are
     theirs, not a global's or a cljf.ext/defalias's."
     #{}))

(declare ts-call-type)

#?(:clj
   (defn- ts-type
     "The TypeScript type of a type tag, ^[...] (read as :param-tags), for
     :ts-check's casts. The vector is a type: a symbol names one (a global,
     js/Name, or alias/Name of an npm require), with arguments it applies a
     generic ([Map string number]); [or a b] is a union, fn any function
     (Function), [fn [a b] r] a typed function, a map a ClojureScript map's type of its keywords' values
     ({:mode string :size [? number]}, & any allowing others), [and a b]
     an intersection (a map type's keys and another's), [js {:x number}] a
     JavaScript object's, [ts \"...\"] TypeScript as is. [? T] is a
     T or nil, as a map's value a key that may be left out too, and [opt T] a
     map's key that may be left out, but isn't nil. keyword is any keyword, uuid a UUID, inst a Date,
     regex a RegExp, array and [array T] a JS Array, [vector T],
     [seq T] and [set T] a collection of T's. nil is null,
     strings, numbers, booleans and keywords (cljs.core.Keyword of the
     keyword) are literal types. [for [T bound ...] [fn ...]] is a generic
     function, its type params' names paired with their bounds (any for
     none), and [if-nil T a b] is a when T is nil, b when it can't be, either
     when it may be, for a result that's nil only when an argument is."
     [env tag]
     (let [bad   #(throw (ana/error env (str "Invalid TypeScript type tag ^" (pr-str tag)
                                          (when (not= % tag) (str ", at " (pr-str %))))))
           ;; a cljf.ext/defalias of namespace ns: its name in the namespace
           ;; compiled, else its module's export
           alias (fn [ns sym]
                   (when (contains? (get-in @env/*compiler* [::ana/namespaces ns :cljf.esm/ts-aliases])
                           (symbol (name sym)))
                     (if (= ns ana/*cljs-ns*)
                       (name sym)
                       (str "import(" (pr-str (esm-ns-path ana/*cljs-ns* ns)) ")." (name sym)))))
           goog? #(or (= "goog" %) (string/starts-with? % "goog."))
           tname (fn [sym]
                   (let [ns (namespace sym)
                         lib (when (and ns (not= "js" ns)) (ana/resolve-ns-alias env ns nil))]
                     (cond
                       (and (nil? ns) (contains? *ts-type-params* sym)) (name sym)
                       (nil? ns) (or (alias (-> env :ns :name) sym) (name sym))
                       (= "js" ns) (name sym)
                       ;; an export of a Closure Library namespace's shim
                       ;; (goog.date/UtcDateTime, or of its alias), typed by
                       ;; its .d.ts
                       (some goog? [ns (str lib)])
                       (let [gns (if (goog? (str lib)) (str lib) ns)]
                         (if (contains? (esm-goog-shim-exports gns ana/*cljs-ns*) (name sym))
                           (str "import(" (pr-str (esm-ns-path ana/*cljs-ns* (symbol gns))) ")." (name sym))
                           (bad sym)))
                       (and lib (contains? (::ana/namespaces @env/*compiler*) lib))
                       (or (alias lib sym) (bad sym))
                       (and lib (ana/node-module-dep? lib) (nil? (second (ana/lib&sublib lib)))
                            ;; relative to the namespace's file: only in it
                            (or (= (-> env :ns :name) ana/*cljs-ns*)
                                (not (string/starts-with? (str lib) "."))))
                       (let [lib  (str (first (ana/lib&sublib lib)))
                             ^File src (:src *esm*)
                             ;; a relative require's file by its absolute
                             ;; path, which the check's copy resolves too
                             spec (if (and src (or (string/starts-with? lib "./") (string/starts-with? lib "../")))
                                    (.getCanonicalPath (io/file (.getParentFile (.getAbsoluteFile src)) lib))
                                    (esm-import-specifier lib))]
                         (str "import(" (pr-str spec) ")." (name sym)))
                       :else (bad sym))))
           ident #(if (re-matches #"[A-Za-z_$][\w$]*" %) % (pr-str %))
           ;; a #js object's property, a ClojureScript map's keyword (its fqn)
           prop  #(ident (cond (and (keyword? %) (nil? (namespace %))) (name %)
                               (string? %) %
                               :else (bad %)))
           kprop #(ident (if (keyword? %) (subs (str %) 1) (bad %)))
           obj   (fn [ty m prop]
                   (str "{" (string/join ", "
                              (for [[k v] (dissoc m '&)
                                    :let [h (when (vector? v) (first v))]]
                                ;; [? T]: the key may be left out, or its value
                                ;; nil; [opt T]: left out, but not nil
                                (cond (and (= 'opt h) (= 2 (count v))) (str (prop k) "?: " (ty (second v)))
                                      (= '? h) (str (prop k) "?: " (ty v))
                                      :else (str (prop k) ": " (ty v)))))
                        "}"))
           ;; a function's params and result: (p0: A, p1: B) => R
           ;; [is T], a type guard's result, true when its first param is a T
           ;; [T], so that nil and false are guards' types too
           guard #(when (and (vector? %) (= 'is (first %)))
                    (if (= 2 (count %)) [(second %)] (bad %)))
           fnty  (fn [ty x [params ret :as args]]
                   (if (and (vector? params) (= 2 (count args)) (or (seq params) (not (guard ret))))
                     (str "(" (string/join ", " (map-indexed #(str "p" %1 ": " (ty %2)) params))
                          ") => " (if-let [[t] (guard ret)] (str "p0 is " (ty t)) (ty ret)))
                     (bad x)))
           ty    (fn ty [x]
                   (cond
                     (nil? x) "null"
                     (or (string? x) (boolean? x) (number? x)) (pr-str x)
                     (keyword? x) (str "CljfKeyword<" (pr-str (subs (str x) 1)) ">")
                     (= 'keyword x) "CljfKeyword<string>"
                     (= 'uuid x) "CljfUUID"
                     (= 'fn x) "Function"
                     (= 'inst x) "Date"
                     (= 'regex x) "RegExp"
                     (= 'array x) "Array<any>"
                     ('#{vector seq set} x) "CljfColl<any>"
                     (symbol? x) (if ('#{or and ts ? opt js for if-nil tuple is map ret} x) (bad x) (tname x))
                     ;; a ClojureScript map's, open (& any: other keys may be
                     ;; looked up) or not
                     (map? x) (case (get x '& ::closed)
                                ::closed (str "CljfMap<" (obj ty x kprop) ">")
                                any (str "CljfOpenMap<" (obj ty x kprop) ">")
                                (bad x))
                     (and (vector? x) (seq x))
                     (let [[h & args] x]
                       (case h
                         or (if args (str "(" (string/join " | " (map ty args)) ")") (bad x))
                         ;; of map types, their keys (narrowed where they
                         ;; share one), closed when one of them is
                         and (if args (str "(" (string/join " & " (map ty args)) ")") (bad x))
                         fn (if args (str "(" (fnty ty x args) ")") "Function")
                         ;; a generic function: <T extends bound>(p0: T) => R
                         for (let [[binds f] args]
                               (if (and (= 2 (count args)) (vector? binds) (seq binds) (even? (count binds))
                                        (every? ts-type-param-name? (take-nth 2 binds))
                                        (apply distinct? (take-nth 2 binds))
                                        (vector? f) (= 'fn (first f)))
                                 (let [names (take-nth 2 binds)]
                                   (binding [*ts-type-params* (into *ts-type-params* names)]
                                     (str "(<" (string/join ", " (map (fn [[n b]]
                                                                        (if (= 'any b) (name n) (str (name n) " extends " (ty b))))
                                                                      (partition 2 binds)))
                                          ">" (fnty ty f (rest f)) ")")))
                                 (bad x)))
                         ;; a when t is nil, b when it can't be, either when it may
                         ;; be: unknown and any may, and without strictNullChecks
                         ;; ([null] extends [true]), which drops null from unions,
                         ;; anything but nil may (either without null, which a
                         ;; conditional type's union keeps there)
                         if-nil (if (= 3 (count args))
                                  (let [[t a b] args
                                        t (ty t) a (ty a) b (ty b)
                                        nil-only #(str "[Exclude<" t ", null | undefined>] extends [never] ? " a " : " %)]
                                    (str "([null] extends [true] ? (" (nil-only (str "NonNullable<" a " | " b ">"))
                                         ") : [unknown] extends [" t "] ? " a " | " b
                                         " : [Extract<" t ", null | undefined>] extends [never] ? " b " : "
                                         (nil-only (str a " | " b)) ")"))
                                  (bad x))
                         js (if (and (= 1 (count args)) (map? (first args)) (not (contains? (first args) '&)))
                              (obj ty (first args) prop)
                              (bad x))
                         ;; on one line: the source map counts no newlines
                         ts (if (and (= 1 (count args)) (string? (first args)))
                              (str "(" (string/replace (first args) #"[\r\n\u2028\u2029]+" " ") ")")
                              (bad x))
                         ;; a T or nil (of a map type's key, which may be left
                         ;; out too)
                         ? (if (= 1 (count args)) (str "(" (ty (first args)) " | null)") (bad x))
                         ;; a type of another namespace's names, inferred from
                         ;; a call of its var (cljs.analyzer/ts-body-tag)
                         cljf.esm/in (if (and (= 2 (count args)) (symbol? (first args)) (vector? (second args)))
                                       (str "(" (ts-type (assoc env :ns (get-in @env/*compiler* [::ana/namespaces (first args)]))
                                                         (second args))
                                            ")")
                                       (bad x))
                         ;; only a map type's value
                         opt (bad x)
                         ;; only a fn's result
                         is (bad x)
                         (keyword uuid inst regex) (if args (bad x) (ty h))
                         ;; a JavaScript Array of any or T's
                         array (case (count args)
                                 0 "Array<any>"
                                 1 (str "Array<" (ty (first args)) ">")
                                 (bad x))
                         ;; a vector of its elements' types, by position
                         tuple (if args (str "CljfTuple<[" (string/join ", " (map ty args)) "]>") (bad x))
                         ;; a collection of its elements' type
                         (vector seq set) (if (= 1 (count args)) (str "CljfColl<" (ty (first args)) ">") (bad x))
                         ;; a map of keys K (not keywords' literal types) to values V
                         map (if (= 2 (count args)) (str "CljfMapOf<" (ty (first args)) ", " (ty (second args)) ">") (bad x))
                         ;; a function's result, TypeScript's ReturnType<typeof f>:
                         ;; the type of a call of its arity, any when it has no
                         ;; return tag nor an inferred result (a third element
                         ;; is its return tags the analysis recorded, see
                         ;; cljs.analyzer/ts-ret-tags)
                         ret (if (and (<= 1 (count args) 2) (symbol? (first args)))
                               (let [info (ana/resolve-var (dissoc env :locals) (first args))
                                     rets (:cljf.esm/ts-returns info)
                                     n    (some #(if (= :variadic %) (:max-fixed-arity info 0) %) (sort-by str (keys rets)))]
                                 (when-not (:fn-var info) (bad x))
                                 ;; any of a [ret f] in f's own result type
                                 (if-let [t (when (and n (= 1 (count (distinct (vals rets))))
                                                       (not (contains? *ts-ret-vars* (:name info))))
                                              (binding [*ts-ret-vars* (conj *ts-ret-vars* (:name info))]
                                                (ts-call-type env info (repeat n nil))))]
                                   (str "(" t ")")
                                   "any"))
                               (bad x))
                         ;; a lookup's result, of a body's inferred one
                         ;; (cljs.analyzer/ts-body-tag): of keyword fqn k in
                         ;; map type m, or of another key
                         cljf.esm/get (case (count args)
                                        2 (str "CljfGet<" (ty (first args)) ", " (pr-str (second args)) ">")
                                        1 (str "CljfGetVal<" (ty (first args)) ">")
                                        (bad x))
                         ;; a type without nil
                         cljf.esm/nn (if (= 1 (count args)) (str "NonNullable<" (ty (first args)) ">") (bad x))
                         (cond
                           (nil? args) (ty h)
                           (symbol? h) (str (tname h) "<" (string/join ", " (map ty args)) ">")
                           :else (bad x))))
                     :else (bad x)))
           t     (ty (if (vector? tag) tag (bad tag)))]
       ;; inside the cast's comment
       (if (string/includes? t "*/") (bad tag) t))))

(declare bound-ts-type)

(defn- ts-signature
  "Of a params vector's ^[...] tag, a function's own generic signature, [for
  [T bound ...] [fn [params] ret]]: [binds params ret], else nil (its return
  type, or an invalid tag, which ts-type reports)."
  [tag]
  (when (and (vector? tag) (= 3 (count tag)) (= 'for (first tag)) (vector? (second tag)))
    (let [[_ binds f] tag]
      (when (and (vector? f) (= 3 (count f)) (= 'fn (first f)) (vector? (second f)))
        [binds (second f) (nth f 2)]))))

(defn- ts-subst
  "Type form x with the type params of smap replaced by their types, not
  where an inner [for ...] binds the same names."
  [smap x]
  (cond
    (symbol? x) (get smap x x)
    (map? x) (into {} (map (fn [[k v]] [k (ts-subst smap v)])) x)
    (and (vector? x) (= 'for (first x)) (vector? (second x)))
    (let [[_ binds & more] x
          inner (apply dissoc smap (take-nth 2 binds))]
      (into ['for (vec (mapcat (fn [[n b]] [n (ts-subst inner b)]) (partition 2 binds)))]
            (map #(ts-subst inner %)) more))
    (vector? x) (mapv #(ts-subst smap %) x)
    :else x))

(defn- ts-bounded
  "Of a generic signature's binds, type form x with its type params replaced
  by their bounds (any for none), the bounds naming others resolved too
  (cyclic ones, which TypeScript reports, aren't)."
  [binds x]
  (let [bounds (into {} (map vec) (partition 2 binds))
        smap (reduce (fn [smap _] (into {} (map (fn [[n b]] [n (ts-subst smap b)])) smap)) bounds bounds)]
    (ts-subst smap x)))

(defn- ts-form-tag
  "Type form t as a tag: ^[...] reads [vector] as the collection operator
  without its element, not a bare vector."
  [t]
  (if (vector? t) t ['or t]))

(defn- ts-method-doc
  "For :ts-check, the JSDoc giving a fn method its params' ^[...] type tags
  (bound-ts-type) and its params vector's return type tag, which TypeScript
  checks its returns against. A generic signature's ([for ...], see ts-type)
  are its type params' @template, for [ts ...] types naming them, and its
  params' types, by position, unless their own tags give them, and its return
  type, each with its type params replaced by their bounds: the body is
  checked as of its bounds (TypeScript defers the conditional types of a type
  param, which lookups in a map are), its calls as generic, but a variadic
  arity's (its params include the rest param), which are of its return type
  as of its bounds (ts-call-signature)."
  [{:keys [form env params]}]
  #?(:clj
     (when (:ts-check (:options @env/*compiler*))
       (let [tag (-> form first meta :param-tags)
             ;; a result's type, of a type guard's [is T] its first param's
             ;; predicate
             ret-type (fn [ret]
                        (if (and (vector? ret) (= 'is (first ret)))
                          (if (and (== 2 (count ret)) (seq params))
                            (str (munge (first params)) " is " (ts-type env (ts-form-tag (second ret))))
                            (throw (ana/error env (str "The type guard tag ^" (pr-str tag) " needs a param to test, and one type"))))
                          (ts-type env (ts-form-tag ret))))
             doc (if-let [[binds fparams ret] (ts-signature tag)]
                   (do (ts-type env tag)
                       (when (not= (count fparams) (count params))
                         (throw (ana/error env (str "The type tag ^" (pr-str tag) " has " (count fparams)
                                                    " params, its fn " (count params)))))
                       (str (binding [*ts-type-params* (into *ts-type-params* (take-nth 2 binds))]
                              (apply str (for [[n b] (partition 2 binds)]
                                           (str "@template " (when-not (= 'any b) (str "{" (ts-type env (ts-form-tag b)) "} ")) n " "))))
                            (apply str (map (fn [p t]
                                              (str "@param {" (or (bound-ts-type env p) (ts-type env (ts-form-tag (ts-bounded binds t))))
                                                   "} " (munge p) " "))
                                            params fparams))
                            "@return {" (ret-type (ts-bounded binds ret)) "} "))
                   (str (apply str (keep (fn [p]
                                           (when-let [t (bound-ts-type env p)]
                                             (str "@param {" t "} " (munge p) " ")))
                                     params))
                        (when tag
                          (str "@return {" (if (ana/ts-guard? tag) (ret-type tag) (ts-type env tag)) "} "))))]
         (when (seq doc) (str "/** " doc "*/ "))))))

(defn- ts-arity-tag
  "Of a call of var info with n args, the arity called's entry of tags (by
  fixed arity or :variadic): a fixed arity's, tagged or not, before the
  variadic's."
  [tags info n]
  (if (contains? tags n)
    (get tags n)
    (when (>= n (:max-fixed-arity info 0)) (:variadic tags))))

#?(:clj
   (defn- ts-var-type
     "The TypeScript type of type tag tag of var info: its names resolved in
     the var's namespace, nil when they can't be (relative requires of another
     namespace's file)."
     [env info tag]
     (try
       (ts-type (assoc env :ns (get-in @env/*compiler* [::ana/namespaces (:ns info)])) tag)
       (catch Exception _ nil))))

(defn- ts-call-type
  "For :ts-check, the TypeScript type of a call of var info with args args
  when the arity called has a ^[...] return type tag, of a generic
  signature's as of its bounds (for calls not cast to the signature)."
  [env info args]
  #?(:clj
     (when (:ts-check (:options @env/*compiler*))
       (when-let [tag (ts-arity-tag (:cljf.esm/ts-returns info) info (count args))]
         (cond
           ;; a guard's, not cast to its signature (ts-call-signature)
           (ana/ts-guard? tag) "boolean"

           (ts-signature tag)
           ;; not of a [ts ...] type, which may name the type params, which
           ;; aren't declared here
           (let [[binds _ ret] (ts-signature tag)
                 ret (ts-bounded binds ret)]
             (when-not (some #(and (vector? %) (= 'ts (first %))) (tree-seq coll? seq ret))
               (ts-var-type env info (ts-form-tag ret))))

           :else (ts-var-type env info tag))))))

(defn- ts-exact-keywords?
  "For :ts-check, whether analyzed arg is a keyword or keywords it can't be
  others of: a keyword, a set literal of keywords, or a var defined as
  either, or as a keyword's var (cljs.analyzer's :cljf.esm/ts-keyword)."
  [{:keys [op val items info]}]
  (let [kw? #(or (and (= :const (:op %)) (keyword? (:val %)))
                 (and (= :var (:op %)) (keyword? (:cljf.esm/ts-keyword (:info %)))))]
    (case op
      :const (or (keyword? val) (and (set? val) (seq val) (every? keyword? val)))
      :set (and (seq items) (every? kw? items))
      :var (some? (:cljf.esm/ts-keyword info))
      false)))

(defn- ts-call-signature
  "For :ts-check, the generic function type of a call of var info with args
  args when the arity called has a generic signature ([for ...]): the callee
  is cast to it, so that TypeScript infers its type params from the
  arguments, checks them and gives the result its type. Or of a type guard
  ([is T], its params' tags', any for the others), whose predicate
  TypeScript narrows its first argument by. A generic guard's only when the
  arguments its type params are inferred from are exact keywords
  (ts-exact-keywords?): of a value of a union of them, TypeScript would
  infer the union, of which its false branch would take none, though the
  value is one. Not a variadic arity's, whose calls pass a varying number
  of arguments."
  [env info args]
  #?(:clj
     (when (:ts-check (:options @env/*compiler*))
       (let [n (count args)]
         (when-let [tag (get (:cljf.esm/ts-returns info) n)]
           (cond
             (ts-signature tag)
             (when (or (not (ana/ts-guard? tag))
                       (let [[binds params] (ts-signature tag)
                             names (set (take-nth 2 binds))]
                         (every? (fn [[p arg]] (or (not-any? names (tree-seq coll? seq p)) (ts-exact-keywords? arg)))
                                 (map vector params args))))
               (ts-var-type env info tag))
             (ana/ts-guard? tag) (ts-var-type env info ['fn (mapv #(or % 'any) (or (get (:cljf.esm/ts-params info) n)
                                                                                   (repeat n nil)))
                                                         tag])))))))

(defn- ts-fn-value-type
  "For :ts-check, the function type of arg, a var passed as a value, when
  it's a single-arity, non-variadic fn with a ^[...] tag (its return's or a
  param's, any for the others) or a generic signature, so that what it's
  passed to (map, filter, a ^[fn ...] param) knows its result and params,
  or a multi-arity or variadic fn whose arities all have one return tag,
  of any arguments. Not a dynamic var's, which
  binding rebinds, nor cljs.core's, which its .d.ts types."
  [env {:keys [op info]}]
  #?(:clj
     (when (and (= :var op) (:fn-var info) (not (:dynamic info))
                (not= 'cljs.core (:ns info)))
       (if (and (not (:variadic? info)) (== 1 (count (:method-params info))))
         (let [n      (count (first (:method-params info)))
               ret    (get (:cljf.esm/ts-returns info) n)
               params (get (:cljf.esm/ts-params info) n)]
           (cond
             (ts-signature ret) (ts-var-type env info ret)
             ;; a type guard's predicate, as ts-call-signature's
             (ana/ts-guard? ret)
             (when (pos? n)
               (ts-var-type env info ['fn (mapv #(or % 'any) (take n (concat params (repeat nil)))) ret]))
             (or ret (some some? params))
             (let [ps (map #(if % (ts-var-type env info %) "any") (take n (concat params (repeat nil))))
                   r  (if ret (ts-var-type env info ret) "any")]
               (when (and r (every? some? ps))
                 (str "((" (string/join ", " (map-indexed #(str "p" %1 ": " %2) ps)) ") => " r ")")))))
         ;; of one result that isn't a generic signature's: ts-returns has
         ;; an entry of each arity, nil for an untagged one (:method-params
         ;; leaves out the variadic one)
         (let [rets (:cljf.esm/ts-returns info)
               ret  (first (vals rets))]
           (when (and (some? ret) (apply = (vals rets)) (not (ts-signature ret)))
             (when-let [r (if (ana/ts-guard? ret) "boolean" (ts-var-type env info ret))]
               (str "((...args: any[]) => " r ")"))))))))

(defn- ts-no-params-component?
  "For :ts-check, whether arg, a #x literal's component, is a var of a
  ClojureScript function without params (single-arity, not variadic, not
  dynamic), which takes no props, or a var of a component of no params'
  tags (:cljf.jsx/params [], see ts-component-params)."
  [{:keys [op info]}]
  (and (= :var op) (not (:dynamic info)) (not= 'cljs.core (:ns info))
       (or (= [] (:cljf.jsx/params info))
           (and (:fn-var info) (not (:variadic? info))
                (= [[]] (mapv vec (:method-params info)))))))

(defn- ts-component-params
  "For :ts-check, the function type of arg, a #x literal's component, when
  it's a var marked with the type tags of the params of the function it's a
  component of, ^{:cljf.jsx/params [tag]}, as React's memo of one (a value
  that isn't a function): its props param's, of the tag resolved in the
  var's namespace. nil without a tag of a props param."
  [env {:keys [op info]}]
  #?(:clj
     (when (and (= :var op) (not (:dynamic info)))
       (let [params (:cljf.jsx/params info)]
         (when-let [tag (when (vector? params) (first params))]
           (when-let [t (ts-var-type env info tag)]
             (str "((p0: " t ") => any)")))))))

(defn- ts-fn-value-args
  "For :ts-check, args of a call: each of a var of a tagged fn cast to its
  function type (ts-fn-value-type), so that the callee, a JavaScript
  function or method too, checks it against its param's type."
  [env args]
  #?(:clj
     (if (:ts-check (:options @env/*compiler*))
       (map (fn [arg]
              (if-let [t (ts-fn-value-type env arg)]
                #(emits "/** @type {" t "} */ (" arg ")")
                arg))
            args)
       args)
     :cljs args))

(defn- ts-checked-args
  "For :ts-check, args of a call of var info: its ts-fn-value-args, each of
  a param the arity called has a ^[...] type tag of checked against its
  type, and a call of the variadic arity's rest arguments against its rest
  param's element type (^[seq T]'s T): TypeScript reports an argument that
  doesn't satisfy it."
  [env info args]
  #?(:clj
     (if (:ts-check (:options @env/*compiler*))
       (let [params (:cljf.esm/ts-params info)
             n      (count args)
             tags   (ts-arity-tag params info n)
             fixed  (:max-fixed-arity info 0)
             rest   (when (and (:variadic? info) (not (contains? params n)) (>= n fixed))
                      (:variadic-rest params))]
         (map-indexed (fn [i arg]
                        (if-let [t (some->> (if (and rest (>= i fixed)) rest (get tags i)) (ts-var-type env info))]
                          #(emits "/** @satisfies {" t "} */ (" arg ")")
                          arg))
                      (ts-fn-value-args env args)))
       args)
     :cljs args))

(defn- local-ts-tag
  "A local's :ts-check tag: its ^[...] type tag, js for ^js, nil for neither,
  where it's used (form) before where it's bound (binding, its name)."
  [form binding]
  (some (fn [m]
          (cond
            (:param-tags m) (:param-tags m)
            (= 'js (:tag m)) 'js))
        [(meta form) (meta binding)]))

(defn- bound-tag
  "The ^[...] or ^js tag of binding (a let local's or a fn param's), for
  :ts-check given where it's bound rather than where it's used: its uses are
  then plain, so that TypeScript narrows them (a nil? check, a when). Not a
  loop local's, which recur reassigns, nor others' (catch, letfn), which are
  cast where they're used."
  [binding]
  (when (#{:let :arg} (:local binding))
    (local-ts-tag nil (:name binding))))

(defn- ts-case-type
  "For :ts-check, the type of a case branch's binding of a local again (its
  init, cljs.core/case's :cljf.esm/ts-case): of the local's type where it's
  bound, as TypeScript has narrowed it (typeof), its members of the variants
  (Extract), or the variants when it has none (a fallback's, a type of other
  maps), or those but the variants, for the default branch (Exclude). An any
  local's is the variants', or any for the default."
  [{:keys [init]} {:keys [variants exclude]}]
  (let [x (when (= :local (:op init)) (str (munge (:info init))))
        x (when (and x (re-matches #"[A-Za-z_$][\w$]*(\.[A-Za-z_$][\w$]*)*" x)) (str "typeof " x))
        any? #(str "(0 extends (1 & " x ") ? " % " : " %2 ")")]
    (cond
      (and x exclude) (any? x (str "Exclude<" x ", " variants ">"))
      exclude nil
      x (any? variants (str "([Extract<" x ", " variants ">] extends [never] ? " variants " : Extract<" x ", " variants ">)"))
      :else variants)))

(defn- ts-guarded-type
  "For :ts-check, the type of cond->'s threaded value bound again in the step of
  a test calling a type guard of its expression, local x (cljs.core/cond->'s
  :cljf.esm/ts-guarded): of the value's type, its members of x's type as the
  guard has narrowed it there (typeof), or the value's own when it has none
  (it isn't what the guard tested). An any value's is x's. env, the let's,
  has x."
  [env {:keys [init]} x]
  (let [type-of #(let [n (str (munge %))]
                   (when (re-matches #"[A-Za-z_$][\w$]*" n) (str "typeof " n)))
        g (when (= :local (:op init)) (type-of (:info init)))
        x (some-> (get-in env [:locals x]) type-of)]
    (when (and g x)
      (str "(0 extends (1 & " g ") ? " x " : ([Extract<" g ", " x ">] extends [never] ? "
           g " : Extract<" g ", " x ">))"))))

(defn- bound-ts-type
  "For :ts-check, the TypeScript type binding is given where it's bound, of
  its bound-tag, any for ^js, or of a case branch's narrowing (ts-case-type)
  or a cond-> step's (ts-guarded-type); env resolves the tag's names."
  [env binding]
  #?(:clj
     (when (:ts-check (:options @env/*compiler*))
       (let [m (meta (:name binding))]
         (cond
           (:cljf.esm/ts-case m)
           (when (= :let (:local binding))
             (ts-case-type binding (:cljf.esm/ts-case m)))
           (:cljf.esm/ts-guarded m)
           (when (= :let (:local binding))
             (ts-guarded-type env binding (:cljf.esm/ts-guarded m)))
           :else
           (when-let [tag (bound-tag binding)]
             (if (vector? tag) (ts-type env tag) "any")))))))

(defn- emit-bound-init
  "Emits the init of binding, cast to its bound-ts-type t if it has one."
  [t init]
  (if t
    (emits "/** @type {" t "} */ (" init ")")
    (emits init)))

(defn- ts-fn-tag?
  "Whether a local's :ts-check tag, at line of the namespace compiled, is a
  typed function's, [fn [params] ret] or [for ...], or names a cljf.ext/defalias of one: of a namespace
  required, or of the namespace above line (its emitting lags behind
  analyzing the defaliases after it)."
  [line tag]
  (loop [ns ana/*cljs-ns* tag tag seen #{}]
    (let [sym (cond (symbol? tag) tag
                    (and (vector? tag) (== 1 (count tag)) (symbol? (first tag))) (first tag))
          ans (when sym
                (if-let [a (namespace sym)]
                  (ana/resolve-ns-alias {:ns (get-in @env/*compiler* [::ana/namespaces ns])} a nil)
                  ns))
          n   (when sym (symbol (name sym)))
          own (get-in @env/*compiler* [::ana/namespaces ans])]
      (cond
        (and (vector? tag)
             (or (and (= 'fn (first tag)) (> (count tag) 1))
                 (= 'for (first tag)))) true
        (and ans (not (seen [ans n]))
             (contains? (:cljf.esm/ts-aliases own) n)
             (or (not= ans ana/*cljs-ns*)
                 (when-let [l (get-in own [:cljf.esm/ts-alias-lines n])]
                   (and line (< l line)))))
        (recur ans (get-in own [:cljf.esm/ts-aliases n]) (conj seen [ans n]))
        :else false))))

(defn emit-var
  [{:keys [info env form] :as ast}]
  (if-let [const-expr (:const-expr ast)]
    (emit (assoc const-expr :env env))
    (let [{:keys [options]} @env/*compiler*
          var-name (:name info)
          info (if (= (namespace var-name) "js")
                 (name var-name)
                 info)]
      ;; We need a way to write bindings out to source maps and javascript
      ;; without getting wrapped in an emit-wrap calls, otherwise we get
      ;; e.g. (function greet(return x, return y) {}).
      (cond
        (:binding-form? ast)
        ;; Emit the arg map so shadowing is properly handled when munging
        ;; (prevents duplicate fn-param-names)
        (emits (munge ast))

        ;; ES modules are never loaded by the goog debug loader
        (= 'js/COMPILED var-name)
        (emit-wrap env (emits "true"))

        ;; a compile time constant, bundlers eliminate dead code depending on
        ;; it, set with :closure-defines {goog.DEBUG false}
        (contains? '#{goog/DEBUG js/goog.DEBUG} var-name)
        (when-not (= :statement (:context env))
          (emit-wrap env
            ;; true unless defined as a value goog-define accepts (not nil)
            (let [v (get-in options [:closure-defines "goog.DEBUG"])]
              (emits (pr-str (if (valid-define-value? v) v true))))))

        ;; a direct eval in a module defeats tree shaking and renaming of all
        ;; of the module's bindings
        (= 'js/eval var-name)
        (when-not (= :statement (:context env))
          (emit-wrap env (emits "(0,eval)")))

        ;; namespaces accessed as JavaScript globals, i.e. js/my.ns.foo
        (and (= "js" (namespace var-name)) (esm-js-ns-ref (name var-name)))
        (when-not (= :statement (:context env))
          (emit-wrap env (emits (esm-js-ns-ref (name var-name)))))

        :else
        (when-not (= :statement (:context env))
          (let [reserved (cond-> js-reserved
                           (and (es5>= (:language-out options))
                                ;; we can skip munging things like `my.ns.default`
                                ;; but not standalone `default` variable names
                                ;; as they're not valid ES5 - Antonio
                                (some? (namespace var-name)))
                           (set/difference ana/es5-allowed))
                info (cond-> info
                       (not= form 'js/-Infinity) (munge reserved))]
            (emit-wrap env
              ;; for :ts-check (cljf.esm.ts-check), ^js locals are any: tagged
              ;; where used or bound, not inferred from an npm call's result;
              ;; ^[...] type tags are casts to their TypeScript type
              (let [bound (bound-tag ast)
                    tag   (when (and (:ts-check options) (= :local (:op ast)))
                            (let [tag (local-ts-tag form (-> ast :info :name))]
                              ;; not a tag its binding was cast to (a macro's
                              ;; symbol, tagged, used where it's bound too)
                              (when-not (= tag bound) tag)))]
                (cond
                  ;; a use's tag overrides its binding's, which it needn't
                  ;; overlap with
                  (vector? tag)
                  (emits "/** @type {" #?(:clj (ts-type env tag) :cljs "any") "} */ ("
                         (when bound "/** @type {any} */ (") info (when bound ")") ")")

                  (= 'js tag)
                  (emits "/** @type {any} */ (" info ")")

                  :else (emits info))))))))))

(defmethod emit* :var [expr] (emit-var expr))
(defmethod emit* :binding [expr] (emit-var expr))
(defmethod emit* :js-var [expr] (emit-var expr))
(defmethod emit* :local [expr] (emit-var expr))

(defmethod emit* :the-var
  [{:keys [env var sym meta] :as arg}]
  {:pre [(ana/ast? sym) (ana/ast? meta)]}
  (let [{:keys [name]} (:info var)]
    (emit-wrap env
      (emits (cc "new cljs.core.Var(function(){return ") (munge name) ";},"
        sym "," meta ")"))))

(defn emit-with-meta [expr meta]
  (emits (cc "cljs.core.with_meta(") expr "," meta ")"))

(defmethod emit* :with-meta
  [{:keys [expr meta env]}]
  (emit-wrap env
    (emit-with-meta expr meta)))

(defn distinct-keys? [keys]
  (let [keys (map ana/unwrap-quote keys)]
    (and (every? #(= (:op %) :const) keys)
         (= (count (into #{} keys)) (count keys)))))

(defn obj-map-key [x]
  (if (keyword? x)
    (str \" "\\uFDD0" \'
      (if (namespace x)
        (str (namespace x) "/") "")
      (name x)
      \")
    (str \" x \")))

(defn emit-obj-map [str-keys vals comma-sep distinct-keys?]
  (if (zero? (count str-keys))
    (emits (cc "cljs.core.ObjMap.EMPTY"))
    (emits (cc "cljs.core.ObjMap.fromObject([") (comma-sep str-keys) "], {"
      (comma-sep (map (fn [k v] (str k ":" (emit-str v))) str-keys vals))
      "})")))

(defn emit-lite-map [keys vals comma-sep distinct-keys?]
  (if (zero? (count keys))
    (emits (cc "cljs.core.HashMapLite.EMPTY"))
    (emits (cc "cljs.core.HashMapLite.fromArrays([") (comma-sep keys) "], [" (comma-sep vals) "])")))

(defn emit-map [keys vals comma-sep distinct-keys?]
  (cond
    (zero? (count keys))
    (emits (cc "cljs.core.PersistentArrayMap.EMPTY"))

    (<= (count keys) array-map-threshold)
    (if (distinct-keys? keys)
      (emits (cc "new cljs.core.PersistentArrayMap(null, ") (count keys) ", ["
        (comma-sep (interleave keys vals))
        "], null)")
      (emits (cc "cljs.core.PersistentArrayMap.createAsIfByAssoc([")
        (comma-sep (interleave keys vals))
        "])"))

    :else
    (emits (cc "cljs.core.PersistentHashMap.fromArrays([")
      (comma-sep keys)
      "],["
      (comma-sep vals)
      "])")))

(defmethod emit* :map
  [{:keys [env form keys vals]}]
  (emit-wrap env
    (if (ana/lite-mode?)
      (let [form-keys (clojure.core/keys form)]
        (if (every? #(or (string? %) (keyword? %)) form-keys)
          (emit-obj-map (map obj-map-key form-keys) vals comma-sep distinct-keys?)
          (emit-lite-map keys vals comma-sep distinct-keys?)))
      (emit-map keys vals comma-sep distinct-keys?))))

(defn emit-list [items comma-sep]
  (if (empty? items)
    (emits (cc "cljs.core.List.EMPTY"))
    (emits (cc "cljs.core.list(") (comma-sep items) ")")))

(defn emit-vector [items comma-sep]
  (if (empty? items)
    (emits (cc "cljs.core.PersistentVector.EMPTY"))
    (let [cnt (count items)]
      (if (< cnt 32)
        (emits (cc "new cljs.core.PersistentVector(null, ") cnt
          (cc ", 5, cljs.core.PersistentVector.EMPTY_NODE, [")  (comma-sep items) "], null)")
        (emits (cc "cljs.core.PersistentVector.fromArray([") (comma-sep items) "], true)")))))

(defn emit-lite-vector [items comma-sep]
  (if (empty? items)
    (emits (cc "cljs.core.VectorLite.EMPTY"))
    (emits (cc "new cljs.core.VectorLite(null, [") (comma-sep items) "], null)")))

(defmethod emit* :vector
  [{:keys [items env]}]
  (emit-wrap env
    (if (ana/lite-mode?)
      (emit-lite-vector items comma-sep)
      (emit-vector items comma-sep))))

(defn distinct-constants? [items]
  (let [items (map ana/unwrap-quote items)]
    (and (every? #(= (:op %) :const) items)
         (= (count (into #{} items)) (count items)))))

(defn- checked-set-literals?
  "Whether set literals of non-constant items throw on duplicates (CLJS-3415),
  :checked-set-literals false keeps the earlier behavior: duplicates collapse."
  []
  (not (false? (get-in @env/*compiler* [:options :checked-set-literals]))))

(defn emit-set [items comma-sep distinct-constants?]
  (cond
    (empty? items)
    (emits (cc "cljs.core.PersistentHashSet.EMPTY"))

    (distinct-constants? items)
    (emits (cc "new cljs.core.PersistentHashSet(null, new cljs.core.PersistentArrayMap(null, ") (count items) ", ["
      (comma-sep (interleave items (repeat "null"))) "], null), null)")

    (checked-set-literals?)
    (emits (cc "cljs.core.PersistentHashSet.createWithCheck([") (comma-sep items) "])")

    :else (emits (cc "cljs.core.PersistentHashSet.createAsIfByAssoc([") (comma-sep items) "])")))

(defn emit-lite-set [items comma-sep distinct-constants?]
  (cond
    (empty? items)
    (emits (cc "cljs.core.SetLite.EMPTY"))

    (distinct-constants? items)
    (emits (cc "cljs.core.set_lite([") (comma-sep items) "])")

    (checked-set-literals?)
    (emits (cc "cljs.core.set_lite_check([") (comma-sep items) "])")

    :else (emits (cc "cljs.core.set_lite([") (comma-sep items) "])")))

(defmethod emit* :set
  [{:keys [items env]}]
  (emit-wrap env
    (if (ana/lite-mode?)
      (emit-lite-set items comma-sep distinct-constants?)
      (emit-set items comma-sep distinct-constants?))))

(defn emit-js-object [items emit-js-object-val]
  (emits "({")
  (when-let [items (seq items)]
    (let [[[k v] & r] items]
      (emits "\"" (name k) "\": " (emit-js-object-val v))
      (doseq [[k v] r]
        (emits ", \"" (name k) "\": " (emit-js-object-val v)))))
  (emits "})"))

(defn emit-js-array [items comma-sep]
  (emits "[" (comma-sep items) "]"))

(defmethod emit* :js-object
  [{:keys [keys vals env]}]
  (emit-wrap env
    (emit-js-object (map vector keys vals) identity)))

(defmethod emit* :js-array
  [{:keys [items env]}]
  (emit-wrap env
    (emit-js-array items comma-sep)))

(defn emit-record-value
  [ns name items]
  (emits ns ".map__GT_" name "(" items ")"))

(defmethod emit* :quote
  [{:keys [expr]}]
  (emit expr))

(defmethod emit* :const
  [{:keys [form env]}]
  (when-not (= :statement (:context env))
    (emit-wrap env (emit-constant form))))

(defn truthy-constant? [expr]
  (let [{:keys [op form const-expr]} (ana/unwrap-quote expr)]
    (or (and (= op :const)
             form
             (not (or (and (string? form) (= form ""))
                      (and (number? form) (zero? form)))))
        (and (some? const-expr)
             (truthy-constant? const-expr)))))

(defn falsey-constant? [expr]
  (let [{:keys [op form const-expr]} (ana/unwrap-quote expr)]
    (or (and (= op :const)
             (or (false? form) (nil? form)))
        (and (some? const-expr)
             (falsey-constant? const-expr)))))

(defn safe-test? [env e]
  (let [tag (ana/infer-tag env e)]
    (or ('#{boolean seq} (ana/js-prim-ctor->tag tag tag))
        (truthy-constant? e))))

(defn- and-of-local?
  "Whether ast is an and whose first form is a local, (if x y x), as
  cljs.core/and expands to, or one that's false or nil when its test isn't
  true, (if x y false), as it expands to of a type guard's call."
  [{:keys [op test else unchecked]}]
  (and (= :if op) (not unchecked)
       (or (and (= :local (:op test))
                (= (dissoc test :env) (dissoc else :env)))
           (falsey-constant? else))))

(defn- emit-test
  "Emits if's test, as a JavaScript boolean: (if x y x) of an and, or (if x
  y false), as x's test && its then's test, which narrows x in the if's branches (for
  :ts-check's TypeScript), the value truthy exactly when the and's is. A
  test is parenthesized when paren?, as an operand."
  [env test paren?]
  (cond
    (and-of-local? test)
    (emits (when paren? "(") #(emit-test env (:test test) true) " && " #(emit-test env (:then test) true)
           (when paren? ")"))

    (safe-test? env test)
    (if paren? (emits "(" test ")") (emits test))

    ;; for :ts-check, narrowing the local
    (and (= :local (:op test)) #?(:clj (:ts-check (:options @env/*compiler*)) :cljs false))
    (emits "/** @type {" (if (= :loop (:local test)) "CljfTruthyLoop" "CljfTruthy") "} */ ("
           (cc "cljs.core.truth_") ")(" test ")")

    :else
    (emits (cc "cljs.core.truth_") "(" test ")")))

(defmethod emit* :if
  [{:keys [test then else env unchecked]}]
  (let [context (:context env)
        expr?   (= :expr context)
        test-js (if unchecked
                  #(if expr? (emits "(" test ")") (emits test))
                  #(emit-test env test expr?))]
    (cond
      (truthy-constant? test) (emitln then)
      (falsey-constant? test) (emitln else)
      :else
      (if expr?
        (emits "(" test-js "?" then ":" else ")")
        (do
          (emitln "if(" test-js "){")
          (emitln then "} else {")
          (emitln else "}"))))))

(defn iife-open [{:keys [async]}]
  (str (when async "(await ") "(" (when async "async ") "function (){"))

(defn iife-close [{:keys [async]}]
  (str "})()" (when async ")")))

(defmethod emit* :case
  [{v :test :keys [nodes default env]}]
  (when (= (:context env) :expr)
    (emitln (iife-open env)))
  (let [gs (gensym "caseval__")]
    (when (= :expr (:context env))
      (emitln "let " gs ";"))
    (emitln "switch (" v ") {")
    ;; a block per clause: the clauses of a switch share its scope, where
    ;; their const locals would clash
    (doseq [{ts :tests {:keys [then]} :then} nodes]
      (doseq [test (map :test ts)]
        (emitln "case " test ":"))
      (emitln "{")
      (if (= :expr (:context env))
        (emitln gs "=" then)
        (emitln then))
      (emitln "}")
      (emitln "break;"))
    (when default
      (emitln "default:")
      (emitln "{")
      (if (= :expr (:context env))
        (emitln gs "=" default)
        (emitln default))
      (emitln "}"))
    (emitln "}")
    (when (= :expr (:context env))
      (emitln "return " gs ";"
              (iife-close env)))))

(defmethod emit* :throw
  [{throw :exception :keys [env]}]
  (if (= :expr (:context env))
    (emits (iife-open env) "throw " throw (iife-close env))
    (emitln "throw " throw ";")))

(defn emit-comment
  "Emit a nicely formatted comment string."
  ([doc jsdoc]
    (emit-comment nil doc jsdoc))
  ([env doc jsdoc]
   (let [docs (when doc [doc])
         docs (if jsdoc (concat docs jsdoc) docs)
         docs (remove nil? docs)]
     (letfn [(print-comment-lines [e]
               (let [[x & ys]
                     (string/split-lines e)]
                 (emitln " * " (string/replace x "*/" "* /"))
                 (doseq [next-line ys]
                   (emitln " * "
                     (-> next-line
                       (string/replace #"^   " "")
                       (string/replace "*/" "* /"))))))]
       (when (seq docs)
         (emitln "/**")
         (doseq [e docs]
           (when e
             (print-comment-lines e)))
         (emitln " */"))))))

(defn valid-define-value? [x]
  (or (string? x)
      (true? x)
      (false? x)
      (number? x)))

(defn get-define
  "The value :closure-defines sets var mname to, printed, if it's a define:
  a goog-define (its :goog-define type, of which emit* :def writes the
  @define comment) or a def with a @define jsdoc."
  [mname jsdoc goog-define]
  (let [opts (get @env/*compiler* :options)]
    (and (or goog-define
             (some #?(:clj #(.startsWith ^String % "@define")
                      :cljs #(gstring/startsWith % "@define"))
               jsdoc))
         opts
         (let [define (get-in opts [:closure-defines (str mname)])]
           (when (valid-define-value? define)
             (pr-str define))))))

(defmethod emit* :def
  [{:keys [name var init env doc goog-define jsdoc export test var-ast] ts-keyword :cljf.esm/ts-keyword
    js-value :cljf.esm/js-value}]
  ;; Under ESM a var without init, i.e. (declare ^:dynamic *x*), still needs
  ;; a binding other namespaces can import and set! with binding
  (when (and (not *esm-repl*) (nil? init) (not (:def-emits-var env)))
    (swap! (:hoist *esm*) conj (esm-def! name)))
  ;; We only want to emit if an init is supplied, this is to avoid dead code
  ;; elimination issues. The REPL is the exception to this rule.
  (when (or init (:def-emits-var env))
    (let [mname (binding [*esm-emitting* false] (munge name))
          ;; at the REPL var is the namespace view's property, see *esm-repl*
          esm-local (when-not *esm-repl* (esm-def! name))
          esm-var-decl? (and esm-local
                             (not *esm-in-fn*)
                             (= :statement (:context env))
                             (not (:def-emits-var env)))]
      (when (and esm-local (not esm-var-decl?))
        (swap! (:hoist *esm*) conj esm-local))
      (emit-comment env doc (concat
                              (when goog-define
                                [(str "@define {" goog-define "}")])
                              jsdoc (:jsdoc init)))
      (when (= :return (:context env))
        (emitln "return ("))
      (when (:def-emits-var env)
        (emitln (iife-open env)))
      (when esm-var-decl?
        (emits "var "))
      (emits var)
      (when init
        (emits " = "
          (if-let [define (get-define mname jsdoc goog-define)]
            define
            (if (and goog-define (= :invoke (:op init)))
              ;; no override, the default value of (goog/define name default)
              (second (:args init))
              ;; for :ts-check, a keyword's var is of its literal type, a
              ;; keyword set's a set of theirs
              ;; (cljf.esm.ts-check types other vars any)
              (cond
                (not (:ts-check (:options @env/*compiler*))) init
                ts-keyword (let [kt #(str "CljfKeyword<" (pr-str (subs (str %) 1)) ">")]
                             (list (str "/** @type {"
                                        (if (set? ts-keyword)
                                          (str "CljfSet<" (string/join " | " (map kt (sort ts-keyword))) ">")
                                          (kt ts-keyword))
                                        "} */ (")
                                   init ")"))
                ;; and a JavaScript value's of the value's type, which
                ;; cljf.esm.ts-check doesn't type any
                js-value (list "/* cljf-ts-js */ " init)
                :else init)))))
      (when (:def-emits-var env)
        (emitln "; return (")
        (emits (merge
                 {:op  :the-var
                  :env (assoc env :context :expr)}
                 var-ast))
        (emitln ");"
                (iife-close env)))
      (when (= :return (:context env))
        (emitln ")"))
      (when-not (= :expr (:context env)) (emitln ";"))
      ;; also a global for scripts calling into the build, i.e. my.app.init()
      (when export
        (emitln (munge 'goog/exportSymbol) "('" (binding [*esm-emitting* false] (munge export)) "', " var ");"))
      (when (and ana/*load-tests* test)
        (when (= :expr (:context env))
          (emitln ";"))
        (emitln var ".cljs$lang$test = " test ";")))))

(defn emit-apply-to
  [{:keys [name params env]}]
  (let [arglist (gensym "arglist__")
        delegate-name (str (munge name) "__delegate")]
    (emitln "(function (" arglist "){")
    (doseq [[i param] (map-indexed vector (drop-last 2 params))]
      (emits "const ")
      (emit param)
      (emits (cc " = cljs.core.first("))
      (emitln arglist ");")
      (emitln arglist (cc " = cljs.core.next(") arglist ");"))
    (if (< 1 (count params))
      (do
        (emits "const ")
        (emit (last (butlast params)))
        (emitln (cc " = cljs.core.first(") arglist ");")
        (emits "const ")
        (emit (last params))
        (emitln (cc " = cljs.core.rest(") arglist ");")
        (emits "return " delegate-name "(")
        (doseq [param params]
          (emit param)
          (when-not (= param (last params)) (emits ",")))
        (emitln ");"))
      (do
        (emits "const ")
        (emit (last params))
        (emitln (cc " = cljs.core.seq(") arglist ");")
        (emits "return " delegate-name "(")
        (doseq [param params]
          (emit param)
          (when-not (= param (last params)) (emits ",")))
        (emitln ");")))
    (emits "})")))

(defn emit-fn-params [params]
  (doseq [param params]
    (emit param)
    ; Avoid extraneous comma (function greet(x, y, z,)
    (when-not (= param (last params))
      (emits ","))))

(defn- emit-self
  "this as self__, in the methods of types. A param of that name (the IFn
  methods of multi-arity fns, see emit* :fn) is assigned: var redeclared it,
  const can't."
  [params]
  (if (some #(= "self__" (str (munge %))) params)
    (emitln "self__ = this;")
    (emitln "const self__ = this;")))

(defn- emit-fn-body*
  [expr recurs type params]
  (when type
    (emit-self params))
  (when recurs (emitln "while(true){"))
  (emits expr)
  (when recurs
    (emitln "break;")
    (emitln "}")))

#?(:clj
   (def ^:private ^:dynamic *fn-decls*
     "While an outermost fn's body is written to a buffer in ES module output,
     {:marker m :decls a}: the start of the placeholders the fns in it write,
     and an atom of the declarations of their hoisted locals, {n
     declaration}, see emit-fn-body."
     nil))

#?(:clj
   (defn- fn-decls-marker
     "The start of a fn body's declaration placeholders (marker n \\u0000): a
     NUL and a random nonce, which emitted code doesn't hold. Raw text, i.e.
     #js {} keys, js* and comments, can hold a NUL, not the nonce after it."
     ^String []
     (str (char 0) "cljf" (Long/toHexString (.nextLong (java.util.concurrent.ThreadLocalRandom/current))) ":")))

#?(:clj
   (defn- fill-fn-decls
     "s with the placeholders of emit-fn-body (marker n \\u0000) replaced by
     the declarations of decls, {n declaration}."
     ^String [^String s ^String marker decls]
     (if (empty? decls)
       s
       (let [sb (StringBuilder. (+ (.length s) 64))
             ml (.length marker)]
         (loop [from 0]
           (let [i (.indexOf s marker (int from))]
             (if (neg? i)
               (.toString (.append sb s from (.length s)))
               (let [j (.indexOf s (int 0) (int (+ i ml)))]
                 (.append sb s from i)
                 (.append sb ^String (or (get decls (Long/parseLong (subs s (+ i ml) j))) ""))
                 (recur (inc j))))))))))

(defn emit-fn-body
  "Emits the body of a fn method, after its opening brace (on its line),
  declaring the locals its lets in expression position hoisted (see emit-let)
  at its start with let, on the opening brace's line (after which the source
  map has no entries). The declaration isn't known until the body is emitted:
  the outermost fn's body is written to a buffer, the fns in it write a
  placeholder their declaration replaces once the outermost's is emitted.
  type: this is self__."
  [expr recurs type params]
  (binding [*hoisted-locals* (atom [])]
    #?(:clj
       (let [decl-str #(when (seq %)
                         (str (when-let [locals (seq (remove vector? %))]
                                (str "let " (string/join ", " locals) ";"))
                              (apply str (for [[local t] (filter vector? %)]
                                           (str "/** @type {" t "} */ let " local ";")))))]
         (if-let [{:keys [marker decls]} *fn-decls*]
           (let [n (count @decls)]
             (swap! decls assoc n nil)
             (.write ^Writer *out* (str marker n (char 0)))
             (emitln)
             (emit-fn-body* expr recurs type params)
             (swap! decls assoc n (decl-str @*hoisted-locals*)))
           (let [body   (java.io.StringWriter.)
                 marker (fn-decls-marker)
                 decls  (atom {})]
             (binding [*out* body *fn-decls* {:marker marker :decls decls}]
               (emitln)
               (emit-fn-body* expr recurs type params))
             (when-let [d (decl-str @*hoisted-locals*)]
               (.write ^Writer *out* ^String d))
             (.write ^Writer *out* (fill-fn-decls (str body) marker @decls)))))
       :cljs
       (do
         (emitln)
         (emit-fn-body* expr recurs type params)
         (when-let [locals (seq @*hoisted-locals*)]
           (emitln "var " (comma-sep locals) ";"))))))

(defn emit-fn-method
  [{expr :body :keys [type name params env recurs] :as f}]
  (let [async (:async env)]
    (emit-wrap env
               (emits "(" (ts-method-doc f) (when async "async ") "function " (munge name) "(")
               (emit-fn-params params)
               (emits "){")
               (emit-fn-body expr recurs type params)
               (emits "})"))))

(defn emit-arguments-to-array
  "Emit code that copies function arguments into an array starting at an index.
  Returns name of var holding the array."
  [startslice]
  (assert (and (>= startslice 0) (integer? startslice)))
  (let [mname (munge (gensym))
        i (str mname "__i")
        a (str mname "__a")]
    (emitln "let " i " = 0, "
                   a " = new Array(arguments.length -  " startslice ");")
    (emitln "while (" i " < " a ".length) {"
      a "[" i "] = arguments[" i " + " startslice "]; ++" i ";}")
    a))

(defn emit-variadic-fn-method
  [{expr :body max-fixed-arity :fixed-arity variadic :variadic? :keys [type name params env recurs] :as f}]
  (emit-wrap env
    (let [name (or name (gensym))
          mname (munge name)
          delegate-name (str mname "__delegate")
          async (:async env)]
      (emitln "/*@__PURE__*/(function() { ")
      (emits "const " delegate-name " = " (ts-method-doc f) (when async "async ") "function (")
      (doseq [param params]
        (emit param)
        (when-not (= param (last params)) (emits ",")))
      (emits "){")
      (emit-fn-body expr recurs type params)
      (emitln "};")

      (emitln "const " mname " = " (when async "async ")  "function ("
              (comma-sep
               (if variadic
                 (concat (butlast params) ['var_args])
                 params)) "){")
      (when type
        (emit-self (if variadic (concat (butlast params) ['var_args]) params)))
      (when variadic
        ;; a rest param named var_args is the wrapper's own param
        (when-not (= "var_args" (str (munge (last params))))
          (emits "let "))
        (emit (last params))
        (emitln " = null;")
        (emitln "if (arguments.length > " (dec (count params)) ") {")
        (let [a (emit-arguments-to-array (dec (count params)))]
          (emitln "  " (last params) (cc " = new cljs.core.IndexedSeq(") a ",0,null);"))
        (emitln "} "))
      (emits "return " delegate-name ".call(this,")
      (doseq [param params]
        (emit param)
        (when-not (= param (last params)) (emits ",")))
      (emits ");")
      (emitln "};")

      (emitln mname ".cljs$lang$maxFixedArity = " max-fixed-arity ";")
      (emits mname ".cljs$lang$applyTo = ")
      (emit-apply-to (assoc f :name name))
      (emitln ";")
      (emitln mname ".cljs$core$IFn$_invoke$arity$variadic = " delegate-name ";")
      (emitln "return " mname ";")
      (emitln "})()"))))

(declare ast-children)

(defn- captured-locals
  "The locals of bindings (loop locals, which a fn created in a loop captures
  by value) that fn-ast may refer to: by name, over-approximated with every
  symbol of its form and the js* code it contains."
  [fn-ast bindings]
  (when (seq bindings)
    (let [codes (volatile! [])
          names (loop [names (into #{} (filter symbol?) (tree-seq coll? seq (:form fn-ast)))
                       nodes [fn-ast]]
                  (if-let [node (first nodes)]
                    (recur (case (:op node)
                             :local (conj names (:name node))
                             :js (do (vswap! codes conj (str (:code node) (apply str (:segs node))))
                                     names)
                             names)
                           (into (rest nodes) (ast-children node)))
                    names))]
      (filter (fn [binding]
                (or (contains? names (:name binding))
                    (let [munged (str (munge binding))]
                      (some #(string/includes? % munged) @codes))))
              bindings))))

(defmethod emit* :fn
  [{variadic :variadic? :keys [name named? env methods max-fixed-arity recur-frames in-loop loop-lets] :as ast}]
  ;;fn statements get erased, serve no purpose and can pollute scope if named
  (when-not (= :statement (:context env))
    (let [;; The name def gives a fn is the module binding of its var:
          ;; the function expression's name would shadow it in the fn's body,
          ;; where calls (as the dispatcher of a variadic defn) must see the
          ;; value set! (and with-redefs) assign. The engine names the fn
          ;; after the binding it's assigned to.
          name (when named? name)
          recur-params (mapcat :params (filter #(and % @(:flag %)) recur-frames))
          loop-locals
          (->> (concat recur-params
                 ;; need to capture locals only if in recur fn or loop
                 (when (or in-loop (seq recur-params))
                   (mapcat :params loop-lets)))
               (captured-locals ast)
               (map munge)
               seq)
          async (:async env)]
      (when loop-locals
        (when (= :return (:context env))
            (emits "return "))
        (emitln "((function (" (comma-sep (map munge loop-locals)) "){")
        (when-not (= :return (:context env))
          (emits "return ")))
      (if (= 1 (count methods))
        (if variadic
          (emit-variadic-fn-method (assoc (first methods) :name name))
          (emit-fn-method (assoc (first methods) :name name)))
        (let [name (or name (gensym))
              mname (munge name)
              maxparams (apply max-key count (map :params methods))
              mmap (into {}
                     (map (fn [method]
                            [(munge (symbol (str mname "__" (count (:params method)))))
                             method])
                          methods))
              ms (sort-by #(-> % second :params count) (seq mmap))]
          (when (= :return (:context env))
            (emits "return "))
          ;; only defines and returns the fn, marked pure for bundlers
          (emitln "/*@__PURE__*/(function() {")
          (emitln "let " mname " = null;")
          (doseq [[n meth] ms]
            (emits "const " n " = ")
            (if (:variadic? meth)
              (emit-variadic-fn-method meth)
              (emit-fn-method meth))
            (emitln ";"))
          (emitln mname " = " (when async "async ") "function("
                  (comma-sep (if variadic
                               (concat (butlast maxparams) ['var_args])
                               maxparams)) "){")
          (when (and variadic (not= "var_args" (str (munge (last maxparams)))))
            (emits "const ")
            (emit (last maxparams))
            (emitln " = var_args;"))
          (emitln "switch(arguments.length){")
          (doseq [[n meth] ms]
            (if (:variadic? meth)
              (do (emitln "default:")
                  (let [restarg (munge (gensym))]
                    (emitln "let " restarg " = null;")
                    (emitln "if (arguments.length > " max-fixed-arity ") {")
                    (let [a (emit-arguments-to-array max-fixed-arity)]
                      (emitln restarg (cc " = new cljs.core.IndexedSeq(") a ",0,null);"))
                    (emitln "}")
                    (emitln "return " n ".cljs$core$IFn$_invoke$arity$variadic("
                            (comma-sep (butlast maxparams))
                            (when (> (count maxparams) 1) ", ")
                            restarg ");")))
              (let [pcnt (count (:params meth))]
                (emitln "case " pcnt ":")
                (emitln "return " n ".call(this" (if (zero? pcnt) nil
                                                     (list "," (comma-sep (take pcnt maxparams)))) ");"))))
          (emitln "}")
          (let [arg-count-js (if (= 'self__ (-> ms first val :params first :name))
                               "(arguments.length - 1)"
                               "arguments.length")]
            (emitln "throw(new Error('Invalid arity: ' + " arg-count-js "));"))
          (emitln "};")
          (when variadic
            (emitln mname ".cljs$lang$maxFixedArity = " max-fixed-arity ";")
            (emitln mname ".cljs$lang$applyTo = " (some #(let [[n m] %] (when (:variadic? m) n)) ms) ".cljs$lang$applyTo;"))
          (doseq [[n meth] ms]
            (let [c (count (:params meth))]
              (if (:variadic? meth)
                (emitln mname ".cljs$core$IFn$_invoke$arity$variadic = " n ".cljs$core$IFn$_invoke$arity$variadic;")
                (emitln mname ".cljs$core$IFn$_invoke$arity$" c " = " n ";"))))
          (emitln "return " mname ";")
          (emitln "})()")))
      (when loop-locals
        (emitln ";})(" (comma-sep loop-locals) "))")))))

(def ^:private expr-ops
  "Ops analyzing their children in expression context whatever their own, they
  emit as JavaScript expressions in any context."
  #{:var :js-var :local :the-var :with-meta :map :vector :set :js-object
    :js-array :const :invoke :new :set! :host-field :host-call})

(defn- js-code
  "A js* form's code, without a leading JSDoc type cast (cljf.ext/!'s), an
  expression's comment."
  [{:keys [code segs]}]
  (string/replace (or code (apply str segs)) #"^\s*/\*\* @type \{[^*]*\} \*/ " ""))

(defn- js-expression?
  "Whether the code of a js* form is an expression in a statement position too,
  conservatively."
  [ast]
  (let [code (js-code ast)]
    (and (not (string/blank? code))
         (not (re-find #"[;{}]|/\*|//" code))
         (not (re-find #"^\s*(?:debugger|if|for|while|do|var|let|const|return|throw|try|switch|break|continue|function|class|import|export)\b" code)))))

(defn- ast-children [ast]
  (mapcat #(let [c (get ast %)] (if (vector? c) c (when c [c]))) (:children ast)))

(defn- uses-fn-scope?
  "Whether ast reads this or arguments outside of the fns it contains: moving it
  out of an IIFE changes what they refer to."
  [ast]
  (case (:op ast)
    :fn false
    :js (boolean (re-find #"\bthis\b|\barguments\b" (js-code ast)))
    (:var :js-var) (contains? #{"this" "arguments"} (some-> ast :info :name name))
    (boolean (some uses-fn-scope? (ast-children ast)))))

(defn- ->expr
  "Returns ast, analyzed in any context, as an AST emitting a JavaScript
  expression of its value without wrapping it in an IIFE at its top, nil if it
  can't. Lets keep emitting IIFEs where emit-let can't hoist their locals."
  [ast]
  (let [env (assoc (:env ast) :context :expr)]
    (case (:op ast)
      :if (let [then (->expr (:then ast))
                else (->expr (:else ast))]
            (when (and then else)
              (assoc ast :env env :then then :else else)))
      :do (let [statements (mapv ->expr (:statements ast))
                ret        (->expr (:ret ast))]
            (when (and ret (every? some? statements))
              (assoc ast :env env :statements statements :ret ret ::expr true)))
      (:let :throw) (assoc ast :env env)
      ;; the quoted constant has the quote's context
      :quote (assoc ast :env env :expr (assoc-in (:expr ast) [:env :context] :expr))
      ;; the method of a single arity fn has the fn's context
      :fn (assoc ast :env env :methods (mapv #(assoc-in % [:env :context] :expr) (:methods ast)))
      :js (when (and (js-expression? ast)
                     (not (re-find #"^\s*/\*" (js-code ast))))
            (assoc ast :env env))
      (when (contains? expr-ops (:op ast))
        (assoc ast :env env)))))

(defn- statement-tail?
  "Whether ast, in expression position, needs statements: a loop, case, try or
  letfn, which emit an IIFE there, in a tail position of it."
  [ast]
  (case (:op ast)
    (:loop :case :try :letfn) true
    :if (or (statement-tail? (:then ast)) (statement-tail? (:else ast)))
    :do (statement-tail? (:ret ast))
    :let (statement-tail? (:body ast))
    false))

(defn- assign-tails
  "Returns ast, analyzed in any context, as an AST of statements assigning its
  value to the local named target (a munged name) in each of its tail
  positions, nil if it can't."
  ([ast target] (assign-tails ast target nil))
  ([ast target cast]
  (let [env  (assoc (:env ast) :context :statement)
        tail #(assign-tails % target cast)]
    (case (:op ast)
      :if (let [then (tail (:then ast))
                else (tail (:else ast))]
            (when (and then else)
              (assoc ast :env env :then then :else else)))
      :do (when-let [ret (tail (:ret ast))]
            (assoc ast :env env :ret ret))
      (:let :loop :letfn) (when-let [body (tail (:body ast))]
                            (assoc ast :env env :body body))
      :case (let [nodes   (mapv #(when-let [then (tail (-> % :then :then))]
                                   (assoc-in % [:then :then] then))
                                (:nodes ast))
                  default (some-> (:default ast) tail)]
              (when (and (every? some? nodes)
                         (or default (nil? (:default ast))))
                (assoc ast :env env :nodes nodes :default default)))
      :try (let [body  (tail (:body ast))
                 catch (some-> (:catch ast) tail)]
             (when (and body (or catch (nil? (:catch ast))))
               (assoc ast :env env :body body :catch catch)))
      :throw (assoc ast :env env)
      :recur ast
      (when-let [val (->expr ast)]
        {:op ::assign :env env :target target :cast cast :val val :children [:val]})))))

(defmethod emit* ::assign
  [{:keys [target cast val]}]
  (emits target " = ")
  (emit-bound-init cast val)
  (emitln ";"))

(defmethod emit* :do
  [{:keys [statements ret env] :as ast}]
  (let [context (:context env)
        expr    (when (and (seq statements) (= :expr context))
                  (if (::expr ast) ast (->expr ast)))]
    (if expr
      ;; a comma expression
      (do (emits "(")
          (doseq [s (:statements expr)]
            (emits s ", "))
          (emits (:ret expr) ")"))
      (do
        (when (and (seq statements) (= :expr context)) (emitln (iife-open env)))
        (doseq [s statements] (emitln s))
        (emit ret)
        (when (and (seq statements) (= :expr context)) (emitln (iife-close env)))))))

(defmethod emit* :try
  [{try :body :keys [env catch name finally]}]
  (let [context (:context env)]
    (if (or name finally)
      (do
        (when (= :expr context)
          (emits (iife-open env)))
        (emits "try{" try "}")
        (when name
          (emits "catch (" (munge name) "){" catch "}"))
        (when finally
          (assert (not= :const (:op (ana/unwrap-quote finally))) "finally block cannot contain constant")
          (emits "finally {" finally "}"))
        (when (= :expr context)
          (emits (iife-close env))))
      (emits try))))

(defn- emit-hoisted-let
  "Emits a let in expression position as a comma expression assigning its
  locals, which the enclosing fn body declares. Like those of lets in statement
  position, they're renamed apart from the fn's other locals; fns created in
  loops capture them by value (loop-lets), as they do the locals of lets in
  statement position. env is the let's."
  [bindings expr env]
  (binding [*lexical-renames*
            (into *lexical-renames*
              (map (fn [binding]
                     [(hash-scope binding) (gensym (str (:name binding) "-"))])
                   bindings))]
    (emits "(")
    (doseq [{:keys [init] :as binding} bindings]
      (let [t (bound-ts-type env binding)]
        ;; declared of its type, which a fn closing over it sees
        (swap! *hoisted-locals* conj (cond-> (munge binding) t (vector t)))
        (emit binding)
        (emits " = ")
        (emit-bound-init t init)
        (emits ", ")))
    (emits expr ")")))

(defn- emit-let-scope
  [{expr :body :keys [bindings env]} is-loop]
  (let [context (:context env)]
    (when (= :expr context)
      (emits (iife-open env)))
    (binding [*lexical-renames*
              (into *lexical-renames*
                (when (= :statement context)
                  (map
                    (fn [binding]
                      (let [name (:name binding)]
                        (vector (hash-scope binding)
                          (gensym (str name "-")))))
                    bindings)))]
      (doseq [{:keys [init] :as binding} bindings]
        ;; an init needing statements assigns the binding from them, rather
        ;; than from an IIFE, in a fn body: at a namespace's top level the
        ;; statements would run in module scope, its locals module variables
        ;; (a loop over them is much slower than over an IIFE's locals)
        (let [t      (when-not is-loop (bound-ts-type env binding))
              assign (when (and *hoisted-locals*
                                (statement-tail? init)
                                (not (uses-fn-scope? init)))
                       (assign-tails init (munge binding) t))]
          ;; declared of its type, which a fn closing over it sees
          (when (and assign t) (emits "/** @type {" t "} */ "))
          ;; recur assigns loop locals, and the tails an assigned binding
          (emits (if (or is-loop assign) "let " "const "))
          (emit binding) ; Binding will be treated as a var
          (cond
            assign
            (do (emitln ";")
                (emit assign))
            ;; for :ts-check, a loop local declared uninitialized, which
            ;; TypeScript (noImplicitAny) types by what's assigned to it where
            ;; it's read: its init's and recur's values, not its init's alone
            (and is-loop (:ts-check (:options @env/*compiler*)))
            (do (emits "; ")
                (emit binding)
                (emitln " = " init ";"))
            :else
            (do (emits " = ")
                (emit-bound-init t init)
                (emitln ";")))))
      (when is-loop (emitln "while(true){"))
      (emits expr)
      (when is-loop
        (emitln "break;")
        (emitln "}")))
    (when (= :expr context) (emits (iife-close env)))))

(defn emit-let
  [{expr :body :keys [bindings env] :as ast} is-loop]
  (let [context (:context env)
        hoisted (when (and (= :expr context) (not is-loop) *hoisted-locals*
                           (not (uses-fn-scope? ast)))
                  (->expr expr))]
    (if hoisted
      (emit-hoisted-let bindings hoisted env)
      (emit-let-scope ast is-loop))))

(defmethod emit* :let [ast]
  (emit-let ast false))

(defmethod emit* :loop [ast]
  (emit-let ast true))

(defmethod emit* :recur
  [{:keys [frame exprs env]}]
  (let [temps (vec (take (count exprs) (repeatedly gensym)))
        params (:params frame)]
    (dotimes [i (count exprs)]
      (emitln "const " (temps i) " = " (exprs i) ";"))
    (dotimes [i (count exprs)]
      ;; a param typed where it's bound (bound-tag) is trusted, as its init
      ;; is: recur's value isn't checked against it
      (emitln (munge (params i)) " = "
              (if (bound-ts-type env (params i)) (str "/** @type {any} */ (" (temps i) ")") (temps i)) ";"))
    (emitln "continue;")))

(defmethod emit* :letfn
  [{expr :body :keys [bindings env]}]
  (let [context (:context env)]
    (when (= :expr context) (emits (iife-open env)))
    ;; outside an IIFE renamed apart from the scope's other locals, as let's
    ;; bindings are (see emit-let-scope): a const can't be declared twice
    (binding [*lexical-renames*
              (into *lexical-renames*
                (when (not= :expr context)
                  (map (fn [binding]
                         [(hash-scope binding) (gensym (str (:name binding) "-"))])
                       bindings)))]
      (doseq [{:keys [init] :as binding} bindings]
        (emitln "const " (munge binding) " = " init ";"))
      (emits expr))
    (when (= :expr context) (emits (iife-close env)))))

(defn protocol-prefix [psym]
  (symbol (str (-> (str psym)
                 (.replace #?(:clj \. :cljs (js/RegExp. "\\." "g")) \$)
                 (.replace \/ \$))
            "$")))

(defn- emit-lookup-test
  "Emits the test whether local m has the -lookup method lookup (its property),
  with optional chaining (ES2020): methods are functions, so it's truthy exactly
  when m != null and the method != null."
  [m lookup]
  (emits "(" m "?" lookup ")"))

(defmethod emit* :invoke
  [{f :fn :keys [args env] :as expr}]
  (let [info (:info f)
        fn? (and ana/*cljs-static-fns*
                 (not (:dynamic info))
                 (:fn-var info))
        protocol (:protocol info)
        tag      (ana/infer-tag env (first (:args expr)))
        proto? (and protocol tag
                 (or (and ana/*cljs-static-fns* protocol (= tag 'not-native))
                     (and
                       (or ana/*cljs-static-fns*
                           (:protocol-inline env))
                       (or (= protocol tag)
                           ;; ignore new type hints for now - David
                           (and (not (set? tag))
                                (not ('#{any clj clj-or-nil clj-nil number string boolean function object array js} tag))
                                (when-let [ps (:protocols
                                                (ana/resolve-existing-var env
                                                  ;; we're just checking for protocol methods,
                                                  ;; an internal optimization, don't emit warnings
                                                  (vary-meta tag assoc ::ana/no-resolve true)))]
                                  (ps protocol)))))))
        first-arg-tag (ana/infer-tag env (first (:args expr)))
        opt-not? (and (= (:name info) 'cljs.core/not)
                      (= first-arg-tag 'boolean))
        ;; the call site dispatch below: protocol methods called at the call site
        ;; rather than through the shared fn
        site? fn?
        ;; (get m k) of a local map and a constant or local key: m's -lookup at the
        ;; call site when it has one, see the keyword? case below
        get-lookup? (and site?
                         (= (:name info) 'cljs.core/get)
                         (<= 2 (count args) 3)
                         (= :local (:op (first args)))
                         (#{:const :local} (:op (ana/unwrap-quote (second args)))))
        ;; (nth v i) and (nth v i not-found) of a local and a constant index, as
        ;; sequential destructuring compiles to: v's -nth at the call site when it
        ;; has one, as get-lookup? (a number index, nth's own check, holds)
        ;; a local index is tested to be a number at the call site
        nth-lookup? (and site?
                         (= (:name info) 'cljs.core/nth)
                         (<= 2 (count args) 3)
                         (= :local (:op (first args)))
                         (let [i (ana/unwrap-quote (second args))]
                           (or (and (= :const (:op i)) (number? (:form i)))
                               (= :local (:op i)))))
        ;; (nth v i nil) of a constant index, as sequential destructuring
        ;; compiles to, of a let local certain to hold a JavaScript array (see
        ;; ana/js-array-init?, i.e. #js [1 2]): (v?.length > i ? v[i] : null),
        ;; as nth returns within its bounds (undefined elements too) and nil
        ;; past them, without nth's
        ;; protocol dispatch. Not loop locals or params, which recur may
        ;; assign other values, nor values only hinted ^array
        array-nth? (and nth-lookup?
                        (== 3 (count args))
                        (let [i (ana/unwrap-quote (second args))
                              d (ana/unwrap-quote (nth args 2))]
                          (and (= :const (:op i)) (integer? (:form i)) (<= 0 (:form i))
                               (= :const (:op d)) (nil? (:form d))))
                        (let [{:keys [local init]} (:info (first args))]
                          (and (= :let local) (ana/js-array-init? init))))
        ;; (seq x), (first x), (next x), (count x) of a local: the protocol method these call
        ;; when x implements the protocol, at the call site when x has it, as
        ;; get-lookup?, anything else through the fn as before
        site-method (when (and site?
                               (== 1 (count args))
                               (= :local (:op (first args))))
                      ('{cljs.core/seq   ".cljs$core$ISeqable$_seq$arity$1"
                         cljs.core/first ".cljs$core$ISeq$_first$arity$1"
                         cljs.core/next  ".cljs$core$INext$_next$arity$1"
                         cljs.core/count ".cljs$core$ICounted$_count$arity$1"}
                       (:name info)))
        ;; (= x y) of a local x and a local or constant y: identical, else x's
        ;; -equiv at the call site when it has one (as = calls it), else = as before
        eq-site? (and site?
                      (= (:name info) 'cljs.core/=)
                      (== 2 (count args))
                      (= :local (:op (first args)))
                      (#{:const :local} (:op (ana/unwrap-quote (second args)))))
        ;; (--destructure-map m) of a local, as map destructuring compiles to:
        ;; anything but a seq is m itself, only seqs (keyword arguments) call it
        destructure-map? (and site?
                              (= (:name info) 'cljs.core/--destructure-map)
                              (== 1 (count args))
                              (= :local (:op (first args))))
        ;; predicates of a local through the protocol method their checks find, at
        ;; the call site: (empty? x) as ICounted's (zero? (-count x)), (not-empty x)
        ;; as (when (-seq x) x), (vector? x) and (map? x) true when x has the
        ;; protocol's method; anything else (natively extended, nil) as before
        site-pred (when (and site?
                             (== 1 (count args))
                             (= :local (:op (first args))))
                    ('{cljs.core/empty?    [".cljs$core$ICounted$_count$arity$1" :zero]
                       cljs.core/not-empty [".cljs$core$ISeqable$_seq$arity$1" :seq]
                       cljs.core/vector?   [".cljs$core$IVector$_assoc_n$arity$3" :true]
                       cljs.core/map?      [".cljs$core$IMap$_dissoc$arity$2" :true]}
                     (:name info)))
        opt-count? (and (= (:name info) 'cljs.core/count)
                        (boolean ('#{string array} first-arg-tag)))
        ns (:ns info)
        ftag (ana/infer-tag env f)
        js? (or (= ns 'js) (= ns 'Math) (:foreign info)) ;; foreign - i.e. global / Node.js library
        ;; a local whose type tag is a function, ^[fn ...] or an alias of
        ;; one, is one: called directly, which :ts-check checks the
        ;; arguments of (not .call's)
        ts-fn? (and (= :local (:op f))
                    (ts-fn-tag? (:line env) (local-ts-tag (:form f) (-> f :info :name))))
        ;; for :ts-check, a var defined as a JavaScript value (an npm
        ;; module's function, a global's): called as other functions are,
        ;; with .call(null, ...) (a member call's this would be its
        ;; namespace, and a var set! later may hold any IFn), marked so that
        ;; cljf.esm.ts-check calls it directly, checking its arguments
        ts-js-value? (and (= :var (:op f)) (:cljf.esm/js-value info) (not (:dynamic info))
                          (:ts-check (:options @env/*compiler*)))
        goog? (when ns
                (or (= ns 'goog)
                    (when-let [ns-str (str ns)]
                      (= (get (string/split ns-str #"\.") 0 nil) "goog"))
                    (not (contains? (::ana/namespaces @env/*compiler*) ns))))

        keyword? (or (= 'cljs.core/Keyword ftag)
                     (let [f (ana/unwrap-quote f)]
                       (and (= (-> f :op) :const)
                            (keyword? (-> f :form)))))
        [f variadic-invoke]
        (if fn?
          (let [arity (count args)
                variadic? (:variadic? info)
                mps (:method-params info)
                mfa (:max-fixed-arity info)]
            (cond
             ;; if only one method, no renaming needed
             (and (not variadic?)
                  (= (count mps) 1))
             [f nil]

             ;; direct dispatch to variadic case
             (and variadic? (> arity mfa))
             [(update-in f [:info]
                (fn [info]
                  (-> info
                    (assoc :name (symbol (str (munge info) ".cljs$core$IFn$_invoke$arity$variadic")))
                    ;; bypass local fn-self-name munging, we're emitting direct
                    ;; shadowing already applied
                    (update-in [:info]
                      #(-> % (dissoc :shadow) (dissoc :fn-self-name))))))
              {:max-fixed-arity mfa}]

             ;; direct dispatch to specific arity case
             :else
             (let [arities (map count mps)]
               (if (some #{arity} arities)
                 [(update-in f [:info]
                    (fn [info]
                      (-> info
                        (assoc :name (symbol (str (munge info) ".cljs$core$IFn$_invoke$arity$" arity)))
                        ;; bypass local fn-self-name munging, we're emitting direct
                        ;; shadowing already applied
                        (update-in [:info]
                          #(-> % (dissoc :shadow) (dissoc :fn-self-name)))))) nil]
                 [f nil]))))
          [f nil])
        ;; :ts-check's cast of a call to its arity's ^[...] return type tag
        ;; (not of not's and count's inlined operators, whose type it is:
        ;; a cast of !(x == null) wouldn't narrow x)
        ;; or of the callee to its arity's generic signature, when it's called
        ;; directly
        ts-sig (when (and (= :var (:op (:fn expr))) fn? (not variadic-invoke))
                 (ts-call-signature env info args))
        ts-ret (when (and (= :var (:op (:fn expr))) (not opt-not?) (not opt-count?) (not ts-sig))
                 (ts-call-type env info args))
        ;; and checks of its arguments against its params' (in the calls of
        ;; fns, whatever their arguments)
        targs  (if (= :var (:op (:fn expr))) (ts-checked-args env info args) (ts-fn-value-args env args))
        ;; not a type guard's first, which its signature checks: TypeScript
        ;; narrows a variable, not a @satisfies expression of it
        targs  (if (and ts-sig (seq args) (ana/ts-guard? (ts-arity-tag (:cljf.esm/ts-returns info) info (count args))))
                 (cons (first (ts-fn-value-args env args)) (rest targs))
                 targs)]
    (emit-wrap env
      (when ts-ret (emits "/** @type {" ts-ret "} */ ("))
      (cond
       opt-not?
       (emits "(!(" (first args) "))")

       opt-count?
       (emits "((" (first args) ").length)")

       proto?
       ;; munged whole, as deftype and extend-type name the property: a
       ;; method named as a reserved word (delete) isn't renamed (delete$)
       (let [pimpl (munge (str (protocol-prefix protocol)
                               (name (:name info)) "$arity$" (count args)))]
         (emits (first args) "." pimpl "(" (comma-sep (cons "null" (rest args))) ")"))

       keyword?
       (let [[m nf] args
             lookup (str ".cljs$core$ILookup$_lookup$arity$" (inc (count args)))]
         (if (and (= :const (:op (ana/unwrap-quote f)))
                  (<= 1 (count args) 2)
                  (= :local (:op m)))
           ;; (:k m) of a local: its -lookup at this call site, as get would call
           ;; it, so each site's lookups are as polymorphic as its maps rather
           ;; than as all maps of the program; anything else as before
           (do (emits "(")
               (emit-lookup-test m lookup)
               (emits "?" m lookup "(null," f (when nf (list "," nf)) "):"
                      f ".cljs$core$IFn$_invoke$arity$" (count args) "(" (comma-sep args) "))"))
           (emits f ".cljs$core$IFn$_invoke$arity$" (count args) "(" (comma-sep args) ")")))

       get-lookup?
       (let [[m] args
             lookup (str ".cljs$core$ILookup$_lookup$arity$" (count args))]
         (emits "(")
         (emit-lookup-test m lookup)
         (emits "?" m lookup "(" (comma-sep (cons "null" (rest args))) "):"
                f "(" (comma-sep args) "))"))

       eq-site?
       (let [[x y] args
             equiv ".cljs$core$IEquiv$_equiv$arity$2"]
         (emits "((" x " === " y ") || (")
         (emit-lookup-test x equiv)
         (emits "?" x equiv "(null," y "):" f "(" x "," y ")))"))

       destructure-map?
       (let [[m] args
             first ".cljs$core$ISeq$_first$arity$1"]
         (emits "(")
         (emit-lookup-test m first)
         (emits "?" f "(" m "):" m ")"))

       site-pred
       (let [[x] args
             [method kind] site-pred]
         (emits "(")
         (emit-lookup-test x method)
         (emits "?")
         (case kind
           :zero (emits "(" x method "(null) === 0)")
           :seq  (emits "(" x method "(null) != null ? " x " : null)")
           :true (emits "true"))
         (emits ":" f "(" x "))"))

       site-method
       (let [[x] args]
         (emits "(")
         (emit-lookup-test x site-method)
         (emits "?" x site-method "(null):" f "(" x "))"))

       array-nth?
       (let [[v i] args
             i (:form (ana/unwrap-quote i))]
         (emits "(" v "?.length > " i " ? " v "[" i "] : null)"))

       nth-lookup?
       (let [[v i] args
             nth (str ".cljs$core$IIndexed$_nth$arity$" (count args))]
         (emits "(")
         (when (= :local (:op i))
           (emits "typeof " i " === \"number\" && "))
         (emit-lookup-test v nth)
         (emits "?" v nth "(" (comma-sep (cons "null" (rest args))) "):"
                f "(" (comma-sep args) "))"))

       variadic-invoke
       (let [mfa (:max-fixed-arity variadic-invoke)]
        (emits f "(" (comma-sep (take mfa targs))
               (when-not (zero? mfa) ",")
               (cc "cljs.core.prim_seq.cljs$core$IFn$_invoke$arity$2([")
               (comma-sep (drop mfa targs)) "], 0))"))

       (or fn? js? goog? ts-fn?)
       (emits (if ts-sig #(emits "(/** @type {" ts-sig "} */ (" f "))") f) "(" (comma-sep targs)  ")")

       ts-js-value?
       (emits f ".call(" (comma-sep (cons "/* cljf-ts-call */ null" targs)) ")")

       :else
       (if (and ana/*cljs-static-fns* (#{:var :local :js-var} (:op f)))
         ;; higher order case, static information missing
         (let [fprop (str ".cljs$core$IFn$_invoke$arity$" (count args))]
           (if ana/*fn-invoke-direct*
             (emits "(" f fprop " ? " f fprop "(" (comma-sep targs) ") : "
                    f "(" (comma-sep args) "))")
             (emits "(" f fprop " ? " f fprop "(" (comma-sep targs) ") : "
                    f ".call(" (comma-sep (cons "null" args)) "))")))
         (emits f ".call(" (comma-sep (cons "null" targs)) ")")))
      (when ts-ret (emits ")")))))

(defmethod emit* :new
  [{ctor :class :keys [args env]}]
  (emit-wrap env
             (emits "(new " ctor "("
                    (comma-sep (ts-fn-value-args env args))
                    "))")))

(defmethod emit* :qualified-method
  [{ctor :class :keys [args env kind name]}]
  (if (= :new kind)
    (emit-wrap env
      (emits "(function (...args) { return Reflect.construct(" ctor ", args) })"))
    (emit-wrap env
      (emits "(function (x, ...args) { return Reflect.apply(" ctor ".prototype." name ", x, args) })"))))

(defn- esm-foreign-var
  "If ast references a var of another namespace compiled to an ES module,
  returns [ns name]. Closure Library namespaces run by the compatibility
  layer are objects, set! assigns their properties; shims are modules."
  [{:keys [op info]}]
  (when (= :var op)
    (let [sym (:name info)
          ns  (namespace sym)]
      (when (and ns
                 (or *esm-repl* (not= ns (str ana/*cljs-ns*)))
                 (not (string/includes? (name sym) "."))
                 (or (not (or (= "goog" ns) (string/starts-with? ns "goog.")))
                     #?(:clj (contains? (esm-goog-shim-exports ns ana/*cljs-ns*) (esm-var-name (name sym)))
                        :cljs false))
                 (esm-module-ns? ns))
        [ns (name sym)]))))

(defmethod emit* :set!
  [{:keys [target val env]}]
  ;; Imported ES module bindings are read-only, set! goes through a setter
  ;; exported by the module owning the var.
  (if-let [[ns nm] (esm-foreign-var target)]
    (let [export (esm-var-name nm)]
      (swap! (:refs *esm*) conj ns)
      (emit-wrap env
        (if (:dynamic (:info target))
          (emits (esm-ns-alias ns) ".$set$" export "(" val ")")
          (emits (esm-ns-alias ns) ".$$set(\"" export "\", " val ")"))))
    (emit-wrap env (emits "(" target " = " val ")"))))

(defn sublib-select
  [sublib]
  (when sublib
    (let [xs (string/split sublib #"\.")]
      (apply str
        (map #(str "['" % "']") xs)))))

#?(:clj
   (def esm-goog-shim-exports
     "The names exported by the hand written ES module shim of a Closure
     Library namespace, nil if there's none. Shims implement what cljs.core and
     the standard library use."
     (let [exports
           (memoize
             (fn [ns]
               (when-let [res (io/resource (str "cljf/esm/" (util/ns->relpath ns :js)))]
                 (let [src  (slurp res)
                       decl #"export\s+(/\*\s*stub\s*\*/\s*)?(?:async\s+)?(?:function\*?|class|const|let|var)\s+([\w$]+)"]
                   {:all   (into #{}
                             (concat
                               (map #(nth % 2) (re-seq decl src))
                               (mapcat (fn [[_ names]]
                                         (map #(string/trim (last (string/split % #"\s+as\s+")))
                                           (string/split names #",")))
                                 (re-seq #"export\s*\{([^}]*)\}" src))))
                    ;; export /* stub */ ..., only good enough for cljs.core
                    :stubs (into #{} (keep (fn [[_ stub? name]] (when stub? name))) (re-seq decl src))}))))]
       (fn
         ([ns] (:all (exports ns)))
         ([ns from-ns]
          (when-let [{:keys [all stubs]} (exports ns)]
            (if (= 'cljs.core from-ns) all (reduce disj all stubs))))))))

#?(:clj
   (defn esm-goog-class-shim
     "[parent class] when Closure Library namespace ns is a class its parent
     namespace's shim exports, i.e. goog.math.Long of goog.math's, and ns has
     no shim of its own."
     [ns from-ns]
     (when (and (string/starts-with? ns "goog.") (nil? (esm-goog-shim-exports ns)))
       (let [i      (string/last-index-of ns ".")
             parent (subs ns 0 i)
             class  (subs ns (inc i))]
         (when (contains? (esm-goog-shim-exports parent from-ns) class)
           [parent class])))))

#?(:clj
   (defn esm-goog-child-shim
     "[child member] when the property path nm of Closure Library namespace
     ns starts with a namespace that has a shim of its own (the shortest one)
     and isn't one of ns' shim's exports: goog/Uri.parse is goog.Uri's shim's
     parse, goog/async.nextTick goog.async.nextTick's nextTick, goog/Uri its Uri
     (cljs.core keeps the goog shim's stub), goog.events/EventType the
     goog.events.EventType shim itself (member nil). A path the child's shim
     doesn't export is the property path of its class named like it
     (Uri.prototype.foo), or nil when there's no such class: the Closure
     Library's (goog.net.XhrManager)."
     [ns nm from-ns]
     (when (and (or (= "goog" ns) (string/starts-with? ns "goog."))
                (not (contains? (esm-goog-shim-exports ns from-ns)
                       (esm-var-name (first (string/split nm #"\."))))))
       (let [segs (string/split nm #"\.")]
         (some (fn [k]
                 (let [child (string/join "." (cons ns (take k segs)))
                       rest  (seq (drop k segs))
                       c     (esm-var-name (nth segs (dec k)))]
                   (when-let [exports (esm-goog-shim-exports child from-ns)]
                     (cond
                       (and rest (contains? exports (esm-var-name (first rest))))
                       [child (string/join "." rest)]

                       (contains? exports c)
                       [child (string/join "." (cons c rest))]

                       (nil? rest)
                       [child nil]))))
           (range 1 (inc (count segs))))))))

#?(:clj
   (defn esm-goog-lib-path
     "The output path of the module exporting a Closure Library namespace run
     by the compatibility layer, see cljf.esm/install-goog-libs."
     [ns]
     (str "goog-lib/ns/" ns ".js")))

#?(:clj
   (defn- esm-path
     "Import path of path (relative to the output directory) from namespace
     from."
     [from path]
     (let [from-dir (.getParentFile (io/file (util/ns->relpath from :js)))
           rel      (if from-dir
                      (str (.relativize (.toPath from-dir) (.toPath (io/file path))))
                      path)
           rel      (string/replace rel File/separator "/")]
       (if (string/starts-with? rel ".")
         rel
         (str "./" rel)))))

#?(:clj
   (defn- esm-goog-lib!
     "Records a Closure Library namespace used without a shim, returns the
     import path of its module. Recorded in the analysis of namespace ns-name,
     which the analysis cache keeps: a build compiling none of its users still
     writes its module."
     [ns-name ns]
     (when-not (deps/closure-lib (:js-dependency-index @env/*compiler*) ns)
       (ana/warning :esm-unsupported-goog-ns (ana/empty-env) {:ns ns}))
     (swap! env/*compiler* update-in [::ana/namespaces ns-name :cljf.esm/goog-libs]
       (fnil conj #{}) (str ns))
     (esm-path ns-name (esm-goog-lib-path ns))))

#?(:clj
   (defn esm-ns-path
     "Returns the import path of namespace to relative to namespace from."
     [from to]
     (esm-path from (util/ns->relpath to :js))))

#?(:clj
   (defn- esm-import-specifier
     "Returns the import specifier of a JavaScript library. Package names are
     left as is for the bundler to resolve, paths relative to the source file
     are made relative to the output file."
     [lib]
     (let [lib (str lib)
           {:keys [^File src ^File dest]} *esm*
           ;; canonical paths, the output or source directory may be a symlink
           canonical (fn ^java.nio.file.Path [^File f] (.toPath (.getCanonicalFile f)))
           relative (fn [^java.nio.file.Path target]
                      (let [^java.nio.file.Path target (canonical (.toFile target))
                            ^java.nio.file.Path from   (.getParent ^java.nio.file.Path (canonical dest))
                            rel (str (.relativize from target))
                            rel (string/replace rel File/separator "/")]
                        (if (string/starts-with? rel ".")
                          rel
                          (str "./" rel))))]
       (cond
         (and (or (string/starts-with? lib "./") (string/starts-with? lib "../"))
              src dest)
         (relative (.normalize (.resolve (.getParent (.toAbsolutePath (.toPath src))) lib)))

         ;; classpath relative, i.e. "/my/lib.js"
         (and (string/starts-with? lib "/") dest)
         (let [path (subs lib 1)
               path (if (re-find #"\.[cm]?[jt]sx?$" path) path (str path ".js"))
               res  (io/resource path)]
           (cond
             (nil? res)
             (throw (ex-info (str "Classpath JavaScript file " lib " not found")
                      {:lib lib :clojure.error/phase :compilation}))

             (= "file" (.getProtocol ^java.net.URL res))
             (relative (.toAbsolutePath (.toPath (io/file res))))

             ;; in a jar, copied to the output directory
             :else
             (let [out (io/file (util/output-directory (:options @env/*compiler*)) path)]
               (util/mkdirs out)
               (with-open [in (io/input-stream res)]
                 (io/copy in out))
               (relative (.toAbsolutePath (.toPath out))))))

         :else lib))))

#?(:clj
   (defn- emit-esm-import [ns-name dep]
     (let [dep-str (str dep)]
       (cond
         (ana/node-module-dep? dep)
         (let [[lib sublib] (ana/lib&sublib dep)
               alias (str (munge (symbol (str ns-name) (ana/munge-node-lib dep))))
               spec  (esm-import-specifier lib)]
           ;; REPL forms reach the binding through the namespace's
           ;; registration, see emit-esm-repl-footer
           (some-> (:libs *esm*) (swap! assoc (esm-var-name (ana/munge-node-lib dep)) alias))
           (cond
             ;; like shadow-cljs, :as binds CommonJS modules' module.exports and
             ;; ES modules' namespace, decided by the bundler plugin
             (and (nil? sublib) (= :shadow (:npm-interop (:options @env/*compiler*))))
             (emitln "import " alias " from \"cljs-npm-as:" spec "\";")

             (nil? sublib)
             (emitln "import * as " alias " from \"" spec "\";")

             (= "default" sublib)
             (emitln "import " alias " from \"" spec "\";")

             :else
             (do
               (emitln "import * as " alias "$module from \"" spec "\";")
               (emitln "const " alias " = " alias "$module" (sublib-select sublib) ";"))))

         ;; Closure Library shims are imported when referenced, Closure
         ;; Library namespaces without one are loaded for their side effects.
         ;; A class's namespace, i.e. goog.math.Long, is its parent's shim's
         ;; when the shim exports it
         (or (= "goog" dep-str) (string/starts-with? dep-str "goog."))
         (when-not (or (= "goog" dep-str)
                       (esm-goog-shim-exports dep-str)
                       (esm-goog-class-shim dep-str ns-name))
           (emitln "import \"" (esm-goog-lib! ns-name dep-str) "\";"))

         ;; Closure style libraries on the classpath: shims (transit-js') are
         ;; imported when referenced, others are run by the Closure Library
         ;; compatibility layer
         (and (not (contains? (::ana/namespaces @env/*compiler*) (symbol dep-str)))
              (deps/closure-lib (:js-dependency-index @env/*compiler*) dep-str))
         (when-not (esm-goog-shim-exports dep-str)
           (emitln "import \"" (esm-goog-lib! ns-name dep-str) "\";"))

         (contains? (::ana/namespaces @env/*compiler*) (symbol dep-str))
         (when-not (contains? @(:imported *esm*) dep-str)
           (swap! (:imported *esm*) conj dep-str)
           (emitln "import * as " (esm-ns-alias dep-str) " from \"" (esm-ns-path ns-name dep-str) "\";"))

         :else
         (throw
           (ex-info (str "Unsupported dependency " dep-str " for ES module output")
             {:ns ns-name :dep dep :clojure.error/phase :compilation}))))))

#?(:clj
   (defn esm-preloads
     "The namespaces main namespace ns-name imports first: the :preloads, and
     under :esm-repl the REPL runtime. Main namespaces are :main's and
     :extra-main's."
     [ns-name {:keys [main extra-main preloads esm-repl]}]
     (let [mains (set (map symbol (concat (cond (coll? main) main main [main]) extra-main)))]
       (when (and (contains? mains ns-name)
                  (not (some #{ns-name} (map symbol preloads))))
         (cond->> preloads esm-repl (cons esm-repl-runtime))))))

#?(:clj
   (defn- emit-esm-preloads
     "Main namespaces import the :preloads first, ES modules evaluate their
     imports in order."
     [ns-name]
     (doseq [preload (esm-preloads ns-name (:options @env/*compiler*))]
       (emitln "import \"" (esm-ns-path ns-name preload) "\";"))))

#?(:clj (declare emit-esm-ns-import))

#?(:clj
   (defn- emit-esm-imports [ns-name deps]
     (emit-esm-preloads ns-name)
     (when-not (= 'cljs.core ns-name)
       (emit-esm-import ns-name 'cljs.core)
       (when (-> @env/*compiler* :options :emit-constants)
         (emit-esm-ns-import ns-name ana/constants-ns-sym)))
     (doseq [dep deps]
       (emit-esm-import ns-name dep))))

#?(:clj
   (defn- emit-esm-ns-import
     "Emits the import of a namespace referenced by ns-name."
     [ns-name ns]
     (emitln "import * as " (esm-ns-alias ns) " from \"" (esm-ns-path ns-name ns) "\";")))

#?(:clj
   (defn emit-esm-hmr-header
     "Under :esm-hmr, a reloaded module first restores the values of the
     instance it replaces, so that defonce keeps its value."
     []
     (emitln "if (import.meta.hot && import.meta.hot.data.$$vals) { "
       "const vals = import.meta.hot.data.$$vals; "
       "for (const k in vals) { try { $$set(k, vals[k]); } catch (e) {} } }")))

#?(:clj
   (defn- emit-esm-hmr-footer
     "Under :esm-hmr modules accept their own updates. Importers keep the
     bindings of the module instance they imported, the new instance updates
     the bindings of all previous ones through their $$set. Runs
     ^:dev/before-load and ^:dev/after-load hooks around updates."
     [ns-name exports]
     (let [opts  (:options @env/*compiler*)
           ;; ^:dev/before-load / ^:dev/after-load fns, and fns of this
           ;; namespace given as :esm-before-load / :esm-after-load
           hooks (fn [k]
                   (->> (concat
                          (->> (get-in @env/*compiler* [::ana/namespaces ns-name :defs])
                               (filter (fn [[_ v]] (get-in v [:meta k])))
                               (map (fn [[sym _]] (symbol (str ns-name) (str sym)))))
                          (->> (get opts ({:dev/before-load :esm-before-load
                                           :dev/after-load :esm-after-load} k))
                               (filter #(= (str ns-name) (namespace %)))))
                        distinct
                        (map #(str (munge %)))
                        sort))
           vals  (str "{" (string/join ", " (map (fn [[export local]] (str "\"" export "\": " local)) exports)) "}")]
       (emitln "if (import.meta.hot) {")
       (emitln "const data = import.meta.hot.data;")
       (emitln "const vals = " vals ";")
       (emitln "for (const set of (data.$$sets || [])) for (const k in vals) { try { set(k, vals[k]); } catch (e) {} }")
       (emitln "(data.$$sets || (data.$$sets = [])).push($$set);")
       (emitln "import.meta.hot.dispose((data) => { data.$$vals = " vals "; });")
       (doseq [[k hook event] [[:dev/before-load "before_load" "vite:beforeUpdate"]
                               [:dev/after-load "after_load" "vite:afterUpdate"]]]
         (when-let [fns (seq (hooks k))]
           (emitln "data.$$" hook " = () => { " (string/join " " (map #(str % "();") fns)) " };")
           (emitln "if (!data.$$" hook "_on) { data.$$" hook "_on = true; "
             "import.meta.hot.on(\"" event "\", () => data.$$" hook "()); }")))
       (if (= 'cljs.core ns-name)
         ;; values of a previous cljs.core aren't compatible with a new one
         (emitln "import.meta.hot.accept(() => { if (typeof location !== \"undefined\") location.reload(); });")
         (emitln "import.meta.hot.accept();"))
       (emitln "}"))))

#?(:clj (def ^:private esm-repl-stamps (java.util.concurrent.atomic.AtomicLong.)))

#?(:clj
   (defn- emit-esm-repl-footer
     "Under :esm-repl modules register their namespace object, the setters
     of all their instances (see emit-esm-hmr-footer) and the npm modules
     they import, for the forms evaluated at the REPL, see
     cljf.esm.repl-runtime. gen counts the instances, it changes once a
     hot reload ran the module again. stamp identifies the compile, also
     recorded as :cljf.esm/repl-stamp of the namespace's analysis (which the
     analysis cache keeps): the REPL waits for a page to run the module of a
     compile."
     [ns-name libs]
     (let [ns    (pr-str (str ns-name))
           stamp (str (System/currentTimeMillis) "-" (.incrementAndGet ^java.util.concurrent.atomic.AtomicLong esm-repl-stamps))]
       (swap! env/*compiler* assoc-in [::ana/namespaces ns-name :cljf.esm/repl-stamp] stamp)
       (emitln "{ const $$r = globalThis.$CLJS_ESM || (globalThis.$CLJS_ESM = { nses: new Map() }), $$e = $$r.nses.get(" ns ");")
       (emitln "$$r.nses.set(" ns ", { mod: " (esm-ns-alias ns-name) ", "
         "sets: import.meta.hot ? import.meta.hot.data.$$sets : [$$set], "
         "libs: {" (string/join ", " (map (fn [[k v]] (str "\"" k "\": " v)) (sort libs))) "}, "
         "gen: $$e ? $$e.gen + 1 : 1, stamp: \"" stamp "\" });")
       (emitln "if ($$r.registered) $$r.registered(" ns "); }"))))

#?(:clj
   (defn- dts-param
     "A TypeScript parameter name for a ClojureScript param, destructuring
     forms and gensyms become argN."
     [param i]
     (let [n (when (symbol? param) (str (munge param)))]
       (if (and n
                (re-matches #"[A-Za-z_][\w]*" n)
                (not (string/starts-with? n "p__"))
                (not= "_" n))
         n
         (str "arg" i)))))

#?(:clj
   (defn esm-dts
     "TypeScript declarations of the exports of namespace ns-name, so that
     TypeScript code can import ClojureScript modules, and of its
     cljf.ext/defaliases, any: their typedefs' types are :ts-check's."
     [ns-name export-syms]
     (let [defs (get-in @env/*compiler* [::ana/namespaces ns-name :defs])
           doc  (fn [{:keys [doc]}]
                  (when (and (string? doc) (not (string/blank? doc)))
                    (str "/**\n"
                         (apply str (map #(str " * " (string/replace % "*/" "* /") "\n")
                                      (string/split-lines doc)))
                         " */\n")))]
       (apply str
         "// TypeScript declarations of ClojureScript namespace " ns-name "\n"
         (concat
           (for [n (sort (keys (get-in @env/*compiler* [::ana/namespaces ns-name :cljf.esm/ts-aliases])))]
             ;; a cljf.ext/defunion-by's takes a keyword
             (str "export type " n
                  (when (contains? (get-in @env/*compiler* [::ana/namespaces ns-name :cljf.esm/ts-by-unions]) n)
                    "<K = never>")
                  " = any;\n"))
           (for [[export sym] (sort export-syms)
                 :let [info (get defs (symbol (name sym)))]]
             (str (doc info)
               (if (and (:fn-var info) (seq (:method-params info)))
                 (apply str
                   (for [params (:method-params info)
                         :let [variadic? (and (:variadic? info)
                                              (> (count params) (or (:max-fixed-arity info) 0)))
                               fixed     (if variadic? (butlast params) params)]]
                     (str "export declare function " export "("
                          (string/join ", "
                            (concat
                              (map-indexed (fn [i p] (str (dts-param p i) ": any")) fixed)
                              (when variadic? ["...rest: any[]"])))
                          "): any;\n")))
                 (str "export declare const " export ": any;\n")))))))))

#?(:clj
   (defn emit-esm-footer
     "Emits the imports of namespaces only referenced by fully qualified
     names, the declarations of vars only defined in functions, setters and
     exports."
     [ns-name]
     (let [{:keys [refs imported hoist exports export-syms dynamic self-import goog-lib-refs libs ts-aliases]} *esm*
           ;; for :ts-check, the vars defined as keywords set! in the
           ;; namespace, whose casts don't hold (cljf.esm.ts-check)
           assigned (when (:ts-check (:options @env/*compiler*))
                      (let [defs (get-in @env/*compiler* [::ana/namespaces ns-name :defs])]
                        (sort (for [[export sym] @export-syms
                                    :when (:cljf.esm/ts-assigned (get defs (symbol (name sym))))]
                                (get @exports export)))))
           exports (sort @exports)
           repl?   (:esm-repl (:options @env/*compiler*))]
       (when repl?
         (reset! self-import true))
       (emitln)
       ;; Closure Library namespaces run by the compatibility layer, default
       ;; exports are the namespace objects
       (doseq [ns (sort @goog-lib-refs)]
         (emitln "import " (esm-ns-alias ns) "$ from \"" (esm-goog-lib! ns-name ns) "\";"))
       (when @self-import
         (emitln "import * as " (esm-ns-alias ns-name) " from \"./"
           (.getName (io/file (util/ns->relpath ns-name :js))) "\";"))
       (doseq [ns (sort (remove (conj @imported (str ns-name)) @refs))]
         (emit-esm-ns-import ns-name ns))
       (when (seq @hoist)
         (emitln "var " (string/join ", " (sort @hoist)) ";"))
       (when (seq assigned)
         (emitln "// cljf-ts-assigned: " (string/join " " assigned)))
       ;; the namespace's cljf.ext/defaliases are those it defines now
       (when ts-aliases
         (swap! env/*compiler* assoc-in [::ana/namespaces ns-name :cljf.esm/ts-aliases]
           (not-empty (into {} (map (fn [[n {:keys [tag]}]] [n tag])) @ts-aliases)))
         (doseq [[n {:keys [type template]}] @ts-aliases :when type]
           (emitln "/** " (when template (str "@template " template " ")) "@typedef {" type "} " n " */")))
       ;; imported bindings can't be assigned, set! of another namespace's var
       ;; is emitted as a call of one of these
       (doseq [export (sort @dynamic)]
         (emitln "export function $set$" export "(v) { return ("
           (get (into {} exports) export) " = v); }"))
       (emitln "export function $$set(name, v) {")
       (emitln "switch (name) {")
       (doseq [[export local] exports]
         (emitln "case \"" export "\": return (" local " = v);"))
       (emitln "}")
       (emitln "throw new Error(\"No var " ns-name "/\" + name);")
       (emitln "}")
       (emitln "export { "
         (string/join ", " (map (fn [[export local]] (str local " as " export)) exports))
         " };")
       (when (:esm-hmr (:options @env/*compiler*))
         (emit-esm-hmr-footer ns-name exports))
       (when repl?
         (emit-esm-repl-footer ns-name (some-> libs deref))))))

#?(:clj
   (defn emit-esm-repl
     "Emits ast, a form analyzed for the REPL in :return context, as the body
     of a function, see *esm-repl*. Returns {:js :refs :goog-lib-refs}, refs
     the namespaces it references as esm-ns-alias, goog-lib-refs the Closure
     Library namespaces run by the compatibility layer as esm-ns-alias plus
     $: the function's parameters."
     [ast]
     (let [state (esm-state)
           js    (binding [*esm*          state
                           *esm-emitting* true
                           *esm-repl*     true]
                   (emit-str ast))]
       {:js            js
        :refs          @(:refs state)
        :goog-lib-refs @(:goog-lib-refs state)})))

(defmethod emit* :ns*
  [{:keys [env deps]}]
  (if *esm-repl*
    ;; cljf.esm.repl loads the namespaces
    (emit-wrap env (emits "null"))
    #?(:clj (emit-esm-imports ana/*cljs-ns* deps)
       :cljs nil)))

(defmethod emit* :ns
  [{:keys [name env deps]}]
  (if *esm-repl*
    (emit-wrap env (emits "null"))
    #?(:clj (emit-esm-imports name deps)
       :cljs nil)))

(defmethod emit* :deftype
  [{:keys [t fields pmasks body protocols]}]
  (let [fields (map munge fields)]
    (emitln "")
    (emitln "/**")
    (emitln "* @constructor")
    (doseq [protocol protocols]
      (emitln " * @implements {" (munge (str protocol)) "}"))
    (emitln "*/")
    (emit-esm-type-binding t)
    (emitln " = (function (" (comma-sep fields) "){")
    (doseq [fld fields]
      (emitln "this." fld " = " fld ";"))
    (doseq [[pno pmask] pmasks]
      (emitln "this.cljs$lang$protocol_mask$partition" pno "$ = " pmask ";"))
    (emitln "});")
    (emit body)))

(defmethod emit* :class
  [{:keys [env name base params body]}]
  (emit-wrap env
    (emits "(class " (munge name))
    (when base
      (emits " extends " base))
    (emitln " {")
    (when body
      ;; its params' type tags, as a fn method's (ts-method-doc)
      (emitln (ts-method-doc {:env env :params params}) "constructor(" (comma-sep (map munge params)) ") {")
      ;; this is accessible once the base class' constructor returned
      (emitln (if base "let self__;" "const self__ = this;"))
      (emit body)
      (emitln "}"))
    (emits "})")))

(defmethod emit* :super
  [{:keys [env args]}]
  ;; super() evaluates to this
  (emit-wrap env
    (emits "(self__ = super(" (comma-sep args) "))")))

(defmethod emit* :defrecord
  [{:keys [t fields pmasks body protocols]}]
  (let [fields (concat (map munge fields) '[__meta __extmap __hash])]
    (emitln "")
    (emitln "/**")
    (emitln "* @constructor")
    (doseq [protocol protocols]
      (emitln " * @implements {" (munge (str protocol)) "}"))
    (emitln "*/")
    (emit-esm-type-binding t)
    (emitln " = (function (" (comma-sep fields) "){")
    (doseq [fld fields]
      (emitln "this." fld " = " fld ";"))
    (doseq [[pno pmask] pmasks]
      (emitln "this.cljs$lang$protocol_mask$partition" pno "$ = " pmask ";"))
    (emitln "});")
    (emit body)))

(defn- esm-js-path
  "The JavaScript path of a js/ global, or of fields read from one:
  (.. js/my -ns -foo) is my.ns.foo. nil for anything else."
  [{:keys [op field target] var-name :name}]
  (case op
    :js-var     (when (= "js" (namespace var-name)) (name var-name))
    :host-field (some-> (esm-js-path target) (str "." (munge field #{})))
    nil))

(defn emit-dot
  [{:keys [target field method args env] :as ast}]
  (emit-wrap env
    (if field
      ;; namespaces read as JavaScript globals' fields, i.e.
      ;; (.. js/cljs -core -PersistentArrayMap -EMPTY), as js/my.ns.foo
      (if-some [ref (some-> (esm-js-path ast) esm-js-ns-ref)]
        (emits ref)
        (emits target "." (munge field #{})))
      (emits target "." (munge method #{}) "("
        (comma-sep (ts-fn-value-args env args))
        ")"))))

(defmethod emit* :host-field [ast] (emit-dot ast))
(defmethod emit* :host-call [ast] (emit-dot ast))

(defmethod emit* :js
  [{:keys [op env code segs args form]}]
  (if (and code #?(:clj  (.startsWith ^String (string/trim code) "/*")
                   :cljs (gstring/startsWith (string/trim code) "/*")))
    (emits code)
    (emit-wrap env
      (if code
        (emits (esm-rewrite-core-refs code))
        (let [[segs args]
              (if (:cljf.jsx/ts-component (meta form))
                ;; a #x literal's call of its JSX runtime with a component, its
                ;; second arg: a tagged fn's var cast to its function type, and
                ;; the call cast to CljfJsxCljsComponent, which checks its props
                ;; (CljfJsxCljsNoProps of a component without params)
                (let [[rt c & more] args
                      cast (if-let [t (ts-component-params env c)]
                             #(emits "/** @type {" t "} */ (" c ")")
                             (first (ts-fn-value-args env [c])))]
                  (cond
                    (ts-no-params-component? c)
                    [(map #(string/replace % "{CljfJsxComponent}" "{CljfJsxCljsNoProps}") segs) args]
                    (identical? cast c) [segs args]
                    :else
                    [(map #(string/replace % "{CljfJsxComponent}" "{CljfJsxCljsComponent}") segs)
                     (list* rt cast more)]))
                [segs args])]
          (emits (interleave (concat (map esm-rewrite-core-refs segs) (repeat nil))
                             (concat args [nil]))))))))

#?(:clj
   (defn with-core-cljs
     "Ensure that core.cljs has been loaded."
     ([] (with-core-cljs
           (when env/*compiler*
             (:options @env/*compiler*))))
     ([opts] (with-core-cljs opts (fn [])))
     ([opts body]
      {:pre [(or (nil? opts) (map? opts))
             (fn? body)]}
      (when-not (get-in @env/*compiler* [::ana/namespaces 'cljs.core :defs])
        (ana/analyze-file "cljs/core.cljs" opts))
      (body))))

#?(:clj
   (defn url-path [^File f]
     (.getPath (.toURL (.toURI f)))))

#?(:clj
   (defn compiled-by-string
     ([]
      (compiled-by-string
        (when env/*compiler*
          (:options @env/*compiler*))))
     ([opts]
      (str "// Compiled by ClojureScript "
        (util/clojurescript-version)
        (when opts
          (str " " (pr-str (ana/build-affecting-options opts))))))))

#?(:clj
   (defn macro-ns? [ns ext opts]
     (or (= "clj" ext)
         (= 'cljs.core$macros ns)
         (and (= ns 'cljs.core) (= "cljc" ext))
         (:macros-ns opts))))

#?(:clj
   (defn emit-source-map [src dest sm-data opts]
     (let [sm-file (io/file (str (.getPath ^File dest) ".map"))]
       (if-let [smap (:source-map-asset-path opts)]
         (emitln "\n//# sourceMappingURL=" smap
           (string/replace (util/path sm-file)
             (str (util/path (io/file (:output-dir opts))))
             "")
           (if (true? (:source-map-timestamp opts))
             (str
               (if-not (string/index-of smap "?") "?" "&")
               "rel=" (System/currentTimeMillis))
             ""))
         (emitln "\n//# sourceMappingURL="
           (or (:source-map-url opts) (.getName sm-file))
           (if (true? (:source-map-timestamp opts))
             (str "?rel=" (System/currentTimeMillis))
             "")))
       (spit sm-file
         (sm/encode {(url-path src) (:source-map sm-data)}
           {:lines (+ (:gen-line sm-data) 2)
            :file (url-path dest)
            :source-map-path (:source-map-path opts)
            :source-map-timestamp (:source-map-timestamp opts)
            :source-map-pretty-print (:source-map-pretty-print opts)
            ;; modules are bundled from the output directory, which doesn't
            ;; have the sources (jar ones aren't files)
            :sources-content [(slurp src)]
            :relpaths {(util/path src)
                       (util/ns->relpath (first (:provides opts)) (:ext opts))}})))))

#?(:clj
   (defn- emit-source* [src dest out-file ext opts]
     (with-open [out ^java.io.Writer (io/make-writer out-file {})]
       (binding [*out*                 out
                 ana/*cljs-ns*         'cljs.user
                 ana/*cljs-file*       (.getPath ^File src)
                 reader/*alias-map*    (or (ana/get-bridged-alias-map) reader/*alias-map* {})
                 ana/*checked-arrays*  (or ana/*checked-arrays* (:checked-arrays opts))
                 ana/*cljs-static-fns* (or ana/*cljs-static-fns* (:static-fns opts))
                 *source-map-data*     (when (:source-map opts)
                                         (atom
                                           {:source-map (sorted-map)
                                            :gen-line 0}))
                 *source-map-data-gen-col* (AtomicLong.)
                 find-ns-starts-with   (memoize find-ns-starts-with)
                 *esm*                 (esm-state src dest)]
         (emitln (compiled-by-string opts))
         (when (:esm-hmr opts)
           (emit-esm-hmr-header))
         (with-open [rdr (io/reader src)]
           (let [env (ana/empty-env)
                 emitter (when (:parallel-build opts)
                           (Executors/newSingleThreadExecutor))
                 emit #(binding [*esm-emitting* true] (emit %))
                 emit (if emitter
                        #(.execute emitter ^Runnable (bound-fn [] (emit %)))
                        emit)]
             (try
               (loop [forms       (ana/forms-seq* rdr (util/path src))
                      ns-name     nil
                      deps        []]
                 (if (seq forms)
                   (let [env (assoc env :ns (ana/get-namespace ana/*cljs-ns*))
                         {:keys [op] :as ast} (ana/analyze env (first forms) nil opts)]
                     (cond
                       (= op :ns)
                       (let [ns-name (:name ast)
                             ns-name (if (and (= 'cljs.core ns-name)
                                           (= "cljc" ext))
                                       'cljs.core$macros
                                       ns-name)]
                         ;; its cljf.ext/defaliases, defunions,
                         ;; defunion-bys and extend-unions, and its multimethods' dispatch
                         ;; types, are those this compile defines
                         ;; (each before its uses), not the last's
                         (swap! env/*compiler* update-in [::ana/namespaces (:name ast)]
                           dissoc :cljf.esm/ts-aliases :cljf.esm/ts-alias-lines
                           :cljf.esm/ts-unions :cljf.esm/ts-by-unions :cljf.esm/ts-union-members
                           :cljf.esm/ts-maps :cljf.esm/ts-map-members
                           :cljf.esm/ts-dispatch :cljf.esm/ts-dispatch-variants)
                         (emit ast)
                         (recur (rest forms) ns-name (into deps (:deps ast))))

                       (= :ns* (:op ast))
                       (let [ns-emitted? (some? ns-name)
                             ns-name (if-not ns-emitted?
                                       (ana/gen-user-ns src)
                                       ns-name)]
                         (if-not ns-emitted?
                           (emit (assoc ast :name ns-name :op :ns))
                           (emit ast))
                         (recur (rest forms) ns-name (into deps (:deps ast))))

                       :else
                       (let [ns-emitted? (some? ns-name)
                             ns-name (if-not ns-emitted?
                                       (ana/gen-user-ns src)
                                       ns-name)]
                         (when-not ns-emitted?
                           (emit {:op :ns
                                  :name ns-name}))
                         (emit ast)
                         (recur (rest forms) ns-name deps))))
                   (let [_ (when emitter
                             (.shutdown emitter)
                             (.awaitTermination emitter 1000 TimeUnit/HOURS))
                         _ (binding [*esm-emitting* true]
                             (emit-esm-footer (or ns-name 'cljs.user)))
                         dts (esm-dts (or ns-name 'cljs.user) @(:export-syms *esm*))
                         sm-data (when *source-map-data* (assoc @*source-map-data*
                                                           :gen-col (.get ^AtomicLong *source-map-data-gen-col*)))
                         ret (merge
                               {:ns         (or ns-name 'cljs.user)
                                :macros-ns  (:macros-ns opts)
                                :provides   [ns-name]
                                :requires   (if (= ns-name 'cljs.core)
                                              (vec (distinct deps))
                                              (cond-> (conj (vec (distinct deps)) 'cljs.core)
                                                (get-in @env/*compiler* [:options :emit-constants])
                                                (conj ana/constants-ns-sym)))
                                :file        dest
                                :out-file    (.toString ^File dest)
                                :source-file src}
                               (when sm-data
                                 {:source-map (:source-map sm-data)})
                               {:esm-dts dts})]
                     (when sm-data
                       (emit-source-map src dest sm-data
                         (merge opts {:ext ext :provides [ns-name]})))
                     (ana/ensure-defs ns-name)
                     (let [{:keys [output-dir cache-analysis]} opts]
                       (when (and (true? cache-analysis) output-dir)
                         (ana/write-analysis-cache ns-name
                           (ana/cache-file src (ana/parse-ns src) output-dir :write)
                           src))
                       ret))))
               (catch Throwable e
                 ;; the forms analyzed before the failure are still queued:
                 ;; dropped, and the one being emitted finishes, before the
                 ;; output file is closed (they'd each fail writing to it)
                 (when emitter
                   (.shutdownNow ^ExecutorService emitter)
                   (try
                     (.awaitTermination ^ExecutorService emitter 1 TimeUnit/MINUTES)
                     ;; the thread interrupted: the failure is thrown still
                     (catch InterruptedException _)))
                 (throw e)))))))))

#?(:clj
   (defn emit-source
     "Writes the module of src to dest, and its TypeScript declarations. To a
     temporary file first: dev servers watching the output directory never
     see a partially written module."
     [src ^File dest ext opts]
     (let [tmp (io/file (str (.getPath dest) ".tmp"))
           ret (try
                 (emit-source* src dest tmp ext opts)
                 (catch Throwable e
                   (.delete tmp)
                   (throw e)))
           dts (io/file (string/replace (.getPath dest) #"\.js$" ".d.ts"))]
       (when-not (false? (:esm-dts opts))
         (spit dts (:esm-dts ret)))
       (java.nio.file.Files/move (.toPath tmp) (.toPath dest)
         (into-array java.nio.file.CopyOption
           [java.nio.file.StandardCopyOption/REPLACE_EXISTING
            java.nio.file.StandardCopyOption/ATOMIC_MOVE]))
       ret)))

#?(:clj
   (defn compile-file*
     ([^File src ^File dest]
      (compile-file* src dest
        (when env/*compiler*
          (:options @env/*compiler*))))
     ([^File src ^File dest opts]
      (ensure
        (let [{:keys [ns]} (ana/parse-ns src)]
          ;; compiling cljs.core analyzes it first without writing its
          ;; analysis cache, which the compile writes right after
          (with-core-cljs (cond-> opts
                            (= 'cljs.core ns)
                            (assoc :cache-analysis false))
            (fn []
              (when (and (or ana/*verbose* (:verbose opts))
                         (not (:compiler-stats opts)))
                (util/debug-prn "Compiling" (str src) "to" (str dest)))
              (util/measure (and (or ana/*verbose* (:verbose opts))
                                 (:compiler-stats opts))
                (str "Compiling " (str src) " to " (str dest))
                (let [ext  (util/ext src)
                      opts (if (macro-ns? ns ext opts)
                             (assoc opts :macros-ns true)
                             opts)
                      ret  (emit-source src dest ext opts)]
                  (.setLastModified ^File dest (util/last-modified src))
                  ret)))))))))

#?(:clj
   (defn requires-compilation?
     "Return true if the src file requires compilation."
     ([src dest]
      (requires-compilation? src dest
        (when env/*compiler*
          (:options @env/*compiler*))))
     ([^File src ^File dest opts]
      (ensure
        (or (not (.exists dest))
            (util/changed? src dest)
            (let [version' (util/compiled-by-version dest)
                  version (util/clojurescript-version)]
              (and version (not= version version')))
            (and opts
                 (not= (ana/build-affecting-options opts)
                       (ana/build-affecting-options (util/build-options dest))))
            (and opts (:source-map opts)
                 (not (.exists (io/file (str (.getPath dest) ".map"))))))))))

#?(:clj
   (defn compile-file
     "Compiles src to the module dest, creating missing parent directories,
     unless dest is up to date (see requires-compilation?), or :force.

      Both src and dest may be either a String or a File.

      Returns a map containing {:ns .. :provides .. :requires .. :file ..}.
      If the file was not compiled returns its ns info with :out-file."
     ([src dest]
      (compile-file src dest
        (when env/*compiler*
          (:options @env/*compiler*))))
     ([src dest opts]
      {:post [map?]}
      (binding [ana/*file-defs*        (atom #{})
                ana/*unchecked-if*     false
                ana/*unchecked-arrays* false
                ana/*cljs-warnings*    ana/*cljs-warnings*]
        (let [nses      (get @env/*compiler* ::ana/namespaces)
              src-file  (io/file src)
              dest-file (io/file dest)]
          (if (.exists src-file)
            (try
              (let [{ns :ns :as ns-info} (ana/parse-ns src-file dest-file opts)
                    opts (if (and (not= (util/ext src) "clj") ;; skip cljs.core macro-ns
                                  (= ns 'cljs.core))
                           (cond-> opts
                             (not (false? (:static-fns opts))) (assoc :static-fns true)
                             true (dissoc :checked-arrays))
                           opts)]
                (if (or (requires-compilation? src-file dest-file opts)
                        (:force opts))
                  (do
                    (util/mkdirs dest-file)
                    (when (and (get-in nses [ns :defs])
                               (not= 'cljs.core ns)
                               (not= :interactive (:mode opts)))
                      (ana/remove-namespace! env/*compiler* ns))
                    (compile-file* src-file dest-file opts))
                  (do
                    ;; populate compilation environment with analysis information
                    ;; when constants are optimized
                    (when (and (true? (:optimize-constants opts))
                               (nil? (get-in nses [ns :defs])))
                      (with-core-cljs opts (fn [] (ana/analyze-file src-file opts))))
                    (assoc ns-info :out-file (.toString dest-file)))))
              (catch Exception e
                (throw (ex-info (str "failed compiling file:" src) {:file src :clojure.error/phase :compilation} e))))
            (throw (util/compilation-error (java.io.FileNotFoundException. (str "The file " src " does not exist."))))))))))

#?(:clj
   (defn emit-esm-constants-table
     "The constants module of ES module output (:emit-constants): an export
     of each keyword and symbol constant in table."
     [table]
     (binding [*esm-emitting* true
               ana/*cljs-ns*  ana/constants-ns-sym
               ;; the namespaces cc references, cljs.core is imported below
               *esm*          (esm-state)]
       (emitln "import * as " (esm-ns-alias 'cljs.core) " from \""
         (esm-ns-path ana/constants-ns-sym 'cljs.core) "\";")
       (doseq [[x value] (sort-by (comp str val) table)]
         (emits "export const " value " = /*@__PURE__*/ ")
         (if (keyword? x) (emits-keyword x) (emits-symbol x))
         (emitln ";")))))
