(ns cljf.jsx
  "#x (or #jsx) literals: hiccup compiled to calls of the JSX runtime, see x.
  Also ClojureScript: the macros of the self-hosted compiler (cljf.selfhost),
  compiled with :self-host as cljf/jsx$macros.js."
  (:require [clojure.string :as string]
            #?(:cljs [cljs.tagged-literals :as tags]))
  #?(:clj (:import [cljs.tagged_literals JSValue])))

;; prop names, as cljf.jsx (cljs) names them at runtime: as written, the
;; JavaScript names (:className, :onClick, :fontSize), never renamed

(defn prop-name
  "The JavaScript name of prop (or style) key k, as get reads it: a string as
  it is, a keyword's namespace/name (:ui/variant \"ui/variant\")."
  [k]
  (cond
    (string? k) k
    (keyword? k) (subs (str k) 1)
    :else
    (throw (ex-info (str "#x props' keys are strings or keywords, not " (pr-str k))
                    {:key k}))))

;; code: [template args], a js* template and the forms of its ~{}

(defn- arg [form] ["~{}" [form]])

(defn- pos
  "Form's source position (reader metadata), for the source map entries of
  the forms generated for it."
  [form]
  (select-keys (meta form) [:line :column :end-line :end-column :file]))

(defn- wrap
  "(f form), at form's position."
  [f form]
  (with-meta (list f form) (pos form)))

(defn- js-obj-code
  "The code of a JavaScript object literal of entries, [:spread code] or
  [name code]."
  [entries]
  (let [parts (map (fn [[k [t args]]]
                     [(if (= :spread k) (str "..." t) (str (pr-str k) ": " t)) args])
                   entries)]
    [(str "{" (string/join ", " (map first parts)) "}")
     (vec (mapcat second parts))]))

(def ^:private js-tags '#{js object array string number boolean})

(defn- js-tagged?
  "Whether form is known to be a JavaScript value (or a string, number or
  boolean): a #js literal, a form or local tagged as one."
  [env form]
  (boolean
    (or (instance? #?(:clj JSValue :cljs tags/JSValue) form)
        (js-tags (:tag (meta form)))
        (and (symbol? form)
             (js-tags (get-in env [:locals form :tag]))))))

(defn- x-form?
  "Whether form is another #x literal (cljf.jsx/x, or x referred)."
  [env form]
  (and (seq? form)
       (let [h (first form)]
         (and (symbol? h)
              (nil? (get-in env [:locals h]))
              (or (= 'cljf.jsx/x h)
                  (and (= 'x h) (= 'cljf.jsx (get-in env [:ns :use-macros 'x]))))))))

(def ^:private ^:dynamic *runtime*
  "The namespace (or alias) of the JSX runtime's jsx, jsxs and Fragment."
  'cljf.jsx)

(defn- rt [sym] (symbol (str *runtime*) (str sym)))

(declare element)

(defn- element-vector?
  "Hiccup in a #x literal: [:tag ...] or [Component ...]."
  [form]
  (and (vector? form) (or (keyword? (first form)) (symbol? (first form)))))

(defn- static-child?
  "Whether child form evaluates to something React renders as it is: a
  string, number, boolean, nil, JavaScript value or element. Then it isn't
  converted at runtime, the branches of if and when, and the bodies of do
  and let, are looked into."
  [env form]
  (or (string? form) (number? form) (boolean? form) (nil? form)
      (js-tagged? env form)
      (x-form? env form)
      (and (seq? form)
           (symbol? (first form))
           (nil? (get-in env [:locals (first form)]))
           (let [[h & more] form]
             (case h
               (if if-not) (every? #(static-child? env %) (rest more))
               (when when-not do) (static-child? env (last more))
               ;; the locals they bind shadow env's, untagged
               (let when-let when-some)
               (let [bindings (first more)
                     names    (when (vector? bindings)
                                (->> (take-nth 2 bindings) (tree-seq coll? seq) (filter simple-symbol?)))]
                 (static-child? (update env :locals #(reduce dissoc % names)) (last more)))
               (str cljs.core/str) true
               false)))))

(declare element-form)

(defn- child-code [env form]
  (cond
    (element-vector? form) (arg (element-form env form))
    (static-child? env form) (arg form)
    :else (arg (wrap 'cljf.jsx/child form))))

(defn- style-obj-code
  "A :style map literal's JavaScript object, keyword values as their names."
  [m]
  (js-obj-code (map (fn [[k v]] [(prop-name k) (arg (if (keyword? v) (name v) v))]) m)))

(defn- core-head
  "The cljs.core name of the head h of a form when it's cljs.core's: h
  qualified with cljs.core, or unqualified unless a local, the namespace's
  :refer-clojure :exclude or a referred or renamed var of another namespace
  hides it; else nil."
  [env h]
  (cond
    (= "cljs.core" (namespace h)) (symbol (name h))
    (or (namespace h)
        (get-in env [:locals h])
        (contains? (get-in env [:ns :excludes]) h)
        (some #(contains? (get-in env [:ns %]) h) [:uses :use-macros :renames :rename-macros]))
    nil
    :else h))

(defn- style-form
  "A :style value's form: a map literal as a JavaScript object, as are those
  the branches of if, when and cond, and the bodies of do and let, evaluate
  to (so that (when c {:top 1}) is checked as one too), their values as they
  are; other values converted at runtime unless known to be JavaScript
  values (or nil or strings), as are maps with keys computed at runtime."
  [env v]
  (cond
    (and (map? v) (every? #(or (keyword? %) (string? %)) (keys v)))
    (let [[t args] (style-obj-code v)]
      (with-meta (list* 'js* t args) (assoc (pos v) :tag 'js)))

    (or (nil? v) (string? v) (js-tagged? env v)) v

    (and (seq? v) (symbol? (first v)) (core-head env (first v)))
    (let [[h & more] v
          ;; v with its last form replaced by that form's style-form in env
          last-in  (fn [env] (with-meta (concat (butlast v) [(style-form env (last v))]) (meta v)))]
      (case (core-head env h)
        (if if-not) (if (<= 2 (count more) 3)
                      (with-meta (list* h (first more) (map #(style-form env %) (rest more))) (meta v))
                      (wrap 'cljf.jsx/style v))
        (when when-not) (if (<= 2 (count more)) (last-in env) (wrap 'cljf.jsx/style v))
        cond (if (even? (count more))
               (with-meta (cons h (mapcat (fn [[test then]] [test (style-form env then)]) (partition 2 more))) (meta v))
               (wrap 'cljf.jsx/style v))
        do (if (seq more) (last-in env) v)
        ;; the locals they bind shadow env's (and cljs.core's names), untagged
        (let when-let when-some)
        (let [bindings (first more)]
          (if (and (vector? bindings) (<= 2 (count more)))
            ;; every name in the binding forms, as the locals destructuring may bind
            ;; ({:keys [ui/when :cond]} binds when and cond): one too many only
            ;; leaves a form to be converted at runtime
            (let [names (->> (take-nth 2 bindings) (tree-seq coll? seq)
                             (filter #(or (symbol? %) (keyword? %)))
                             (map #(symbol (name %))))]
              (last-in (update env :locals #(reduce (fn [m n] (assoc m n {:name n})) % names))))
            (wrap 'cljf.jsx/style v)))
        (wrap 'cljf.jsx/style v)))

    :else (wrap 'cljf.jsx/style v)))

(defn- style-code
  "A :style value's code, see style-form."
  [env v]
  (if (and (map? v) (every? #(or (keyword? %) (string? %)) (keys v)))
    (style-obj-code v)
    (arg (style-form env v))))

(defn- prop-value
  "A prop's value: a DOM element's (dom?) keyword literal as its name, other
  forms as they are (a keyword they evaluate to isn't converted). Components
  get keywords, as ClojureScript compares them."
  [dom? v]
  (if (and dom? (keyword? v)) (name v) v))

(def ^:private class-keys
  "The keys of classes, joined when they're collections: React's className,
  the class of Preact, Hono and the DOM."
  #{:className :class})

(defn- class-code
  "A :className (or :class) value: a string, a vector literal of classes joined (nil and
  false left out) when compiling, others joined at runtime when they're
  collections, see cljf.jsx/class-name."
  [env v]
  (cond
    (string? v) (arg v)
    (keyword? v) (arg (name v))

    (and (vector? v) (every? #(or (string? %) (keyword? %)) v))
    (arg (string/join " " (map #(if (keyword? %) (name %) %) v)))

    (or (nil? v) (js-tags (:tag (meta v)))
        (and (symbol? v) ('#{string} (get-in env [:locals v :tag]))))
    (arg v)

    :else (arg (wrap 'cljf.jsx/class-name v))))

(defn- prop-entries
  "The entries of a props map literal's JavaScript object, without :key, of
  a DOM element (dom?) or a component."
  [env dom? props]
  (mapcat
    (fn [[k v]]
      (cond
        (= :& k) (cond
                   (map? v) (prop-entries env dom? v)
                   (or (nil? v) (js-tagged? env v)) [[:spread (arg v)]]
                   :else [[:spread (arg (wrap (if dom? 'cljf.jsx/props 'cljf.jsx/component-props) v))]])
        (= :key k) nil
        (= :style k) [["style" (style-code env v)]]
        (class-keys k) [[(name k) (class-code env v)]]
        :else [[(prop-name k) (arg (prop-value dom? v))]]))
    ;; spreads first, the map's other props override them
    (sort-by (fn [[k]] (if (= :& k) 0 1)) props)))

(defn- literal-key
  "[found? form] of the :key of a props map literal: its own, else its
  nested {:& {...}} literals' (the last one's)."
  [props]
  (if (contains? props :key)
    [true (:key props)]
    (let [nested (filter map? (keep (fn [[k v]] (when (= :& k) v)) props))]
      (or (last (filter first (map literal-key nested))) [false nil]))))

(defn- runtime-spreads
  "The spreads of a props map literal converted at runtime, nested {:& {...}}
  literals' too, in order."
  [env props]
  (mapcat (fn [[k v]]
            (when (= :& k)
              (cond
                (map? v) (runtime-spreads env v)
                (or (nil? v) (js-tagged? env v)) nil
                :else [v])))
          props))

(defn- parse-tag
  "[type id classes] of an element's tag, :div.a.b#id's [\"div\" \"id\" [\"a\" \"b\"]]."
  [t]
  (cond
    (= :<> t) [(rt 'Fragment) nil nil]

    (keyword? t)
    (let [n     (name t)
          parts (re-seq #"[#.]?[^#.]+" n)
          tag   (if (#{\# \.} (first n)) "div" (first parts))]
      [tag
       (some #(when (string/starts-with? % "#") (subs % 1)) parts)
       (keep #(when (string/starts-with? % ".") (subs % 1)) parts)])

    :else [t nil nil]))

(defn- key-code
  "The code of an element's key, the runtime's key argument, nil without
  one: a literal :key (nil leaves the element without a key, as in
  Reagent), else the :key of the maps spread at runtime, the last one's
  that has one (spread-forms, locals the element binds them to). A str
  call, never nil, goes without the nil check, which TypeScript reports
  unreachable for the string concatenation str compiles to."
  [env props spread-forms]
  (let [[found? k] (literal-key props)]
    (cond
      (and found? (or (string? k) (number? k))) (arg k)
      (and found? (keyword? k)) (arg (name k))
      ;; str is cljs.core's unless a local or the namespace (:refer-clojure :exclude or
      ;; :rename, or its own str) hides it, as for the core macro's expansion
      (and found? (seq? k)
           (case (first k)
             cljs.core/str true
             str (and (nil? (get-in env [:locals 'str]))
                      (not (contains? (get-in env [:ns :excludes]) 'str)))
             false))
      (arg k)
      found? ["(~{} ?? undefined)" [k]]
      (seq spread-forms)
      [(str "(" (string/join " ?? " (repeat (count spread-forms) "~{}")) ")")
       (vec (map #(list 'cljf.jsx/spread-key %) (reverse spread-forms)))])))

(defn- bind-spreads
  "Props with the forms of the maps spread at runtime that aren't locals
  replaced by gensyms, read twice (for the props and the key): [props
  bindings]."
  [env props]
  (let [bindings (volatile! [])
        walk     (fn walk [props]
                   (into (empty props)
                     (map (fn [[k v]]
                            (if (= :& k)
                              (cond
                                (map? v) [k (walk v)]
                                (or (nil? v) (js-tagged? env v) (symbol? v)) [k v]
                                :else (let [g (gensym "spread")]
                                        (vswap! bindings conj g v)
                                        [k (with-meta g (pos v))]))
                              [k v])))
                     props))]
    (let [props (walk props)]
      [props @bindings])))

(defn- ts-check-runtime
  "With :ts-check, the JSX runtime module of the namespace of env, whose
  JSX.IntrinsicElements the check types tags' props with (CljfJsxRuntimes,
  cljf.esm.ts-check): its :jsx-import-source's (a relative one by its
  absolute path), else the build's. :any for a runtime the check can't
  import: a ClojureScript namespace, a classpath-relative one (\"/my/rt\"),
  a build's relative one. nil without :ts-check, and self-hosted."
  [env]
  #?(:clj
     (let [options (some-> (resolve 'cljs.env/*compiler*) deref deref :options)]
       (when (:ts-check options)
         (let [own (get-in env [:ns :requires 'cljf-jsx-runtime])
               m   (str (or own ((resolve 'cljs.analyzer/jsx-runtime) (:jsx-import-source options))))
               file (some-> (resolve 'cljs.analyzer/*cljs-file*) deref)]
           (cond
             (or (symbol? own) (string/starts-with? m "/")) :any
             (not (or (string/starts-with? m "./") (string/starts-with? m "../"))) m
             (and own file) (.getCanonicalPath (java.io.File. (.getParentFile (.getAbsoluteFile (java.io.File. (str file)))) m))
             :else :any))))))

(defn element
  "The code calling the JSX runtime for hiccup form [tag props? & children]:
  [js*-template args bindings], bindings to bind around it."
  [env [t & more :as form]]
  (let [[props children] (if (map? (first more)) [(first more) (rest more)] [nil more])
        [props bindings] (if (and props (not (first (literal-key props))) (seq (runtime-spreads env props)))
                           (bind-spreads env props)
                           [props []])
        [type id classes] (parse-tag t)
        ;; the tag's classes join the props' :class when they have one (Preact,
        ;; Hono), else :className
        class-k  (if (contains? props :class) :class :className)
        props    (cond-> (or props {})
                   id (update :id #(or % id))
                   (seq classes)
                   (update class-k (fn [c]
                                    (let [s (string/join " " classes)]
                                      (cond
                                        (nil? c) s
                                        (string? c) (str s " " c)
                                        (keyword? c) (str s " " (name c))
                                        (vector? c) (into [s] c)
                                        :else [s c])))))
        children (remove nil? children)
        entries  (concat (prop-entries env (string? type) props)
                         (case (count children)
                           0 nil
                           1 [["children" (child-code env (first children))]]
                           [["children" (let [cs (map #(child-code env %) children)]
                                          [(str "[" (string/join ", " (map first cs)) "]")
                                           (vec (mapcat second cs))])]]))
        [pt pargs] (js-obj-code entries)
        [kt kargs] (key-code env props (runtime-spreads env props))]
    [(str (if-let [m (ts-check-runtime env)]
            ;; :ts-check's props check, as of JSX
            (str "(/** @type {"
                 (cond
                   (not (string? type)) "CljfJsxComponent"
                   (= :any m) "CljfJsxTag<any>"
                   :else (str "CljfJsxTag<CljfJsxRuntimes[" (pr-str m) "]>"))
                 "} */ (~{}))")
            "~{}")
          "(~{}, " pt (when kt (str ", " kt)) ")")
     (vec (concat [(rt (if (< 1 (count children)) 'jsxs 'jsx)) type]
                  pargs
                  kargs))
     bindings]))

(defn- element-form
  "The form calling the JSX runtime for hiccup form, at its position."
  [env form]
  (let [[t args bindings] (element env form)
        m    (ts-check-runtime env)
        ;; :ts-check's type of the element, which a function returning it is
        ;; inferred to return (cljs.analyzer/ts-body-tag): its runtime's
        ;; JSX.Element (CljfJsxElements, which cljf.esm.ts-check declares)
        call (with-meta (list* 'js* t args)
               (cond-> (assoc (pos form) :tag 'js)
                 (string? m) (assoc ::ts-element (str "CljfJsxElements[" (pr-str m) "]"))
                 ;; a component's, whose var the compiler casts to its function
                 ;; type, so that its props are checked against its params' tags
                 ;; (cljs.compiler/emit* :js)
                 (and m (not (keyword? (first form)))) (assoc ::ts-component true)))]
    (if (seq bindings)
      (with-meta (list 'let* bindings call) (assoc (pos form) :tag 'js))
      call)))

(defmacro x
  "#x [:div {:className \"a\" :onClick f} \"Hi \" name] (or #jsx) is
  (cljf.jsx/x [...]): the element of hiccup, created by the JSX runtime
  (react/jsx-runtime): jsx(\"div\", {className: \"a\", onClick: f, children:
  [\"Hi \", name]}).

  A props map literal is a JavaScript object built where the element is,
  its keys the JavaScript names as written (see prop-name), :style's map
  literal one too: only values the compiler can't see into are converted at
  runtime. {:& props} spreads props, a map converted (once per map) or a
  JavaScript object. :key is the runtime's key argument. [:<> ...] is a
  fragment, [:div.a#b] has id b and class a.

  Children vectors are elements too, other forms escape back to
  ClojureScript: #x again returns elements from them. Children that aren't
  known to be strings, numbers, JavaScript values or elements are converted
  at runtime, sequences (i.e. of for) to arrays."
  [form]
  (when-not (element-vector? form)
    (throw (ex-info (str "#x needs hiccup, [:tag ...] or [Component ...], not " (pr-str form))
                    {:form form})))
  (when-not (or (= 'cljf.jsx (get-in &env [:ns :name]))
                (some #{'cljf.jsx} (vals (get-in &env [:ns :requires]))))
    (throw (ex-info (str "#x needs cljf.jsx, which a namespace whose source file has #x literals"
                         " requires implicitly: (:require [cljf.jsx]) in the ns of "
                         (get-in &env [:ns :name]))
                    {:form form})))
  ;; a namespace's own :jsx-import-source, see cljs.analyzer/implicit-jsx-require
  (binding [*runtime* (if (get-in &env [:ns :requires 'cljf-jsx-runtime]) 'cljf-jsx-runtime 'cljf.jsx)]
    (element-form &env form)))
