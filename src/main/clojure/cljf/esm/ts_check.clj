(ns cljf.esm.ts-check
  "Experimental :ts-check: type checks the JavaScript interop of a build's
  namespaces with TypeScript. The compiled modules of the project's own
  namespaces are copied into <output-dir>/.ts-check with every ClojureScript
  value typed any (imports of other compiled namespaces and top-level vars),
  so that only interop is checked: js/ globals, npm modules (typed by their
  packages), goog shims (typed by their .d.ts) and what values flow from
  them through locals. tsc checks the copies (checkJs, not strict) and its
  diagnostics are reported as :ts-check warnings at the ClojureScript
  position the output's source map gives.

  :ts-check {:tsconfig \"tsconfig.ts-check.json\"} extends the generated
  tsconfig with the project's: its compilerOptions (paths of packages the
  bundler aliases, types) apply, and the files its include and files name
  (declarations of globals pages load with script tags) are checked with the
  copies.

  :ts-check {:strict-null true} checks them with strictNullChecks, or only
  the namespaces of a set (#{app.core app.*.views}, whose * matches any
  characters, and \"../lib/src\", a source directory's): its namespaces are
  checked by a second tsc program, run alongside.

  :ts-check {:no-js-hints true} reports the checked namespaces' ^js and
  ^js/Type hints, which the check types any, as warnings too.

  :warnings {:ts-check :error} (or :warnings-as-errors) reports every
  diagnostic, then fails the build with their count, and fails a check that
  can't run (no tsc, a tsc failing without diagnostics)."
  (:require [cljs.analyzer :as ana]
            [cljs.env :as env]
            [cljs.source-map :as sm]
            [cljs.util :as util]
            [cljs.vendor.clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as string])
  (:import [java.io File]))

(def ^:private dir ".ts-check")

(def ^:private any-var
  "The prefix typing a top-level var any."
  "/** @type {any} */ ")

(defn- canonical ^String [f]
  (.getCanonicalPath (io/file f)))

(def ^:private keyword-var
  "A top-level var's declaration of a keyword's var, which the compiler
  casts to its keyword's type, or of a keyword set's, cast to a set of
  theirs (cljs.compiler/emit* :def): its local name and type."
  ;; possessive, without alternation inside the repetitions, which Java's
  ;; regexes match recursively: a large set's line would overflow the stack
  #"^var ([\w$]+) = /\*\* @type \{(CljfKeyword<\"[^\"\\]*+(?:\\.[^\"\\]*+)*+\">|CljfSet<CljfKeyword<\"[^\"\\]*+(?:\\.[^\"\\]*+)*+\">(?: \| CljfKeyword<\"[^\"\\]*+(?:\\.[^\"\\]*+)*+\">)*+>)\} \*/ ")

(def ^:private js-var
  "A top-level var's declaration of a JavaScript value's var (an npm
  module's, a global's), which the compiler marks (cljs.compiler/emit*
  :def): its local name and the value's expression."
  #"^var ([\w$]+) = /\* cljf-ts-js \*/ ([\w$.]+);$")

(defn- holding
  "Of a compiled module's lines, the vars of declaration regex re (its
  groups the local name and what's typed) whose type holds: their local
  names' types. Not of one declared again (a def redefining it, a
  declare's hoisted var) or set! in the module (the compiler lists them,
  cljs.compiler/emit-esm-footer)."
  [re lines]
  (let [types (into {} (keep #(when-let [[_ local t] (re-find re %)] [local t])) lines)]
    (if (empty? types)
      {}
      (let [ident  #"[\w$]+"
            decls  (frequencies
                     (for [line lines
                           :when (string/starts-with? line "var ")
                           local (if (string/includes? line "=")
                                   [(re-find ident (subs line 4))]
                                   (re-seq ident (subs line 4)))]
                       local))
            set    (into #{}
                     (for [line lines
                           :when (string/starts-with? line "// cljf-ts-assigned: ")
                           local (string/split (subs line (count "// cljf-ts-assigned: ")) #" ")]
                       local))]
        (into {} (remove (fn [[local]] (or (not= 1 (decls local)) (set local)))) types)))))

(defn- keyword-vars
  "Of a compiled module's lines, the keywords' vars (keyword-var) whose type
  holds: their local names' types."
  [lines]
  (holding keyword-var lines))

(defn- npm-type
  "The type of :npm-interop :shadow's import of spec, as the Vite plugin
  resolves it: an ES module's namespace, its default export if that's all
  it exports, a CommonJS module's module.exports (export =)."
  [spec]
  (let [m (str "typeof import(" (json/write-str spec :escape-slash false) ")")]
    (str "([Exclude<keyof " m ", \"default\">] extends [never] ? (" m " extends {default: infer D} ? D : " m ") : " m ")")))

(defn- js-vars
  "Of a compiled module's lines, the JavaScript values' vars (js-var) whose
  type holds: their local names' types, of an npm or JavaScript import's
  property or a global's. resolve resolves an import's spec: a package's as
  is, a relative one's to its file. compiled? tells a compiled module's file
  (another namespace, a goog shim), whose import isn't typed by its
  JavaScript."
  [lines resolve compiled?]
  (let [module  #(str "(typeof import(" (json/write-str % :escape-slash false) "))")
        imports (reduce
                  (fn [imports line]
                    (or
                      ;; :npm-interop :shadow's
                      (when-let [[_ alias spec] (re-matches #"import ([\w$]+) from \"cljs-npm-as:([^\"]+)\";" line)]
                        (some->> (resolve spec) npm-type (assoc imports alias)))
                      ;; a namespace's, a default export's (as TypeScript's
                      ;; synthetic default import types a CommonJS module's)
                      (when-let [[_ star alias spec] (re-matches #"import (\* as )?([\w$]+) from \"(?!cljs-npm-as:)([^\"]+)\";" line)]
                        (some->> (resolve spec) (#(when-not (compiled? %) %)) module
                          (#(if star % (str "(" % " extends {default: infer D} ? D : " % ")")))
                          (assoc imports alias)))
                      ;; a sublib's (["pkg$a.b" :as x]), selected from its
                      ;; module's namespace
                      (when-let [[_ alias m sel] (re-matches #"const ([\w$]+) = ([\w$]+\$module)((?:\['[^']*'\])+);" line)]
                        (some->> (imports m) (#(str "(" % sel ")")) (assoc imports alias)))
                      imports))
                  {} lines)
        ;; the module's other imports' names (a single-segment namespace's
        ;; js/ name compiles to its import), which aren't globals
        imported (into #{} (keep #(second (re-find #"^(?:import (?:\* as )?|const )([\w$]+)" %))) lines)]
    (into {}
      (keep (fn [[local expr]]
              (let [[root & path] (string/split expr #"\.")
                    props (apply str (map #(str "[" (json/write-str % :escape-slash false) "]") path))]
                (cond
                  (imports root) [local (str "(" (imports root) props ")")]
                  ;; a global's (js/ names compile to themselves), not a
                  ;; literal (a goog-define's value)
                  (and (re-matches #"[A-Za-z_]\w*" root) (not (#{"true" "false" "null" "undefined"} root))
                       (not (imported root)))
                  [local (str "(typeof " expr ")")]))))
      (holding js-var lines))))

(defn- module-type
  "The type of the namespace object of compiled module js: its keywords'
  vars' (keyword-vars) exports of their types, and when it's a source
  directory's (source?) its JavaScript values' vars' (js-vars), others any;
  any when it has none. compiled holds the compiled modules' files (the
  build's namespaces', the goog shims'), whose imports aren't typed by their
  JavaScript, unlike JavaScript files copied into the output directory."
  [^File js source? compiled]
  (let [lines (when (.exists js) (string/split-lines (slurp js)))
        parent (.getParentFile js)
        types (merge (keyword-vars lines)
                     (when source?
                       (js-vars lines
                         #(if (string/starts-with? % ".") (canonical (io/file parent %)) %)
                         compiled)))
        props (when (seq types)
                (for [line lines
                      :when (string/starts-with? line "export {")
                      [_ local export] (re-seq #"([\w$]+) as ([\w$]+)" line)
                      :let [t (types local)]
                      :when t]
                  (str export ": " t ", ")))]
    (if (seq props)
      (str "{" (apply str props) "[k: string]: any}")
      "any")))

(defn- check-source
  "The copy of output module js (its lines, one for one) tsc checks: imports
  of other compiled modules (inside the output directory, but not the goog
  shims) are any but their keywords' vars (module-type of the module), as
  are top-level vars but keywords'; relative imports of files outside the
  output directory are absolute; cljs-npm-as: imports (:npm-interop :shadow)
  import the package's namespace."
  [^File js output shims ^File core-dts ^File constants-dts module-type]
  (let [parent (.getParentFile js)
        ;; cljs.core typed by ts_check_core.d.ts, its constants module by
        ;; the declarations constants-dts writes
        core   {(canonical (io/file output "cljs/core.js"))           [core-dts "Core"]
                (canonical (io/file output "cljs/core/constants.js")) [constants-dts nil]}
        lines  (string/split (slurp js) #"\n" -1)
        typed  (keyword-vars lines)
        ;; JavaScript values' vars, typed by their values where they're
        ;; declared, as TypeScript infers them
        js-typed (holding js-var lines)]
    (->> lines
         ;; :npm-interop :shadow's imports, which the Vite plugin resolves:
         ;; an ES module's namespace, its default export if that's all it
         ;; exports, a CommonJS module's module.exports, as TypeScript's
         ;; import types type them (export = for CommonJS)
         (map (fn [line]
                (if-let [[_ alias spec] (re-matches #"import ([\w$]+) from \"cljs-npm-as:([^\"]+)\";" line)]
                  (let [spec (if (string/starts-with? spec ".") (canonical (io/file parent spec)) spec)]
                    (str "const " alias " = /** @type {" (npm-type spec) "} */ (/** @type {any} */ (null));"))
                  line)))
         (map (fn [line]
                (if-let [[_ star alias spec] (re-matches #"import (\* as )?([\w$]+) from \"(\.[^\"]*)\";" line)]
                  (let [target (canonical (io/file parent spec))]
                    (cond
                      (and star (core target))
                      (let [[^File dts t] (core target)]
                        [(str "var " alias " = /** @type {" (if t "" "typeof ") "import("
                              (json/write-str (canonical dts) :escape-slash false) ")" (some->> t (str "."))
                              "} */ (/** @type {any} */ (null));")])

                      ;; another compiled namespace
                      (and star (string/starts-with? target (str output File/separator)) (not (shims target)))
                      [(str "var " alias " = /** @type {" (module-type target) "} */ (/** @type {any} */ (null));")]
                      ;; a JavaScript file of the sources, from the copy's directory
                      (not (string/starts-with? target (str output File/separator)))
                      (str "import " star alias " from " (json/write-str target :escape-slash false) ";")
                      :else line))
                  (cond-> line
                    (and (string/starts-with? line "var ")
                         (not (some-> (re-find keyword-var line) second typed))
                         (not (some-> (re-find js-var line) second js-typed)))
                    (->> (str any-var))))))
         ;; the vars of compiled namespaces' imports (vectors above), all on
         ;; the first one's line: the imports of namespaces the code names
         ;; without requiring them follow it, which ES modules' hoisted
         ;; imports allow, but a var used before it's assigned fails with
         ;; strictNullChecks
         (#(let [vars (filter vector? %)
                 at   (first (keep-indexed (fn [i line] (when (vector? line) i)) %))]
             (map-indexed (fn [i line]
                            (cond (= i at)       (string/join " " (map peek vars))
                                  (vector? line) ""
                                  :else          line))
                          %)))
         ;; calls of JavaScript values' vars, which run with .call(null, ...),
         ;; called directly, so their arguments are checked
         (map #(string/replace % #"\.call\(/\* cljf-ts-call \*/ null(,|\))"
                 (fn [[_ end]] (if (= ")" end) "()" "("))))
         ;; only the copies are checked, not the JavaScript they import:
         ;; in place of the "Compiled by" comment, keeping lines
         (#(cons "// @ts-check" (rest %)))
         (string/join "\n"))))

(defn- constants-dts
  "Declarations of the constants module of :optimize-constants (output
  cljs/core/constants.js), when there is one, written to dts: each keyword
  constant's type is its keyword's literal one, Keyword<\"fqn\">, as a
  keyword constructed where it's used is."
  [^File output ^File dts]
  (let [constants (io/file output "cljs/core/constants.js")]
    (spit dts
      (str "import type { Keyword, CljsSymbol } from \"./cljs-core.d.ts\";\n"
           (when (.exists constants)
             (with-open [r (io/reader constants)]
               (->> (line-seq r)
                    (keep (fn [line]
                            (if-let [[_ n fqn] (re-find #"^export const (cst\$kw\$[\w$]+) = .*?new cljs\$core\.Keyword\((?:null|\"(?:[^\"\\]|\\.)*\"),\"(?:[^\"\\]|\\.)*\",(\"(?:[^\"\\]|\\.)*\")" line)]
                              (str "export declare const " n ": Keyword<" fqn ">;\n")
                              (when-let [[_ n] (re-find #"^export const (cst\$[\w$]+) = " line)]
                                (str "export declare const " n ": "
                                     (if (string/starts-with? n "cst$sym$") "CljsSymbol" "any") ";\n")))))
                    (apply str))))))))

(defn- unions-dts
  "Declarations of the cljf.ext/defunions, defunion-bys and defmaps of the build's
  namespaces (of the compiler's namespaces those it holds, not those that
  left the build): each union's global interface (cljf.ext/union-interface),
  whose properties are its keywords, keyed by their fqns, so that the union's
  type, I[keyof I] (CljfUnion, any keyword of none), is the merged
  interface's. A union's keywords are those extend-union adds in any of them, its member unions' included (cycles too,
  which TypeScript's types of each other's interfaces would make any). A
  defunion-by's properties are its variants, the defaliases extend-union
  adds, keyed by the fqns of their keywords at its path (CljfByUnion), of
  the namespaces checked, whose copies have their typedefs (another's are
  its .d.ts's any, which would make the union any: its keyword is the
  fallback's), and a digest of the defaliases they and the union are made
  of, so that changing one, which its namespace's dependents don't see,
  checks every namespace. A defmap's properties are its extensions, the
  defaliases extend-map defines, keyed by their namespace (CljfMerged),
  of the namespaces checked, and a digest of the defaliases they're made of."
  [namespaces checked]
  (let [iface   #(str "CljfUnion$" (string/replace (str (munge %1)) "." "$") "$" %2)
        map-iface #(str "CljfMapExt$" (string/replace (str (munge %1)) "." "$") "$" %2)
        unions  (into #{} (for [[ns {:cljf.esm/keys [ts-unions]}] namespaces, n ts-unions] [ns n]))
        direct  (reduce (fn [m [target ms]] (update m target into ms))
                  (zipmap unions (repeat #{}))
                  (for [[_ {:cljf.esm/keys [ts-union-members]}] namespaces
                        [target ms] ts-union-members
                        ;; of a union still defined
                        :when (unions target)]
                    [target (filter #(or (string? %) (unions %)) ms)]))
        keywords (fn [u]
                   (loop [todo [u] seen #{} kws #{}]
                     (if-let [[x & more] (seq todo)]
                       (if (seen x)
                         (recur more seen kws)
                         (let [ms (direct x)]
                           (recur (into (vec more) (remove string?) ms) (conj seen x) (into kws (filter string?) ms))))
                       kws)))
        by-unions (into #{} (for [[ns {:cljf.esm/keys [ts-by-unions]}] namespaces, n (keys ts-by-unions)] [ns n]))
        maps      (into #{} (for [[ns {:cljf.esm/keys [ts-maps]}] namespaces, n (keys ts-maps)] [ns n]))
        ;; a defmap's extensions, [ns alias] of each namespace's, of a
        ;; namespace checked (another's is its .d.ts's any, which would make
        ;; the map any)
        extensions (fn [m]
                     (for [[_ {:cljf.esm/keys [ts-map-members]}] namespaces
                           [ans an] (get ts-map-members m)
                           :when (and (contains? checked ans)
                                      (contains? (get-in namespaces [ans :cljf.esm/ts-aliases]) an))]
                       [ans an]))
        ;; of a defalias still defined, in a namespace checked
        variants (fn [u]
                   (for [[_ {:cljf.esm/keys [ts-union-members]}] namespaces
                         m (get ts-union-members u)
                         :when (and (map? m)
                                    (let [[ans an] (:alias m)]
                                      (and (contains? checked ans)
                                           (contains? (get-in namespaces [ans :cljf.esm/ts-aliases]) an))))]
                     m))
        ;; the defaliases of namespaces nses and of those their tags name
        aliases  (fn [nses]
                   (loop [todo (vec nses) seen (sorted-map)]
                     (if-let [[ns & more] (seq todo)]
                       (if (contains? seen ns)
                         (recur more seen)
                         (let [as   (get-in namespaces [ns :cljf.esm/ts-aliases])
                               reqs (get-in namespaces [ns :requires])]
                           (recur (into (vec more)
                                    (for [x (tree-seq coll? seq (vals as))
                                          :when (and (symbol? x) (namespace x))
                                          :let [r (get reqs (symbol (namespace x)))]
                                          :when (contains? namespaces r)]
                                      r))
                                  (assoc seen ns as))))
                       seen)))]
    (str "declare global {\n"
         (apply str
           (for [[ns n :as u] (sort-by str unions)]
             (str "  interface " (iface ns n) " {\n"
                  (apply str
                    (for [k (sort (keywords u))]
                      (str "    " (pr-str k) ": CljfKeyword<" (pr-str k) ">;\n")))
                  "  }\n")))
         ;; a defunion-by's variants, by their keyword's fqn (of a keyword
         ;; more than one has, either)
         (apply str
           (for [[ns n :as u] (sort-by str by-unions)]
             (str "  interface " (iface ns n) " {\n"
                  "    // " (hash (aliases (cons ns (map (comp first :alias) (variants u))))) "\n"
                  (apply str
                    (for [[k as] (sort (group-by :key (variants u)))]
                      (str "    " (pr-str k) ": "
                           (string/join " | "
                             (for [[ans an] (sort (distinct (map :alias as)))]
                               (str "import(" (pr-str (str "./" (util/ns->relpath ans :js))) ")." an)))
                           ";\n")))
                  "  }\n")))
         ;; a defmap's extensions, by their namespace, and a digest of the
         ;; defaliases they're made of, as a defunion-by's variants'
         (apply str
           (for [[ns n :as m] (sort-by str maps)
                 :let [es (sort (distinct (extensions m)))]]
             (str "  interface " (map-iface ns n) " {\n"
                  "    // " (hash (aliases (cons ns (map first es)))) "\n"
                  (apply str
                    (for [[ans an] es]
                      (str "    " (pr-str (str ans)) ": "
                           "import(" (pr-str (str "./" (util/ns->relpath ans :js))) ")." an ";\n")))
                  "  }\n")))
         "}\nexport {};\n")))

(defn forget-unions!
  "Deletes the cljf.ext/defunions' declarations of :ts-check's last check of
  output directory output-dir, after a check that failed or threw: the next
  compares the unions with none, checking every namespace against them, as
  the failed one would have."
  [output-dir]
  (io/delete-file (io/file output-dir dir "cljs-unions.d.ts") true))

(defn- find-tsc
  "The tsc of the :ts-check option's :tsc, else of the node_modules nearest
  to the output directory or the working directory."
  [{:keys [ts-check output-dir]}]
  (or (when-let [tsc (when (map? ts-check) (:tsc ts-check))]
        ;; tsc runs in <output-dir>/.ts-check: a path is the working
        ;; directory's, a bare name is looked up on the PATH
        (cond-> tsc (string/includes? tsc "/") canonical))
      (some (fn [start]
              (loop [d (io/file (canonical start))]
                (when d
                  (let [tsc (io/file d "node_modules/.bin/tsc")]
                    (if (.exists tsc) (.getPath tsc) (recur (.getParentFile d)))))))
        [output-dir "."])))

(def ^:private diagnostic
  #"^(?:(.+?)\((\d+),(\d+)\): )?error (TS\d+): (.*)$")

(defn- noise?
  "Diagnostics of the output's shape rather than of interop: properties
  ClojureScript adds (cljs$core$IFn$_invoke$arity$2, protocol methods),
  whose names are munged, comma expressions the compiler emits for
  let-bound arguments, and the implicit anys of untyped ClojureScript values
  noImplicitAny reports. With strictNullChecks too: calls of the protocol
  methods the compiler emits directly, which the map and collection types
  declare optional, and assignments to what TypeScript typed null from its
  initial value (core.async's state arrays, a useRef(null)'s current),
  which ClojureScript's nil doesn't mean, and the typeof test of a defonce's
  var, which it declares in the branch after it. text is the output's from
  the diagnostic's position, before its line's before it."
  [{:keys [code message text before]}]
  (or (= "TS2695" code)
      (and (string/starts-with? code "TS7") (string/includes? message "implicitly"))
      (and (#{"TS2339" "TS2551"} code)
           (re-find #"^Property '[^']*\$[^']*' does not exist" message))
      (and (= "TS2722" code) (some->> text (re-find #"^\(?[\w$.]*?\)?\.[\w$]*\$[\w$]*\(")))
      (and (= "TS2322" code) (string/ends-with? message "is not assignable to type 'null'."))
      (and (= "TS2454" code) (some-> before (string/ends-with? "typeof ")))))

(defn- source-position
  "The ClojureScript [line column] (1-based) of output js' 1-based line and
  column, from its source map: the last mapping at or before it on the line,
  the innermost form of those starting at the same column (an enclosing let
  and the call in it start where the call does)."
  [source-map line column]
  (when-let [segs (get source-map (dec line))]
    (when-let [[_ ms] (first (rsubseq segs <= (dec column)))]
      (let [{:keys [line col]} (peek ms)]
        [(inc line) (inc col)]))))

(defn- js-hints
  "The positions ({:line :column}, 1-based) of the ^js and ^js/Type hints
  of the forms ClojureScript reads and compiles in source s: not in
  strings, regexes, comments or character literals, nor in forms #_
  discards, (comment ...) bodies or a reader conditional's branches other
  than the one ClojureScript reads (:cljs's, else :default's)."
  [^String s]
  (let [n            (.length s)
        hints        (volatile! [])
        delim?       (fn [c] (or (Character/isWhitespace (char c)) (string/includes? ",()[]{}\";" (str c))))
        symbol-char? (fn [c] (or (Character/isLetterOrDigit (char c)) (string/includes? "*+!-_'?<>=.:#$&" (str c))))
        at?          (fn [i c] (and (< i n) (= c (.charAt s i))))
        closer?      (fn [i] (string/includes? ")]}" (str (.charAt s i))))
        atom-end     (fn [i] (loop [i (min i n)] (if (and (< i n) (not (delim? (.charAt s i)))) (recur (inc i)) i)))
        ;; the end of a string or regex whose opening quote is before i
        str-end      (fn [i] (loop [i i]
                               (cond (>= i n) n
                                     (at? i \\) (recur (+ i 2))
                                     (at? i \") (inc i)
                                     :else (recur (inc i)))))]
    (letfn [;; the position of the next form from i, after whitespace, commas,
            ;; comments and #_ forms
            (ws [i]
              (loop [i i]
                (cond
                  (>= i n) n
                  (let [c (.charAt s i)] (or (Character/isWhitespace c) (= \, c))) (recur (inc i))
                  (at? i \;) (recur (let [j (.indexOf s "\n" (int i))] (if (neg? j) n j)))
                  (and (at? i \#) (at? (inc i) \_)) (recur (form (+ i 2) true))
                  :else i)))
            ;; the end of the forms from i to the closing bracket's
            (coll [i skip?]
              (loop [j i]
                (let [k (ws j)]
                  (cond (>= k n) n
                        (closer? k) (inc k)
                        :else (let [m (form k skip?)] (recur (if (> m k) m (inc k))))))))
            ;; the end of a reader conditional's branches from i, scanning the
            ;; one ClojureScript reads
            (branches [i skip?]
              (loop [j i read? false]
                (let [k (ws j)]
                  (cond (>= k n) n
                        (closer? k) (inc k)
                        :else (let [key-end (form k true)
                                    this?   (and (not read?) (contains? #{":cljs" ":default"} (subs s k key-end)))
                                    end     (form key-end (or skip? (not this?)))]
                                (recur (max end (inc k)) (or read? this?)))))))
            ;; the end of the form from i (i, not past it, of a closing
            ;; bracket), its hints added unless skip?
            (form [i skip?]
              (let [i (ws i)]
                (if (>= i n)
                  n
                  (case (.charAt s i)
                    (\) \] \}) i
                    \( (let [k (ws (inc i))]
                         (coll (inc i) (or skip? (and (.startsWith s "comment" (int k))
                                                      (let [e (+ k 7)] (or (>= e n) (delim? (.charAt s e))))))))
                    (\[ \{) (coll (inc i) skip?)
                    \" (str-end (inc i))
                    ;; a character literal: the character after the backslash,
                    ;; and a name's others (\newline)
                    \\ (atom-end (+ i 2))
                    \^ (do (when (and (not skip?) (.startsWith s "js" (int (inc i)))
                                      (let [k (+ i 3)] (or (>= k n) (= \/ (.charAt s k)) (not (symbol-char? (.charAt s k))))))
                             (vswap! hints conj i))
                           ;; the metadata, then the form it's on
                           (form (form (inc i) skip?) skip?))
                    (\' \` \@) (form (inc i) skip?)
                    \~ (form (if (at? (inc i) \@) (+ i 2) (inc i)) skip?)
                    \# (if (>= (inc i) n)
                         n
                         (case (.charAt s (inc i))
                           (\( \{) (coll (+ i 2) skip?)
                           \" (str-end (+ i 2))
                           \? (let [j (if (at? (+ i 2) \@) (+ i 3) (+ i 2))]
                                (if (at? j \() (branches (inc j) skip?) (atom-end j)))
                           (\' \=) (form (+ i 2) skip?)
                           \# (atom-end (+ i 2))
                           ;; a tagged literal (#js, #inst) or a namespaced map
                           ;; (#:a{}): its tag, then its form
                           (form (atom-end (inc i)) skip?)))
                    (atom-end i)))))]
      (loop [i 0]
        (when (< i n)
          (let [j (form i false)]
            (recur (if (> j i) j (inc i))))))
      (let [starts (int-array (cons 0 (keep-indexed (fn [i c] (when (= \newline c) (inc i))) s)))]
        (mapv (fn [o]
                (let [r  (java.util.Arrays/binarySearch starts (int o))
                      li (if (neg? r) (- (- r) 2) r)]
                  {:line (inc li) :column (inc (- o (aget starts li)))}))
              @hints)))))

(defn- strict-null-ns
  "A predicate of the namespaces (ns and its source file) of a :strict-null
  set: those it names, those matching its symbols with a *, which matches
  any characters, dots too (board.*.gfx is board.text.gfx and
  board.text.object.gfx), and those whose sources are in the directories
  its strings name (\"../lib/src\")."
  [strict]
  (let [patterns (for [s strict :when (symbol? s) :let [s (str s)] :when (string/includes? s "*")]
                   (re-pattern (string/join ".*" (map #(java.util.regex.Pattern/quote %) (string/split s #"\*" -1)))))
        path     #(.toPath (io/file (canonical %)))
        dirs     (for [s strict :when (string? s)] (path s))]
    (fn [ns source-file]
      (or (contains? strict ns)
          (boolean (some #(re-matches % (str ns)) patterns))
          (boolean (some #(.startsWith ^java.nio.file.Path (path source-file) ^java.nio.file.Path %) dirs))))))

(defn diagnostics
  "Runs tsc over the build's inputs ({:ns :source-file}) whose sources are
  in source directories dirs: nil when none are, {:failed message} when the
  check can't run (no tsc, a tsc failing without diagnostics), else
  {:checked namespaces :diagnostics [{:message :ns :file :line :column}]},
  :ns and :file the ClojureScript namespace and source a diagnostic is of
  (nil for the tsconfig's), :line and :column its position there (nil when
  the source map has none, :message then names the output's). hold calls
  its fn while the outputs are copied, i.e. holding a watch's lock: tsc and
  the mapping run on the copies (and their source maps) after. only, when
  given, checks only those of the namespaces it holds (a watch's
  recompiled ones), unless a cljf.ext/defunion's keywords changed."
  ([inputs dirs opts output-file shims]
   (diagnostics inputs dirs opts output-file shims #(%) nil))
  ([inputs dirs {:keys [output-dir] :as opts} output-file shims hold only]
  (let [output (canonical output-dir)
        root   (io/file output dir)
        shims  (into #{} (map #(canonical (io/file output %))) shims)
        sources (filter (fn [{:keys [source-file]}]
                          (and (instance? File source-file)
                               (some #(string/starts-with? (canonical source-file) (str % File/separator)) dirs)))
                  inputs)
        ;; the output modules of the source directories' namespaces, whose
        ;; JavaScript values' vars are typed in other modules (a library's
        ;; may name globals or packages the project doesn't declare)
        source-js (into #{} (map #(canonical (output-file (:ns %) opts))) sources)
        own    (cond->> sources only (filter (comp only :ns)))
        compiled (into shims (map #(canonical (output-file (:ns %) opts))) inputs)
        tsc    (find-tsc opts)]
    (cond
      ;; not (empty? own): a recompile of other namespaces may change a
      ;; union the source directories' use
      (empty? sources) nil

      (not tsc)
      {:failed ":ts-check needs TypeScript: no node_modules/.bin/tsc near the output directory, set :ts-check {:tsc path}"}

      :else
      (let [;; the copies, taken holding hold
            [checked configs]
            (hold
              (fn []
                (let [core-dts (io/file root "cljs-core.d.ts")
                      _        (do (io/make-parents core-dts)
                                   (spit core-dts (slurp (io/resource "cljf/esm/ts_check_core.d.ts"))))
                      consts   (doto (io/file root "cljs-constants.d.ts") (->> (constants-dts (io/file output))))
                      ;; of every namespace compiled, not only the copies'
                      unions   (io/file root "cljs-unions.d.ts")
                      text     (unions-dts (some-> env/*compiler* deref ::ana/namespaces (select-keys (map :ns inputs)))
                                           (into #{} (map :ns) sources))
                      ;; a union whose keywords changed may be used by any
                      ;; namespace, not only those recompiled
                      own      (if (and only (not= text (when (.exists unions) (slurp unions)))) sources own)
                      _        (spit unions text)
                      ;; of the modules the copies import, each read once
                      mtype    (memoize #(module-type (io/file %) (source-js %) compiled))
                      checked (into {}
                                (keep (fn [{:keys [ns source-file]}]
                                        (let [^File js (output-file ns opts)]
                                          (when (.exists js)
                                            (let [rel  (subs (canonical js) (inc (count output)))
                                                  copy (io/file root rel)]
                                              (io/make-parents copy)
                                              (spit copy (check-source js output shims core-dts consts mtype))
                                              (let [m (io/file (str (.getPath js) ".map"))]
                                                (when (.exists m)
                                                  (io/copy m (io/file (str (.getPath copy) ".map")))))
                                              [(canonical copy) {:ns ns :js js :source-file source-file}])))))
                                own)
                      ;; the JSX.IntrinsicElements and JSX.Element of the
                      ;; runtimes the copies' #x literals call (cljf.jsx), or
                      ;; their functions return, any for one without (no
                      ;; types, or types that don't export JSX), and those of
                      ;; the previous check's, which a watch's checks only some
                      ;; copies of may still import through others' typedefs
                      runtimes (io/file root "jsx-runtimes.d.ts")
                      _        (spit runtimes
                                 (->> (keys checked)
                                      (mapcat #(map second (re-seq #"CljfJsx(?:Runtimes|Elements)\[(\"[^\"]*\")\]" (slurp %))))
                                      (concat (when (.exists runtimes)
                                                (map second (re-seq #"(?m)^    (\"[^\"]*\"): R\d+\.IntrinsicElements;" (slurp runtimes)))))
                                      (into (sorted-set))
                                      (map-indexed (fn [i m]
                                                     [(str "// @ts-ignore\nimport type { JSX as R" i " } from " m ";\n")
                                                      (str "    " m ": R" i ".IntrinsicElements;\n")
                                                      (str "    " m ": R" i ".Element;\n")]))
                                      (#(str (string/join (map first %))
                                             "declare global {\n  interface CljfJsxRuntimes {\n"
                                             (string/join (map second %))
                                             "  }\n  interface CljfJsxElements {\n"
                                             (string/join (map last %))
                                             "  }\n}\nexport {};\n"))))
                      ;; :strict-null's namespaces, checked by a program of their own
                      strict  (let [ts (:ts-check opts)] (when (map? ts) (:strict-null ts)))
                      groups  (cond
                                (empty? checked) []

                                (set? strict)
                                (let [strict? (strict-null-ns strict)
                                      {s true l false} (group-by #(let [{:keys [ns source-file]} (checked %)] (strict? ns source-file))
                                                         (keys checked))]
                                  (cond-> [] (seq l) (conj [false l]) (seq s) (conj [true s])))

                                :else [[(boolean strict) (keys checked)]])]
                  [checked
                   (vec
                     (for [[strict? paths] groups]
                       ;; not tsconfig.json, which Vite watches for, reloading pages
                       ;; when it changes
                       (let [config (io/file root (if strict? "config-strict.json" "config.json"))]
                         (spit config
                           (json/write-str
                             (cond-> {:compilerOptions {:allowJs true :checkJs false :noEmit true :strict false :skipLibCheck true
                                                        ;; types the temporaries the compiler declares
                                                        ;; uninitialized (let G__1;) by what's assigned
                                                        ;; to them, such as some->'s in a let binding,
                                                        ;; which are otherwise any
                                                        :noImplicitAny true
                                                        :target "es2022" :module "esnext" :moduleResolution "bundler"
                                                        :lib ["esnext" "dom" "dom.iterable"]
                                                        ;; the copies' relative imports of the goog shims
                                                        :rootDirs [".." "."]}
                                      ;; with :tsconfig's include, which a tsconfig extending
                                      ;; it keeps unless it sets one: its files are replaced
                                      :files (conj (vec (sort (map #(subs % (inc (count (canonical root)))) paths)))
                                                    (.getName core-dts) (.getName runtimes) (.getName unions))}
                               ;; without :strict-null, the :tsconfig's strictNullChecks
                               (some? strict) (assoc-in [:compilerOptions :strictNullChecks] strict?)
                               (and (map? (:ts-check opts)) (:tsconfig (:ts-check opts)))
                               (assoc :extends (canonical (:tsconfig (:ts-check opts)))))
                             :escape-slash false))
                         [config (set paths)])))])))
            results (->> configs
                         (mapv (fn [[^File config own]]
                                 (future
                                   (try
                                     (let [proc  (-> (ProcessBuilder. ^java.util.List [tsc "-p" (.getName config) "--pretty" "false"])
                                                     (.directory root)
                                                     (.redirectErrorStream true)
                                                     (.start))
                                           lines (with-open [r (io/reader (.getInputStream proc))] (vec (line-seq r)))]
                                       [lines (.waitFor proc) own])
                                     (catch java.io.IOException e
                                       [[(.getMessage e)] -1 own])))))
                         (mapv deref))
            ;; the programs' diagnostics of their own copies (a :strict-null
            ;; program checks the copies its own import too, which the other
            ;; one reports), once those of files both check (the tsconfig's)
            canon (memoize #(canonical (io/file root %)))
            lines (vec (distinct
                         (mapcat (fn [[lines _ own]]
                                   (remove #(when-let [file (second (re-matches diagnostic %))]
                                              (and (checked (canon file)) (not (own (canon file)))))
                                           lines))
                                 results)))
            ;; tsc exits 1 on the diagnostics noise? leaves out too, but one
            ;; that fails without any (a crash, a tsc that doesn't run) checked
            ;; nothing
            failed (some (fn [[lines exit _]]
                           (when (and (not (zero? exit)) (not-any? #(re-matches diagnostic %) lines))
                             lines))
                     results)
            src   (memoize #(string/split-lines (slurp (io/file %))))
            maps  (atom {})]
        (cond
          (empty? checked) nil

          failed
          (do (forget-unions! output-dir)
              {:failed (str ":ts-check: " tsc " failed:\n" (string/join "\n" failed))})

          :else
          {:checked     (mapv :ns (vals checked))
           :diagnostics
           (into
             ;; :no-js-hints: the checked namespaces' ^js hints, which are any
             (vec (when (let [ts (:ts-check opts)] (and (map? ts) (:no-js-hints ts)))
                    (for [{:keys [ns ^File source-file]} (vals checked)
                          {:keys [line column]} (js-hints (slurp source-file))]
                      {:ns ns :file (str source-file) :line line :column column
                       :message "^js hint, which is any: give the value a type tag, ^[...] (^[any] for one that stays untyped)"})))
             (for [l lines
                   :let [[_ file line col code message] (re-matches diagnostic l)
                         path (some->> file (io/file root) canonical)
                         [before text] (when (and path (string/ends-with? path ".js"))
                                         (let [l (nth (src path) (dec (Long/parseLong line)) "")
                                               c (dec (Long/parseLong col))]
                                           (when (<= c (count l)) [(subs l 0 c) (subs l c)])))]
                   :when (and code (not (noise? {:code code :message message :text text :before before}))
                              ;; not another namespace's copy, one an alias's
                              ;; import() type brought in: its check reports
                              ;; its own
                              (not (and path (not (checked path)) (string/ends-with? path ".js")
                                        (string/starts-with? path (str (canonical root) File/separator)))))]
               (let [{:keys [ns ^File js source-file]} (checked path)
                     line (some-> line Long/parseLong)
                     col  (some-> col Long/parseLong)]
                 (cond
                   ;; tsconfig's: without a file, or of another file
                   (not file)
                   {:message (str code " " message)}

                   (not js)
                   {:message (str path ":" line ":" col " " code " " message)}

                   :else
                   (let [col  (cond-> col
                                (string/starts-with? (nth (src path) (dec line) "") any-var)
                                (- (count any-var)))
                         smap (or (get @maps js)
                                  (let [f (io/file (str path ".map"))
                                        m (when (.exists f) (sm/decode (json/read-str (slurp f) :key-fn keyword)))]
                                    (swap! maps assoc js m)
                                    m))
                         [sl sc] (some-> smap (source-position line col))]
                     {:ns      ns
                      :file    (str source-file)
                      :line    sl
                      :column  sc
                      :message (str code " " message
                                    (when-not sl (str " (" (.getName js) ":" line ":" col ")")))})))))}))))))

(defn check!
  "Runs :ts-check over the build's inputs ({:ns :source-file}) whose sources
  are in source directories dirs, reports tsc's diagnostics as :ts-check
  warnings."
  [inputs dirs opts output-file shims]
  (let [{:keys [failed diagnostics]} (diagnostics inputs dirs opts output-file shims)
        ;; :ts-check :error reports every diagnostic, then fails the build:
        ;; the analyzer's :error throws at the first. It fails a check that
        ;; can't run too, which is otherwise a warning.
        error? (= :error (:ts-check ana/*cljs-warnings*))]
    (if failed
      (if error?
        (throw (ex-info failed {}))
        (binding [*out* *err*] (println (str "WARNING: " failed))))
      (do
        (binding [ana/*cljs-warnings* (cond-> ana/*cljs-warnings* error? (assoc :ts-check :warning))]
          ;; not of the namespace (its output's warnings, which hold back
          ;; hot reload until it recompiles): a watch checks separately
          (doseq [{:keys [file line column message]} diagnostics]
            (binding [ana/*cljs-file* file]
              (ana/warning :ts-check (cond-> {} line (assoc :line line :column column)) {:message message}))))
        (when (and error? (seq diagnostics))
          (let [n (count diagnostics)]
            (throw (ex-info (str ":ts-check: " n " TypeScript error" (when (< 1 n) "s")) {:ts-check n}))))))))
