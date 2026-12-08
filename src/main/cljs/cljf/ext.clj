(ns cljf.ext)

(defn- super-calls
  "Form with its (super ...) calls as super*, sets found when it has any."
  [form found]
  (let [walk #(super-calls % found)]
    (cond
      (and (seq? form) (= 'super (first form)))
      (do (reset! found true)
          (with-meta (list* 'super* (map walk (rest form))) (meta form)))

      (seq? form) (with-meta (apply list (map walk form)) (meta form))
      (vector? form) (with-meta (mapv walk form) (meta form))
      (map? form) (with-meta (into {} (map (fn [[k v]] [(walk k) (walk v)])) form) (meta form))
      (set? form) (with-meta (into #{} (map walk) form) (meta form))
      :else form)))

(defmacro defclass
  "(defclass Name
     (extends Base)
     (constructor [this & params]
       (super & args)
       ...)
     Object
     (method [this & args] ...)
     Protocol
     (protocol-fn [this & args] ...))

  Defines Name as a JavaScript class, for APIs needing one: one they construct
  with new, or a subclass. Like shadow-cljs' shadow.cljs.modern/defclass.

  (extends Base) and (constructor ...) are optional. this is bound once
  (super & args) called the base class' constructor, which a constructor
  without a (super ...) call does first with its params. Without a
  constructor, the class has JavaScript's default one. The methods and
  protocol implementations are extend-type's, on the class' prototype."
  [name & body]
  (loop [[x & more :as forms] body base nil ctor nil]
    (cond
      (and (seq? x) (= 'extends (first x)) (nil? base))
      (recur more (second x) ctor)

      (and (seq? x) (= 'constructor (first x)) (nil? ctor))
      (recur more base x)

      (and (some? x) (not (symbol? x)))
      (throw (ex-info (str "defclass " name ": expected (extends Base), (constructor [this & params] ...)"
                           " or a protocol, got " (pr-str x))
                      {:form x}))

      :else
      (let [[_ [_ & params :as ctor-params] & ctor-body] ctor
            found     (atom false)
            ctor-body (super-calls ctor-body found)
            _         (when-not (or @found (nil? base) (every? symbol? params))
                        (throw (ex-info (str "defclass " name ": a constructor with destructured params"
                                             " calls (super ...) itself")
                                        {:form ctor})))
            ctor-body (if (or @found (nil? base))
                        ctor-body
                        (cons (list* 'super* params) ctor-body))]
        `(do
           (def ~name
             (~'class* ~name ~base ~@(if ctor (cons ctor-params ctor-body) [nil])))
           ~@(when (seq forms)
               [`(cljs.core/extend-type ~name ~@forms)]))))))

(defmacro !
  "(! expr)

  expr's value, asserted not to be nil, as TypeScript's non-null assertion
  (expr!): with asserts (*assert*), a nil value throws, without them it's
  expr's value. With :ts-check, its type is expr's without null and
  undefined, so that what may be nil is used where nil isn't taken:

    ($geom/pad (! (b.o.m/rect object)) padding)

  Clojure loading a .cljc file asserts too."
  [expr]
  (let [v   (gensym "v")
        msg (str "Assert failed: Expected a value: " (pr-str expr))]
    (if-not (:ns &env)
      `(let [~v ~expr]
         ~(when *assert* `(when (nil? ~v) (throw (AssertionError. ~msg))))
         ~v)
      ;; NonNullable of the local's own type, as TypeScript infers it, for
      ;; when asserts are elided
      (let [value (if (:ts-check (:options @@(requiring-resolve 'cljs.env/*compiler*)))
                    (list 'js* "/** @type {NonNullable<typeof ~{}>} */ (~{})" v v)
                    v)]
        `(let [~v ~expr]
           ~(if *assert*
              ;; an expression, not assert's statement, which the let would
              ;; wrap in a function
              `(if (nil? ~v) (throw (js/Error. ~msg)) ~value)
              value))))))

(defn- check-type-name
  "Throws unless name can name a :ts-check type: a symbol of a TypeScript
  identifier, not a predefined type's or a reserved word."
  [macro name]
  (when-not (and (simple-symbol? name) (re-matches #"[A-Za-z_$][\w$]*" (str name))
                 ;; TypeScript's own types and reserved words, which a typedef
                 ;; or a .d.ts type can't be named, and a tag's operators, keyword, uuid and collections
                 (not ('#{any unknown never void undefined null object string number boolean bigint symbol keyword uuid inst regex array vector seq set
                          or and fn ts opt js if-nil tuple map ret
                          break case catch class const continue debugger default delete do else enum
                          export extends false finally for function if implements import in instanceof
                          interface let new package private protected public return static super switch
                          this throw true try typeof var while with yield}
                       name)))
    (throw (ex-info (str macro ": a name is a symbol of a TypeScript identifier, not a predefined"
                         " type's or a reserved word, got " (pr-str name))
                    {:name name}))))

(defn- add-alias!
  "Defines a defalias of tag in the namespace compiled: a generic one of
  JSDoc @template params template (\"[K=never]\"), when given."
  [env form name tag & [template]]
  (let [compiler @(requiring-resolve 'cljs.env/*compiler*)
        tag      (@(requiring-resolve 'cljs.analyzer/ts-ret-tags) env tag)]
    ;; for the tags after it, and the module's footer, which emits the
    ;; typedefs (cljs.compiler/emit-esm-footer)
    (swap! compiler update-in [:cljs.analyzer/namespaces @(requiring-resolve 'cljs.analyzer/*cljs-ns*)]
      #(-> %
           (assoc-in [:cljf.esm/ts-aliases name] tag)
           ;; a function's alias makes calls below it direct (cljs.compiler/ts-fn-tag?)
           (assoc-in [:cljf.esm/ts-alias-lines name] (:line (meta form)))))
    (when-let [aliases (:ts-aliases @(requiring-resolve 'cljs.compiler/*esm*))]
      (swap! aliases assoc name
        {:tag      tag
         :template template
         ;; a tag's vector: a map, a name or a keyword is one alone
         :type (when (:ts-check (:options @compiler))
                 (@(requiring-resolve 'cljs.compiler/ts-type) env (if (vector? tag) tag [tag])))}))))

(defmacro defalias
  "(defalias Name tag)

  Names a :ts-check type tag, ^[...]: ^[Name] in the namespace, ^[alias/Name]
  where it's required, is the tag's type. Any tag can be named: a union of
  keywords, a ClojureScript map's or a JavaScript object's type, a function's.
  An alias can name others.

    (defalias Mode [or :light :dark])
    (defalias Theme {:mode Mode :size [? number]})
    (defn theme [^[Theme] t] ...)

  Emits no code: with :ts-check, a JSDoc @typedef TypeScript exports from the
  namespace's module. Clojure loading a .cljc file does nothing with it."
  [name tag]
  (check-type-name 'defalias name)
  ;; ClojureScript's &env has its :ns, Clojure's is the locals: Clojure
  ;; doesn't load the compiler for it
  (when (:ns &env)
    (add-alias! &env &form name tag))
  nil)

(defn- union-interface
  "The global interface whose properties' types are union name's of namespace
  ns (cljf.esm.ts-check writes them)."
  [ns name]
  (str "CljfUnion$" (.replace (str (munge ns)) "." "$") "$" name))

(defmacro defunion
  "(defunion Name)

  Defines an open union of keywords for :ts-check: a type tag name, as a
  defalias', whose keywords are those that extend-union adds to it, in this
  namespace or any other the build compiles (any keyword when it compiles
  none that does). A namespace defines a union that the namespaces
  requiring it extend, each with its own keywords, as their defmethods
  extend a multimethod.

    (defunion ObjectType)
    (defn object-type ^[or nil ObjectType] [object] ...)

  Emits no code: with :ts-check, a JSDoc @typedef TypeScript exports from the
  namespace's module, of the global interface the check declares the union's
  keywords on. Clojure loading a .cljc file does nothing with it."
  [name]
  (check-type-name 'defunion name)
  (when (:ns &env)
    (let [ns (-> &env :ns :name)
          i  (union-interface ns name)]
      (swap! @(requiring-resolve 'cljs.env/*compiler*)
        update-in [:cljs.analyzer/namespaces ns :cljf.esm/ts-unions] (fnil conj #{}) name)
      (add-alias! &env &form name ['ts (str "CljfUnion<" i ">")])))
  nil)

(defn- map-interface
  "The global interface whose properties' types are the extensions of defmap
  name of namespace ns (cljf.esm.ts-check writes them)."
  [ns name]
  (str "CljfMapExt$" (.replace (str (munge ns)) "." "$") "$" name))

(defn- defmap* [env form name base]
  (check-type-name 'defmap name)
  (when-not (map? base)
    (throw (ex-info (str "defmap " name ": a base is a map type, got " (pr-str base)) {:form form})))
  (when (:ns env)
    (let [ns (-> env :ns :name)]
      (swap! @(requiring-resolve 'cljs.env/*compiler*)
        assoc-in [:cljs.analyzer/namespaces ns :cljf.esm/ts-maps name] {})
      (add-alias! env form name ['and base ['ts (str "CljfMerged<" (map-interface ns name) ">")]])))
  nil)

(defmacro defmap
  "(defmap Name)
  (defmap Name base)

  Defines an open map type for :ts-check: a type tag name, as a defalias',
  whose keys are those of base, a map type (any other keys when it's left
  out, {& any}), and those that extend-map adds to it, in this namespace or
  any other the build compiles, as TypeScript's interfaces are merged: one
  namespace defines a state map's type, the namespaces requiring it add the
  keys they keep in it, each with their types.

    (defmap AppDb)
    (extend-map uf/AppDb {::items [map uuid Item]})

  Whether other keys may be looked up is base's: {& any}'s may, {}'s may
  not.

  Emits no code: with :ts-check, a JSDoc @typedef TypeScript exports from the
  namespace's module, of the global interface the check declares the
  extensions on. Clojure loading a .cljc file does nothing with it."
  ([name] (defmap* &env &form name '{& any}))
  ([name base] (defmap* &env &form name base)))

(defn- alias-of
  "[ns name] of the defalias sym names in namespace ns of the compiler's
  namespaces, else nil."
  [namespaces ns sym]
  (when (symbol? sym)
    (let [ans (if-let [a (namespace sym)]
                ((requiring-resolve 'cljs.analyzer/resolve-ns-alias) {:ns (get namespaces ns)} a nil)
                ns)
          n   (symbol (name sym))]
      (when (contains? (get-in namespaces [ans :cljf.esm/ts-aliases]) n)
        [ans n]))))

(defn- defunion-by* [env form name path fallback]
  (check-type-name 'defunion-by name)
  (when-not (and (vector? path) (seq path) (every? keyword? path))
    (throw (ex-info (str "defunion-by " name ": a path is a vector of keywords, got " (pr-str path)) {:form form})))
  (when (:ns env)
    (let [ns       (-> env :ns :name)
          compiler @(requiring-resolve 'cljs.env/*compiler*)
          i        (union-interface ns name)]
      (when (and (some? fallback) (not (alias-of (:cljs.analyzer/namespaces @compiler) ns fallback)))
        (throw (ex-info (str "defunion-by " name ": " (pr-str fallback) " isn't a defalias' name") {:form form})))
      (swap! compiler assoc-in [:cljs.analyzer/namespaces ns :cljf.esm/ts-by-unions name] {:by path})
      (add-alias! env form name
        ['CljfByUnion ['ts i] (if (some? fallback) fallback ['ts "never"])
         ['ts (str "[" (apply str (interpose "," (map #(pr-str (subs (str %) 1)) path))) "]")]
         ['ts "K"]]
        "[K=never]")))
  nil)

(defmacro defunion-by
  "(defunion-by Name path)
  (defunion-by Name path Fallback)

  Defines an open union of map types for :ts-check, told apart by the
  keyword at key path path, of their own: a type tag name, as a defalias',
  whose variants are the defaliases that extend-union adds to it, in this
  namespace or any other the build compiles, as defunion's keywords. Each
  variant's tag has one keyword at path. Fallback, a defalias of a map type,
  is the union's map type of the keywords at path that no variant has (of
  its own type there, without the variants'), so that the variants can be
  added a few at a time.

    (defunion-by Object [:data :object-type] ObjectBase)
    (defalias Shape [and ObjectBase {:data {:object-type :shape ...}}])
    (extend-union Object Shape)

  [Name k], of a keyword or a union of them k (a [for ...] tag's type param
  too), is the variants of k's keywords: [Object :shape] is Shape, and of a
  keyword no variant has, Fallback with it at path.

  Emits no code: with :ts-check, a JSDoc @typedef TypeScript exports from the
  namespace's module. Clojure loading a .cljc file does nothing with it."
  ([name path] (defunion-by* &env &form name path nil))
  ([name path fallback] (defunion-by* &env &form name path fallback)))

(defn- tag-keyword
  "The keyword at key path path of tag, a type tag of namespace ns: through
  its maps, its ands' and the defaliases it names, nil when it isn't one."
  [namespaces ns tag path]
  (letfn [(walk [ns x path seen]
            (cond
              (keyword? x) (when (empty? path) x)
              (map? x) (when (seq path)
                         (let [v (get x (first path))]
                           (when (some? v) (walk ns v (rest path) seen))))
              (and (vector? x) (= 1 (count x))) (walk ns (first x) path seen)
              ;; a defunion-by's: its fallback's
              (and (vector? x) (= 'CljfByUnion (first x))) (walk ns (nth x 2 nil) path seen)
              (and (vector? x) (= 'and (first x)))
              (let [ks (into #{} (keep #(walk ns % path seen)) (rest x))]
                (when (= 1 (count ks)) (first ks)))
              :else (when-let [[ans n :as a] (alias-of namespaces ns x)]
                      (when-not (seen a)
                        (walk ans (get-in namespaces [ans :cljf.esm/ts-aliases n]) path (conj seen a))))))]
    (walk ns tag path #{})))

(defmacro extend-union
  "(extend-union Union & members)

  Adds keywords to a defunion's union: Union is its name, Name in its
  namespace and alias/Name where it's required, and each member a keyword,
  a var defined as one (that :ts-check types as its keyword) or another
  union, whose keywords are this one's too.

    (def ot-link :link)
    (extend-union b.o.m/ObjectType ot-link)

  Adds variants to a defunion-by's union: each member is a defalias whose
  tag has one keyword at the union's path, or another defunion-by, whose
  fallback's keyword there is that of all its variants.

    (extend-union b.o.m/Object Shape)
    (extend-union items.m/Item b.o.m/Object)

  Emits no code. Without :ts-check, and in Clojure loading a .cljc file, it
  does nothing."
  [union & members]
  (when (and (:ns &env) (:ts-check (:options @@(requiring-resolve 'cljs.env/*compiler*))))
    (let [compiler    @(requiring-resolve 'cljs.env/*compiler*)
          namespaces  (:cljs.analyzer/namespaces @compiler)
          ns          (-> &env :ns :name)
          ;; [ns name] of a defunion's (or a defunion-by's) name, else nil
          union-of    (fn [k sym]
                        (when (symbol? sym)
                          (let [uns (if-let [a (namespace sym)]
                                      ((requiring-resolve 'cljs.analyzer/resolve-ns-alias) &env a nil)
                                      ns)
                                n   (symbol (name sym))]
                            (when (contains? (get-in namespaces [uns k]) n)
                              [uns n]))))
          bad         #(throw (ex-info (str "extend-union " union ": " %) {:form &form}))
          target      (or (union-of :cljf.esm/ts-unions union) (union-of :cljf.esm/ts-by-unions union)
                          (bad (str (pr-str union) " is neither a defunion's nor a defunion-by's name")))
          by          (get-in namespaces [(first target) :cljf.esm/ts-by-unions (second target) :by])
          ;; a keyword's fqn, a union's [ns name], or a variant's {:key fqn
          ;; :alias [ns name]}
          member      (fn [m]
                        (cond
                          by
                          (let [a (or (alias-of namespaces ns m)
                                      (bad (str "a member is a defalias' name, got " (pr-str m))))
                                k (or (tag-keyword namespaces ns m by)
                                      (bad (str (pr-str m) " has no keyword at " (pr-str by) " of its own")))]
                            {:key (subs (str k) 1) :alias a})

                          (keyword? m) (subs (str m) 1)
                          (symbol? m)
                          (or (union-of :cljf.esm/ts-unions m)
                              (let [k (:cljf.esm/ts-keyword ((requiring-resolve 'cljs.analyzer/resolve-var) &env m))]
                                (when (keyword? k) (subs (str k) 1)))
                              (bad (str (pr-str m) " is neither a var defined as a keyword nor a defunion's name")))
                          :else (bad (str "a member is a keyword, a var or a union, got " (pr-str m)))))]
      (swap! compiler update-in [:cljs.analyzer/namespaces ns :cljf.esm/ts-union-members target]
        (fnil into #{}) (map member members))))
  nil)

(defmacro extend-map
  "(extend-map Map tag)

  Adds keys to a defmap's map type: Map is its name, Name in its namespace
  and alias/Name where it's required, and tag a map type of the keys this
  namespace adds, with their values' types, as TypeScript merges an
  interface's declarations. A namespace extending a map more than once adds
  each's keys.

    (extend-map uf/AppDb {::items [map uuid Item] ::loading? [? boolean]})

  Emits no code. Without :ts-check, and in Clojure loading a .cljc file, it
  does nothing."
  [target tag]
  (when (and (:ns &env) (:ts-check (:options @@(requiring-resolve 'cljs.env/*compiler*))))
    (let [compiler   @(requiring-resolve 'cljs.env/*compiler*)
          namespaces (:cljs.analyzer/namespaces @compiler)
          ns         (-> &env :ns :name)
          bad        #(throw (ex-info (str "extend-map " target ": " %) {:form &form}))
          [tns tn :as t] (when (symbol? target)
                           (let [tns (if-let [a (namespace target)]
                                       ((requiring-resolve 'cljs.analyzer/resolve-ns-alias) &env a nil)
                                       ns)
                                 n   (symbol (name target))]
                             (when (contains? (get-in namespaces [tns :cljf.esm/ts-maps]) n)
                               [tns n])))
          _          (when-not t (bad (str (pr-str target) " isn't a defmap's name")))
          _          (when-not (map? tag) (bad (str "the keys are a map type, got " (pr-str tag))))
          ;; whether other keys may be looked up is the defmap's base's
          _          (when (contains? tag '&) (bad (str "the keys are a map type without &, got " (pr-str tag))))
          ;; this namespace's keys of the map, a defalias of its own, open,
          ;; so that the merged type's other keys are base's
          an         (symbol (str "CljfExt$" (.replace (str (munge tns)) "." "$") "$" tn))
          prior      (get-in namespaces [ns :cljf.esm/ts-aliases an])]
      (add-alias! &env &form an (assoc (merge prior tag) '& 'any))
      (swap! compiler update-in [:cljs.analyzer/namespaces ns :cljf.esm/ts-map-members t]
        (fnil conj #{}) [ns an])))
  nil)
