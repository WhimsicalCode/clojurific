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
                 (not ('#{any unknown never void undefined null object string number boolean bigint symbol keyword uuid vector seq set
                          or and fn ts opt js if-nil tuple
                          break case catch class const continue debugger default delete do else enum
                          export extends false finally for function if implements import in instanceof
                          interface let new package private protected public return static super switch
                          this throw true try typeof var while with yield}
                       name)))
    (throw (ex-info (str macro ": a name is a symbol of a TypeScript identifier, not a predefined"
                         " type's or a reserved word, got " (pr-str name))
                    {:name name}))))

(defn- add-alias!
  "Defines a defalias of tag in the namespace compiled."
  [env form name tag]
  (let [compiler @(requiring-resolve 'cljs.env/*compiler*)]
    ;; for the tags after it, and the module's footer, which emits the
    ;; typedefs (cljs.compiler/emit-esm-footer)
    (swap! compiler update-in [:cljs.analyzer/namespaces @(requiring-resolve 'cljs.analyzer/*cljs-ns*)]
      #(-> %
           (assoc-in [:cljf.esm/ts-aliases name] tag)
           ;; a function's alias makes calls below it direct (cljs.compiler/ts-fn-tag?)
           (assoc-in [:cljf.esm/ts-alias-lines name] (:line (meta form)))))
    (when-let [aliases (:ts-aliases @(requiring-resolve 'cljs.compiler/*esm*))]
      (swap! aliases assoc name
        {:tag  tag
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
  namespace or any other the build compiles. A namespace defines a union
  that the namespaces requiring it extend, each with its own keywords, as
  their defmethods extend a multimethod.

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
      (add-alias! &env &form name ['ts (str i "[keyof " i "]")])))
  nil)

(defmacro extend-union
  "(extend-union Union & members)

  Adds keywords to a defunion's union: Union is its name, Name in its
  namespace and alias/Name where it's required, and each member a keyword,
  a var defined as one (that :ts-check types as its keyword) or another
  union, whose keywords are this one's too.

    (def ot-link :link)
    (extend-union b.o.m/ObjectType ot-link)

  Emits no code. Without :ts-check, and in Clojure loading a .cljc file, it
  does nothing."
  [union & members]
  (when (and (:ns &env) (:ts-check (:options @@(requiring-resolve 'cljs.env/*compiler*))))
    (let [compiler    @(requiring-resolve 'cljs.env/*compiler*)
          ns          (-> &env :ns :name)
          ;; [ns name] of a defunion's name, else nil
          union-of    (fn [sym]
                        (when (symbol? sym)
                          (let [uns (if-let [a (namespace sym)]
                                      ((requiring-resolve 'cljs.analyzer/resolve-ns-alias) &env a nil)
                                      ns)
                                n   (symbol (name sym))]
                            (when (contains? (get-in @compiler [:cljs.analyzer/namespaces uns :cljf.esm/ts-unions]) n)
                              [uns n]))))
          bad         #(throw (ex-info (str "extend-union " union ": " %) {:form &form}))
          target      (or (union-of union) (bad (str (pr-str union) " isn't a defunion's name")))
          ;; a keyword's fqn, or a union's [ns name]
          member      (fn [m]
                        (cond
                          (keyword? m) (subs (str m) 1)
                          (symbol? m)
                          (or (union-of m)
                              (let [k (:cljf.esm/ts-keyword ((requiring-resolve 'cljs.analyzer/resolve-var) &env m))]
                                (when (keyword? k) (subs (str k) 1)))
                              (bad (str (pr-str m) " is neither a var defined as a keyword nor a defunion's name")))
                          :else (bad (str "a member is a keyword, a var or a union, got " (pr-str m)))))]
      (swap! compiler update-in [:cljs.analyzer/namespaces ns :cljf.esm/ts-union-members target]
        (fnil into #{}) (map member members))))
  nil)
