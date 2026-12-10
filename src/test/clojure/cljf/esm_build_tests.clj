(ns cljf.esm-build-tests
  "cljf.esm builds reusing the output of a previous build."
  (:require [cljf.esm :as esm]
            [cljf.main]
            [cljs.analyzer :as ana]
            [cljs.compiler :as comp]
            [cljs.env :as env]
            [cljs.util :as util]
            [cljs.vendor.clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as string]
            [clojure.test :refer [deftest is testing]])
  (:import [java.io File]
           [java.net URL URLClassLoader]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- temp-dir ^File []
  (.toFile (Files/createTempDirectory "cljs-esm-build" (make-array FileAttribute 0))))

(defn- write-source!
  "Writes namespace ns' source to dir, modified at time ms. Returns [ns file]."
  [^File dir ns source ms]
  (let [f (io/file dir (str (string/replace (str ns) "." "_") ".cljs"))]
    (spit f source)
    (.setLastModified f ms)
    [ns f]))

(defn- build!
  "Builds namespace main of sources {ns file} into dir/out. Returns the names
  of the source files it compiled."
  [^File dir sources main]
  (let [compiled      (atom #{})
        compile-file* comp/compile-file*]
    (with-redefs [comp/compile-file* (fn [^File src dest opts]
                                       (swap! compiled conj (.getName src))
                                       (compile-file* src dest opts))]
      (binding [esm/*generated-sources* sources]
        (esm/build {:main main :output-dir (str (io/file dir "out"))})))
    @compiled))

(defn- output [^File dir ns]
  (slurp (io/file dir "out" (str (string/replace (str ns) "." "/") ".js"))))

(deftest recompiles-dependents-of-api-changes
  (let [dir    (temp-dir)
        before (- (System/currentTimeMillis) 60000)
        after  (+ (System/currentTimeMillis) 60000)
        b      (write-source! dir 'test.b "(ns test.b (:require [test.a :as a])) (def y (a/f 1))" before)
        build  #(build! dir (into {} [b (write-source! dir 'test.a % %2)]) 'test.b)]
    (build "(ns test.a) (defn f [x] x)" before)
    (testing "a changed without changing its api"
      (is (= #{"test_a.cljs"} (build "(ns test.a) (defn f [x] (inc x))" after))))
    (testing "a changed its api: b calls f's arity directly (:static-fns)"
      (is (= #{"test_a.cljs" "test_b.cljs"} (build "(ns test.a) (defn f ([x] x) ([x y] y))" (+ after 1000))))
      (is (string/includes? (output dir 'test.b) "cljs$core$IFn$_invoke$arity$1(")))
    (testing "a changed a component's params' tags (:cljf.jsx/params), which b's #x calls are checked against"
      (build "(ns test.a) (defn f ([x] x) ([x y] y)) (def ^{:cljf.jsx/params []} C nil)" (+ after 2000))
      (is (= #{"test_a.cljs" "test_b.cljs"}
             (build "(ns test.a) (defn f ([x] x) ([x y] y)) (def ^{:cljf.jsx/params [[{:label string}]]} C nil)"
                    (+ after 3000)))))))

(deftest watch-recompiles-in-dependency-order
  (let [dir     (temp-dir)
        ms      (- (System/currentTimeMillis) 60000)
        a       (write-source! dir 'test.ra "(ns test.ra) (defn f [x] x)" ms)
        b       (write-source! dir 'test.rb "(ns test.rb (:require [test.ra :as a])) (def y (a/f 1))" ms)
        sources (into {} [a b])
        opts    (#'esm/prepare-opts {:main 'test.rb :output-dir (str (io/file dir "out"))})
        env     (env/default-compiler-env opts)]
    (binding [esm/*generated-sources* sources]
      (esm/build opts env)
      (testing "a batch naming a dependent before the namespace whose new var it uses (i.e. after a rebase)"
        (write-source! dir 'test.ra "(ns test.ra) (defn f [x] x) (defn g [x] x)" (+ ms 1000))
        (write-source! dir 'test.rb "(ns test.rb (:require [test.ra :as a])) (def y (a/g 1))" (+ ms 1000))
        (let [warnings (atom [])
              inputs   (env/with-compiler-env env (esm/find-sources ['test.rb] opts))
              done     (env/with-compiler-env env
                         (binding [ana/*cljs-warning-handlers*
                                   [(fn [type _ extra] (swap! warnings conj [type extra]))]]
                           (#'esm/recompile! env inputs '[test.rb test.ra] opts (atom []))))]
          (is (= '#{test.ra test.rb} done))
          (is (empty? @warnings))))
      (testing "a batch failing after writing a namespace reports it written"
        (write-source! dir 'test.ra "(ns test.ra) (defn f [x] x) (defn g [x] x) (defn h [x] x)" (+ ms 2000))
        (write-source! dir 'test.rb "(ns test.rb (:require [test.ra :as a])) (def y (a/h 1)" (+ ms 2000))
        (let [written (atom [])
              inputs  (env/with-compiler-env env (esm/find-sources ['test.rb] opts))]
          (is (thrown? Exception
                (env/with-compiler-env env
                  (#'esm/recompile! env inputs '[test.rb test.ra] opts written))))
          (is (= '[test.ra] @written))
          (is (string/includes? (output dir 'test.ra) "h = ")))))))

(deftest writes-closure-libraries-of-cached-namespaces
  (let [dir     (temp-dir)
        sources (into {} [(write-source! dir 'test.c "(ns test.c (:require [goog.functions]))"
                            (- (System/currentTimeMillis) 60000))])
        lib     (io/file dir "out" "goog-lib" "ns" "goog.functions.js")]
    (build! dir sources 'test.c)
    (is (.exists lib))
    (testing "a build compiling none of its users"
      (doseq [^File f (reverse (file-seq (io/file dir "out" "goog-lib")))]
        (.delete f))
      (build! dir sources 'test.c)
      (is (.exists lib)))))

(defn- core-jar!
  "A jar in dir holding cljs/core.cljs as the classpath has it, the entry
  modified at time ms, first on the thread's context class loader: the build
  finds cljs.core in a jar, as a project depending on the compiler's artifact
  does, and copies its source into the output directory to compile it."
  ^ClassLoader [^File dir ms ^ClassLoader parent]
  (let [jar (io/file dir "core.jar")]
    (with-open [out (java.util.jar.JarOutputStream. (io/output-stream jar))]
      (let [entry (java.util.jar.JarEntry. "cljs/core.cljs")]
        (.setTime entry ms)
        (.putNextEntry out entry)
        (io/copy (io/input-stream (io/resource "cljs/core.cljs")) out)
        (.closeEntry out)))
    ;; the jar's resources shadow the parent's, as a jar on the classpath
    ;; where the compiler's sources aren't: cljs/core.cljs once
    (proxy [URLClassLoader] [(into-array URL [(.toURL (.toURI jar))]) parent]
      (getResource [name]
        (or (.findResource ^URLClassLoader this name)
            (proxy-super getResource name)))
      (getResources [name]
        (if-let [found (.findResource ^URLClassLoader this name)]
          (java.util.Collections/enumeration [found])
          (proxy-super getResources name))))))

(deftest restores-core-from-the-cache
  (let [dir     (temp-dir)
        cache   (io/file dir "cache")
        thread  (Thread/currentThread)
        loader  (.getContextClassLoader thread)
        ms      (- (System/currentTimeMillis) 60000)
        sources (into {} [(write-source! dir 'test.g "(ns test.g) (def s (str 1))" ms)])
        out     (io/file dir "out")
        ;; cljs.core uses the Closure Library's shims only
        lib     (io/file out "goog-lib")]
    (.setContextClassLoader thread (core-jar! dir ms loader))
    (try
      (with-redefs [cljf.main/cache-dir (fn [name] (io/file cache name))]
        (testing "a cold build without a cache entry compiles cljs.core from the jar's source, copied, and stores its output"
          (is (contains? (build! dir sources 'test.g) "core.cljs"))
          (is (.exists (io/file out "cljs" "core.cljs")))
          (is (not (.exists lib)))
          (is (seq (.listFiles (io/file cache "cljs-core")))))
        (testing "a cold build with the entry: cljs.core's output restored, not compiled"
          (doseq [^File f (reverse (file-seq out))]
            (.delete f))
          (is (not (contains? (build! dir sources 'test.g) "core.cljs")))
          (is (.exists (io/file out "cljs" "core.js")))
          (is (not (.exists lib)))))
      (finally
        (.setContextClassLoader thread loader)))))

(deftest js-references-to-closure-libraries-without-a-shim
  (let [dir     (temp-dir)
        sources (into {} [(write-source! dir 'test.n
                            "(ns test.n (:require [goog.async.run]))
                             (defn f [g] (set! js/goog.async.run.schedule_ g))"
                            (- (System/currentTimeMillis) 60000))])]
    (build! dir sources 'test.n)
    (let [out (output dir 'test.n)]
      (is (string/includes? out "import goog$async$run$ from \"../goog-lib/ns/goog.async.run.js\""))
      (is (string/includes? out "goog$async$run$.schedule_ = g")))))

(deftest builds-without-the-closure-compiler
  (let [dir     (temp-dir)
        sources (into {} [(write-source! dir 'test.d "(ns test.d) (defn f [x] (if (js/isNaN x) 1 2))"
                            (- (System/currentTimeMillis) 60000))])]
    (build! dir sources 'test.d)
    (is (nil? (find-ns 'cljs.externs)))
    (testing "the default externs' types, from cljs/externs/default.edn: isNaN returns a boolean"
      (is (string/includes? (output dir 'test.d) "if(isNaN(x))")))))

(deftest fails-with-another-compiler-on-the-classpath
  (let [dir    (temp-dir)
        stock  (io/file dir "stock")
        thread (Thread/currentThread)
        loader (.getContextClassLoader thread)]
    (io/make-parents (io/file stock "cljs" "analyzer.cljc"))
    (spit (io/file stock "cljs" "analyzer.cljc") "(ns cljs.analyzer)")
    (.setContextClassLoader thread (URLClassLoader. (into-array URL [(.toURL (.toURI stock))]) loader))
    (try
      (let [e (try
                (esm/build {:main 'test.e :output-dir (str (io/file dir "out"))})
                nil
                (catch clojure.lang.ExceptionInfo e e))]
        (is (string/starts-with? (ex-message e) "More than one ClojureScript compiler is on the classpath"))
        (is (= ["cljs/analyzer.cljc"] (keys (:resources (ex-data e)))))
        (is (some #(string/includes? % (str stock)) (get-in (ex-data e) [:resources "cljs/analyzer.cljc"]))))
      (finally
        (.setContextClassLoader thread loader)))))

(deftest extra-main-adds-main-namespaces
  (let [dir     (temp-dir)
        ms      (- (System/currentTimeMillis) 60000)
        sources (into {} [(write-source! dir 'test.f "(ns test.f)" ms)
                          (write-source! dir 'test.g "(ns test.g)" ms)])]
    (binding [esm/*generated-sources* sources]
      (esm/build {:main 'test.f :extra-main '[test.g test.f] :output-dir (str (io/file dir "out"))}))
    (is (.exists (io/file dir "out" "test" "g.js")))
    (is (= {"test.f" "test/f.js" "test.g" "test/g.js"}
           (get (json/read-str (slurp (io/file dir "out" "cljs-esm.json"))) "main")))))

(deftest extra-main-namespaces-import-the-preloads
  (let [dir     (temp-dir)
        ms      (- (System/currentTimeMillis) 60000)
        sources (into {} [(write-source! dir 'test.p "(ns test.p)" ms)
                          (write-source! dir 'test.m "(ns test.m)" ms)
                          (write-source! dir 'test.x "(ns test.x (:require [test.m]))" ms)])
        build   #(binding [esm/*generated-sources* sources]
                   (esm/build (merge {:preloads '[test.p] :output-dir (str (io/file dir "out"))} %)))]
    (build {:main 'test.x})
    (is (not (string/includes? (output dir 'test.m) "import \"./p.js\";")))
    (testing "a namespace compiled before it was a main namespace, i.e. a page's script, is recompiled"
      (build {:main 'test.x :extra-main '[test.m]})
      (is (string/includes? (output dir 'test.m) "import \"./p.js\";")))))

(deftest js-entries-import-the-preloads-and-the-repl-runtime
  (let [dir     (temp-dir)
        ms      (- (System/currentTimeMillis) 60000)
        sources (into {} [(write-source! dir 'test.p "(ns test.p)" ms)
                          (write-source! dir 'test.s "(ns test.s) (def app 1)" ms)])
        build   #(binding [esm/*generated-sources* sources]
                   (esm/build (merge {:preloads '[test.p] :output-dir (str (io/file dir "out"))
                                      :js-entries '{server {:exports {default test.s/app}}}}
                                 %)))
        entry   #(slurp (io/file dir "out" "cljs-esm-entries" "server.js"))]
    (build {})
    (is (= (str "import \"../test/p.js\";\n"
                "export { app as default } from \"../test/s.js\";\n")
           (entry)))
    (testing "under :esm-repl the REPL runtime first, the REPL evaluates in a server running the entry"
      (build {:esm-repl true ::esm/repl-mains (atom #{})})
      (is (= (str "import \"../cljf/esm/repl_runtime.js\";\n"
                  "import \"../test/p.js\";\n"
                  "export { app as default } from \"../test/s.js\";\n")
             (entry))))))

(deftest reuses-output-compiled-with-a-released-version
  (let [dir     (temp-dir)
        sources (into {} [(write-source! dir 'test.h "(ns test.h)" (- (System/currentTimeMillis) 60000))])]
    ;; as script/stamp-version sets it in released compilers
    (binding [util/*clojurescript-version* {:major 1 :minor 12 :qualifier "clojurific-0.12.3"}]
      (is (contains? (build! dir sources 'test.h) "test_h.cljs"))
      (is (string/starts-with? (output dir 'test.h) "// Compiled by ClojureScript 1.12.clojurific-0.12.3 "))
      (testing "a second build compiles nothing"
        (is (= #{} (build! dir sources 'test.h)))))))

(defn- executor-threads
  "The live threads of executors (Executors' default thread names)."
  []
  (into #{} (filter #(re-matches #"pool-\d+-thread-\d+" (.getName ^Thread %))) (keys (Thread/getAllStackTraces))))

(deftest parallel-build-errors-name-their-file-and-location
  (let [dir     (temp-dir)
        ms      (- (System/currentTimeMillis) 60000)
        ;; forms analyzed before the failing one, queued for the emitter
        forms   (apply str (for [i (range 200)] (str "(defn f" i " [x] (let [a (inc x)] (if (pos? a) [a " i "] a)))\n")))
        bad     (write-source! dir 'test.bad (str "(ns test.bad)\n" forms "(defn g [x] (let [a] x))") ms)
        sources (into {} (cons bad (for [i (range 4)]
                                     (write-source! dir (symbol (str "test.d" i))
                                       (str "(ns test.d" i " (:require [test.bad]))") ms))))
        main    (write-source! dir 'test.main (str "(ns test.main (:require " (string/join " " (map #(str "[test.d" % "]") (range 4))) "))") ms)
        before  (executor-threads)
        err     (try
                  (binding [esm/*generated-sources* (into sources [main])]
                    (esm/build {:main 'test.main :output-dir (str (io/file dir "out")) :parallel-build true}))
                  nil
                  (catch Throwable e e))
        data    (#'esm/error-data err)]
    (is (some? err))
    (is (= {:file (.getPath ^File (second bad)) :line 202 :column 13} (select-keys data [:file :line :column])))
    (is (string/ends-with? (:message data) "(expanding cljs.core/let)"))
    (testing "events print values JSON lacks, i.e. a File in ex-data"
      (let [out (java.io.StringWriter.)]
        (with-redefs [esm/stdout (delay out)]
          (esm/event! "error" {:file (second bad)}))
        (is (= {"file" (.getPath ^File (second bad)) "type" "error"}
               (json/read-str (subs (str out) (count "[cljf.esm] ")))))))
    (testing "the queued emits don't outlive the build, nor leave its output file behind"
      (is (empty? (remove before (filter #(.isAlive ^Thread %) (executor-threads)))))
      (is (not (.exists (io/file dir "out" "test" "bad.js.tmp")))))))

(deftest failed-parallel-builds-compile-the-namespaces-not-requiring-the-failed-one
  (let [dir     (temp-dir)
        ms      (- (System/currentTimeMillis) 60000)
        bad     (write-source! dir 'test.fbad "(ns test.fbad)\n(defn g [x] (let [a] x))" ms)
        dep     (write-source! dir 'test.fdep "(ns test.fdep (:require [test.fbad]))" ms)
        dep2    (write-source! dir 'test.fdep2 "(ns test.fdep2 (:require [test.fdep]))" ms)
        indep   (write-source! dir 'test.findep "(ns test.findep) (defn h [x] x)" ms)
        ;; requires both the failed namespace and one that compiles: never ready
        diamond (write-source! dir 'test.fdia "(ns test.fdia (:require [test.fbad] [test.findep]))" ms)
        main    (write-source! dir 'test.fmain "(ns test.fmain (:require [test.fdep2] [test.findep] [test.fdia]))" ms)
        err     (deref
                  (future
                    (try
                      (binding [esm/*generated-sources* (into {} [bad dep dep2 indep diamond main])]
                        (esm/build {:main 'test.fmain :output-dir (str (io/file dir "out")) :parallel-build true}))
                      ::no-error
                      (catch Throwable e e)))
                  60000 ::timeout)]
    (is (instance? Throwable err) "fails, without waiting forever for the failed namespace's dependents")
    (is (.exists (io/file dir "out" "test" "findep.js")) "a namespace not requiring the failed one is compiled")
    (is (not (.exists (io/file dir "out" "test" "fdep2.js"))) "its dependents, transitively, aren't")
    (is (not (.exists (io/file dir "out" "test" "fdia.js"))) "nor one also requiring a namespace that compiled")))

(deftest ns-first-segments-after-a-removal-and-an-addition
  ;; a removal and an addition leave the count of namespaces unchanged
  (let [cenv (env/default-compiler-env)
        segs @#'comp/ns-first-segments]
    (swap! cenv update ::ana/namespaces assoc 'aaa.x {} 'bbb.y {})
    (is (contains? (segs cenv) "aaa"))
    (ana/remove-namespace! cenv 'aaa.x)
    (swap! cenv update ::ana/namespaces assoc 'ccc.z {})
    (is (not (contains? (segs cenv) "aaa")))
    (is (contains? (segs cenv) "ccc"))))

(deftest compiler-source-root-through-a-symlinked-directory
  ;; the compiler classes' cache key hashes the sources under this root: a
  ;; symlink inside the resource path (cljf/ linked to a differently named
  ;; directory) must not make it a path that isn't the classpath directory
  (let [dir    (temp-dir)
        real   (io/file dir "real" "compiler-src")
        cp     (io/file dir "cp")
        nofa   (make-array java.nio.file.attribute.FileAttribute 0)
        thread (Thread/currentThread)
        before (.getContextClassLoader thread)]
    (.mkdirs real) (.mkdirs cp)
    (spit (io/file real "esm.clj") "(ns cljf.esm)")
    (Files/createSymbolicLink (.toPath (io/file cp "cljf")) (.toPath real) nofa)
    ;; no parent: only cp, not the compiler's own cljf/esm.clj
    (.setContextClassLoader thread (URLClassLoader. (into-array URL [(.toURL (.toURI cp))]) nil))
    (try
      (let [root (@(requiring-resolve 'cljf.main/source-root) "cljf/esm.clj")]
        (is (some? root))
        (is (= (.getCanonicalPath cp) (some-> ^File root .getCanonicalPath)))
        (is (.isDirectory ^File root)))
      (finally
        (.setContextClassLoader thread before)))))

(deftest parse-ns-cache-without-a-compiler-env
  ;; the watcher looks up changed files' namespaces outside any compiler env,
  ;; with the per-recompile cache bound
  (let [dir (temp-dir)
        [_ f] (write-source! dir 'test.pnc "(ns test.pnc)" (System/currentTimeMillis))]
    (binding [env/*compiler* nil
              ana/*parse-ns-cache* (java.util.concurrent.ConcurrentHashMap.)]
      (is (= 'test.pnc (:ns (ana/parse-ns f))))
      (is (= 'test.pnc (:ns (ana/parse-ns f))) "and from the cache"))))

(deftest errors-in-macro-namespaces-name-their-file-and-line
  (let [dir    (temp-dir)
        ms     (- (System/currentTimeMillis) 60000)
        thread (Thread/currentThread)
        loader (.getContextClassLoader thread)
        ;; macro namespaces are required with Compiler/LOADER's class loader,
        ;; their errors' files are resources
        cl     (doto (clojure.lang.DynamicClassLoader. loader) (.addURL (.toURL (.toURI dir))))]
    (push-thread-bindings {clojure.lang.Compiler/LOADER cl})
    (.setContextClassLoader thread cl)
    (try
      (doseq [parallel? [false true]]
        (testing (str ":parallel-build " parallel?)
          ;; a namespace per build: a macro namespace is loaded once
          (let [mac    (str "test.mac" parallel?)
                macros (io/file dir "test" (str "mac" parallel? ".clj"))
                _      (io/make-parents macros)
                _      (spit macros (str "(ns " mac ")\n\n(defmacro m [] (no-such-fn))\n"))
                uses   (write-source! dir 'test.uses (str "(ns test.uses (:require-macros [" mac "]))\n(def x (" mac "/m))") ms)
                main   (write-source! dir 'test.umain "(ns test.umain (:require [test.uses]))" ms)
                err    (try
                         (binding [esm/*generated-sources* (into {} [uses main])]
                           (esm/build {:main 'test.umain :output-dir (str (io/file dir (str "out" parallel?))) :parallel-build parallel?}))
                         nil
                         (catch Throwable e e))
                data   (#'esm/error-data err)]
            (is (= {:file (.getPath macros) :line 3} (select-keys data [:file :line])))
            (is (not (string/includes? (:message data) "(expanding"))))))
      (finally
        (.setContextClassLoader thread loader)
        (pop-thread-bindings)))))

(deftest watch-reloads-macro-namespaces-in-dependency-order
  (let [dir    (temp-dir)
        thread (Thread/currentThread)
        loader (.getContextClassLoader thread)
        cl     (doto (clojure.lang.DynamicClassLoader. loader) (.addURL (.toURL (.toURI dir))))
        spit!  (fn [ns source]
                 (let [f (io/file dir (str (string/replace (str ns) "." "/") ".clj"))]
                   (io/make-parents f)
                   (spit f source)))]
    (push-thread-bindings {clojure.lang.Compiler/LOADER cl})
    (.setContextClassLoader thread cl)
    (try
      (spit! 'test.mreload.impl "(ns test.mreload.impl) (defn f [] 1)")
      (spit! 'test.mreload.core "(ns test.mreload.core (:require [test.mreload.impl :as impl])) (defn h [] (impl/f))")
      (require 'test.mreload.core)
      (testing "a batch naming a namespace before the one whose new var it uses (i.e. after a rebase)"
        (spit! 'test.mreload.impl "(ns test.mreload.impl) (defn f [] 1) (defn g [] 2)")
        (spit! 'test.mreload.core "(ns test.mreload.core (:require [test.mreload.impl :as impl])) (defn h [] (impl/g))")
        (#'esm/reload-macro-nses! '[test.mreload.core test.mreload.impl])
        (is (= 2 ((resolve 'test.mreload.core/h)))))
      (testing "namespaces not loaded aren't"
        (#'esm/reload-macro-nses! '[test.mreload.never])
        (is (nil? (find-ns 'test.mreload.never))))
      (finally
        (.setContextClassLoader thread loader)
        (pop-thread-bindings)
        (remove-ns 'test.mreload.core)
        (remove-ns 'test.mreload.impl)
        (dosync (alter @#'clojure.core/*loaded-libs* disj 'test.mreload.core 'test.mreload.impl))))))

(deftest closure-defines-set-goog-defines
  (let [dir     (temp-dir)
        ms      (- (System/currentTimeMillis) 60000)
        sources (into {} [(write-source! dir 'test.gdef
                            "(ns test.gdef) (goog-define FLAG false) (goog-define NAME \"x\") (goog-define N 1)" ms)])
        values  (fn [opts]
                  (binding [esm/*generated-sources* sources]
                    (esm/build (merge {:main 'test.gdef :output-dir (str (io/file dir (str "out" (hash opts))))} opts)))
                  (let [out (slurp (io/file dir (str "out" (hash opts)) "test" "gdef.js"))]
                    (mapv #(second (re-find (re-pattern (str "var test\\$gdef\\$" % " = ([^;]+);")) out))
                      ["FLAG" "NAME" "N"])))]
    (is (= ["false" "\"x\"" "(1)"] (values {})))
    (testing "by symbol or by name"
      (is (= ["true" "\"y\"" "2"] (values {:closure-defines '{test.gdef/FLAG true "test.gdef.NAME" "y" test.gdef/N 2}}))))))

(deftest release-builds-define-goog-debug-false
  (let [dir     (temp-dir)
        ms      (- (System/currentTimeMillis) 60000)
        sources (into {} [(write-source! dir 'test.dbg "(ns test.dbg) (def debug? goog.DEBUG)" ms)])
        debug?  (fn [opts]
                  (binding [esm/*generated-sources* sources]
                    (esm/build (merge {:main 'test.dbg :output-dir (str (io/file dir "out"))} opts)))
                  (second (re-find #"test\$dbg\$debug_QMARK_ = (\w+)" (output dir 'test.dbg))))]
    (is (= "true" (debug? {})))
    (is (= "true" (debug? {:mode :dev})))
    (testing "a :release build is a production build, as in shadow-cljs' release mode"
      (is (= "false" (debug? {:mode :release}))))
    (testing ":closure-defines sets it in a :release build too"
      (is (= "true" (debug? {:mode :release :closure-defines '{goog.DEBUG true}}))))
    (testing "a nil define doesn't set it (the Vite plugin's compilerOptions write null as nil)"
      (is (= "false" (debug? {:mode :release :closure-defines '{goog.DEBUG nil}})))
      (is (= "true" (debug? {:closure-defines '{goog.DEBUG nil}}))))))

(deftest a-test-runner-without-its-runner-fails-clearly
  (let [dir   (temp-dir)
        build (fn [test-runner]
                (try
                  (esm/build {:output-dir (str (io/file dir "out")) :test-runner test-runner})
                  nil
                  (catch clojure.lang.ExceptionInfo e (ex-message e))))]
    (doseq [test-runner [{:ns 'my.test-runner} {:ns 'my.test-runner :runner nil}
                         {:ns 'my.test-runner :runner 'start} {:runner 'my.test/start}]]
      (is (some-> (build test-runner) (string/starts-with? ":test-runner needs :ns"))
          (pr-str test-runner)))))

(deftest compiled-events-report-the-build-s-outstanding-warnings
  (let [outstanding #'esm/outstanding-warnings
        w           (fn [output message] {:output output :message message})
        a1          (w "out/a.js" "a1")
        b1          (w "out/b.js" "b1")]
    (testing "a compile's warnings replace those of the files it compiled"
      (is (= [{"out/a.js" [a1]} [a1]]
             (outstanding {} {:files ["out/a.js"] :warnings [a1]} #{"out/a.js" "out/b.js"})))
      (is (= [{"out/a.js" [a1] "out/b.js" [b1]} [a1 b1]]
             (outstanding {"out/a.js" [a1]} {:files ["out/b.js"] :warnings [b1]} #{"out/a.js" "out/b.js"})))
      (is (= [{} []]
             (outstanding {"out/a.js" [a1]} {:files ["out/a.js"] :warnings []} #{"out/a.js"}))))
    (testing "a namespace removed from the build has no warnings, though it isn't compiled again"
      (is (= [{} []]
             (outstanding {"out/a.js" [a1]} {:files ["out/main.js"] :warnings []} #{"out/main.js"}))))
    (testing "the warnings of no namespace in the build (i.e. raised in cljs.user) are reported once"
      (let [user (w "out/cljs/user.js" "user")]
        (is (= [{"out/a.js" [a1]} [a1 user]]
               (outstanding {} {:files ["out/a.js"] :warnings [a1 user]} #{"out/a.js"})))
        (is (= [{"out/a.js" [a1]} [a1]]
               (outstanding {"out/a.js" [a1]} {:files [] :warnings []} #{"out/a.js"})))))))

(deftest jsx-literals-require-cljf-jsx-only-when-there-are-any
  (let [dir (temp-dir)
        n   (atom 0)
        ;; a file per source: whether a file has literals is cached by its
        ;; path and modification time, which rewriting it can leave unchanged
        ns-requires (fn [source]
                      (let [f (io/file dir (str "t" (swap! n inc) ".cljs"))]
                        (spit f source)
                        (set (:requires (ana/parse-ns f)))))]
    (is (contains? (ns-requires "(ns t) (defn f [] #x [:p])") 'cljf.jsx))
    (is (contains? (ns-requires "(ns t (:require [clojure.string :as s])) (def a #jsx [:p (s/trim \" \")])") 'cljf.jsx))
    (testing "not for the tags in strings and comments, nor other tags"
      (is (not (contains? (ns-requires "(ns t) ;; #x [:p]\n(def s \"#x [:p]\") (def u #uuid \"00000000-0000-0000-0000-000000000000\")") 'cljf.jsx))))))

(deftest jsx-literals-call-the-jsx-runtime
  (let [dir     (temp-dir)
        ms      (- (System/currentTimeMillis) 60000)
        runtime (io/file dir "node_modules" "react" "jsx-runtime.js")
        sources (into {} [;; a namespace's own when, which isn't looked into
                          (write-source! dir 'test.excl
                            "(ns test.excl (:refer-clojure :exclude [when]))
                             (defn when [_ m] (assoc m :left 2))
                             (defn el [] #x [:em {:style (when true {:top 1})}])"
                            ms)
                          (write-source! dir 'test.jsx
                            "(ns test.jsx (:require [test.excl]))
                             (defn Item [^js p] #x [:li (.-label p)])
                             (defn view [{:keys [items extra style n]}]
                               #jsx [:<>
                                     [:div#main.a {:className \"b\" :onClick identity :data-x 1
                                                   :style {:fontSize 12 :--gap \"1px\"} :key \"k\"}
                                      (if (seq items) #x [:ul (for [i items] #x [Item {:label i :key i}])] \"none\")
                                      n]
                                     [:p {:& extra :title \"t\" :style style}]
                                     [:i {:style (when (seq items) (let [o 1] {:display :block :order o}))}]
                                     [:b {:style (when n {(str \"--\" \"w\") \"1px\"})}]
                                     [:s {:style (cond (not n) {:top 1} (seq items) {:left 2} :else nil)}]
                                     [:u {:style (let [when (fn [_ m] (assoc m :left 2))] (when true {:top 1}))}]
                                     [:q {:style (let [{:keys [ui/when]} {:ui/when (fn [_ m] (assoc m :left 2))}] (when true {:top 1}))}]
                                     [:a {:style {(str \"--\" \"h\") \"2px\"}}]
                                     (test.excl/el)])
                             (js/console.log (js/JSON.stringify
                               (view {:items [1 2] :n 3 :extra {:tabIndex 2 :aria-label \"l\"} :style {:zIndex 1}})))"
                            ms)])]
    (io/make-parents runtime)
    (spit runtime "const el = (type, props, key) => ({type: typeof type === 'function' ? type.name : type, key: key ?? null, props});
                   export const jsx = el, jsxs = el, Fragment = 'Fragment';")
    (spit (io/file dir "node_modules" "react" "package.json")
      "{\"name\": \"react\", \"type\": \"module\", \"exports\": {\"./jsx-runtime\": \"./jsx-runtime.js\"}}")
    (binding [esm/*generated-sources* sources]
      (esm/build {:main 'test.jsx :output-dir (str (io/file dir "out"))}))
    (let [out (output dir 'test.jsx)]
      (testing "a namespace with #x literals requires cljf.jsx implicitly"
        (is (string/includes? out "import * as cljf$jsx from \"../cljf/jsx.js\";")))
      (testing "literal props are JavaScript objects, their keys as written"
        (is (string/includes? out "{\"className\": \"a b\", \"onClick\": cljs$core.identity, \"data-x\": (1), \"style\": {\"fontSize\": (12), \"--gap\": \"1px\"}, \"id\": \"main\""))
        (is (string/includes? out "}, \"k\")")))
      (testing "only the values the compiler can't see into are converted"
        (is (string/includes? out "{...cljf$jsx.props(extra), \"title\": \"t\", \"style\": cljf$jsx.style(style)}"))
        (is (string/includes? out "jsx(test$jsx$Item, {\"label\": i}, (i ?? undefined))"))
        (is (string/includes? out "cljf$jsx.child(n)")))
      (testing "and so are the style map literals that the branches of when and the bodies of let evaluate to"
        (is (string/includes? out "{\"display\": \"block\", \"order\": o}"))
        (is (string/includes? out "{\"left\": (2)}"))
        ;; style, the maps whose keys are computed, and the lets binding their own when
        (is (= 5 (count (re-seq #"cljf\$jsx\.style\(" out))))))
    (let [proc (.start (doto (ProcessBuilder. ["node" (str (io/file dir "out" "test" "jsx.js"))])
                         (.redirectErrorStream true)))
          res  (json/read-str (string/trim (slurp (.getInputStream proc))))]
      (.waitFor proc)
      (is (= {"type" "Fragment" "key" nil
              "props" {"children"
                       [{"type" "div" "key" "k"
                         "props" {"className" "a b" "data-x" 1 "style" {"fontSize" 12 "--gap" "1px"} "id" "main"
                                  "children" [{"type" "ul" "key" nil
                                               "props" {"children" [{"type" "test$jsx$Item" "key" 1 "props" {"label" 1}}
                                                                    {"type" "test$jsx$Item" "key" 2 "props" {"label" 2}}]}}
                                              3]}}
                        {"type" "p" "key" nil
                         "props" {"tabIndex" 2 "aria-label" "l" "title" "t" "style" {"zIndex" 1}}}
                        {"type" "i" "key" nil "props" {"style" {"display" "block" "order" 1}}}
                        {"type" "b" "key" nil "props" {"style" {"--w" "1px"}}}
                        {"type" "s" "key" nil "props" {"style" {"left" 2}}}
                        {"type" "u" "key" nil "props" {"style" {"top" 1 "left" 2}}}
                        {"type" "q" "key" nil "props" {"style" {"top" 1 "left" 2}}}
                        {"type" "a" "key" nil "props" {"style" {"--h" "2px"}}}
                        {"type" "em" "key" nil "props" {"style" {"top" 1 "left" 2}}}]}}
             res)))))

(defn- stub-jsx-runtime!
  "A JSX runtime (src/jsx-runtime, src an import source: a package or a
  package's subpath) in dir's node_modules, its elements naming src, keys
  as React's: none when undefined, else strings (null as \"null\")."
  [^File dir src]
  (let [[pkg-name sub] (string/split src #"/" 2)
        pkg  (io/file dir "node_modules" pkg-name)
        path (str (when sub (str sub "/")) "jsx-runtime.js")]
    (io/make-parents (io/file pkg path))
    (spit (io/file pkg path)
      (str "const el = (type, props, key) => ({runtime: '" src "', type: typeof type === 'function' ? type.name : type, key: key === undefined ? null : '' + key, props});
            export const jsx = el, jsxs = el, Fragment = '" src "-Fragment';"))
    (spit (io/file pkg "package.json")
      (str "{\"name\": \"" pkg-name "\", \"type\": \"module\", \"exports\": {\"./" (str (when sub (str sub "/")) "jsx-runtime") "\": \"./" path "\"}}"))))

(defn- run-node [^File f]
  (let [proc (.start (doto (ProcessBuilder. ["node" (str f)]) (.redirectErrorStream true)))
        out  (slurp (.getInputStream proc))]
    (.waitFor proc)
    out))

(deftest jsx-str-keys-skip-the-nil-check
  ;; TypeScript reports `("" + ...) ?? undefined` unreachable. Keys typed string or number by
  ;; hints or return tags can be nil (parse-long), so they keep the check, as locals and
  ;; a str that isn't cljs.core's do.
  (let [dir     (temp-dir)
        sources (into {} [(write-source! dir 'test.ownstr
                            "(ns test.ownstr (:refer-clojure :exclude [str]))
                             (defn str [_] nil)
                             (defn view [] #x [:o {:key (str 1)}])"
                            (- (System/currentTimeMillis) 60000))
                          (write-source! dir 'test.keys
                            "(ns test.keys (:require [test.ownstr :as own]))
                             (defn view [n ^string h]
                               (let [s (str \"s\" n)]
                                 #js [#x [:b {:key (str \"b\" n)}]
                                      #x [:i {:key (cljs.core/str \"i\" n)}]
                                      #x [:u {:key s}]
                                      #x [:p {:key (parse-long \"nope\")}]
                                      #x [:a {:key h}]
                                      (let [str (fn [_] nil)] #x [:q {:key (str n)}])
                                      (own/view)]))
                             (js/console.log (js/JSON.stringify (.map (view 1 nil) (fn [e] (.-key e)))))"
                            (- (System/currentTimeMillis) 60000))])]
    (stub-jsx-runtime! dir "react")
    (binding [esm/*generated-sources* sources]
      (esm/build {:main 'test.keys :output-dir (str (io/file dir "out"))}))
    (let [out (str (output dir 'test.keys) (output dir 'test.ownstr))]
      (is (= 5 (count (re-seq #"\?\? undefined" out))) "only the str calls go without the check")
      (is (= ["b1" "i1" "s1" nil nil nil nil] (json/read-str (run-node (io/file dir "out" "test" "keys.js"))))))))

(deftest the-generated-test-runner-runs-the-block-its-runner-returns
  (let [dir     (temp-dir)
        ;; Outside dir: a watched directory holding the output isn't watched
        out     (str (temp-dir))
        ms      (- (System/currentTimeMillis) 60000)
        test-ns (fn [ns]
                  (write-source! dir ns
                    (str "(ns " ns " (:require [cljs.test :refer [deftest]]))
                          (deftest t (js/console.log \"ran " ns "\"))")
                    ms))
        sources (into {} [(test-ns 'test.a-test)
                          (test-ns 'test.b-test)
                          (write-source! dir 'test.run
                            "(ns test.run (:require [cljs.test :as ct]))
                             (defn start [run-tests]
                               (run-tests (ct/empty-env))
                               (js/console.log \"wrapped:\")
                               (run-tests (ct/empty-env)
                                          (fn [block]
                                            (interpose (fn [] (js/console.log \"between\")) block))))"
                            ms)])]
    ;; Generates the runner as a :test-runner build does, which looks its
    ;; sources up on the classpath rather than in *generated-sources*.
    (binding [esm/*generated-sources* (merge sources
                                             (#'esm/generate-test-runner
                                               {:output-dir out
                                                :watch-dirs [(str dir)]
                                                :test-runner {:ns 'test.runner :runner 'test.run/start}}))]
      (esm/build {:main 'test.runner :output-dir out}))
    (let [[plain wrapped] (string/split (run-node (io/file out "test" "runner.js")) #"wrapped:")
          runs #(re-seq #"ran test\.\w+-test" %)]
      (testing "run-tests given an env runs every test namespace"
        (is (= ["ran test.a-test" "ran test.b-test"] (runs plain))))
      (testing "given a fn of the block too, it runs the block the fn returns"
        (is (= ["ran test.a-test" "ran test.b-test"] (runs wrapped)))
        (is (re-find #"ran test\.a-test[\s\S]*between[\s\S]*ran test\.b-test" wrapped))
        (is (not (string/includes? plain "between")))))))

(deftest jsx-import-source-picks-the-jsx-runtime
  (let [dir     (temp-dir)
        ms      (- (System/currentTimeMillis) 60000)
        sources (into {} [(write-source! dir 'test.jsxsrc
                            "(ns test.jsxsrc (:require [test.jsxsrv :as srv]))
                             (js/console.log (js/JSON.stringify #js [#x [:<> [:p]] (srv/page)]))"
                            ms)
                          (write-source! dir 'test.jsxsrv
                            "(ns ^{:jsx-import-source \"hono/jsx\"} test.jsxsrv)
                             (defn page [] #x [:<> [:h1 {:className \"t\"} \"Hi\"]])"
                            ms)])]
    (stub-jsx-runtime! dir "preact")
    (stub-jsx-runtime! dir "hono/jsx")
    (binding [esm/*generated-sources* sources]
      (esm/build {:main 'test.jsxsrc :output-dir (str (io/file dir "out")) :jsx-import-source "preact"}))
    (testing "the build's :jsx-import-source is cljf.jsx's runtime"
      (is (string/includes? (slurp (io/file dir "out" "cljf" "jsx.js")) "from \"preact/jsx-runtime\"")))
    (testing "a namespace's :jsx-import-source metadata imports its own"
      (is (string/includes? (output dir 'test.jsxsrv) "from \"hono/jsx/jsx-runtime\"")))
    (is (= [{"runtime" "preact" "type" "preact-Fragment" "key" nil
             "props" {"children" {"runtime" "preact" "type" "p" "key" nil "props" {}}}}
            {"runtime" "hono/jsx" "type" "hono/jsx-Fragment" "key" nil
             "props" {"children" {"runtime" "hono/jsx" "type" "h1" "key" nil
                                  "props" {"className" "t" "children" "Hi"}}}}]
           (json/read-str (string/trim (run-node (io/file dir "out" "test" "jsxsrc.js"))))))))

(deftest a-changed-jsx-import-source-recompiles
  (let [dir     (temp-dir)
        sources (into {} [(write-source! dir 'test.jsxchg "(ns test.jsxchg) (def e #x [:p])"
                            (- (System/currentTimeMillis) 60000))])
        build   #(binding [esm/*generated-sources* sources]
                   (esm/build (merge {:main 'test.jsxchg :output-dir (str (io/file dir "out"))} %)))]
    (build {})
    (is (string/includes? (slurp (io/file dir "out" "cljf" "jsx.js")) "from \"react/jsx-runtime\""))
    (build {:jsx-import-source "preact"})
    (is (string/includes? (slurp (io/file dir "out" "cljf" "jsx.js")) "from \"preact/jsx-runtime\""))))

(deftest jsx-literals-keys-classes-and-children
  (let [dir     (temp-dir)
        ms      (- (System/currentTimeMillis) 60000)
        sources (into {} [(write-source! dir 'test.jsxrev
                            "(ns test.jsxrev)
                             (defn k [e] (.-key e))
                             (defn props [e] (.-props e))
                             (defn run [^js items m on? attrs]
                               (js/console.log (js/JSON.stringify
                                 #js {:nil-key        (k #x [:li {:key (:id {})}])
                                      :literal-key    (k #x [:li {:key :a}])
                                      :nested-key     (k #x [:li {:& {:key \"n\" :title \"t\"}}])
                                      :spread-key     (k #x [:li {:& m}])
                                      :spread-nil     (k #x [:li {:& (:attrs {})}])
                                      :spread-js      (k #x [:li {:& (js-obj \"title\" \"t\")}])
                                      :spread-props   (props #x [:li {:& m}])
                                      :outer-key-wins (k #x [:li {:& m :key \"o\"}])
                                      :class-vector   (.-className (props #x [:div.a {:className [\"b\" (when on? \"c\") nil]}]))
                                      :class-runtime  (.-className (props #x [:div {:className (if on? [:x [\"y\"]] \"z\")}]))
                                      :keyword-value  (.-type (props #x [:button {:type :submit}]))
                                      :component-kw   (keyword? (.-variant (props #x [k {:variant :primary}])))
                                      :spread-comp-kw (keyword? (.-variant (props #x [k {:& (assoc m :variant :primary)}])))
                                      :spread-dom-kw  (.-type (props #x [:button {:& (assoc m :type :submit)}]))
                                      :qualified      (js/Object.keys (props #x [k {:ui/variant 1 :& {:ui/size 2}}]))
                                      :spread-qual    (unchecked-get (props #x [k {:& (assoc m :ui/variant 3)}]) \"ui/variant\")
                                      :class-merged   (props #x [:div.a {:class [\"b\" (when on? \"c\")]}])
                                      :class-spread   (.-class (props #x [:div {:& (assoc m :class [:s :t])}]))
                                      :vector-child   (.-children (props #x [:ul (mapv (fn [i] #x [:li i]) [1 2])]))
                                      :shadowed-local (.-children (props #x [:ul (let [items (for [i items] i)] items)]))
                                      :hiccup-child   (try (props #x [:ul [:li] (identity [:li])]) nil (catch :default e (.-message e)))
                                      :map-child      (try (props #x [:div attrs]) nil (catch :default e (.-message e)))})))
                             (run #js [1 2] {:key \"m\" :tabIndex 1 :className [:p :q]} true {:className \"x\"})"
                            ms)])]
    (stub-jsx-runtime! dir "react")
    (binding [esm/*generated-sources* sources]
      (esm/build {:main 'test.jsxrev :output-dir (str (io/file dir "out"))}))
    (let [r (json/read-str (string/trim (run-node (io/file dir "out" "test" "jsxrev.js"))))]
      (testing "a nil :key is no key, as in Reagent"
        (is (nil? (get r "nil-key"))))
      (is (= "a" (get r "literal-key")))
      (testing "the :key of maps spread, literal or at runtime, is the key argument, not a prop"
        (is (= "n" (get r "nested-key")))
        (is (= "m" (get r "spread-key")))
        (testing "(nil or a JavaScript object spread is no key, not React's \"null\")"
          (is (nil? (get r "spread-nil")))
          (is (nil? (get r "spread-js"))))
        (is (= {"tabIndex" 1 "className" "p q"} (get r "spread-props")))
        (is (= "o" (get r "outer-key-wins"))))
      (testing ":className collections are joined, keyword values are their names"
        (is (= "a b c" (get r "class-vector")))
        (is (= "x y" (get r "class-runtime")))
        (is (= "submit" (get r "keyword-value"))))
      (testing "components get keyword values as keywords, DOM elements their names"
        (is (true? (get r "component-kw")))
        (is (true? (get r "spread-comp-kw")))
        (is (= "submit" (get r "spread-dom-kw"))))
      (testing "qualified keys are their namespace/name, as get reads them"
        (is (= ["ui/size" "ui/variant"] (get r "qualified")))
        (is (= 3 (get r "spread-qual"))))
      (testing ":class, Preact's and Hono's name, is joined and has the tag's classes, without a className"
        (is (= {"class" "a b c"} (get r "class-merged")))
        (is (= "s t" (get r "class-spread"))))
      (testing "vectors of elements are children, the locals let binds aren't the outer ones"
        (is (= 2 (count (get r "vector-child"))))
        (is (= [1 2] (get r "shadowed-local"))))
      (testing "hiccup and maps outside #x fail clearly"
        (is (string/starts-with? (get r "hiccup-child") "A hiccup vector isn't a #x child"))
        (is (string/starts-with? (get r "map-child") "A map isn't a #x child"))))))
(deftest functions-declare-their-locals-with-const-and-let
  (let [dir     (temp-dir)
        sources (into {} [(write-source! dir 'test.decl
                            "(ns test.decl)
                             (deftype T [a] Object (get [this] a))
                             (defn f [x & more]
                               (let [y (inc x)
                                     z (case y 1 :one 2 (let [s \"two\"] s) :other)
                                     n (loop [i 0 acc 0] (if (< i y) (recur (inc i) (+ acc i)) acc))
                                     xs (for [i (range n)] (* i y))]
                                 (letfn [(g [v] (if (pos? v) (g (dec v)) z))]
                                   [y (g 2) n (vec xs) (count more) (.get (T. 1))])))
                             (defn h ([a] a) ([a b & cs] (apply + a b cs)))
                             (js/console.log (pr-str (f 2 :a :b) (h 1) (h 1 2 3)))"
                            (- (System/currentTimeMillis) 60000))])]
    (binding [esm/*generated-sources* sources]
      (esm/build {:main 'test.decl :output-dir (str (io/file dir "out"))}))
    (let [out    (output dir 'test.decl)
          ;; the module's own bindings are module scoped vars: hot reloads and
          ;; defonce assign them
          in-fns (remove #(or (re-find #"^var test\$decl\$" %) (re-find #"No var test" %))
                         (string/split-lines out))]
      (testing "no var in functions"
        (is (not-any? #(re-find #"\bvar " %) in-fns) (string/join "\n" (filter #(re-find #"\bvar " %) in-fns))))
      (testing "loop locals and the locals hoisted from expressions are let, the rest const"
        (is (re-find #"\blet i_\d+ = " out))
        (is (re-find #"\bconst y = " out))
        (is (re-find #"\(function \(x,more\)\{let [^;]+;" out)))
      (testing "case clauses are blocks"
        (is (re-find #"case \(2\):\n\{" out))))
    (is (= "[3 :other 3 [0 3 6] 2 1] 1 6\n"
           (run-node (io/file dir "out" "test" "decl.js"))))))

(deftest letfn-and-var-args-locals-are-declared-once
  (let [dir     (temp-dir)
        sources (into {} [(write-source! dir 'test.decl2
                            "(ns test.decl2)
                             (defn f1 [x] (letfn [(h [] 1)] (h)) (letfn [(h [] (if (pos? x) 2 (h)))] (h)))
                             (letfn [(top [] 1)] (top))
                             (letfn [(top [] 2)] (def t (top)))
                             (defn f3 [] (let [a (letfn [(x [] 1)] (x)) x 2] [a x]))
                             (defn f4 [n] (letfn [(ev? [n] (if (zero? n) true (od? (dec n))))
                                                  (od? [n] (if (zero? n) false (ev? (dec n))))]
                                            (ev? n)))
                             (def f (fn [a & var_args] var_args))
                             (def g (fn ([a] a) ([a & var_args] var_args)))
                             (js/console.log (pr-str (f1 1) t (f3) (f4 4) (f 1 2 3) (g 1 2 3) (g 1)))"
                            (- (System/currentTimeMillis) 60000))])]
    (binding [esm/*generated-sources* sources]
      (esm/build {:main 'test.decl2 :output-dir (str (io/file dir "out"))}))
    (is (= "2 2 [1 2] true (2 3) (2 3) 1\n" (run-node (io/file dir "out" "test" "decl2.js"))))))

(deftest destructuring-js-arrays-reads-them-by-index
  (let [dir     (temp-dir)
        sources (into {} [(write-source! dir 'test.arrd
                            "(ns test.arrd)
                             (defn f []
                               (let [[x y]   #js [3]
                                     [p q]   [4]
                                     [a]     (js/Array.of 5)]
                                 [x (identical? nil y) p q a]))
                             (defn g [] (loop [v #js [1] n 0]
                                          (let [[a] v] (if (< n 1) (recur [9 8] (inc n)) a))))
                             (defn h [^array x] (let [[a] x] a))
                             (defn u [] (let [[a b] #js [js/undefined]] [(identical? js/undefined a) (identical? nil b)]))
                             (js/console.log (pr-str (f) (g) (h [5]) (u)))"
                            (- (System/currentTimeMillis) 60000))])]
    (binding [esm/*generated-sources* sources]
      (esm/build {:main 'test.arrd :output-dir (str (io/file dir "out"))}))
    (let [out (output dir 'test.arrd)]
      (testing "#js [] literals are read by index, past their end as nil"
        (is (re-find #"const x = \(vec__(\d+)\?\.length > 0 \? vec__\1\[0\] : null\);" out))
        (is (re-find #"const y = \(vec__(\d+)\?\.length > 1 \? vec__\1\[1\] : null\);" out)))
      (testing "other values through nth: vectors, other JavaScript calls, loop locals, ^array hints"
        (doseq [l ["p" "a"]]
          (is (re-find (re-pattern (str "const " l " = \\(\\(vec__\\d+\\?\\.cljs\\$core\\$IIndexed")) out) l))
        (is (not (re-find #"\bv\?\.length" out)))
        (is (not (re-find #"\bx\?\.length" out)))))
    (is (= "[3 true 4 nil 5] 9 5 [true true]\n" (run-node (io/file dir "out" "test" "arrd.js"))))))

(deftest locals-munged-alike-one-a-namespace-s-first-segment-are-renamed-apart
  ;; shadow-depth counts a namespace's first segment at every link: file-meta
  ;; (a namespace's) and file_meta (shadowing it, munged alike) would both be
  ;; file_meta__$1 otherwise
  (let [dir     (temp-dir)
        sources (into {} [(write-source! dir 'file-meta.core "(ns file-meta.core) (defn x [] 1)"
                            (- (System/currentTimeMillis) 60000))
                          (write-source! dir 'test.fmeta
                            "(ns test.fmeta (:require [file-meta.core]))
                             (defn f [file-meta] (let [file_meta 2] [file-meta file_meta]))
                             (defn g [file_meta] (let [file-meta 2] [file_meta file-meta]))
                             (defn h [file-meta] (let [r (let [file_meta 2] file_meta)] [file-meta r]))
                             (defn k [file-meta] (let [file_meta 2 file-meta 3] [file-meta file_meta]))
                             (js/console.log (pr-str (f 1) (g 1) (h 1) (k 1) (file-meta.core/x)))"
                            (- (System/currentTimeMillis) 60000))])]
    (binding [esm/*generated-sources* sources]
      (esm/build {:main 'test.fmeta :output-dir (str (io/file dir "out"))}))
    (is (= "[1 2] [1 2] [1 2] [3 2] 1\n" (run-node (io/file dir "out" "test" "fmeta.js"))))))

(deftest fns-with-nuls-in-raw-text-fill-their-declarations
  ;; a #js {} key, js* and comments are emitted as they are: a NUL in them
  ;; isn't the start of a declaration placeholder (emit-fn-body)
  (let [dir     (temp-dir)
        sources (into {} [(write-source! dir 'test.nul
                            "(ns test.nul)
                             (defn f [x] (let [o #js {\"\\u0000\" 1 \"\\u00000\\u0000\" 2}]
                                           [(aget o \"\\u0000\") (aget o \"\\u00000\\u0000\")
                                            (vec (map (fn [y] (+ y (if (pos? y) (let [z 1] z) 0))) x))]))
                             (js/console.log (pr-str (f [1 2])))"
                            (- (System/currentTimeMillis) 60000))])]
    (binding [esm/*generated-sources* sources]
      (esm/build {:main 'test.nul :output-dir (str (io/file dir "out"))}))
    (is (= "[1 2 [2 3]]\n" (run-node (io/file dir "out" "test" "nul.js"))))))

(deftest watch-build-status
  (let [compiled {:type "compiled"}
        failed   (fn [file msg] {:type "error" :message msg :file-key file})
        after    (fn [& steps]
                   (reduce (fn [s [event compiled full?]] (esm/compiled-status s event compiled full?))
                     {:compiling true :errors {}} steps))
        messages #(set (map :message (vals (:errors %))))]
    (testing "a failed compile's error is outstanding"
      (is (= #{"A"} (messages (after [(failed "a.cljs" "A") nil])))))
    (testing "a compile of other files succeeding doesn't fix it"
      (let [s (after [(failed "a.cljs" "A") nil] [compiled ["b.cljs"]])]
        (is (= #{"A"} (messages s)))
        (is (= compiled (:last s)))
        (is (false? (:compiling s)))))
    (testing "a compile of its file does, or of the whole build"
      (is (empty? (messages (after [(failed "a.cljs" "A") nil] [compiled ["b.cljs" "a.cljs"]]))))
      (is (empty? (messages (after [(failed "a.cljs" "A") nil] [compiled [] true])))))
    (testing "each file's error stays until its file compiles, fixed one at a time"
      (let [s (after [(failed "a.cljs" "A") nil] [(failed "b.cljs" "B") nil])]
        (is (= #{"A" "B"} (messages s)))
        (is (= #{"A"} (messages (esm/compiled-status s compiled ["b.cljs"] false))))
        (is (empty? (messages (-> s
                                  (esm/compiled-status compiled ["b.cljs"] false)
                                  (esm/compiled-status compiled ["a.cljs"] false)))))))
    (testing "a dependent's error, which its changed file didn't cause: fixed by compiling the dependent"
      (let [s (after [(failed "b.cljs" "B, a dependent of a.cljs") nil])]
        (is (empty? (messages (esm/compiled-status s compiled ["b.cljs"] false))))))
    (testing "an error without a file, until any compile succeeds"
      (let [s (after [{:type "error" :message "X"} nil])]
        (is (= #{"X"} (messages s)))
        (is (empty? (messages (esm/compiled-status s compiled ["c.cljs"] false))))))))

(deftest self-host-evaluates-forms-in-the-runtime
  ;; :self-host: the compiler in the runtime (cljf.selfhost), cljs.core's
  ;; macros compiled as ClojureScript
  (let [dir     (temp-dir)
        out     (io/file dir "out")
        sources (into {} [(write-source! dir 'test.selfhost
                            "(ns test.selfhost (:require [clojure.string :as str] [goog.string] [goog.crypt.base64 :as b64] [test.selfother]))
                             (defonce state (atom {:n 1}))
                             (defn greet [s] (str \"Hi \" (str/upper-case s)))
                             ;; not in the goog.string shim: the build runs the namespace
                             ;; with the compatibility layer
                             (defn esc [s] (goog.string/caseInsensitiveCompare s s))"
                            (- (System/currentTimeMillis) 60000))
                          (write-source! dir 'test.selfother "(ns test.selfother) (def a 1)"
                            (- (System/currentTimeMillis) 60000))])
        runner  (io/file dir "run.mjs")]
    (binding [esm/*generated-sources* sources]
      (esm/build {:main 'test.selfhost :output-dir (str out) :esm-repl true :self-host true}))
    (testing "cljs.core's macros module parses (.. is a name, not a property path)"
      (is (string/includes? (slurp (io/file out "cljs" "core$macros.js")) "cljs$core$macros$_DOT__DOT_")))
    ;; fetch of the analysis caches from the output directory, as a dev server serves them
    (spit runner
      (str "import fs from 'node:fs';
            import { pathToFileURL } from 'node:url';
            const out = " (pr-str (str (.getCanonicalPath out) "/")) ";
            globalThis.fetch = async (url) => {
              const f = decodeURIComponent(new URL(url).pathname);
              return fs.existsSync(f)
                ? new Response(fs.readFileSync(f), { headers: { 'content-type': 'application/json' } })
                : new Response('', { status: 404, headers: { 'content-type': 'text/html' } });
            };
            globalThis.$CLJS_ESM = { nses: new Map(), root: pathToFileURL(out).href };
            await import(pathToFileURL(out + 'test/selfhost.js').href);
            const res = [];
            for (const f of [// a build's namespace redefined in the page, its analysis
                             // read after: the page's definitions are kept
                             '(ns test.selfother) (defn g [] (+ a 6))',
                             '(g)',
                             '(let [x 1] (-> x inc (* 10)))',
                             '(vec (for [x (range 4) :when (odd? x)] (* x x)))',
                             '(in-ns (quote test.selfhost))',
                             '(greet \"there\")',
                             '(swap! state update :n inc)',
                             '(defn twice [x] (* 2 x))',
                             '(twice (str/index-of \"abc\" \"c\"))',
                             '::k',
                             '(nope 1)',
                             // a falsy form isn't the end of the input
                             'nil (+ 1 2)',
                             'false',
                             // forms read once the ones before them ran
                             '(ns test.sh2 (:require [clojure.string :as s])) [::k ::s/k]',
                             // an error keeps the namespace its form ran in
                             '(in-ns (quote test.sh3)) (throw (js/Error. \"err\"))',
                             '::k',
                             // printing a lazy sequence that throws, throwing nil
                             '(map (fn [_] (throw (js/Error. \"lazy\"))) [1])',
                             '(throw nil)',
                             // namespaces only defined in the page
                             '(ns test.page) (def x 5)',
                             '(ns test.page2 (:require [test.page :as p])) p/x',
                             // a Closure Library member the shim doesn't have
                             '(goog.string/caseInsensitiveCompare \"a\" \"B\")',
                             // a shim cljs.core doesn't use
                             '(in-ns (quote test.selfhost)) (b64/encodeString \"abc\")']) {
              try { res.push(await globalThis.cljs_selfhost_eval(f, { print: true })); }
              catch (e) { res.push('error: ' + e.message); }
            }
            console.log(JSON.stringify(res));"))
    (is (= ["#'test.selfother/g" "7"
            "20" "[1 9]" "nil" "\"Hi THERE\"" "{:n 2}" "#'test.selfhost/twice" "4" ":test.selfhost/k"
            "error: Form not evaluated: 1 warning(s)"
            "3" "false"
            "[:test.sh2/k :clojure.string/k]"
            "error: err" ":test.sh3/k"
            "error: lazy" "error: Unknown error"
            "#'test.page/x" "5"
            "-1" "\"YWJj\""]
           (json/read-str (last (string/split-lines (string/trim (run-node runner)))))))))

(deftest self-host-macros-with-optimize-constants
  ;; the macro modules' constants are inline: the constants module is the
  ;; build's
  (let [dir     (temp-dir)
        out     (io/file dir "out")
        sources (into {} [(write-source! dir 'test.selfconst "(ns test.selfconst (:require [cljf.selfhost])) (def k :a)"
                            (- (System/currentTimeMillis) 60000))])
        runner  (io/file dir "run.mjs")]
    (binding [esm/*generated-sources* sources]
      (esm/build {:main 'test.selfconst :output-dir (str out) :esm-repl true :self-host true :optimize-constants true}))
    (is (not (string/includes? (slurp (io/file out "cljs" "core$macros.js")) "constants.js")))
    (spit runner
      (str "import fs from 'node:fs';
            import { pathToFileURL } from 'node:url';
            const out = " (pr-str (str (.getCanonicalPath out) "/")) ";
            globalThis.fetch = async (url) => {
              const f = decodeURIComponent(new URL(url).pathname);
              return fs.existsSync(f)
                ? new Response(fs.readFileSync(f), { headers: { 'content-type': 'application/json' } })
                : new Response('', { status: 404, headers: { 'content-type': 'text/html' } });
            };
            globalThis.$CLJS_ESM = { nses: new Map(), root: pathToFileURL(out).href };
            await import(pathToFileURL(out + 'test/selfconst.js').href);
            console.log(JSON.stringify([await globalThis.cljs_selfhost_eval('(-> 1 inc (* 10) (vector :b))', { print: true })]));"))
    (is (= ["[20 :b]"] (json/read-str (last (string/split-lines (string/trim (run-node runner)))))))))

(deftest webmcp-registers-the-self-hosted-compilers-tools
  ;; cljf.webmcp with a stub of WebMCP's document.modelContext, its tools
  ;; called as an agent would
  (let [dir     (temp-dir)
        out     (io/file dir "out")
        sources (into {} [(write-source! dir 'test.webmcp
                            "(ns test.webmcp \"Tools' test.\" (:require [cljf.webmcp] [clojure.string]))
                             (defn greet \"Greets.\" [s] (str \"Hi \" s))"
                            (- (System/currentTimeMillis) 60000))])
        runner  (io/file dir "run.mjs")]
    (binding [esm/*generated-sources* sources]
      (esm/build {:main 'test.webmcp :output-dir (str out) :esm-repl true :self-host true}))
    (spit runner
      (str "import fs from 'node:fs';
            import { pathToFileURL } from 'node:url';
            const out = " (pr-str (str (.getCanonicalPath out) "/")) ";
            globalThis.fetch = async (url) => {
              const f = decodeURIComponent(new URL(url).pathname);
              return fs.existsSync(f)
                ? new Response(fs.readFileSync(f), { headers: { 'content-type': 'application/json' } })
                : new Response('', { status: 404, headers: { 'content-type': 'text/html' } });
            };
            globalThis.$CLJS_ESM = { nses: new Map(), root: pathToFileURL(out).href };
            const tools = new Map();
            globalThis.document = { modelContext: {
              registerTool(t, { signal }) {
                if (tools.has(t.name)) return Promise.reject(new Error('taken'));
                tools.set(t.name, t);
                signal.addEventListener('abort', () => tools.delete(t.name));
                return Promise.resolve();
              } } };
            await import(pathToFileURL(out + 'test/webmcp.js').href);
            const webmcp = await import(pathToFileURL(out + 'cljf/webmcp.js').href);
            const unregister = webmcp.register_BANG_();
            const names = [...tools.keys()];
            const call = async (n, input) => JSON.parse(await tools.get(n).execute(input, {}));
            const res = { names,
              eval: await call('cljs_eval', { code: '(println \"out\") (in-ns (quote test.webmcp)) (greet \"there\")' }),
              limited: await call('cljs_eval', { code: '(range 60)' }),
              unlimited: await call('cljs_eval', { code: '(range 60)', print_length: null }),
              warned: await call('cljs_eval', { code: '(nope)' }),
              doc: await call('cljs_doc', { symbol: 'greet', ns: 'test.webmcp' }),
              docAlias: await call('cljs_doc', { symbol: 'clojure.string/join' }),
              docSpecial: await call('cljs_doc', { symbol: 'if' }),
              docNone: await call('cljs_doc', { symbol: 'nope' }),
              apropos: await call('cljs_apropos', { query: 'GREE' }),
              nsInfo: await call('cljs_ns_info', { ns: 'test.webmcp' }),
              expand: await call('cljs_macroexpand', { form: '(when x y)', mode: 'macroexpand-1' }),
              nses: await call('cljs_namespaces', { prefix: 'test.' }) };
            unregister();
            res.after = tools.size;
            console.log(JSON.stringify(res));"))
    (let [r (json/read-str (last (string/split-lines (string/trim (run-node runner)))))]
      (is (= ["cljs_eval" "cljs_doc" "cljs_apropos" "cljs_ns_info" "cljs_macroexpand" "cljs_namespaces"] (get r "names")))
      (testing "eval: the value, the output, the namespace after the forms"
        (is (= {"ns" "test.webmcp" "value" "\"Hi there\"" "out" "out\n"} (get r "eval"))))
      (testing "eval: print_length 50 unless given, null for none"
        (is (string/ends-with? (get-in r ["limited" "value"]) "49 ...)"))
        (is (string/ends-with? (get-in r ["unlimited" "value"]) "58 59)")))
      (testing "eval: warnings, the form not evaluated"
        (is (= "Form not evaluated: 1 warning(s)" (get-in r ["warned" "error"])))
        (is (string/includes? (get-in r ["warned" "warnings" 0 "message"]) "nope")))
      (testing "doc"
        (is (= {"name" "test.webmcp/greet" "kind" "var" "arglists" ["[s]"] "doc" "Greets."} (get r "doc")))
        (is (= "clojure.string/join" (get-in r ["docAlias" "name"])))
        (is (= "special form" (get-in r ["docSpecial" "kind"])))
        (is (contains? (get r "docNone") "error")))
      (testing "apropos, ns_info, namespaces"
        (is (= ["test.webmcp/greet"] (get-in r ["apropos" "matches"])))
        (is (= "Tools' test." (get-in r ["nsInfo" "doc"])))
        (is (= [{"name" "greet" "arglists" ["[s]"] "doc" "Greets."}] (get-in r ["nsInfo" "publics"])))
        (is (= ["test.webmcp"] (get-in r ["nses" "namespaces"]))))
      (testing "macroexpand"
        (is (= "(if x (do y))" (get-in r ["expand" "expansion"]))))
      (testing "unregistering"
        (is (= 0 (get r "after")))))))

(deftest self-host-evaluates-jsx-literals-and-provided-modules
  ;; cljf.jsx's macros compiled as ClojureScript, npm modules the page
  ;; provides (cljf.selfhost/provide-module!)
  (let [dir     (temp-dir)
        out     (io/file dir "out")
        sources (into {} [(write-source! dir 'test.selfjsx
                            "(ns test.selfjsx (:require [cljf.jsx] [cljf.selfhost]))"
                            (- (System/currentTimeMillis) 60000))])
        runner  (io/file dir "run.mjs")]
    (stub-jsx-runtime! dir "react")
    (binding [esm/*generated-sources* sources]
      (esm/build {:main 'test.selfjsx :output-dir (str out) :esm-repl true :self-host true}))
    (testing "cljf.jsx's macros module, and its analysis where the self-hosted compiler fetches it"
      (is (.exists (io/file out "cljf" "jsx$macros.js")))
      (is (.exists (io/file out "cljf" "jsx$macros.cljc.cache.json")))
      (is (not (.exists (io/file out "cljf" "jsx.cljc.cache.json")))))
    (spit runner
      (str "import fs from 'node:fs';
            import { pathToFileURL } from 'node:url';
            const out = " (pr-str (str (.getCanonicalPath out) "/")) ";
            globalThis.fetch = async (url) => {
              const f = decodeURIComponent(new URL(url).pathname);
              return fs.existsSync(f)
                ? new Response(fs.readFileSync(f), { headers: { 'content-type': 'application/json' } })
                : new Response('', { status: 404, headers: { 'content-type': 'text/html' } });
            };
            globalThis.$CLJS_ESM = { nses: new Map(), root: pathToFileURL(out).href };
            await import(pathToFileURL(out + 'test/selfjsx.js').href);
            const sh = await import(pathToFileURL(out + 'cljf/selfhost.js').href);
            sh.provide_module_BANG_('lib', { twice: (x) => 2 * x });
            const res = [];
            for (const f of ['(.-length #js [#x [:b]])',
                             '(js/JSON.stringify #x [:div.a {:onClick identity :data-n 1} (for [i [1 2]] #x [:i {:key i} i])])',
                             '(defn Hi [{:keys [n]}] #x [:<> [:b \"Hi \" n]])',
                             '(js/JSON.stringify #js [(.-props #x [Hi {:n 1}]) (Hi #js {:n 2})])',
                             '(ns app.lib (:require [\"lib\" :as lib]))',
                             '(lib/twice 21)',
                             '(ns app.nope (:require [\"nope\" :as nope]))',
                             // the macros' arities are checked, from their analysis
                             '(cljf.jsx/x [:p] [:p])']) {
              try { res.push(await globalThis.cljs_selfhost_eval(f, { print: true })); }
              catch (e) { res.push('error: ' + e.message); }
            }
            console.log(JSON.stringify(res));"))
    (let [[in-js el defn' type ns' v nope arity] (json/read-str (last (string/split-lines (string/trim (run-node runner)))))]
      (testing "#x in a #js literal, the first form with #x"
        (is (= "1" in-js)))
      (testing "#x in a namespace without cljf.jsx, which requires it"
        (is (= (pr-str "{\"runtime\":\"react\",\"type\":\"div\",\"key\":null,\"props\":{\"data-n\":1,\"className\":\"a\",\"children\":[{\"runtime\":\"react\",\"type\":\"i\",\"key\":\"1\",\"props\":{\"children\":1}},{\"runtime\":\"react\",\"type\":\"i\",\"key\":\"2\",\"props\":{\"children\":2}}]}}")
               el)))
      (testing "components"
        (is (= "#'cljs.user/Hi" defn'))
        (is (= (pr-str "[{\"n\":1},{\"runtime\":\"react\",\"type\":\"react-Fragment\",\"key\":null,\"props\":{\"children\":{\"runtime\":\"react\",\"type\":\"b\",\"key\":null,\"props\":{\"children\":[\"Hi \",2]}}}}]") type)))
      (testing "a provided npm module"
        (is (= "nil" ns'))
        (is (= "42" v)))
      (testing "other npm modules"
        (is (string/starts-with? nope "error: npm module nope isn't in the page")))
      (testing "#x's arity"
        (is (re-find #"(?i)wrong number of args" arity) arity)))))

(deftest closure-library-shims
  (let [dir     (temp-dir)
        sources (into {} [(write-source! dir 'test.s
                            "(ns test.s
                               (:require [goog.crypt :as crypt]
                                         [goog.crypt.base64 :as base64]
                                         [goog.crypt.Sha256]
                                         [goog.math.Long]
                                         [goog.async.nextTick]
                                         [goog.date :as date]
                                         [goog.date.UtcDateTime]
                                         [goog.date.Interval]
                                         [goog.date.duration :as duration]
                                         [goog.net.ErrorCode]
                                         [goog.Uri]
                                         [goog.Uri.QueryData]
                                         [goog.events.EventType])
                               (:import [goog.string StringBuffer]
                                        [goog.date Date]
                                        [goog.net EventType XhrIo Cookies]))
                             (defprotocol Day (day-of [d]))
                             (extend-type Date Day (day-of [d] (.getUTCDate d)))
                             (let [sha (goog.crypt.Sha256.)]
                               (.update sha (crypt/stringToUtf8ByteArray \"abc\"))
                               (goog.async.nextTick
                                 #(js/console.log
                                    (crypt/byteArrayToHex (.digest sha))
                                    (base64/encodeByteArray (crypt/stringToUtf8ByteArray \"abc\")
                                      base64/Alphabet.WEBSAFE_NO_PADDING)
                                    (str (.add (goog.math.Long/fromBits 1 1) (goog.math.Long/getOne)))
                                    (str (.append (StringBuffer. \"a\") \"b\"))
                                    (let [t (goog.date.UtcDateTime/fromIsoString \"2026-11-27T13:45:10Z\")]
                                      (.add t (goog.date.Interval. goog.date.Interval/DAYS 5))
                                      (str (.toUTCIsoString t true) \",\" (day-of t) \",\" (date/isLeapYear 2024)))
                                    (duration/format 90060000)
                                    (let [c (Cookies. #js {:cookie \"a=1; b=2\"})]
                                      (str (.get c \"b\") (.getCount c)))
                                    (.getLastErrorCode (XhrIo.))
                                    XhrIo.ResponseType.BLOB
                                    EventType.COMPLETE
                                    goog.net.ErrorCode.ABORT
                                    (str (.resolve (goog.Uri/parse \"http://a.com/b/c?x=1\") (goog.Uri. \"../d?y=2#f\")))
                                    (str (goog.Uri.QueryData/createFromMap #js {:a 1 :b \"x y\"}))
                                    (uri? (goog.Uri. \"x\"))
                                    (goog.Uri/haveSameDomain \"http://a.com/x\" \"http://a.com/y\")
                                    ;; a shim as a value, js/ references
                                    (get (js->clj goog.events.EventType) \"CLICK\")
                                    (str (js/goog.Uri. \"http://b.com\"))
                                    (instance? js/goog.math.Long (goog.math.Long/getOne))
                                    ;; set! of a shim's member, as of a Closure Library namespace's
                                    (with-redefs [base64/encodeByteArray (fn [_] \"redef\")]
                                      (base64/encodeByteArray #js [1])))))"
                            (- (System/currentTimeMillis) 60000))])]
    (build! dir sources 'test.s)
    (testing "classes' namespaces and their statics are their parents' shims'"
      (is (not (.exists (io/file dir "out" "goog-lib"))))
      (is (= (str "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad YWJj 4294967298 ab "
                  "2026-12-02T13:45:10,2,true 1 day 1 hour 1 minute 22 0 blob complete 7 "
                  "http://a.com/d?y=2#f a=1&b=x%20y true true click http://b.com true redef")
             (string/trim (run-node (io/file dir "out" "test" "s.js"))))))
    (testing "the shims' declarations are beside them"
      (is (every? #(.exists (io/file dir "out" %)) ["goog.d.ts" "goog/math.d.ts" "goog/Uri.d.ts" "goog/net.d.ts"
                                                    "goog/date.d.ts" "com/cognitect/transit-js.d.ts"
                                                    "com/cognitect/transit.d.ts"])))))

(deftest transit-shim
  (let [dir     (temp-dir)
        sources (into {} [(write-source! dir 'test.t
                            "(ns test.t
                               (:require [cognitect.transit :as t]))
                             (let [r (t/reader :json)
                                   s \"[\\\"~i9007199254740993\\\",\\\"~u531a379e-31bb-4ce1-8690-158dceb64be6\\\",[\\\"~#point\\\",[1,2]]]\"
                                   a (t/read r s)
                                   b (t/read r s)]
                               (js/console.log (= (first a) (first b)) (= (hash (first a)) (hash (first b)))
                                 (= a b) (str (first a)) (t/tagged-value? (nth a 2))
                                 (t/write (t/writer :json) {:x #{1} :y [1.5 nil]})))"
                            (- (System/currentTimeMillis) 60000))])]
    (build! dir sources 'test.t)
    (testing "transit-js is a shim whose large integers are cljs.core's goog.math.Long"
      (is (not (.exists (io/file dir "out" "goog-lib"))))
      (is (= "true true true 9007199254740993 true [\"^ \",\"~:x\",[\"~#set\",[1]],\"~:y\",[1.5,null]]"
             (string/trim (run-node (io/file dir "out" "test" "t.js"))))))))

(deftest closure-library-beside-shims
  (let [dir     (temp-dir)
        sources (into {} [(write-source! dir 'test.b
                            "(ns test.b
                               (:require [goog.async.nextTick]
                                         [goog.async.Delay]
                                         [goog.net.XhrManager]
                                         [goog.events.EventType])
                               (:import [goog.net XhrManager XhrIo]
                                        [goog.events EventType]))
                             (goog.async.nextTick
                               #(js/console.log (some? (goog.async.Delay. identity 10)) (some? (XhrManager.))
                                  (some? (XhrIo.)) EventType.CLICK (count (js->clj EventType))))"
                            (- (System/currentTimeMillis) 60000))])]
    (build! dir sources 'test.b)
    (testing "Closure Library classes under shimmed namespaces (goog.async, goog.net) are the Closure Library's"
      (is (= "true true true click 162"
             (string/trim (run-node (io/file dir "out" "test" "b.js"))))))))

(def ^:private test-tsc
  "tsc of CLJF_TEST_NODE_MODULES (a node_modules with TypeScript), nil without."
  (some (fn [bin] (some-> (System/getenv "CLJF_TEST_NODE_MODULES") (io/file "typescript" "bin" bin)
                    (#(when (.exists ^File %) (.getPath ^File %)))))
    ["tsc" "tsc6"]))

(deftest ts-check
  (if-not test-tsc
    (println "ts-check skipped: no TypeScript (set CLJF_TEST_NODE_MODULES)")
    (let [dir      (temp-dir)
          src      (doto (io/file dir "src") .mkdirs)
          sources  (into {} [(write-source! src 'test.ts
                               "(ns test.ts
                                  (:require [goog.Uri]
                                            [goog.string :as gstr]
                                            [\"my-pkg\" :as my-pkg] [\"my-pkg\" :default my-default] [test.ts-lib :as lib])
                                  (:import [goog.net XhrIo]))
                                (defrecord R [a])
                                (defn f [s]
                                  (let [u (goog.Uri/parse s)
                                        x (XhrIo.)]
                                    (.setTimeoutInterval x \"1s\")
                                    (gstr/padNumber 1 2 3 4)
                                    (set! (.-class (.createElement js/document \"a\")) \"c\")
                                    (assoc (->R 1) :b (map inc [(.getPort u)]))
                                    (my-pkg/hi \"x\")
                                    (js/Analytics.track 1)
                                    (.nope ^js u)
                                    (let [^js a (.createElement js/document \"a\")] (.nope a))
                                    (let [r (my-pkg/hi 1)] (.nope r))
                                    (.setAttribute (.createElement js/document \"a\") \"role\" :button)
                                    (.addEventListener js/document \"click\" identity {:passive true})
                                    (js/Promise.all [(.toUpperCase (str 1)) (.toFixed (count [1]) 2)])
                                    (.setAttribute (.createElement js/document \"a\") (name :x) (keys {:a 1}))
                                    (.focus (.querySelector js/document \"a\") (assoc {} :preventScroll true))
                                    (set! (.-title js/document) (pr-str (.-message (ex-info (name :x) {}))))
                                    (set! (.-title js/document) (.toUpperCase (not-empty \"abc\")))
                                    (.then (js/Promise.resolve 1) (map inc))
                                    (js/console.log (.-state (atom 1)) (.-key (first {:a 1})))
                                    (lib/hi2 \"x\")
                                    (lib/hi2 1)
                                    (lib/hi3 1)
                                    (lib/dflt2 \"x\")
                                    (lib/sub-f \"x\")
                                    (lib/rel-f \"x\")
                                    (.toFixed (lib/label 1) 2)
                                    (.toUpperCase (lib/size \"x\"))
                                    (.getDomain u)))"
                               (- (System/currentTimeMillis) 60000))
                             ;; a def of an npm module's function, typed by it
                             ;; in other namespaces, and called directly
                             (write-source! src 'test.ts-lib
                               "(ns test.ts-lib (:require [\"my-pkg\" :as my-pkg] [test.ts-ext]
                                                         [\"my-pkg2\" :default dflt] [\"my-pkg2$sub\" :as sub] [\"./rel.js\" :as rel]))
                                (def hi2 my-pkg/hi)
                                (def ^js hi3 my-pkg/hi)
                                (def dflt2 dflt)
                                (defn label [x] (str x))
                                (defn size [x] (count x))
                                (def sub-f sub/f)
                                (def rel-f rel/f)"
                               (- (System/currentTimeMillis) 60000))
                             ;; a library's (not of the source directories),
                             ;; whose globals the project may not declare
                             (write-source! (doto (io/file dir "lib") .mkdirs) 'test.ts-ext
                               "(ns test.ts-ext) (def p js/undeclaredGlobal)"
                               (- (System/currentTimeMillis) 60000))])
          ts       (doto (io/file dir "ts") .mkdirs)
          _        (spit (io/file ts "globals.d.ts") "declare const Analytics: { track(event: string): void };\n")
          _        (spit (io/file ts "my-pkg.ts") "export function hi(n: number): string { return String(n); }\n")
          _        (spit (io/file ts "my-pkg2.ts")
                     (str "export default function (n: number): string { return String(n); }\n"
                          "export const sub = { f(n: number): string { return String(n); } };\n"))
          _        (spit (io/file src "rel.js") "/** @param {number} n */\nexport function f(n) { return n; }\n")
          _        (spit (io/file ts "tsconfig.json")
                     "{\"compilerOptions\": {\"paths\": {\"my-pkg\": [\"./my-pkg.ts\"], \"my-pkg2\": [\"./my-pkg2.ts\"]}}, \"include\": [\"globals.d.ts\"]}")
          warnings (atom [])]
      (binding [esm/*generated-sources* sources
                ana/*cljs-warning-handlers* [(fn [type env extra]
                                               (when (= :ts-check type)
                                                 (swap! warnings conj [(:line env) (:message extra)])))]]
        (esm/build {:main 'test.ts :output-dir (str (io/file dir "out")) :watch-dirs [(str src)]
                    :ts-check {:tsc test-tsc :tsconfig (str (io/file ts "tsconfig.json"))}}))
      (testing "interop TypeScript types fails at its line, ClojureScript (records, core fns) and ^js
                locals don't (a local of an npm call's result does), keywords and maps aren't strings or options
                objects (vectors are iterables, str a string), a def of an npm function is typed
                by it in other namespaces (lib/hi2, of a default export, a sublib or a relative JavaScript
                file too, not a ^js one, nor a library's), a project function's call is of its
                inferred string or number result (lib/label, lib/size), with :tsconfig's paths and declarations; a missing default export fails at
                its import (no ClojureScript line)"
        (is (= [[nil "TS1192"] [10 "TS2345"] [11 "TS2554"] [12 "TS2339"] [14 "TS2345"] [15 "TS2345"] [18 "TS2339"] [19 "TS2345"] [20 "TS2769"] [22 "TS2345"] [23 "TS2559"] [28 "TS2345"] [31 "TS2345"] [32 "TS2345"] [33 "TS2345"] [34 "TS2551"] [35 "TS2339"]]
               (mapv (fn [[line message]] [line (re-find #"TS\d+" message)]) (sort @warnings))))
        (testing "with a null this, as other calls, which only the check's copy calls directly"
          (is (re-find #"\.hi2\.call\(/\* cljf-ts-call \*/ null,\"x\"\)" (slurp (io/file dir "out" "test" "ts.js"))))))
      (testing ":warnings {:ts-check :error} reports every diagnostic, then fails the build"
        (reset! warnings [])
        (binding [esm/*generated-sources* sources
                  ana/*cljs-warning-handlers* (conj ana/*cljs-warning-handlers*
                                                (fn [type env extra]
                                                  (when (= :ts-check type)
                                                    (swap! warnings conj [(:line env) (:message extra)]))))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #":ts-check: 17 TypeScript errors"
                (esm/build {:main 'test.ts :output-dir (str (io/file dir "out")) :watch-dirs [(str src)]
                            :warnings {:ts-check :error}
                            :ts-check {:tsc test-tsc :tsconfig (str (io/file ts "tsconfig.json"))}}))))
        (is (= 17 (count @warnings))))
      (testing "under :error, a tsc that fails without diagnostics, or with one of no file, fails the build"
        (reset! warnings [])
        (binding [esm/*generated-sources* sources
                  ana/*cljs-warning-handlers* [(fn [type _ extra]
                                                 (when (= :ts-check type)
                                                   (swap! warnings conj (:message extra))))]]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #":ts-check: \S*/false failed"
                (esm/build {:main 'test.ts :output-dir (str (io/file dir "out")) :watch-dirs [(str src)]
                            :warnings {:ts-check :error} :ts-check {:tsc "/bin/false"}})))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #":ts-check: \d+ TypeScript errors"
                (esm/build {:main 'test.ts :output-dir (str (io/file dir "out")) :watch-dirs [(str src)]
                            :warnings {:ts-check :error}
                            :ts-check {:tsc test-tsc :tsconfig (str (io/file ts "missing.json"))}})))
          (is (some #(re-find #"^TS5083 Cannot read file" %) @warnings))))
      (testing "otherwise, a tsc that fails or doesn't start is a warning"
        (binding [esm/*generated-sources* sources]
          (doseq [tsc ["/bin/false" (str (io/file dir "no-tsc"))]]
            (is (= "WARNING: :ts-check:"
                   (subs (with-out-str
                           (binding [*err* *out*]
                             (esm/build {:main 'test.ts :output-dir (str (io/file dir "out")) :watch-dirs [(str src)]
                                         :ts-check {:tsc tsc}})))
                         0 19))
                tsc)))))))

(deftest ts-check-no-js-hints
  (if-not test-tsc
    (println "ts-check-no-js-hints skipped: no TypeScript (set CLJF_TEST_NODE_MODULES)")
    (let [dir      (temp-dir)
          src      (doto (io/file dir "src") .mkdirs)
          sources  (into {} [(write-source! src 'test.hints
                               "(ns test.hints (:require [test.hints-lib]))
                                (defn f [^js a b]
                                  (let [s \"^js in a string \\\" ^js\"
                                        r #\"\\^js\"
                                        c \\^
                                        ^js/HTMLElement el b
                                        ^jsx y 1]
                                    ;; ^js in a comment
                                    [s r c el y (.-x ^js a)]))
                                #_(.-y ^js a) (comment (.-z ^js a))
                                (defn g [^js b] b)"
                               (- (System/currentTimeMillis) 60000))
                             ;; a library's (not of the source directories)
                             (write-source! (doto (io/file dir "lib") .mkdirs) 'test.hints-lib
                               "(ns test.hints-lib) (defn g [^js a] (.-x a))"
                               (- (System/currentTimeMillis) 60000))])
          warnings (atom [])
          build    #(binding [esm/*generated-sources* sources
                              ana/*cljs-warning-handlers* [(fn [type env extra]
                                                             (when (= :ts-check type)
                                                               (swap! warnings conj [(:line env) (:column env) (:message extra)])))]]
                      (reset! warnings [])
                      (esm/build {:main 'test.hints :output-dir (str (io/file dir "out")) :watch-dirs [(str src)]
                                  :ts-check (merge {:tsc test-tsc} %)})
                      (sort @warnings))]
      (testing ":no-js-hints reports the source directories' ^js and ^js/Type hints where they're written,
                not in strings, regexes, comments or character literals, nor ^jsx, nor in #_ forms or comment
                bodies, which aren't compiled"
        (is (= [[2 42 "^js"] [6 41 "^js"] [9 54 "^js"] [11 42 "^js"]]
               (mapv (fn [[line column message]] [line column (re-find #"^\^js" message)]) (build {:no-js-hints true})))))
      (testing "without it, they're any, as before"
        (is (= [] (build {})))))))

(deftest ts-check-maps-and-lookups
  (if-not test-tsc
    (println "ts-check-maps-and-lookups skipped: no TypeScript (set CLJF_TEST_NODE_MODULES)")
    (let [dir      (temp-dir)
          src      (doto (io/file dir "src") .mkdirs)
          items    (fn [loading]
                     (str "(ns test.mitems (:require [test.mdb :as db]))
                           (defalias Item {:item-id uuid :title string})
                           (extend-map db/AppDb {::items [map uuid Item] ::scores [map keyword number]})
                           (extend-map db/AppDb {::loading? " loading "})
                           (extend-map db/Closed {::extra string})
                           (defn items [^[db/AppDb] db] (::items db))
                           (defn item [^[ret items] is id] (get is id))
                           (defn title [^[db/AppDb] db id] (:title (item (items db) id)))
                           (defn user-name [^[db/AppDb] {:keys [user]}] (get-in user [:name]))
                           (defn f [^[db/AppDb] db ^[db/Closed] c id ^[or [map string number] [map string string]] u]
                             (.toUpperCase (user-name db))
                             (.toFixed (user-name db) 1)
                             (.toUpperCase (title db id))
                             (.toFixed (::loading? db) 1)
                             (:whatever db)
                             (:whatever c)
                             (.toUpperCase (::extra c))
                             (assoc db ::loading? 1)
                             (assoc (items db) id {:item-id id :title \"t\"})
                             (assoc (items db) id 1)
                             (assoc (items db) :k {:item-id id :title \"t\"})
                             (assoc (::scores db) :k 1)
                             (assoc-in (::scores db) [:x :y] 1)
                             (assoc u \"a\" 1))
                           (defn title-or [^[ret item] i] (if i (:title i) \"none\"))
                           (defn g [] (.toUpperCase (title-or nil)))
                           (defn h [^[or [map string number] [map number number]] u] (assoc u \"a\" 1))"))
          warnings (atom [])
          ;; ms: when the sources were modified, or a map of each's
          build    (fn [sources ms]
                     (reset! warnings [])
                     (binding [esm/*generated-sources* (into {} (map (fn [[ns s]] (write-source! src ns s (get ms ns ms))))
                                                         sources)
                               ana/*cljs-warning-handlers* [(fn [type env extra]
                                                              (when (= :ts-check type)
                                                                (swap! warnings conj [ana/*cljs-file* (:line env) (:message extra)])))]]
                       (esm/build {:main ['test.mitems 'test.muse] :output-dir (str (io/file dir "out")) :watch-dirs [(str src)]
                                   :ts-check {:tsc test-tsc :strict-null true}}))
                     (mapv (fn [[file line message]] [(.getName (io/file (str file))) line (re-find #"TS\d+" message)])
                       (sort-by (juxt (comp str first) second) @warnings)))
          sources  {'test.mdb  "(ns test.mdb)
                                (defmap AppDb)
                                (defmap Closed {:base number})
                                (extend-map AppDb {:user {:name string}})"
                    ;; of the extension of a namespace it doesn't require
                    'test.muse "(ns test.muse (:require [test.mdb :as db]))
                                (defn g [^[db/AppDb] d] (.toFixed (:test.mitems/loading? d) 1))"}
          ms       (- (System/currentTimeMillis) 60000)]
      (testing "a defmap is its base's keys and those each namespace's extend-maps add (twice too), an open base's
                other keys any and a closed one's failing. A [map K V]'s lookups are a V or nil and its assoc checks
                the key and value (a union's against each map's, assoc-in's inner maps too), [ret f] (not nil where tested) is f's result, and an untagged function's result is inferred through keyword
                lookups, get, get-in and destructuring of typed values"
        (is (= [["test_mitems.cljs" 12 "TS2551"] ["test_mitems.cljs" 13 "TS2531"] ["test_mitems.cljs" 14 "TS2339"]
                ["test_mitems.cljs" 16 "TS2345"] ["test_mitems.cljs" 18 "TS2345"] ["test_mitems.cljs" 20 "TS2345"]
                ["test_mitems.cljs" 21 "TS2345"] ["test_mitems.cljs" 23 "TS2345"] ["test_mitems.cljs" 24 "TS2345"]
                ["test_mitems.cljs" 27 "TS2345"] ["test_muse.cljs" 2 "TS2339"]]
               (build (assoc sources 'test.mitems (items "boolean")) ms))))
      (testing "changing an extension retypes the map in the namespaces that don't require the extending one"
        (is (= [["test_mitems.cljs" 12 "TS2551"] ["test_mitems.cljs" 13 "TS2531"] ["test_mitems.cljs" 16 "TS2345"]
                ["test_mitems.cljs" 20 "TS2345"] ["test_mitems.cljs" 21 "TS2345"] ["test_mitems.cljs" 23 "TS2345"]
                ["test_mitems.cljs" 24 "TS2345"] ["test_mitems.cljs" 27 "TS2345"]]
               ;; only test.mitems modified
               (build (assoc sources 'test.mitems (items "number"))
                      {'test.mdb ms 'test.muse ms 'test.mitems (System/currentTimeMillis)}))))
      (testing "extend-map takes a defmap's name"
        (is (= "extend-map Nope: Nope isn't a defmap's name"
               (try (build (assoc sources 'test.mitems "(ns test.mitems) (extend-map Nope {:a number})")
                           (+ (System/currentTimeMillis) 1000))
                    nil
                    (catch Exception e
                      (some #(re-find #"extend-map [^\n]*name" (str (ex-message %)))
                        (take-while some? (iterate ex-cause e)))))))))))

(deftest ts-check-ret-tags
  (if-not test-tsc
    (println "ts-check-ret-tags skipped: no TypeScript (set CLJF_TEST_NODE_MODULES)")
    (let [dir      (temp-dir)
          src      (doto (io/file dir "src") .mkdirs)
          warnings (atom [])
          build    (fn [sources ms]
                     (reset! warnings [])
                     (binding [esm/*generated-sources* (into {} (map (fn [[ns s]] (write-source! src ns s (get ms ns)))) sources)
                               ana/*cljs-warning-handlers* [(fn [type env extra]
                                                              (when (= :ts-check type)
                                                                (swap! warnings conj [ana/*cljs-file* (:line env) (:message extra)])))]]
                       (esm/build {:main ['test.rc] :output-dir (str (io/file dir "out")) :watch-dirs [(str src)]
                                   :ts-check {:tsc test-tsc}}))
                     (mapv (fn [[file line message]] [(.getName (io/file (str file))) line (re-find #"TS\d+" message)])
                       (sort-by (juxt (comp str first) second) @warnings)))
          ra       #(str "(ns test.ra) (defn f ^[" % "] [x] x)")
          sources  {'test.rb "(ns test.rb (:require [test.ra :as a]))
                              (defn g [^[ret a/f] x] x)
                              (defalias R [ret a/f])
                              (defn s [^[ret s] x] x)"
                    ;; of a/f's result through test.rb's tags, not requiring test.ra
                    'test.rc "(ns test.rc (:require [test.rb :as b]))
                              (defn h [^[b/R] r]
                                (.toFixed (b/g nil) 1)
                                (.toUpperCase (b/g nil))
                                (.toFixed r 1)
                                (.toFixed (b/s 1) 1))"}
          ms       (- (System/currentTimeMillis) 60000)]
      ;; a [ret f] in f's own result type is any
      (testing "[ret f] is f's result type in the namespaces using the tags naming it"
        (is (= [["test_rc.cljs" 3 "TS2551"] ["test_rc.cljs" 5 "TS2551"]]
               (build (assoc sources 'test.ra (ra "string")) {'test.ra ms 'test.rb ms 'test.rc ms}))))
      (testing "changing f's result type rechecks them"
        (is (= [["test_rc.cljs" 4 "TS2339"]]
               (build (assoc sources 'test.ra (ra "number"))
                      {'test.ra (System/currentTimeMillis) 'test.rb ms 'test.rc ms})))))))

(deftest ts-check-inferred-returns
  (if-not test-tsc
    (println "ts-check-inferred-returns skipped: no TypeScript (set CLJF_TEST_NODE_MODULES)")
    (let [dir      (temp-dir)
          src      (doto (io/file dir "src") .mkdirs)
          sources  (into {} [(write-source! src 'test.infer-lib
                               "(ns test.infer-lib)
                                (defalias C HTMLCanvasElement)
                                (defn canvas ^[C] [] (.createElement js/document \"canvas\"))
                                (defn maybe-canvas ^[? C] [x] (when x (canvas)))"
                               (- (System/currentTimeMillis) 60000))
                             (write-source! src 'test.infer
                               "(ns test.infer (:require [test.infer-lib :as lib]))
                                (defn el [] (let [c (lib/canvas)] c))
                                (defn el-or-nil [x] (when x (lib/canvas)))
                                (defn mode [x] (if x :light :dark))
                                (defn local [^[HTMLCanvasElement] c] (do (js/console.log c) c))
                                (defn thrown [x] (if x (lib/canvas) (throw (js/Error. \"no\"))))
                                (defn untyped [x] (if x (lib/canvas) (get x :a)))
                                (defn f []
                                  (.getContext (el) 1)
                                  (.getContext (el-or-nil true) 1)
                                  (js/parseInt (mode true))
                                  (.nope (local nil))
                                  (.getContext (thrown true) 1)
                                  (.nope (untyped 1)))
                                (defn len ^[number] [^[string] s] (count s)) (defn up ^[string] [^[string] s] (.toUpperCase s))
                                (defn only-num ^[number] [^[number] n] n)
                                (defn g1 [^[string] s k] (cond-> s (= k 1) len (= k 2) up))
                                (defn g2 [^[string] s k] (cond-> s (= k 1) up (= k 2) only-num))
                                (defn g3 [k] (let [s (up \"a\")] (cond-> s (= k 1) up (= k 2) only-num)))
                                (defn g4 [^[string] s k] (cond-> (if k (up s) s) (= k 1) len (= k 2) up))"
                               (- (System/currentTimeMillis) 60000))
                             ;; with :strict-null
                             (write-source! src 'test.infer3
                               "(ns test.infer3 (:require [test.infer-lib :as lib]))
                                (defn maybe ^[? lib/C] [x] (when x (lib/canvas)))
                                (defn via-or [x] (or (maybe x) (lib/canvas)))
                                (defn via-if-let [x] (if-let [c (maybe x)] c (lib/canvas)))
                                (defn via-loop [xs] (loop [xs xs] (if (seq xs) (recur (next xs)) (lib/canvas))))
                                (defn hinted [] (let [^js c (lib/canvas)] c))
                                (defn maybe-up ^[? string] [^[string] s] (when (seq s) (.toUpperCase s)))
                                (defn up ^[string] [^[string] s] (.toUpperCase s))
                                (defn select-id [ignored ^[for [T any] [fn [T] T]] f] f)
                                (defn h [^[string] s k]
                                  (.getContext (via-or 1) \"2d\")
                                  (.getContext (via-if-let 1) \"2d\")
                                  (.getContext (via-loop nil) 1)
                                  (.nope (hinted))
                                  ((select-id 0 (fn [x] x)) \"value\")
                                  (cond-> s (= k 1) maybe-up (= k 2) up))
                                (defn via-lib-or [] (or (lib/maybe-canvas 1) (lib/canvas)))
                                (defn h2 [] (.getContext (via-lib-or) \"2d\"))
                                (defn same-name [x]
                                  (let [w (let [v (maybe x)] v)
                                        v (lib/canvas)]
                                    (if v w (lib/canvas))))
                                (defn h3 [] (.getContext (same-name 1) \"2d\"))"
                               (- (System/currentTimeMillis) 60000))
                             ;; of a function inferred from another namespace's
                             (write-source! src 'test.infer2
                               "(ns test.infer2 (:require [test.infer :as infer]))
                                (defn g [] (.getContext (infer/el) 1))"
                               (- (System/currentTimeMillis) 60000))])
          warnings (atom [])]
      (binding [esm/*generated-sources* sources
                ana/*cljs-warning-handlers* [(fn [type env extra]
                                               (when (= :ts-check type)
                                                 (swap! warnings conj [(:file env ana/*cljs-file*) (:line env) (:message extra)])))]]
        (esm/build {:main ['test.infer 'test.infer2 'test.infer3] :output-dir (str (io/file dir "out")) :watch-dirs [(str src)]
                    :ts-check {:tsc test-tsc :strict-null #{'test.infer3}}}))
      (testing "an untagged function's result is its body's type when the forms it returns from are typed: a call of
                a tagged function (of its namespace's names, in other namespaces too), through let, do and if (a nil
                branch's nil, a throw's nothing), a tagged param, keywords; not when one isn't. A cond-> step of
                another type than the value threaded makes it any after it, so the next steps aren't checked against
                both types, while a step of its type keeps it, as does one of a value whose type the macro can't tell (19)
                or of its type or nil (strict-null's 16). A branch returning the local its if tests isn't nil (or, if-let, of
                another namespace's result too), but not another local of its name in a let local's init,
                recur returns nothing, and a ^js local or a local of a generic function's tag leaves the result any"
        (is (= [["test_infer.cljs" 9 "TS2769"] ["test_infer.cljs" 10 "TS2769"] ["test_infer.cljs" 11 "TS2345"]
                ["test_infer.cljs" 12 "TS2339"] ["test_infer.cljs" 13 "TS2769"] ["test_infer.cljs" 18 "TS1360"]
                ["test_infer.cljs" 19 "TS1360"]
                ["test_infer2.cljs" 2 "TS2769"]
                ["test_infer3.cljs" 13 "TS2769"] ["test_infer3.cljs" 16 "TS1360"]
                ["test_infer3.cljs" 23 "TS2531"]]
               (mapv (fn [[file line message]] [(.getName (io/file (str file))) line (re-find #"TS\d+" message)])
                     (sort-by (juxt (comp str first) second) @warnings))))))))

(deftest ts-check-type-tags
  (if-not test-tsc
    (println "ts-check-type-tags skipped: no TypeScript (set CLJF_TEST_NODE_MODULES)")
    (let [dir      (temp-dir)
          src      (doto (io/file dir "src") .mkdirs)
          source   (fn [code]
                     (into {} [(write-source! src 'test.tags
                                 (str "(ns test.tags (:require [\"my-pkg\" :as my-pkg] [\"./shapes.js\" :as shapes] [goog.date :as gdate]))\n" code)
                                 (- (System/currentTimeMillis) 60000))]))
          _        (spit (io/file src "shapes.js") "export class Circle { constructor() { this.r = 1; } }\n")
          _        (spit (io/file src "shapes.d.ts") "export class Circle { r: number }\n")
          ts       (doto (io/file dir "ts") .mkdirs)
          _        (spit (io/file ts "my-pkg.ts") "export class Box { size: number = 1 }\n")
          _        (spit (io/file ts "tsconfig.json") "{\"compilerOptions\": {\"paths\": {\"my-pkg\": [\"./my-pkg.ts\"]}}}")
          warnings (atom [])
          build    (fn [code & [opts]]
                     (binding [esm/*generated-sources* (source code)
                              ana/*cljs-warning-handlers* [(fn [type env extra]
                                                             (when (= :ts-check type)
                                                               (swap! warnings conj [(:line env) (:message extra)])))]]
                      (reset! warnings [])
                      (esm/build (merge {:main 'test.tags :output-dir (str (io/file dir "out")) :watch-dirs [(str src)]
                                         :ts-check {:tsc test-tsc :tsconfig (str (io/file ts "tsconfig.json"))}}
                                        opts))
                      (mapv (fn [[line message]] [line (re-find #"TS\d+" message)]) (sort @warnings))))]
      (testing "[vector T], [seq T] and [set T] are collections of T: their elements are typed through first,
                nth, get, destructuring and the functions keeping them or mapping them with a typed function, a
                vector literal by its elements; other collections' elements are any"
        (is (= [[3 "TS2551"] [4 "TS2339"] [5 "TS2551"] [6 "TS2551"] [7 "TS2551"] [8 "TS1360"] [9 "TS2551"]]
               (build "(defn f [^[vector string] v ^[seq number] s ^[set string] st]
                         (.toFixed (first v) 2)
                         (.toUpperCase (nth s 0))
                         (let [[a] v] (.toFixed a))
                         (.toFixed (first (filter some? v)))
                         (.toFixed (get v 0))
                         (f [1 2] s st)
                         (.toFixed (first (map str s)))
                         (f [\"a\"] (rest s) st)
                         [(.nope (first [])) (.nope (first (conj v 1))) (.toUpperCase (first st))])"))))
      (testing "a set literal is a set of its elements, of constants (which aren't all keywords: any) or not,
                and contains? and calling it (with a default too) fail for its keywords the key never is, a set of
                a value of a union of keywords only when the key is never any of them"
        (is (= [[4 "TS1360"] [7 "TS1360"] [8 "TS1360"] [9 "TS2345"] [11 "TS2345"] [16 "TS2345"] [17 "TS2345"] [19 "TS2345"]]
               (build "(def b :b)
                       (defn f [^[set [or :a :b]] s ^[or :a :c nil] k]
                         [(f #{:a :c} k)
                          (f #{:a b} k)
                          (f #{:a 1} k)
                          (f #{b :c} k)
                          (f #{(first #{:c})} k)
                          (contains? #{:a b} k)
                          (contains? #{:a :c} k)
                          (#{b :c} k)
                          (#{:a 1} k)
                          (contains? s :z)
                          (contains? [:a :b] 0)
                          (contains? #{k} :a)
                          (#{k} :d)
                          (#{b :c} k :none)
                          (#{:a :c} k :none)
                          (contains? (when k #{:b}) k)
                          (contains? (if k #{:a} #{:c}) :a)])"))))
      (testing "a set as some's, every?'s, not-any?'s, not-every?'s, filter's, remove's or filterv's predicate
                fails for its keywords the collection's elements never are, a var's only when they're never any"
        (is (= [[4 "TS2345"] [6 "TS2345"] [7 "TS2345"] [9 "TS2345"] [11 "TS2345"] [14 "TS2551"]]
               (build "(def ks #{:y :z}) (def shared #{:a :z})
                       (defn g [^[vector [or :a :b nil]] v ^[vector string] sv]
                         [(some #{:a :c} v)
                          (some shared v)
                          (every? ks v)
                          (not-any? #{:c} v)
                          (not-every? #{:b} v)
                          (filter #{:c} v)
                          (remove #{:a :b} v)
                          (filterv #{:c} v)
                          (some odd? v)
                          (some #{:c} [1 2])
                          (.toFixed (first (filterv some? sv)))])"))))
      (testing "a var of a single-arity fn with a type tag or an inferred result passed as an argument is of its
                function type: map's and mapv's results are of its return type, and a ^[fn ...] param checks it;
                a multi-arity or variadic fn's whose arities have one return tag is of it; other fns are any"
        (is (= [[13 "TS2551"] [15 "TS2345"] [16 "TS1360"] [19 "TS2339"] [20 "TS2339"] [21 "TS2339"] [23 "TS2551"]
                [24 "TS2339"] [26 "TS2551"]]
               (build "(defn arities (^[string] [x] (str x)) (^[string] [x y] (str y)))
                       (defn variadic ^[number] [x & ys] 1)
                       (defn both (^[string] [x] (str x)) (^[string] [x & ys] (str x ys)))
                       (defn mixed (^[string] [x] \"\") (^[number] [x y] 1))
                       (defn label ^[string] [x] (str x))
                       (defn kind ^[or :a :b] [x] :a)
                       (defn takes-num [^[number] n] n)
                       (defn many ([x] x) ([x y] y))
                       (defn pred? [x] (boolean x))
                       (defn id ^[for [T any] [fn [T] T]] [x] x)
                       (defn g [^[vector number] v ^[fn [string] any] cb]
                         [(.toFixed (first (map label v)))
                          (.toUpperCase (first (mapv label v)))
                          (contains? #{:c} (first (map kind v)))
                          (g v takes-num)
                          (g v label)
                          (.nope (first (map many v)))
                          (.toFixed (first (map pred? v)))
                          (.toUpperCase (first (map id v)))
                          (.toUpperCase (first (mapv id v)))
                          (.nope (first (map id (identity v))))
                          (.toFixed (first (map arities v)))
                          (.toUpperCase (first (map variadic v)))
                          (.nope (first (map mixed v)))
                          (.toFixed (first (map both v)))])"))))
      (testing "a call's rest arguments are checked against its rest param's ^[seq T] tag's T"
        (is (= [[5 "TS1360"] [6 "TS1360"]] (build "(defn ft? [f & ^[seq [or :a :b]] ts] (some #{f} ts))
                              (defn two ([x] x) ([x & ^[seq number] ns] (.toFixed (first ns))))
                              (defn u [] [(ft? 1 :b) (ft? 1) (two \"s\")])
                              (defn v [] (ft? 1 :a :c))
                              (defn w [] (two 1 2 \"x\"))"))))
      (testing "assoc, dissoc and update of a tagged map check its keys and values, keep its type and type their
                results (a key dissoc'ed may be left out); of a map literal they add and remove its keys; a key
                of a union of keywords fails when any of them does; a key assoc'ed to an open map can change"
        (is (= [[3 "TS2345"] [4 "TS2345"] [5 "TS2345"] [6 "TS2345"] [7 "TS2345"] [8 "TS2345"] [10 "TS2322"] [11 "TS2322"]
                [16 "TS2345"] [17 "TS2345"]]
               (build "(defn f [^[{:mode [or :light :dark] :size [? number]}] m]
                         [(assoc m :mode :drak)
                          (assoc m :moed :light)
                          (dissoc m :moed)
                          (assoc m :mode :dark :size \"x\")
                          (update m :mode str)
                          (assoc m :mode :dark :size 1 :moed 2)
                          (assoc (dissoc m :mode) :mode :light)])
                       (defn g ^[{:mode [or :light :dark]}] [^[{:mode [or :light :dark]}] m] (dissoc m :mode))
                       (defn h ^[{:mode [or :light :dark]}] [] (assoc {:mode :light} :mode :drak))
                       (defn i ^[{:x number :y number}] [^[{:x number & any}] p] (assoc p :y 1))
                       (defn j ^[{:x number :y number}] [^[{:x [opt number] :y number}] p] (-> {} (assoc :x 1) (merge p) (assoc :x 2 :y 3 :z 4)))
                       (defn k [m] [(assoc m :a 1) (update m :a inc) (dissoc m :a :b) (assoc [1] 0 2) (assoc nil :a 1 :b 2 :c 3)])
                       (defn l [^[{:a number :b string}] m ^[or :a :b] k ^[or :a :moed] j]
                         [(assoc m k \"x\")
                          (assoc m j 1)])
                       (defn o ^[{:x number :mode keyword}] [^[{:x number & any}] m] (-> m (assoc :mode :a) (assoc :mode :b :n nil) (assoc :n 1)))
                       (defn p [^[{:a [or \"x\" \"y\"] :b number :c [or \"p\" \"q\"]}] m] (assoc m :a \"x\" :b 1 :c \"p\"))"))))
      (testing "assoc-in and update-in of a literal path check and type each key as assoc does, and that a value
                they go on in may be a map; of a union of literal paths, each; other paths aren't checked"
        (is (= [[3 "TS2345"] [4 "TS2345"] [5 "TS2345"] [7 "TS2345"] [8 "TS2345"] [9 "TS2345"] [12 "TS2322"]
                [18 "TS2345"] [19 "TS2345"]]
               (build "(defn f [^[{:mode [or :light :dark] :rect [? {:x number :y number}] :style {:fill string & any}}] m p x]
                         [(assoc-in m [:rect :x] \"1\")
                          (assoc-in m [:rcet :x] 1)
                          (assoc-in m [:rect :z] 1)
                          (assoc-in m [:style :stroke] 1)
                          (update-in m [:style :fill] inc)
                          (update-in m [:mode] (fn [_] :drak))
                          (assoc-in m (if x [:rect :x] [:rect :zz]) 1)
                          (assoc-in m (if x [:rect :x] [:rect :y]) 1)
                          [(assoc-in m p 1) (assoc-in m (when x [:mode]) :dark) (update-in m [:rect :y] + 1 2 3 4)]])
                       (defn g ^[{:a {:b number}}] [] (assoc-in {} [:a :b] \"x\"))
                       (defn h ^[{:a {:b number} :c [? {:b number}]}] [^[{:a {:b number} :c [? {:b number}]}] m]
                         (-> m (assoc-in [:a :b] 1) (update-in [:c :b] + 1)))
                       (defn i [m v] [(assoc-in m [:a :b] 1) (update-in m [:a :b] inc) (assoc-in nil [:a :b] 1) (assoc-in v [0 :a] 1) (assoc-in m [] 1)])
                       (defn j [^[{:n number :s [? string] :v [vector number] :m [? {:x number}]}] m]
                         [(assoc-in m [:n] 2) (assoc-in m [:v 0] 1) (assoc-in m [:m :x] 1)
                          (assoc-in m [:n :x] 1)
                          (update-in m [:s :x] str)])"))))
      (testing "[and A B] of map types has the keys of both, narrowed where they share one, and is closed when one
                of them is; an export of a goog shim is a type name, of its alias too"
        (is (= [[8 "TS2345"] [9 "TS2345"] [10 "TS2345"] [12 "TS2322"]]
               (build "(defalias Item {:item-id uuid :item-type [or :file :folder] :created [opt goog.date/UtcDateTime]})
                       (defalias File [and Item {:item-type :file :data {:file-type [or :board :page] & any}}])
                       (defalias Wide [and File {:b string :u [opt gdate/UtcDateTime]}])
                       (defn item-id [^[Item] i] (:item-id i))
                       (defn f [^[File] file ^[Wide] w]
                         [(item-id file) (:anything (:data file)) (.getTime (:created file)) (:item-id w) (.getTime (:u w))
                          (:moed file)
                          (assoc-in file [:data :file-type] :brd)
                          (assoc file :item-type :folder)])
                       (defn g ^[File] [] {:item-id (random-uuid) :item-type :file :data {:file-type :board}})
                       (defn h ^[File] [] {:item-id (random-uuid) :item-type :folder :data {:file-type :board}})"))))
      (testing "[tuple A B] is a vector of A or B: a vector literal is checked position by position, another vector
                as a collection of either"
        (is (= [[6 "TS1360"] [7 "TS1360"] [8 "TS1360"] [9 "TS1360"] [10 "TS1360"]]
               (build "(defn f [^[tuple :a number] t] t)
                              (defmulti m (fn ^[tuple [or :a :b] [or :c :d]] [x] [:a :c]))
                              (defmethod m [:b :d] [_] 1)
                              (defn g [^[vector any] v] [(f [:a 1]) (f v)])
                              (defn h [] (f [1 :a]))
                              (defn i [] (f [:a 1 2]))
                              (defn j [] (f [:b 1]))
                              (defmethod m [:c :a] [_] 2)
                              (defn k [] (f []))"))))
      (testing "condp of a symbol pred calls it, so (condp = k ...)'s tests are checked as = calls"
        (is (= [[4 "TS2345"]] (build "(defn f [^[or :a :b] k]
                                        [(condp = k :b 1 2)
                                         (condp = k :a 1 :c 2 3)
                                         (condp contains? k #{:a} 1 2)])"))))
      (testing "such a var passed to a JavaScript method, constructor or function, or a ^[fn ...] local, is checked
                against its param's type"
        (is (= [[6 "TS2345"] [7 "TS2345"] [8 "TS2345"]]
               (build "(defn on-key [^[KeyboardEvent] e] (.-key e))
                       (defn half ^[number] [^[number] x] (/ x 2))
                       (defn h [^[HTMLElement] el ^[fn [[fn [string] any]] any] f]
                         [(.addEventListener el \"keydown\" on-key)
                          (.map #js [1 2] on-key)
                          (f half)
                          (js/ResizeObserver. on-key)])"))))
      (testing "[for [T bound] [fn [params] ret]] on a params vector is the fn's generic signature: a call infers
                its type params from the arguments, checks them against their bounds and is of its result, the
                body is checked as of the bounds, and [if-nil T a b] gives a result that's nil only when the
                argument may be"
        (let [ms    (- (System/currentTimeMillis) 60000)
              lib   "(ns test.gen (:require [cljf.ext :refer [defalias]]))
                     (defalias Pt {:x number})
                     (defn center ^[for [R [or Pt nil]] [fn [R] [if-nil R nil number]]] [r] (when r (:x r)))
                     (defn pick (^[for [T any] [fn [[vector T]] T]] [v] (first v)) ([v i] (nth v i)))
                     (defn bad ^[for [T number] [fn [T] T]] [n] \"s\")
                     (defn arr ^[for [T any] [fn [T] [ts \"Array<T>\"]]] [x] #js [x])
                     (defn kind ^[for [X [or string nil]] [fn [X] [if-nil X :empty :present]]] [x] (if (nil? x) :empty :present))
                     (defn opt ^[for [T any] [fn [T] [if-nil T nil number]]] [x] (when x 1))
                     (defn ^:dynamic dyn ^[for [R [or Pt nil]] [fn [R] [if-nil R nil number]]] [r] (when r (:x r)))
                     (defn v ^[for [T number] [fn [T [seq any]] T]] [a & more] (.toUpperCase a))
                     (defn bare ^[for [T any] [fn [vector T] T]] [v a] a)
                     (defn nest ^[for [T [or string number]] [fn [[for [T string] [fn [T] T]] T] T]] [f x] x)
                     (defn ^:dynamic dynarr ^[for [T any] [fn [T] [ts \"Array<T>\"]]] [x] #js [x])"
              uses  "(ns test.gen-use (:require [test.gen :as g]))
                     (defn f [^[{:x number}] p ^[or {:x number} nil] q ^[ts \"unknown\"] u ^[for [T any] [fn [T] T]] id]
                       [(.toFixed (g/center p))
                        (.toFixed (g/center q))
                        (.toUpperCase (g/pick [\"a\"]))
                        (.toUpperCase (g/pick [1]))
                        (.toUpperCase (g/pick [1] 0))
                        (g/center \"no\")
                        (.toFixed (g/opt u))
                        (.toUpperCase (id 1))
                        (.toFixed (g/dyn q))
                        (case (g/kind \"a\") :present 1 :empty 0)
                        [(.toUpperCase (g/v 1)) (.toUpperCase (g/v 1 2 3)) (g/dynarr 1)]])"
              build (fn [lib uses strict ms]
                      (reset! warnings [])
                      (binding [esm/*generated-sources* (into {} [(write-source! src 'test.gen lib ms)
                                                                  (write-source! src 'test.gen-use uses ms)])
                                ana/*cljs-warning-handlers* [(fn [type env extra]
                                                               (when (= :ts-check type)
                                                                 (swap! warnings conj [ana/*cljs-file* (:line env) (:message extra)])))]]
                        (esm/build {:main 'test.gen-use :output-dir (str (io/file dir "out-gen")) :watch-dirs [(str src)]
                                    :ts-check {:tsc test-tsc :strict-null strict}}))
                      (mapv (fn [[file line message]] [(.getName (io/file (str file))) line (re-find #"TS\d+" message)])
                        (sort-by (juxt (comp str first) second) @warnings)))
              cause (fn [lib ms]
                      (try (build lib "(ns test.gen-use (:require [test.gen]))" false ms) nil
                           (catch Exception e
                             (some #(re-find #"The type tag .*" (str (ex-message %)))
                               (take-while some? (iterate ex-cause e))))))]
          ;; a call of the untagged arity, of a ^[for ...] local and with a ts type
          ;; naming the type param are checked too, a dynamic var's and a variadic
          ;; arity's as of its bounds
          (is (= [["test_gen-use.cljs" 6 "TS2339"] ["test_gen-use.cljs" 8 "TS2345"] ["test_gen-use.cljs" 10 "TS2339"]
                  ["test_gen-use.cljs" 13 "TS2339"] ["test_gen-use.cljs" 13 "TS2339"]
                  ["test_gen.cljs" 5 "TS2322"] ["test_gen.cljs" 10 "TS2339"]]
                 (build lib uses false ms)))
          (testing "with :strict-null, unknown may be nil, and a non-nil argument's result is b only"
            (is (= [["test_gen-use.cljs" 4 "TS2531"] ["test_gen-use.cljs" 6 "TS2339"] ["test_gen-use.cljs" 8 "TS2345"]
                    ["test_gen-use.cljs" 9 "TS2531"] ["test_gen-use.cljs" 10 "TS2339"] ["test_gen-use.cljs" 11 "TS2531"]
                    ["test_gen-use.cljs" 12 "TS2678"] ["test_gen-use.cljs" 13 "TS2339"] ["test_gen-use.cljs" 13 "TS2339"]
                    ["test_gen.cljs" 5 "TS2322"] ["test_gen.cljs" 10 "TS2339"]]
                   (build lib uses true ms))))
          (testing "its params are the fn's"
            (is (re-find #"has 2 params, its fn 1"
                  (str (cause "(ns test.gen) (defn v ^[for [T any] [fn [T T] T]] [a] a)" (+ (System/currentTimeMillis) 2000))))))))
      (testing ":strict-null checks for null in all namespaces or a set's, not in calls of the protocol methods the
                compiler emits, assignments to what's initially nil or the typed imports; a nil check narrows a
                tagged local or param, as does a test of an untagged one (if, when, when-let), in a let in
                expression position too, which a fn closing over it sees typed, a local and tests, and an and
                as if's test; an :or default leaves an optional key's value nilable; a defonce isn't used before
                it's assigned; not, without :strict-null, a loop local recur sets from a value computed from it"
        (let [code "(defn a [] (.-id (.querySelector js/document \"a\")))
                    (defn b [^[or string nil] s] (.toUpperCase s))
                    (defn c [^[{:x number}] {:keys [x]}] (let [o #js {:v nil}] (set! (.-v o) 1) (inc x)))
                    (defn d [] (my-pkg/Box.))
                    (defn e [^[or string nil] s] (when (some? s) (.toUpperCase s)))
                    (defn f [] (when-let [el (.querySelector js/document \"a\")] (.-id el)))
                    (defn g [x] (str (let [^[or Element nil] el (.querySelector js/document x)]
                                       [(if el (.-id el) \"\") #(.-id el)])))
                    (defn w [xs] (loop [xs xs m nil]
                                   (when-let [x (first xs)] (if (and m (> (- x m) 1)) m (recur (rest xs) (max (or m 0) x))))))
                    (defn h [] (let [a (.querySelector js/document \"a\") b (.querySelector js/document \"b\")]
                                 (when (and a b) [(.-id a) (.-id b)])))
                    (defn k [^[{:x [? number]}] {:keys [x] :or {x 0}} ^[{:y [? number]}] {:keys [y]}] [(.toFixed x) (.toFixed y)])
                    (defonce dd :d) (defn ddd [] dd)"
              opts #(hash-map :ts-check {:tsc test-tsc :tsconfig (str (io/file ts "tsconfig.json")) :strict-null %})]
          (is (= [] (build code)))
          (is (= [[2 "TS2531"] [3 "TS18047"] [9 "TS18047"] [14 "TS18047"] [14 "TS18047"]] (build code (opts true))))
          (is (= [[2 "TS2531"] [3 "TS18047"] [9 "TS18047"] [14 "TS18047"] [14 "TS18047"]] (build code (opts '#{test.tags}))))
          (is (= [] (build code (opts '#{test.other}))))
          (testing "without :strict-null, as :tsconfig's strictNullChecks has it"
            (spit (io/file ts "strict.json") "{\"extends\": \"./tsconfig.json\", \"compilerOptions\": {\"strictNullChecks\": true}}")
            (is (= [[2 "TS2531"] [3 "TS18047"] [9 "TS18047"] [14 "TS18047"] [14 "TS18047"]]
                   (build code {:ts-check {:tsc test-tsc :tsconfig (str (io/file ts "strict.json"))}}))))))
      (testing "an async function's calls are its promises, not of its body's inferred result"
        (is (= [] (build "(defn ^:async label [] \"ok\")
                          (defn uses [] [(.then (label) identity)])"))))
      (testing "a dynamic fn's calls aren't of its inferred result; a defclass constructor's tagged params are typed;
                recur's value isn't checked against a tagged param; a local's test narrows it, with :strict-null,
                to its types but nil and false, and its else branch to nil or false, not a boolean to never"
        (let [code "(defn ^:dynamic *hook* [x] \"\")
                    (defclass Room (constructor [this ^[HTMLElement] el] (js/console.log (.-idd el))))
                    (defn walk [^[HTMLElement] el] (if (.-hidden el) el (recur (.-parentNode el))))
                    (defn uses [^[boolean] b] [(.-foo (*hook* 1)) (if b 1 (.valueOf b)) (when-not b (.valueOf b))])
                    (defn n [^[or string nil] s] (if s (.toUpperCase s) (.toUpperCase s)))"]
          (is (= [[3 "TS2339"]] (build code)))
          (is (= [[3 "TS2339"] [6 "TS18047"]]
                 (build code {:ts-check {:tsc test-tsc :tsconfig (str (io/file ts "tsconfig.json")) :strict-null true}})))))
      (testing "[? T] is a T or nil; a map type's [? T] key may be left out or nil, its [opt T] key left out, not nil"
        (let [code "(defn f [^[? string] s] (.toUpperCase s))
                    (defn g ^[{:a [? string]}] [] (if (f nil) {} {:a nil}))
                    (defn h [] [(f \"x\") (f nil) (f 1) (.toUpperCase (:a (g)))])
                    (defn o [^[{:a [opt string]}] {:keys [a] :or {a \"\"}}] [(.toUpperCase a) (o {}) (o {:a \"x\"})])
                    (defn p [] (o {:a nil}))
                    (defn q [^[{:a [opt string]}] m] (.toUpperCase (:a m)))"]
          (is (= [[4 "TS1360"]] (build code)))
          (is (= [[2 "TS18047"] [4 "TS1360"] [4 "TS2531"] [6 "TS1360"] [7 "TS2531"]]
                 (build code {:ts-check {:tsc test-tsc :tsconfig (str (io/file ts "tsconfig.json")) :strict-null true}})))))
      (testing "with :strict-null, a keyword's default leaves an optional key's value nilable, as its key may hold nil"
        (is (= [[3 "TS2531"]] (build "(defn g ^[{:y [? number]}] [] {:y 1})
                          (defn f [] (.toFixed (:y (g) 0)))"
                         {:ts-check {:tsc test-tsc :tsconfig (str (io/file ts "tsconfig.json")) :strict-null true}}))))
      (testing "with :strict-null, a nilable map's lookup and a nilable collection's element may be nil, but with a
                default or of a collection made of it; its keys are checked either way"
        (let [code "(defn f [^[or {:x number} nil] m ^[or [vector string] nil] v]
                      [(.toFixed (:x m))
                       (.toFixed (:x m 0))
                       (.toFixed (get m :x 0))
                       (:y m)
                       (.toUpperCase (first v))
                       (.toUpperCase (first (vec v)))
                       (.toUpperCase (nth v 0 \"\"))])"]
          (is (= [[6 "TS2345"]] (build code)))
          (is (= [[3 "TS2531"] [6 "TS2345"] [7 "TS2531"]]
                 (build code {:ts-check {:tsc test-tsc :tsconfig (str (io/file ts "tsconfig.json")) :strict-null true}})))))
      (testing "with :strict-null, assoc and assoc-in of a map that may be nil are of its type or of nil's literal of
                the keys assoc'ed, which isn't the map's type, but whose other keys are still checked"
        (let [code "(defalias R {:x number :y number})
                    (defn f ^[R] [^[? R] r] (assoc r :x 1))
                    (defn g ^[R] [^[? R] r] (assoc (! r) :x 1))
                    (defn h ^[{:r [? R]}] [^[{:r [? R]}] m] (assoc-in m [:r :x] 1))
                    (defn i ^[{:r [? R]}] [^[{:r [? R]}] m] (assoc m :r (assoc (! (:r m)) :x 1)))
                    (defn j [^[{:r [? R] :s string}] m] (assoc (assoc-in m [:r :x] 1) :s 2))"]
          (is (= [[7 "TS2345"]] (build code)))
          (is (= [[3 "TS2322"] [5 "TS2322"] [7 "TS2345"]]
                 (build code {:ts-check {:tsc test-tsc :tsconfig (str (io/file ts "tsconfig.json")) :strict-null true}})))))
      (testing "a :strict-null set's namespaces are checked for null, not those whose types they import"
        (let [ms      (- (System/currentTimeMillis) 60000)
              sources (into {} [(write-source! src 'test.sn
                                  "(ns test.sn (:require [test.sn-lib :as lib]))
                                   (defn f [^[lib/P] p] [(.-x p) (.-id (.querySelector js/document \"a\"))])"
                                  ms)
                                (write-source! src 'test.sn-lib
                                  "(ns test.sn-lib (:require [cljf.ext :refer [defalias]]))
                                   (defalias P [js {:x number}])
                                   (defn g [] (.-id (.querySelector js/document \"a\")))"
                                  ms)])]
          (reset! warnings [])
          (binding [esm/*generated-sources* sources
                    ana/*cljs-warning-handlers* [(fn [type env extra]
                                                   (when (= :ts-check type)
                                                     (swap! warnings conj [(.getName (io/file (str ana/*cljs-file*))) (:line env)])))]]
            (esm/build {:main 'test.sn :output-dir (str (io/file dir "out-sn")) :watch-dirs [(str src)]
                        :ts-check {:tsc test-tsc :strict-null '#{test.sn}}}))
          (is (= [["test_sn.cljs" 2]] @warnings))
          (testing "or those matching its symbols with a *, which matches the whole name"
            (reset! warnings [])
            (binding [esm/*generated-sources* sources
                      ana/*cljs-warning-handlers* [(fn [type env extra]
                                                     (when (= :ts-check type)
                                                       (swap! warnings conj [(.getName (io/file (str ana/*cljs-file*))) (:line env)])))]]
              (esm/build {:main 'test.sn :output-dir (str (io/file dir "out-sn-glob")) :watch-dirs [(str src)]
                          :ts-check {:tsc test-tsc :strict-null '#{test.s*n}}}))
            (is (= [["test_sn.cljs" 2]] @warnings)))
          (testing "or those whose sources are in a directory it names"
            (doseq [[strict expected] [[#{(str src)} #{["test_sn.cljs" 2] ["test_sn-lib.cljs" 3]}]
                                       [#{(str (io/file dir "elsewhere"))} #{}]]]
              (reset! warnings [])
              (binding [esm/*generated-sources* sources
                        ana/*cljs-warning-handlers* [(fn [type env extra]
                                                       (when (= :ts-check type)
                                                         (swap! warnings conj [(.getName (io/file (str ana/*cljs-file*))) (:line env)])))]]
                (esm/build {:main 'test.sn :output-dir (str (io/file dir "out-sn-dir")) :watch-dirs [(str src)]
                            :ts-check {:tsc test-tsc :strict-null strict}}))
              (is (= expected (set @warnings)))))))
      (testing "with :strict-null, a namespace named without a require, imported after the code, isn't used before
                it's assigned"
        (let [ms      (- (System/currentTimeMillis) 60000)
              sources (into {} [(write-source! src 'test.late
                                  "(ns test.late (:require [test.late-mid]))
                                   (js/console.log (name test.late-lib/mode))"
                                  ms)
                                (write-source! src 'test.late-mid "(ns test.late-mid (:require [test.late-lib]))" ms)
                                (write-source! src 'test.late-lib "(ns test.late-lib) (def mode :a)" ms)])]
          (reset! warnings [])
          (binding [esm/*generated-sources* sources
                    ana/*cljs-warning-handlers* [(fn [type env extra]
                                                   (when (= :ts-check type)
                                                     (swap! warnings conj [(:line env) (:message extra)])))]]
            (esm/build {:main 'test.late :output-dir (str (io/file dir "out-late")) :watch-dirs [(str src)]
                        :ts-check {:tsc test-tsc :strict-null true}}))
          (is (re-find #"(?m)^import \* as test\$late_lib " (slurp (io/file dir "out-late" "test" "late.js"))))
          (is (= [] @warnings))))
      (testing "cljf.ext/! is its value without null's type, throws on nil with asserts, not without them, and its let
                isn't wrapped in a function in expression position; cljf.ext's macros need no require, but in a
                namespace defining a var of the name"
        (let [sources (into {} [(write-source! src 'test.bang
                                  "(ns test.bang (:require [test.bang-own :as own]))
                                   (defalias S [or string nil])
                                   (defn f [s] (.-id (! (.querySelector js/document s))))
                                   (defn g [^[S] s] (.toFixed (! s) 1))
                                   (defn h [^[S] s] (.toUpperCase (! s)))
                                   (js/console.log (h \"a\") (try (h nil) (catch :default e (.-name e))) own/r)"
                                  (- (System/currentTimeMillis) 60000))
                                (write-source! src 'test.bang-own
                                  "(ns test.bang-own)
                                   (defn ! [x] (str \"own-\" x))
                                   (def r (! 1))"
                                  (- (System/currentTimeMillis) 60000))])
              build   (fn [out opts]
                        (reset! warnings [])
                        (binding [esm/*generated-sources* sources
                                  ana/*cljs-warning-handlers* [(fn [type env extra]
                                                                 (when (= :ts-check type)
                                                                   (swap! warnings conj [(:line env) (re-find #"TS\d+" (:message extra))])))]]
                          (esm/build (merge {:main 'test.bang :output-dir (str (io/file dir out)) :watch-dirs [(str src)]
                                             :ts-check {:tsc test-tsc :strict-null true}}
                                            opts)))
                        (let [js (io/file dir out "test" "bang.js")]
                          [@warnings (boolean (re-find #"\(v\d+_\d+ = document\.querySelector\(s\)" (slurp js))) (string/trim (run-node js))]))]
          (is (= [[[4 "TS2551"]] true "A Error own-1"] (build "out-bang" {})))
          (is (= [[[4 "TS2551"]] true "A TypeError own-1"] (build "out-bang-elided" {:elide-asserts true})))))
      (testing "^[...] locals are cast to their TypeScript types: names, globals, npm and relative requires'
                types, generics, unions, functions, object types with optional properties and TypeScript as is"
        (is (= [[7 "TS2339"] [8 "TS2345"] [9 "TS2339"] [10 "TS2339"] [11 "TS2769"] [12 "TS2339"] [13 "TS2339"]
                [14 "TS2322"]]
               (build "(defn ok [^[MouseEvent] e ^[my-pkg/Box] b ^[shapes/Circle] c ^[fn [MouseEvent] nil] on-click]
                         (let [^[js/HTMLCanvasElement] cv (.getElementById js/document \"c\")
                               ^[Map string [or number nil]] m (js/Map.)
                               ^[js {:x number :y [? string] \"a-b\" true}] p #js {:x 1 \"a-b\" true}
                               ^[ts \"Record<string, number>\"] r #js {}]
                           (.toUpperCase ^[or string number] e)
                           (.set m 1 (.-clientX e))
                           (.-nope b)
                           (.toFixed (.-nope c))
                           (.addEventListener js/document \"click\" (.-r c))
                           (.toUpperCase (.-x p))
                           (.nope cv)
                           (set! (.-y p) 1)
                           (.getContext cv \"2d\")
                           (.set m \"a\" nil)
                           (.toFixed (.-size b) (.-r c))
                           (.addEventListener js/document \"click\" on-click)
                           (js/console.log (aget r \"a\") (.-y p) (aget p \"a-b\"))))")))
        (is (= [] (build "(defn f [^[my-pkg/Box] b] (.-size b))")))
        (testing "a ^[fn ...] local's calls are checked"
          (is (= [[3 "TS2345"] [3 "TS2554"]]
                 (build "(defn f [^[fn [MouseEvent] void] cb ^[MouseEvent] e] (cb e)
                           (cb 1) (cb e e))"))))
        (testing "bare fn is Function, standalone and inside compound tags and defaliases"
          (is (= [[10 "TS1360"] [10 "TS2740"] [11 "TS2740"] [12 "TS1360"] [13 "TS1360"] [15 "TS2352"]]
                 (build "(defalias Handler [or fn keyword])
                         (defalias AnyFn fn)
                         (defn run-fn [^[fn] cb] (cb 1 2))
                         (defn run-any [^[AnyFn] cb] (cb 1))
                         (defn run-handler [^[Handler] h] h)
                         (defn with-opts [^[{:cb fn :opt [? fn]}] {:keys [cb opt]}] [cb opt])
                         (defn ret-fn ^[fn] [^[fn] f] f)
                         (defn uses []
                           (run-fn (fn [x] x)) (run-fn inc) (run-fn :bad) (run-fn \"no\")
                           (run-any (fn [x] x)) (run-any :bad)
                           (run-handler :ok) (run-handler (fn [] nil)) (run-handler 123)
                           (with-opts {:cb (fn [] nil)}) (with-opts {:cb :bad})
                           (ret-fn (fn [] nil))
                           (let [^[fn] bad-ret 123] bad-ret))")))
          (let [out (slurp (io/file dir "out" "test" "tags.js"))]
            (is (string/includes? out "cb.cljs$core$IFn$_invoke$arity$2"))
            (is (string/includes? out "cb.cljs$core$IFn$_invoke$arity$1"))))
        (testing "array, [array T], inst and regex alias Array, Date and RegExp"
          (is (= [[5 "TS2339"] [10 "TS2322"] [11 "TS1360"] [11 "TS1360"] [12 "TS1360"] [13 "TS1360"] [13 "TS1360"] [16 "TS2352"]]
                 (build "(defalias Nums [array number])
                         (defalias AnyArr array)
                         (defalias Pattern [or regex string])
                         (defn check-nums [^[array number] xs] [(.toFixed (aget xs 0)) (.toUpperCase (aget xs 0))])
                         (defn check-any [^[AnyArr] xs] (.-length xs))
                         (defn check-inst [^[inst] d] (.getTime d))
                         (defn check-regex [^[regex] r ^[Pattern] p] [(.test r \"a\") p])
                         (defn uses []
                           (check-nums #js [1 2]) (check-nums #js [\"a\"])
                           (check-any #js [1 \"a\"]) (check-any [1 2]) (check-any \"no\")
                           (check-inst (js/Date.)) (check-inst #inst \"2026-01-01T00:00:00Z\") (check-inst \"2026-01-01\")
                           (check-regex #\"abc\" \"s\") (check-regex (js/RegExp. \"a\") #\"b\") (check-regex \"no\" :bad)
                           (let [^[{:xs [array number] :at [? inst] :re [? regex]}] m {:xs #js [1] :at (js/Date.) :re #\"x\"}] m)
                           (check-nums #js [1])
                           (let [^[{:xs [array string]}] bad {:xs #js [1]}] bad))"))))
        (testing "values threaded through some-> in a let binding, whose temporaries the compiler declares
                  uninitialized, stay typed"
          (is (= [[3 "TS2339"] [4 "TS2339"]]
                 (build "(defn f [^[Event] e ^[HTMLElement] el]
                           (let [t (some-> e .-dataTransfer .-files)
                                 h (some-> (.-firstElementChild el) .-offsetHeight)
                                 n (some-> el .-firstElementChild .-tagName)]
                             [t h n]))"))))
        (testing "keywords are literal types, a union of them checks case's branches; a defn's calls' arguments
                  are checked against its params' tags, of single, multi-arity and variadic defns"
          (is (= [[2 "TS2678"] [6 "TS1360"] [7 "TS1360"] [8 "TS1360"] [9 "TS2322"] [10 "TS1360"] [13 "TS1360"]
                  [13 "TS1360"]]
                 (build "(defn mode [^[or :light :dark] m] (case m :light 1 :drak 2 3))
                         (defn multi ([^[number] a] a) ([^[:a] a ^[js {:x [? :y]}] b] [a b]))
                         (defn vari [^[string] s & more] (apply str s more))
                         (defn uses [x]
                           (mode :drak) (mode :dark) (mode x) (mode (if x :light :dark))
                           (multi \"s\")
                           (multi :b nil)
                           (multi :a #js {:x :z})
                           (vari 1 2 3) (vari \"a\" 2 3))
                         (defn fixed ([a] a) ([^[string] a & more] (apply str a more)))
                         (def fixed-fn (fn ([a] a) ([^[string] a & more] a)))
                         (defn untagged-fixed [] (fixed 1) (fixed-fn 1) (fixed 1 2) (fixed-fn 1 2))")))
          (testing "a loop local is typed by its init's and recur's values"
            (is (= [[6 "TS2339"] [6 "TS2678"]]
                   (build "(defn f [xs]
                             (loop [k :a m {:n 1} xs xs]
                               (if (seq xs)
                                 (recur :b {:n \"s\"} (rest xs))
                                 [(.toUpperCase (:n m)) (case k :a 1 :b 2 :c 3)])))"))))
          (testing "^[{...}] types a ClojureScript map's keywords' values: a tagged or literal map's lookups (keyword,
                    get, destructuring, of a param or a let) are typed, a tag's unknown keys fail, and literals passed for a
                    tagged param are checked"
            (is (= [[3 "TS2678"] [4 "TS2339"] [5 "TS2345"] [9 "TS1360"] [10 "TS1360"] [11 "TS1360"] [12 "TS1360"]
                    [15 "TS1360"] [17 "TS2339"] [19 "TS2551"]]
                   (build "(defn theme [^[{:mode [or :light :dark] :size [? number]}] {:keys [mode size] :as opts}]
                             (case mode :light 1 :drak 2 3)
                             (.toUpperCase size)
                             (:nope opts)
                             (.toFixed (get opts :size) 1) (:nope (if size opts {})))
                           (defn uses [m x]
                             (theme {:mode :light})
                             (theme {:mode :drak})
                             (theme {:mode :dark :size \"big\"})
                             (theme {:size 1})
                             (theme {})
                             (theme (assoc m :mode :dark))
                             (theme {:mode (if x :light :dark) :size 1 :extra 2})
                             (theme {:mode :drak :a 1 :b 2 :c 3 :d 4 :e 5 :f 6 :g 7 :h 8})
                             (let [lit {:n 1}]
                               (.toUpperCase (:n lit))
                               (:other lit))
                             (let [^[{:k string}] {:keys [k]} m] (.toFixed k 1)))"))))
          (testing "an open map type (& any) may have other keys looked up, typed any"
            (is (= [[3 "TS2678"] [4 "TS2339"]]
                   (build "(defn f [^[{:mode [or :a :b] :n number & any}] {:keys [mode n other] :as m}]
                             (case mode :a 1 :c 2 3)
                             [(.toUpperCase n) (.toUpperCase other) (:x m) (get m :y)])"))))
          (testing "a map type takes another tag's map with other keys, not another collection; literals' strings,
                    numbers and booleans are of literal types; an empty closed map has no keys"
            (is (= [[5 "TS1360"] [6 "TS1360"] [6 "TS1360"] [7 "TS2345"]]
                   (build "(defn inner [^[{:mode [or :a :b] :n [? number]}] m] (:mode m))
                           (defn outer [^[{:mode [or :a :b] :x number}] m ^[{:mode :a}] o] (inner m) (inner o))
                           (defn lit [^[{:kind \"box\" :v 1 :ok true}] m] m)
                           (defn uses [m] (lit {:kind \"box\" :v 1 :ok true}) (lit {:kind \"bag\" :v 1 :ok true})
                             (inner []) (inner #{}) (inner (assoc m :mode :a)))
                           (defn none [^[{}] m] (:nope m))"))))
          (testing "with :optimize-constants, whose keywords are constants of their literal types"
            (is (= [[2 "TS2678"] [3 "TS1360"]]
                   (build "(defn mode [^[or :light :dark] m] (case m :light 1 :drak 2 3))
                           (defn uses [] (mode :drak) (mode :dark))"
                          {:optimize-constants true}))))))
      (testing "a params vector's ^[...] tag is its return type: the body's returns are checked against it and
                calls of its arity are cast to it, of single, multi-arity and variadic defns, other namespaces' (from
                their analysis, as their params' tags) and fn literals"
        (let [ms      (- (System/currentTimeMillis) 60000)
              sources (into {} [(write-source! src 'test.ret
                                  "(ns test.ret (:require [test.ret-lib :as lib]))
                                   (defn label ^[string] [x] (str \"#\" x))
                                   (defn bad ^[string] [x] (if x :a 1))
                                   (defn multi (^[number] [a] (count a)) (^[HTMLElement] [a b] (.createElement js/document \"a\")))
                                   (defn vari ^[string] [a & more] (if a (apply str a more) 1))
                                   (defn use-them []
                                     (.toFixed (label 1) 2)
                                     (.toUpperCase (multi [1]))
                                     (.focus (multi 1 2))
                                     (.toFixed (vari 1 2 3) 2)
                                     (.toFixed (lib/el) 2)
                                     (.toUpperCase (label 1))
                                     ((fn ^[number] [] \"x\")))
                                   (defn mv ([a] 1) (^[string] [a & more] (apply str a more)))
                                   (defn single ^[string] [x] (if x (.toFixed (single false) 2) \"ok\"))
                                   (defn uses [^[MouseEvent] e ^[ts \"{a: number,
                                                                  b: string}\"] o]
                                     (.toFixed (mv 1) 2) (.toFixed (mv 1 2) 2)
                                     (.-custom ^js e) (.toFixed (.-b o) 1))
                                   (defn kinds [] (lib/kind :a)
                                     (lib/kind :c))"
                                  ms)
                                (write-source! src 'test.ret-lib
                                  "(ns test.ret-lib)\n(defn el ^[HTMLDivElement] [] (.createElement js/document \"div\"))
                                   (defn kind [^[or :a :b] k] k)"
                                  ms)])]
          (let [build-ret #(do (reset! warnings [])
                               (binding [esm/*generated-sources* sources
                                         ana/*cljs-warning-handlers* [(fn [type env extra]
                                                                        (when (= :ts-check type)
                                                                          (swap! warnings conj [(:line env) (:message extra)])))]]
                                 (esm/build {:main 'test.ret :output-dir (str (io/file dir "out-ret")) :watch-dirs [(str src)]
                                             :ts-check {:tsc test-tsc}}))
                               (mapv (fn [[line message]] [line (re-find #"TS\d+" message)]) (sort @warnings)))]
            ;; an untagged fixed arity isn't its variadic's, a self call is cast, a use site's ^js wins, a
            ;; multi-line :ts type keeps the lines after it
            (is (= [[3 "TS2322"] [3 "TS2322"] [5 "TS2322"] [7 "TS2551"] [8 "TS2339"] [10 "TS2551"] [11 "TS2339"]
                    [13 "TS2322"] [15 "TS2551"] [18 "TS2551"] [19 "TS2551"] [21 "TS1360"]]
                   (build-ret)))
            (testing "changing a return tag rechecks its callers"
              (write-source! src 'test.ret-lib "(ns test.ret-lib)\n(defn el ^[string] [] \"div\")\n(defn kind [^[or :a :b] k] k)"
                (System/currentTimeMillis))
              (is (= [11 "TS2551"] (nth (build-ret) 6))))
            (testing "changing a param tag rechecks its callers"
              (write-source! src 'test.ret-lib "(ns test.ret-lib)\n(defn el ^[string] [] \"div\")\n(defn kind [^[:c] k] k)"
                (+ (System/currentTimeMillis) 1000))
              (is (= [20 "TS1360"] (last (build-ret))))))))
      (testing "a def of a keyword, or of another such var, is of the keyword's literal type, in its namespace and
                others; not a dynamic var, one set!, declared or defined again, or one whose name ends a comment"
        (let [ms      (- (System/currentTimeMillis) 60000)
              lib     (fn [a]
                        (str "(ns test.kw-lib)\n(def mode-a " a ")\n(def mode-c :c)\n(def alias-a mode-a) (def alias-c mode-c)
                              (def ^:dynamic *dyn* :c)
                              (defn local [] (case mode-a :a 1 :zz 2 3))
                              (def state :idle) (defn run [] (set! state :running))
                              (declare fwd) (defn use-fwd [] fwd) (def fwd :a)
                              (do (def twice 1) (def twice :a))
                              (def comment-end :a*/b)
                              (def after-set state)
                              (def mutable :a) (defn put! [v] (set! mutable v)) (defn read [] (case mutable :b 1 2))
                              (def text \"kept = 1\") (def kept :c)"))
              sources (into {} [(write-source! src 'test.kw
                                  "(ns test.kw (:require [test.kw-lib :as lib] [test.kw-mid :as mid]))
                                   (defn mode [^[or :a :b] m] m)
                                   (defn uses [] (mode lib/mode-a) (mode lib/alias-a) (mode mid/alias-a) (mode lib/*dyn*)
                                     (mode lib/mode-c) (mode lib/alias-c) (mode lib/after-set) (mode lib/kept))"
                                  ms)
                                (write-source! src 'test.kw-lib (lib ":a") ms)
                                (write-source! src 'test.kw-mid "(ns test.kw-mid (:require [test.kw-lib :as lib]))\n(def alias-a lib/mode-a)" ms)])
              build   (fn [constants?]
                        (reset! warnings [])
                        (binding [esm/*generated-sources* sources
                                  ana/*cljs-warning-handlers* [(fn [type env extra]
                                                                 (when (= :ts-check type)
                                                                   (swap! warnings conj [ana/*cljs-file* (:line env) (:message extra)])))]]
                          (esm/build {:main 'test.kw :output-dir (str (io/file dir (str "out-kw-" constants?))) :watch-dirs [(str src)]
                                      :optimize-constants constants? :ts-check {:tsc test-tsc}}))
                        (mapv (fn [[file line message]] [(.getName (io/file (str file))) line (re-find #"TS\d+" message)])
                          (sort-by (juxt (comp str first) second) @warnings)))]
          (doseq [constants? [false true]]
            (is (= [["test_kw-lib.cljs" 6 "TS2678"] ["test_kw.cljs" 4 "TS1360"] ["test_kw.cljs" 4 "TS1360"]
                    ["test_kw.cljs" 4 "TS1360"]]
                   (build constants?))
                (str ":optimize-constants " constants?)))
          (testing "the comment ending keyword's def isn't cast"
            (is (not (string/includes? (slurp (io/file dir "out-kw-false" "test" "kw_lib.js")) "\"a*/b\">"))))
          (testing "changing a keyword recompiles the vars defined as it and rechecks their uses"
            (write-source! src 'test.kw-lib (lib ":c") (System/currentTimeMillis))
            (is (= [["test_kw-lib.cljs" 6 "TS2678"] ["test_kw-lib.cljs" 6 "TS2678"] ["test_kw.cljs" 3 "TS1360"] ["test_kw.cljs" 3 "TS1360"]
                    ["test_kw.cljs" 3 "TS1360"] ["test_kw.cljs" 4 "TS1360"] ["test_kw.cljs" 4 "TS1360"]
                    ["test_kw.cljs" 4 "TS1360"]]
                   (build false))))))
      (testing "a def of a set literal of keywords (and vars defined as one), or of another such var, is a set of
                their types, in its namespace and others, whose keys fail when they can't be any of its keywords;
                not one of other values, a dynamic var or one set!"
        (let [ms      (- (System/currentTimeMillis) 60000)
              sources (into {} [(write-source! src 'test.ks-lib
                                  "(ns test.ks-lib)
                                   (def a :a)
                                   (def kinds #{a :b})
                                   (def mixed #{:a 1})
                                   (def alias-kinds kinds)
                                   (def ^:dynamic *dyn* #{:b})
                                   (def changed #{:b}) (defn change [] (set! changed #{:z}))
                                   (defn local [^[or :a :c] k ^[or :c :d] d] [(kinds k) (kinds d)])"
                                  ms)
                                (write-source! src 'test.ks
                                  "(ns test.ks (:require [test.ks-lib :as lib]))
                                   (defn f [^[or :a :c] k ^[set [or :a :c]] s ^[or :c :d] d]
                                     [(contains? lib/kinds d)
                                      (contains? lib/alias-kinds d)
                                      (contains? lib/mixed d)
                                      (contains? lib/*dyn* d)
                                      (contains? lib/changed d)
                                      (contains? lib/kinds k)
                                      (f :a lib/kinds :c)
                                      (f :a lib/mixed :c)])"
                                  ms)])]
          (reset! warnings [])
          (binding [esm/*generated-sources* sources
                    ana/*cljs-warning-handlers* [(fn [type env extra]
                                                   (when (= :ts-check type)
                                                     (swap! warnings conj [ana/*cljs-file* (:line env) (:message extra)])))]]
            (esm/build {:main 'test.ks :output-dir (str (io/file dir "out-ks")) :watch-dirs [(str src)]
                        :ts-check {:tsc test-tsc}}))
          (is (= [["test_ks-lib.cljs" 8 "TS2345"] ["test_ks.cljs" 3 "TS2345"] ["test_ks.cljs" 4 "TS2345"]
                  ["test_ks.cljs" 9 "TS1360"]]
                 (mapv (fn [[file line message]] [(.getName (io/file (str file))) line (re-find #"TS\d+" message)])
                   (sort-by (juxt (comp str first) second) @warnings))))))
      (testing "a cljf.ext/defalias names a tag, in its namespace and where it's required; changing it rechecks its
                uses, an unknown one fails the compile"
        (let [ms      (- (System/currentTimeMillis) 60000)
              lib     (fn [mode]
                        (str "(ns test.al-lib (:require [cljf.ext :refer [defalias]]))
                              (defalias Mode " mode ")
                              (defalias Theme {:mode Mode :size [? number]})
                              (defalias Point [js {:x number}])
                              (defn theme [^[Theme] t] (case (:mode t) :light 1 :drak 2 3))
                              (defn label ^[Mode] [x] (if x :light :dark))
                              (defalias Handler [fn [string] number])
                              (defalias Off false)
                              (defalias Nil nil)
                              (defn k [^[Later] f] (f 1))
                              (defalias Later [fn [string] number])
                              (defn k2 [^[Handler] f] (f 1))"))
              uses    "(ns test.al (:require [test.al-lib :as lib] [test.al-lib :as-alias l]))
                       (defn uses [^[lib/Point] p]
                         (.toUpperCase (.-x p))
                         (lib/theme {:mode :dim})
                         (lib/theme {:mode :dark :size 2}))
                       (defn h [^[lib/Handler] f ^[lib/Off] o ^[lib/Nil] n] [(f 1) (.-x o) (.-x n)])
                       (defn h2 [^[l/Handler] f] (f 2))
                       (defn kw [^[keyword] k] k) (kw :any) (kw \"no\")
                       (defn id [^[uuid] u] u) (id (random-uuid)) (id \"no\")"
              build   (fn [al al-lib ms]
                        (reset! warnings [])
                        (binding [esm/*generated-sources* (into {} [(write-source! src 'test.al al ms)
                                                                    (write-source! src 'test.al-lib al-lib ms)])
                                  ana/*cljs-warning-handlers* [(fn [type env extra]
                                                                 (when (= :ts-check type)
                                                                   (swap! warnings conj [ana/*cljs-file* (:line env) (:message extra)])))]]
                          (esm/build {:main 'test.al :output-dir (str (io/file dir "out-al")) :watch-dirs [(str src)]
                                      :ts-check {:tsc test-tsc}}))
                        (mapv (fn [[file line message]] [(.getName (io/file (str file))) line (re-find #"TS\d+" message)])
                          (sort-by (juxt (comp str first) second) @warnings)))
              cause   (fn [f] (try (f) nil
                                   (catch Exception e
                                     (some #(re-find #"Invalid TypeScript type tag [^\s,]+|defalias: [^,]+" (str (ex-message %)))
                                       (take-while some? (iterate ex-cause e))))))]
          ;; a function alias of the namespace calls directly below it (k2),
          ;; not above it (k), in every compile
          (is (= [["test_al-lib.cljs" 5 "TS2678"] ["test_al-lib.cljs" 12 "TS2345"] ["test_al.cljs" 3 "TS2339"]
                  ["test_al.cljs" 4 "TS1360"] ["test_al.cljs" 6 "TS2345"] ["test_al.cljs" 6 "TS2339"]
                  ["test_al.cljs" 6 "TS18047"] ["test_al.cljs" 7 "TS2345"] ["test_al.cljs" 8 "TS1360"]
                  ["test_al.cljs" 9 "TS1360"]]
                 (build uses (lib "[or :light :dark]") ms)))
          (testing "the .d.ts exports the aliases, as any"
            (is (string/includes? (slurp (io/file dir "out-al" "test" "al_lib.d.ts"))
                  "export type Handler = any;\nexport type Later = any;\nexport type Mode = any;\nexport type Nil = any;\nexport type Off = any;\n")))
          (testing "changing an alias rechecks its uses in other namespaces"
            (is (= [["test_al-lib.cljs" 5 "TS2678"] ["test_al-lib.cljs" 6 "TS2322"] ["test_al-lib.cljs" 12 "TS2345"]
                    ["test_al.cljs" 3 "TS2339"] ["test_al.cljs" 5 "TS1360"] ["test_al.cljs" 6 "TS2345"]
                    ["test_al.cljs" 6 "TS2339"] ["test_al.cljs" 6 "TS18047"] ["test_al.cljs" 7 "TS2345"]
                    ["test_al.cljs" 8 "TS1360"] ["test_al.cljs" 9 "TS1360"]]
                   (build uses (lib "[or :light :dim]") (System/currentTimeMillis)))))
          (is (= "Invalid TypeScript type tag ^[lib/Nope]"
                 (cause #(build "(ns test.al (:require [test.al-lib :as lib]))\n(defn f [^[lib/Nope] x] x)"
                                (lib ":a") (+ (System/currentTimeMillis) 1000)))))
          (is (= "defalias: a name is a symbol of a TypeScript identifier"
                 (cause #(build uses "(ns test.al-lib (:require [cljf.ext :refer [defalias]]))\n(defalias my-mode number)"
                                (+ (System/currentTimeMillis) 2000)))))
          (is (= "defalias: a name is a symbol of a TypeScript identifier"
                 (cause #(build uses "(ns test.al-lib (:require [cljf.ext :refer [defalias]]))\n(defalias string number)"
                                (+ (System/currentTimeMillis) 3000)))))
          (is (= "defalias: a name is a symbol of a TypeScript identifier"
                 (cause #(build uses "(ns test.al-lib (:require [cljf.ext :refer [defalias]]))\n(defalias class number)"
                                (+ (System/currentTimeMillis) 4000)))))
          (is (= "defalias: a name is a symbol of a TypeScript identifier"
                 (cause #(build uses "(ns test.al-lib (:require [cljf.ext :refer [defalias]]))\n(defalias keyword number)"
                                (+ (System/currentTimeMillis) 5000)))))
          (is (= "defalias: a name is a symbol of a TypeScript identifier"
                 (cause #(build uses "(ns test.al-lib (:require [cljf.ext :refer [defalias]]))\n(defalias uuid number)"
                                (+ (System/currentTimeMillis) 6000)))))
          (is (= "defalias: a name is a symbol of a TypeScript identifier"
                 (cause #(build uses "(ns test.al-lib (:require [cljf.ext :refer [defalias]]))\n(defalias fn number)"
                                (+ (System/currentTimeMillis) 7000)))))
          (is (= "defalias: a name is a symbol of a TypeScript identifier"
                 (cause #(build uses "(ns test.al-lib (:require [cljf.ext :refer [defalias]]))\n(defalias array number)"
                                (+ (System/currentTimeMillis) 8000)))))
          (is (= "defalias: a name is a symbol of a TypeScript identifier"
                 (cause #(build uses "(ns test.al-lib (:require [cljf.ext :refer [defalias]]))\n(defalias inst number)"
                                (+ (System/currentTimeMillis) 9000)))))
          (is (= "defalias: a name is a symbol of a TypeScript identifier"
                 (cause #(build uses "(ns test.al-lib (:require [cljf.ext :refer [defalias]]))\n(defalias regex number)"
                                (+ (System/currentTimeMillis) 10000)))))))
      (testing "an invalid type tag fails the compile, naming it"
        (doseq [tag ["[fn string]" "[fn []]" "[:nope string]" "[{:x [? string number]}]" "[nope/T]" "[ts \"*/\"]" "[or]" "[?]" "[? string number]" "[opt string]" "[{:x [opt string number]}]" "[js string]" "[{\"a\" number}]" "[{& string}]" "[js {& any}]" "[keyword string]" "[uuid string]" "[inst string]" "[regex string]" "[array string number]" "[vector]" "[seq string number]"
                     "[for [T any] T]" "[for [T any] fn]" "[for [T any] [fn]]"
                     "[for [array any] [fn [array] array]]" "[for [inst any] [fn [inst] inst]]" "[for [regex any] [fn [regex] regex]]"
                     "[for [string any] [fn [string] string]]" "[for [T any T number] [fn [T] T]]"
                     "[for [my-type any] [fn [my-type] my-type]]" "[if-nil string]"]]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo
                (re-pattern (str "Invalid TypeScript type tag \\^" (java.util.regex.Pattern/quote tag)))
                (try (build (str "(defn f [^" tag " x] (.-y x))"))
                     (catch clojure.lang.ExceptionInfo e
                       (throw (or (some #(when (re-find #"Invalid TypeScript" (str (ex-message %))) %)
                                        (take-while some? (iterate ex-cause e)))
                                  e)))))
              tag))))))

(deftest ts-check-jsx
  (if-not test-tsc
    (println "ts-check-jsx skipped: no TypeScript (set CLJF_TEST_NODE_MODULES)")
    (let [dir      (temp-dir)
          src      (doto (io/file dir "src") .mkdirs)
          ms       (- (System/currentTimeMillis) 60000)
          sources  (into {} [(write-source! src 'test.jsx
                               "(ns test.jsx (:require [\"my-ui\" :refer [Button Gen Cls Poly Memo]] [test.rel] [test.nojsx]))
                                (defn Mine [props] (.-x props))
                                (defn ok [f r]
                                  [#x [:div.a {:onClick f :data-wc \"x\" :aria-busy true :hx-get \"/x\"} \"hi\" [:span]]
                                   #x [Button {:label \"a\" :onPress f}]
                                   #x [Mine {:anything 1}]
                                   #x [:<> [:my-el {:foo 1}]]
                                   #x [Gen {:items #js [1] :render (fn [v] (.toFixed v))}]
                                   #x [Cls {:ref r}] #x [Poly {:component \"a\" :href \"/x\"}]
                                   #x [:div {:className (when f \"a\") :onClick (when f f)}] #x [:div {:style (when f {:top 1})}]])
                                (defn bad [f] [#x [:div {:onClik f}]
                                   #x [:div {:onClick \"x\"}]
                                   #x [Button {:label 1}]
                                   #x [Button {}]
                                   #x [Button {:label \"a\" :onPres f}]
                                   #x [:divv {}]
                                   #x [:div {:aria-busy 1}]])
                                (defn Label [] #x [:span \"x\"])
                                (defn Bare [] (when (Label) #x [:span]))
                                (defn label-len [] (.-length (Label)))
                                (defn rel-len [] (.-length (test.rel/el)))
                                (defn nojsx-len [] (.-length (test.nojsx/el)))
                                (defn Tagged [^[{:label string :size [opt number]}] {:keys [label]}] label)
                                (defn Open [^[{:label string & any}] {:keys [label]}] label)
                                (defn Kw [^[{:mode [or :a :b] :children [opt any]}] {:keys [mode]}] mode)
                                (defn ok-cljs [] [#x [Tagged {:label \"a\" :size 1 :data-wc \"x\"}] #x [Open {:label \"a\" :extra 1}]
                                                  #x [Kw {:mode :a} \"child\"] #x [Kw {:mode (if (Label) :a :b)}]
                                                  #x [Label] #x [Label {:data-wc \"x\" :key 1}] #x [Bare]])
                                (defn bad-cljs [] [#x [Tagged {:label 1}]
                                   #x [Tagged {:lable \"a\"}]
                                   #x [Tagged {}]
                                   #x [Tagged {:label \"a\"} \"child\"]
                                   #x [Open {:size 1}]
                                   #x [Kw {:mode :c}]])
                                (defn Nilable [^[? {:label string}] p] p)
                                (defn bad-more [f] [#x [Kw {:mode :a :on-chnage 1}]
                                   #x [Nilable {:label 1}]
                                   #x [:div {:style (when f {:topp 1})}]
                                   #x [:div {:style (cond (not f) {:top 1} :else {:lft 2})}]
                                   #x [Label {:label 1}]
                                   #x [Bare {} \"child\"]])
                                (def ^{:cljf.jsx/params []} Wrapped (identity Label))
                                (defn wrapped [] [#x [Wrapped] #x [Wrapped {:x 1}]])
                                (def ^{:cljf.jsx/params [[{:label string}]]} WrappedTagged (identity Tagged))
                                (defn wrapped-tagged [] [#x [WrappedTagged {:label \"a\"}] #x [WrappedTagged {:label 1}]])
                                (def ^{:cljf.jsx/params []} WrappedMemo Memo)
                                (defn wrapped-memo [] [#x [WrappedMemo] #x [WrappedMemo {:x 1}]])"
                               ms)
                             ;; a runtime relative to the namespace's source
                             (write-source! src 'test.rel
                               "(ns ^{:jsx-import-source \"./rt\"} test.rel)
                                (defn bad [] #x [:b {:y 1}])
                                (defn el [] #x [:b])"
                               ms)
                             ;; a runtime whose types don't export JSX
                             (write-source! src 'test.nojsx
                               "(ns ^{:jsx-import-source \"nojsx\"} test.nojsx)

                                (defn ok [] #x [:div {:onClik 1}])
                                (defn el [] #x [:div])"
                               ms)])
          ts       (doto (io/file dir "ts") .mkdirs)
          runtime  (fn [elements]
                     (str (when elements (str "export namespace JSX { type Element = {jsx: true}; interface IntrinsicElements {" elements "} }\n"))
                          "export function jsx(type: any, props: unknown, key?: any): any;\n"
                          "export function jsxs(type: any, props: unknown, key?: any): any;\n"
                          "export const Fragment: (props: {children?: any}) => any;\n"))
          ;; a JSX runtime's types, as react/jsx-runtime's
          _        (spit (io/file ts "jsx-runtime.d.ts")
                     (runtime (str " div: {className?: string; onClick?: (e: MouseEvent) => void; \"aria-busy\"?: boolean; style?: {top?: number}; children?: any};"
                                   " span: {children?: any} ")))
          _        (spit (io/file ts "nojsx-runtime.d.ts") (runtime nil))
          _        (doto (io/file src "rt" "jsx-runtime.js") io/make-parents (spit "export function jsx() {}\n"))
          _        (spit (io/file src "rt" "jsx-runtime.d.ts") (runtime " b: {x?: number} "))
          _        (spit (io/file ts "my-ui.ts")
                     (str "export function Button(props: {label: string; onPress?: (e: MouseEvent) => void}): any { return null; }\n"
                          "export function Gen<V>(props: {items: V[]; render: (v: V) => string}): any { return null; }\n"
                          "export class Cls { constructor(props: {label: string}) {} }\n"
                          ;; a polymorphic component, as MUI's
                          "export declare const Memo: {(props: {}): any; readonly $$typeof: symbol};\n"
                          "export declare const Poly: {<C extends string>(props: {component: C; href?: string}): any; (props: {label: string}): any};\n"))
          _        (spit (io/file ts "tsconfig.json")
                     (str "{\"compilerOptions\": {\"paths\": {\"my-ui\": [\"./my-ui.ts\"],"
                          " \"react/jsx-runtime\": [\"./jsx-runtime.d.ts\"], \"nojsx/jsx-runtime\": [\"./nojsx-runtime.d.ts\"]}}}"))
          warnings (atom [])
          out      (io/file dir "out")]
      (binding [esm/*generated-sources* sources
                ana/*cljs-warning-handlers* [(fn [type env extra]
                                               (when (= :ts-check type)
                                                 (swap! warnings conj [(.getName (io/file (str ana/*cljs-file*))) (:line env) (:message extra)])))]]
        (esm/build {:main 'test.jsx :output-dir (str out) :watch-dirs [(str src)]
                    :ts-check {:tsc test-tsc :tsconfig (str (io/file ts "tsconfig.json"))}}))
      (testing "#x literals' props are checked as JSX's: a tag's against the runtime's intrinsic elements (hyphenated
                attributes go anywhere, a misspelled tag fails), a function component's against its props (a generic
                one's inferred), a ClojureScript one's against its props param's map tag (closed unless it's open, its
                keywords' values passed as they are), one without params taking none, as does a var marked :cljf.jsx/params [] (of React's memo's type too), one marked with a props tag taking its; untagged ClojureScript, class and overloaded components and custom
                elements aren't, nor are tags of a runtime without JSX types; a namespace's relative runtime is its source's; a function returning an
                element is inferred to return its runtime's JSX.Element, in other namespaces too (any of a runtime
                without JSX types)"
        (is (= [["test_jsx.cljs" 11 "TS2353"] ["test_jsx.cljs" 12 "TS2322"] ["test_jsx.cljs" 13 "TS2769"]
                ["test_jsx.cljs" 14 "TS2769"] ["test_jsx.cljs" 15 "TS2769"] ["test_jsx.cljs" 16 "TS2345"]
                ["test_jsx.cljs" 17 "TS2322"] ["test_jsx.cljs" 20 "TS2339"] ["test_jsx.cljs" 21 "TS2339"]
                ["test_jsx.cljs" 29 "TS2769"] ["test_jsx.cljs" 30 "TS2769"] ["test_jsx.cljs" 31 "TS2769"]
                ["test_jsx.cljs" 32 "TS2769"] ["test_jsx.cljs" 33 "TS2769"] ["test_jsx.cljs" 34 "TS2769"]
                ["test_jsx.cljs" 36 "TS2769"] ["test_jsx.cljs" 37 "TS2769"] ["test_jsx.cljs" 38 "TS2353"] ["test_jsx.cljs" 39 "TS2353"]
                ["test_jsx.cljs" 40 "TS2353"] ["test_jsx.cljs" 41 "TS2353"] ["test_jsx.cljs" 43 "TS2353"]
                ["test_jsx.cljs" 45 "TS2769"] ["test_jsx.cljs" 47 "TS2353"]
                ["test_rel.cljs" 2 "TS2353"]]
               (mapv (fn [[file line message]] [file line (re-find #"TS\d+" message)]) (sort @warnings)))
            (pr-str @warnings)))
      (testing "with :strict-null, a prop's nil is a prop left out (React's undefined)"
        (reset! warnings [])
        (binding [esm/*generated-sources* sources
                  ana/*cljs-warning-handlers* [(fn [type env extra]
                                                 (when (= :ts-check type)
                                                   (swap! warnings conj [(.getName (io/file (str ana/*cljs-file*))) (:line env)])))]]
          (esm/build {:main 'test.jsx :output-dir (str (io/file dir "out-strict")) :watch-dirs [(str src)]
                      :ts-check {:tsc test-tsc :tsconfig (str (io/file ts "tsconfig.json")) :strict-null true}}))
        (is (= [["test_jsx.cljs" 11] ["test_jsx.cljs" 12] ["test_jsx.cljs" 13] ["test_jsx.cljs" 14] ["test_jsx.cljs" 15]
                ["test_jsx.cljs" 16] ["test_jsx.cljs" 17] ["test_jsx.cljs" 20] ["test_jsx.cljs" 21]
                ["test_jsx.cljs" 29] ["test_jsx.cljs" 30] ["test_jsx.cljs" 31] ["test_jsx.cljs" 32] ["test_jsx.cljs" 33]
                ["test_jsx.cljs" 34] ["test_jsx.cljs" 36] ["test_jsx.cljs" 37] ["test_jsx.cljs" 38] ["test_jsx.cljs" 39]
                ["test_jsx.cljs" 40] ["test_jsx.cljs" 41] ["test_jsx.cljs" 43] ["test_jsx.cljs" 45] ["test_jsx.cljs" 47] ["test_rel.cljs" 2]]
               (sort @warnings))))
      (testing "without :ts-check, the runtime's calls aren't cast"
        (binding [esm/*generated-sources* sources]
          (esm/build {:main 'test.jsx :output-dir (str (io/file dir "out-plain")) :watch-dirs [(str src)]}))
        (is (re-find #"CljfJsx" (slurp (io/file out "test" "jsx.js"))))
        (is (not (re-find #"CljfJsx" (slurp (io/file dir "out-plain" "test" "jsx.js")))))))))

(deftest ts-check-unions
  (if-not test-tsc
    (println "ts-check-unions skipped: no TypeScript (set CLJF_TEST_NODE_MODULES)")
    (let [dir      (temp-dir)
          src      (doto (io/file dir "src") .mkdirs)
          lib      "(ns test.un-lib (:require [cljf.ext :refer [defalias defunion defunion-by extend-union]]))
                    (defunion Kind)
                    (def k-a :a)
                    (extend-union Kind k-a :b)
                    (defn kind ^[or nil Kind] [x] (:kind x))
                    (defmulti handle kind)
                    (defmethod handle :a [_] 1)
                    (defmethod handle :default [_] 0)
                    (defmulti handle2 (fn [x _] (kind x)))
                    (defmulti loose kind :hierarchy (atom (make-hierarchy)))
                    (defmulti untyped :kind)
                    (defunion Sub) (extend-union Sub :s) (extend-union Kind Sub)
                    (defunion C1) (defunion C2) (extend-union C1 :c1 C2) (extend-union C2 :c2 C1)
                    (defn gkind ^[for [X any] [fn [X] [or nil Kind]]] [x] (:kind x))
                    (defmulti generic gkind)
                    (defmulti shadowed (fn [kind] (kind)))
                    (defunion Empty) (defalias EB {:t Empty & any}) (defunion-by EU [:t] EB)
                    (defn et ^[? Empty] [^[? EU] x] (get x :t))"
          ext      (fn [extend?]
                     (str "(ns test.un-ext (:require [test.un-lib :as lib]))\n"
                          (if extend? "(extend-union lib/Kind :c)" "") "\n"
                          "(defmethod lib/handle :c [_] 3)"))
          uses     "(ns test.un (:require [test.un-lib :as lib] [test.un-ext]))
                    (defmethod lib/handle :d [_] 4)
                    (defmethod lib/handle2 :b [_ _] 2)
                    (defmethod lib/handle2 :e [_ _] 2)
                    (defmethod lib/loose :anything [_] 5) (defmethod lib/untyped :anything [_] 5)
                    (defn eq [x] [(= :c (lib/kind x)) (= :z (lib/kind x)) (not= lib/k-a (lib/kind x)) (= :z (:other x))])
                    (defn cs [x] (case (lib/kind x) :a 1 :c 2 :zz 3 0))
                    (defn h [^[lib/Kind] k] k) (h :b) (h :c) (h :q)
                    (defmethod lib/generic :a [_] 1) (defmethod lib/generic :q [_] 1)
                    (defmethod lib/shadowed :anything [_] 1)
                    (h :s) (defn c [^[lib/C1] x] x) (c :c2) (c :bogus)
                    (defn ka ^[or :a nil] [x] (when x :a)) (defn kb ^[or :b nil] [x] (when x :b))
                    (defn ne [x] [(= (ka x) (kb x)) (= :a (kb x))])
                    (defn e [^[lib/Empty] k] k) (e :anything) (lib/et {:t :anything})"
          warnings (atom [])
          ms       (- (System/currentTimeMillis) 60000)
          ;; test.un-ext's source modified at ext-ms, the others' at ms: only
          ;; it is recompiled once it changes
          build    (fn [extend? ext-ms out]
                     (reset! warnings [])
                     (binding [esm/*generated-sources* (into {} [(write-source! src 'test.un uses ms)
                                                                 (write-source! src 'test.un-lib lib ms)
                                                                 (write-source! src 'test.un-ext (ext extend?) ext-ms)])
                               ana/*cljs-warning-handlers* [(fn [type env extra]
                                                              (when (= :ts-check type)
                                                                (swap! warnings conj [(.getName (io/file (str ana/*cljs-file*))) (:line env) (:message extra)])))]]
                       (esm/build {:main 'test.un :output-dir (str (io/file dir out)) :watch-dirs [(str src)]
                                   :ts-check {:tsc test-tsc}}))
                     (mapv (fn [[file line message]] [file line (re-find #"TS\d+" message)]) (sort @warnings)))]
      (testing "a cljf.ext/defunion's keywords are those extend-union adds in any namespace (a keyword, a var
                defined as one or another union's, cycles too): a defmethod's dispatch value is checked against its
                multimethod's dispatch fn's return type (of a var, a generic one's as of its bounds, or of a fn
                calling one, not its own param), unless it has a :hierarchy; = and not= of keywords never equal
                (without :strict-null, those that may both be nil too), case's branches and tagged params are
                checked against it"
        (is (= [["test_un.cljs" 2 "TS1360"] ["test_un.cljs" 4 "TS1360"] ["test_un.cljs" 6 "TS2345"]
                ["test_un.cljs" 7 "TS2678"] ["test_un.cljs" 8 "TS1360"] ["test_un.cljs" 9 "TS1360"]
                ["test_un.cljs" 11 "TS1360"] ["test_un.cljs" 13 "TS2345"] ["test_un.cljs" 13 "TS2345"]]
               (build true ms "out"))
            (pr-str @warnings)))
      (testing "the .d.ts exports the union, as any"
        (is (string/includes? (slurp (io/file dir "out" "test" "un_lib.d.ts")) "export type Kind = any;\n")))
      (testing "a namespace no longer extending a union rechecks the others' uses of its keywords"
        (is (= [["test_un-ext.cljs" 3 "TS1360"] ["test_un.cljs" 2 "TS1360"] ["test_un.cljs" 4 "TS1360"]
                ["test_un.cljs" 6 "TS2345"] ["test_un.cljs" 6 "TS2345"] ["test_un.cljs" 7 "TS2678"]
                ["test_un.cljs" 7 "TS2678"] ["test_un.cljs" 8 "TS1360"] ["test_un.cljs" 8 "TS1360"]
                ["test_un.cljs" 9 "TS1360"] ["test_un.cljs" 11 "TS1360"] ["test_un.cljs" 13 "TS2345"]
                ["test_un.cljs" 13 "TS2345"]]
               (build false (System/currentTimeMillis) "out"))
            (pr-str @warnings)))
      (testing "with :strict-null, = of keyword types that may both be nil isn't reported"
        (reset! warnings [])
        (binding [esm/*generated-sources* (into {} [(write-source! src 'test.un uses ms)
                                                    (write-source! src 'test.un-lib lib ms)
                                                    (write-source! src 'test.un-ext (ext true) ms)])
                  ana/*cljs-warning-handlers* [(fn [type env extra]
                                                 (when (= :ts-check type)
                                                   (swap! warnings conj [(.getName (io/file (str ana/*cljs-file*))) (:line env) (:message extra)])))]]
          (esm/build {:main 'test.un :output-dir (str (io/file dir "out-strict")) :watch-dirs [(str src)]
                      :ts-check {:tsc test-tsc :strict-null true}}))
        (is (= [["test_un.cljs" 13 "TS2345"]]
               (keep (fn [[file line message]] (when (= 13 line) [file line (re-find #"TS\d+" message)])) @warnings))
            (pr-str @warnings)))
      (testing "extending a name that isn't a union's, or with a var that isn't a keyword's, fails the compile"
        (doseq [[form msg] [["(extend-union Nope :a)" "extend-union Nope: Nope is neither a defunion's nor a defunion-by's name"]
                            ["(def n 1) (extend-union lib/Kind n)"
                             "extend-union lib/Kind: n is neither a var defined as a keyword nor a defunion's name"]]]
          (is (= msg
                 (try (binding [esm/*generated-sources* (into {} [(write-source! src 'test.un-lib lib ms)
                                                                  (write-source! src 'test.un
                                                                    (str "(ns test.un (:require [test.un-lib :as lib]))\n" form)
                                                                    (+ (System/currentTimeMillis) 1000))])]
                        (esm/build {:main 'test.un :output-dir (str (io/file dir "out-bad")) :watch-dirs [(str src)]
                                    :ts-check {:tsc test-tsc}}))
                      nil
                      (catch Exception e
                        (some #(re-find #"extend-union [^\n]*name" (str (ex-message %)))
                              (take-while some? (iterate ex-cause e)))))))))
      (testing "without :ts-check, defmethod's dispatch values aren't cast"
        (binding [esm/*generated-sources* (into {} [(write-source! src 'test.un uses ms)
                                                    (write-source! src 'test.un-lib lib ms)
                                                    (write-source! src 'test.un-ext (ext true) ms)])]
          (esm/build {:main 'test.un :output-dir (str (io/file dir "out-plain")) :watch-dirs [(str src)]}))
        (is (not (string/includes? (slurp (io/file dir "out-plain" "test" "un.js")) "@satisfies")))))))

(deftest ts-check-by-unions
  (if-not test-tsc
    (println "ts-check-by-unions skipped: no TypeScript (set CLJF_TEST_NODE_MODULES)")
    (let [dir      (temp-dir)
          src      (doto (io/file dir "src") .mkdirs)
          lib      "(ns test.bu-lib (:require [cljf.ext :refer [defalias defunion defunion-by extend-union]]))
                    (defunion Kind) (extend-union Kind :a :b :c)
                    (defalias Base {:id string :data {:kind Kind & any} & any})
                    (defunion-by Obj [:data :kind] Base)
                    (defalias A [and Base {:data {:kind :a :size number}}])
                    (extend-union Obj A)
                    (defn size [^[Obj :a] o] (:size (:data o)))
                    (defunion-by Strict [:kind])"
          ;; outside the source directories checked
          out-ns   "(ns test.bu-out (:require [test.bu-lib :as lib] [cljf.ext :refer [defalias extend-union]]))
                    (defalias C [and lib/Base {:data {:kind :c :n number}}]) (extend-union lib/Obj C)"
          uses     "(ns test.bu (:require [test.bu-lib :as lib] [test.bu-out] [cljf.ext :refer [defalias defunion defunion-by extend-union]]))
                    (defalias B [and lib/Base {:data {:kind :b :name string}}]) (extend-union lib/Obj B)
                    (defn sz [^[lib/Obj :b] o] (lib/size o))
                    (defn ok [^[lib/Obj :a] o] (lib/size o))
                    (defn whole [^[lib/Obj] o] (lib/size o))
                    (defn fb [^[lib/Obj :c] o] (lib/size o))
                    (defn up ^[lib/Obj] [^[lib/Obj :c] o] o)
                    (defn nm ^[string] [^[lib/Obj :b] o] (:name (:data o))) (defn lk ^[number] [^[lib/Obj :b] o] (:name (:data o)))
                    (defalias S {:kind :s}) (extend-union lib/Strict S)
                    (defn st [^[lib/Strict] o] o) (st {:kind :s}) (st {:kind :t})
                    (defn either ^[lib/Obj] [^[lib/Obj [or :a :b]] o] o)
                    (defn gen ^[for [T lib/Kind] [fn [T [lib/Obj T]] [lib/Obj T]]] [k o] o)
                    (defn gb ^[lib/Obj :a] [^[lib/Obj :b] o] (gen :b o)) (defn ga ^[lib/Obj :a] [^[lib/Obj :a] o] (gen :a o))
                    (defn ai ^[lib/Obj] [^[lib/Obj] o] (assoc-in o [:data :size] 1)) (defn ai2 ^[lib/Obj :a] [^[lib/Obj :a] o] (assoc-in o [:data :size] \"x\"))
                    (defunion K2) (extend-union K2 :x) (defalias B2 {:k K2 & any}) (defunion-by U2 [:k] B2) (defalias X2 [and B2 {:k :x :n number}]) (extend-union U2 X2)
                    (defn g2 ^[U2 :x] [^[U2] o] o)"
          ms       (- (System/currentTimeMillis) 60000)
          warnings (atom [])
          build    (fn [uses out]
                     (reset! warnings [])
                     (binding [esm/*generated-sources* (into {} [(write-source! src 'test.bu uses (+ ms (count out)))
                                                                 (write-source! src 'test.bu-lib lib ms)
                                                                 (write-source! (doto (io/file dir "outside") .mkdirs) 'test.bu-out out-ns ms)])
                               ana/*cljs-warning-handlers* [(fn [type env extra]
                                                              (when (= :ts-check type)
                                                                (swap! warnings conj [(:line env) (:message extra)])))]]
                       (esm/build {:main 'test.bu :output-dir (str (io/file dir out)) :watch-dirs [(str src)]
                                   :ts-check {:tsc test-tsc}}))
                     (mapv (fn [[line message]] [line (re-find #"TS\d+" message)]) (sort @warnings)))]
      (testing "a cljf.ext/defunion-by's variants are the defaliases extend-union adds in any namespace, by their
                keyword at its path: [Union k] is the variants of k's keywords (of a type param's too, inferred from
                another param), and of a keyword none has, the fallback with it there; without a fallback, its
                keywords are its variants'. assoc-in checks and keeps each variant's type, a union whose variants
                have all its keywords has no fallback left, and a variant in a namespace that isn't checked is the
                fallback's, not any"
        (is (= [[3 "TS1360"] [5 "TS1360"] [6 "TS1360"] [8 "TS2322"] [10 "TS1360"] [13 "TS2322"] [14 "TS2322"] [14 "TS2345"]]
               (build uses "out"))
            (pr-str @warnings)))
      (testing "the .d.ts exports the union, as any of a keyword"
        (is (string/includes? (slurp (io/file dir "out" "test" "bu_lib.d.ts")) "export type Obj<K = never> = any;\n")))
      (testing "a variant is a defalias with one keyword at the union's path, a fallback a defalias"
        (doseq [[form msg] [["(extend-union lib/Obj :a)" "extend-union lib/Obj: a member is a defalias' name, got :a"]
                            ["(defalias N {:data {:kind [or :a :b]}}) (extend-union lib/Obj N)"
                             "extend-union lib/Obj: N has no keyword at [:data :kind] of its own"]
                            ["(defunion-by X [:a] Nope)" "defunion-by X: Nope isn't a defalias' name"]
                            ["(defunion-by X :a)" "defunion-by X: a path is a vector of keywords, got :a"]]]
          (is (= msg
                 (try (binding [esm/*generated-sources* (into {} [(write-source! src 'test.bu-lib lib ms)
                                                                  (write-source! src 'test.bu
                                                                    (str "(ns test.bu (:require [test.bu-lib :as lib] [cljf.ext :refer [defalias defunion-by extend-union]]))\n" form)
                                                                    (+ (System/currentTimeMillis) 1000))])]
                        (esm/build {:main 'test.bu :output-dir (str (io/file dir "out-bad")) :watch-dirs [(str src)]
                                    :ts-check {:tsc test-tsc}}))
                      nil
                      (catch Exception e
                        (some #(re-find #"(?:extend-union|defunion-by) [^\n]*" (str (ex-message %)))
                              (take-while some? (iterate ex-cause e))))))))))))

(deftest ts-check-by-union-methods
  (if-not test-tsc
    (println "ts-check-by-union-methods skipped: no TypeScript (set CLJF_TEST_NODE_MODULES)")
    (let [dir      (temp-dir)
          src      (doto (io/file dir "src") .mkdirs)
          lib      (str "(ns test.bm-lib (:require [cljf.ext :refer [defalias defunion defunion-by extend-union]]))\n"
                        "(defunion Kind) (extend-union Kind :a :b :c)\n"
                        "(defalias Base {:t :o :data {:kind Kind & any} & any}) (defunion-by Obj [:data :kind] Base)\n"
                        "(defalias A [and Base {:data {:kind :a :size number}}]) (defalias B [and Base {:data {:kind :b :name string}}])\n"
                        "(extend-union Obj A B)\n"
                        "(defn kind ^[Kind] [^[Obj] o] (get-in o [:data :kind]))\n"
                        "(defn id ^[string] [^[Obj] o] (:id o))\n"
                        "(defmulti m kind) (defmulti m2 (fn [_db o] (kind o))) (defmulti m3 (fn [o] (get-in o [:data :kind])))\n"
                        ;; a union of others, told apart at another path
                        "(defunion-by Outer [:t]) (extend-union Outer Obj) (defn t ^[keyword] [^[Outer] x] (:t x)) (defmulti mo t)\n"
                        ;; get and ->, not a get with a default; a default of a var of a keyword
                        "(defn t2 ^[keyword] [^[Outer] x] (get x :t)) (defmulti mo2 t2)\n"
                        "(defn t3 ^[keyword] [^[Outer] x] (get x :t :o)) (defmulti mo3 t3)\n"
                        "(defn kind2 ^[Kind] [^[Obj] o] (-> o :data :kind)) (defmulti m4 kind2)\n"
                        "(def fb :a) (defmulti m6 kind :default fb)\n"
                        ;; of a param that may be nil
                        "(defn kn ^[? Kind] [^[? Obj] o] (get-in o [:data :kind])) (defmulti m7 kn)\n"
                        "(defn kn2 ^[? Kind] [^[or nil Obj] o] (-> o :data :kind)) (defmulti m8 kn2)\n"
                        ;; Outer's :t, or its Obj variant's kind
                        "(defalias P {:t :p :n number & any}) (extend-union Outer P) (def ko :o)\n"
                        "(defn ok ^[keyword] [^[? Outer] x] (if (= :o (:t x)) (get-in x [:data :kind]) (:t x))) (defmulti mn ok)\n"
                        "(defn ok2 ^[keyword] [^[Outer] x] (if (= (get x :t) ko) (-> x :data :kind) (get x :t))) (defmulti mn2 ok2)\n"
                        ;; another of Outer's, of :r, whose :p is P's :t too; a case over both
                        ;; a plain variant of :r too, ahead of R
                        "(defalias RP {:t :r :z number}) (extend-union Outer RP)\n"
                        "(defalias RB {:t :r :r [or :r1 :p :r]}) (defunion-by R [:r] RB) (extend-union Outer R)\n"
                        "(defalias R1 [and RB {:r :r1 :m number}]) (defalias R2 [and RB {:r :p :s string}]) (extend-union R R1 R2)\n"
                        "(defn oc ^[keyword] [^[Outer] x] (case (:t x) :o (get-in x [:data :kind]) :r (:r x) (:t x))) (defmulti mc oc)\n"
                        ;; of a key of a map param, destructured
                        "(defn pk [{:keys [o]}] (kn o)) (defmulti mp pk) (defmulti mp2 (fn [_db {:keys [o]}] (kn o)))\n"
                        "(defmulti mp3 (fn [{x :o}] (kind x))) (defn pc [{:keys [x]}] (oc x)) (defmulti mpc pc)\n"
                        ;; not of a key with a default, a param a local shadows, nor a case of a default only
                        "(defmulti mpo (fn [{:keys [o] :or {o nil}}] (kn o))) (defn sh [^[? Obj] o {:keys [o]}] (get-in o [:data :kind])) (defmulti msh sh)\n"
                        "(defn dc [m] (case (:k m) (:k m))) (defmulti md dc)\n"
                        "(defn sg [^[? Obj] o {:keys [get-in]}] (get-in o [:data :kind])) (defmulti msg sg)\n"
                        ;; of the last param binding a name
                        "(defmulti mdd (fn [{:keys [o]} {:keys [o]}] (kn o))) (defn dd [{:keys [o]} {:keys [o]}] (kn o)) (defmulti mdd2 dd)\n")
          ;; a get of its own
          lib2     (str "(ns test.bm-lib2 (:refer-clojure :exclude [get]) (:require [test.bm-lib :as lib]))\n"
                        "(defn get [_ _] :o) (defn t ^[keyword] [^[lib/Outer] x] (get x :t)) (defmulti m t)\n")
          uses     (string/join "\n"
                     ["(ns test.bm (:require [test.bm-lib :as lib] [test.bm-lib2 :as lib2]))"
                      "(defn num ^[number] [^[number] x] x) (def kb :b)"
                      "(defmethod lib/m :a [o] (num (:size (:data o))))"
                      "(defmethod lib/m :b [o] (num (:name (:data o))))"
                      "(defmethod lib/m2 :b [_db o] (num (:name (:data o))))"
                      "(defmethod lib/m kb [o] (num (:name (:data o))))"
                      "(defmethod lib/m :default [o] (num (:name (:data o))))"
                      "(defmethod lib/m :b [^[any] o] (num (:name (:data o))))"
                      "(defmethod lib/m3 :b [o] (num (:name (:data o))))"
                      "(defmethod lib/m :b ([o] (num (:name (:data o)))) ([o _] o))"
                      "(defmethod lib/m :b named [{{n :name} :data}] (num n))"
                      "(defn only-b [^[lib/Obj :b] o] o) (defmethod lib/mo :o [x] (only-b x))"
                      "(defmethod lib/mo :o [x] (lib/kind x))"
                      "(defmethod lib/mo2 :o [x] (only-b x))"
                      "(defmethod lib/mo3 :o [x] (only-b x))"
                      "(defmethod lib/m4 :b [o] (num (:name (:data o))))"
                      "(defmethod lib/m6 lib/fb [o] (only-b o))"
                      "(defmethod lib2/m :o [x] (only-b x))"
                      "(defmethod lib/m6 :b [o] (num (:name (:data o))))"
                      "(defmethod lib/m7 :b [o] (num (:name (:data o))))"
                      "(defmethod lib/m7 nil [o] (num (:name (:data o))))"
                      "(defmethod lib/m8 :b [o] (num (:name (:data o))))"
                      "(defmethod lib/mn :b [x] (only-b x)) (defmethod lib/mn :p [x] (num (:n x)))"
                      "(defmethod lib/mn :a [x] (only-b x))"
                      "(defmethod lib/mn :p [x] (only-b x))"
                      "(defmethod lib/mn2 :b [x] (only-b x)) (defmethod lib/mn2 :p [x] (num (:n x)))"
                      "(defmethod lib/mn2 :a [x] (only-b x))"
                      "(defmethod lib/mc :b [x] (only-b x)) (defmethod lib/mc :r1 [x] (num (:m x)))"
                      "(defmethod lib/mc :r1 [x] (only-b x))"
                      "(defn only-p [^[lib/P] x] x) (defmethod lib/mc :p [x] (only-p x))"
                      (str "(defmethod lib/mp :b [{:keys [o z]}] (only-b o)) (defmethod lib/mp2 :b [_ {:keys [o]}] (only-b o))"
                           " (defmethod lib/mp3 :b [{x :o}] (only-b x))")
                      "(defmethod lib/mp :a [{:keys [o]}] (only-b o))"
                      "(defmethod lib/mp2 :a [_ {:keys [o]}] (only-b o))"
                      "(defmethod lib/mp3 :a [{x :o}] (only-b x))"
                      "(defmethod lib/mpc :b [{:keys [x]}] (only-b x)) (defmethod lib/mpc :r1 [{:keys [x]}] (num (:m x)))"
                      "(defmethod lib/mpc :r1 [{:keys [x]}] (only-b x))"
                      "(defn only-rr [^[lib/R :r] x] x) (defmethod lib/mc :r [x] (only-rr x))"
                      "(defmethod lib/mpo :a [{:keys [o]}] (only-b o)) (defmethod lib/msh :a [o _] (only-b o))"
                      "(defmethod lib/msg :a [o _] (only-b o))"
                      "(defmethod lib/mdd :a [{:keys [o]} _] (only-b o)) (defmethod lib/mdd2 :a [{:keys [o]} _] (only-b o))"
                      "(defmethod lib/mdd :a [_ {:keys [o]}] (only-b o))"
                      "(defmethod lib/mdd2 :a [_ {:keys [o]}] (only-b o))"])
          warnings (atom [])]
      (binding [esm/*generated-sources* (into {} [(write-source! src 'test.bm uses (System/currentTimeMillis))
                                                  (write-source! src 'test.bm-lib lib (System/currentTimeMillis))
                                                  (write-source! src 'test.bm-lib2 lib2 (System/currentTimeMillis))])
                ana/*cljs-warning-handlers* [(fn [type env extra]
                                               (when (= :ts-check type)
                                                 (swap! warnings conj [(:line env) (:message extra)])))]]
        (esm/build {:main 'test.bm :output-dir (str (io/file dir "out")) :watch-dirs [(str src)]
                    :ts-check {:tsc test-tsc}}))
      (testing "a defmethod's param is its dispatch value's variant of a cljf.ext/defunion-by union when the
                multimethod dispatches on a fn that only reads the union's path of its param tagged with it (or with it
                or nil, of whose nil dispatch value it isn't), or on a
                fn calling one with that param: of a keyword or a var of one, not of the default, nor of a param with
                its own tag, nor of a dispatch fn that reads the path of an untagged param, with a get of its own or a
                get with a default value. A defunion-by is another's variant of its fallback's keyword at the other's
                path, as all of its variants. A dispatch fn reading the union's path, or for one of its keywords whose
                variant is a defunion-by the variant's path (an if's or a case's), types a method of a keyword as the
                variant of each union with it at its path. A dispatch fn passing a key of a map param it destructures to
                such a fn types a method's param as a map of the variant at the key, not of a key with a default, and a
                keyword whose branch reads a nested union's path as that union's variant only. Not of a read or op a
                local shadows, but of the last param binding the name"
        (is (= [[4 "TS1360"] [5 "TS1360"] [6 "TS1360"] [10 "TS1360"] [11 "TS1360"] [12 "TS1360"] [14 "TS1360"]
                [16 "TS1360"] [19 "TS1360"] [20 "TS1360"] [22 "TS1360"]
                [24 "TS1360"] [25 "TS1360"] [27 "TS1360"]
                [29 "TS1360"] [30 "TS1360"] [32 "TS1360"] [33 "TS1360"] [34 "TS1360"] [36 "TS1360"]
                [41 "TS1360"] [42 "TS1360"]]
               (mapv (fn [[line message]] [line (re-find #"TS\d+" message)]) (sort @warnings)))
            (pr-str @warnings))))))

(deftest ts-check-type-guards
  (if-not test-tsc
    (println "ts-check-type-guards skipped: no TypeScript (set CLJF_TEST_NODE_MODULES)")
    (let [dir      (temp-dir)
          src      (doto (io/file dir "src") .mkdirs)
          lib      (str "(ns test.tg-lib (:require [cljf.ext :refer [defalias defunion defunion-by extend-union]]))\n"
                        "(defunion Kind) (extend-union Kind :a :b)\n"
                        "(defalias Base {:data {:kind Kind & any} & any}) (defunion-by Obj [:data :kind] Base)\n"
                        "(defalias A [and Base {:data {:kind :a :size number}}]) (defalias B [and Base {:data {:kind :b :name string}}])\n"
                        "(extend-union Obj A B)\n"
                        "(defn kind ^[Kind] [^[Obj] o] (get-in o [:data :kind]))\n"
                        "(defn a? ^[is A] [o] (= :a (kind o)))\n"
                        "(defn kind? ^[for [K Kind] [fn [any K] [is [Obj K]]]] [o k] (= k (kind o)))\n"
                        "(defn tagged-a? ^[is A] [^[Obj] o] (= :a (kind o))) (def ka :a)\n"
                        "(defn absent? ^[is nil] [x] (nil? x))\n"
                        "(defn touch ^[for [T Obj] [fn [T] T]] [o] o) (defn reset ^[Obj] [^[Obj] o] o)\n")
          uses     (string/join "\n"
                     ["(ns test.tg (:require [test.tg-lib :as lib]))"
                      "(defn only-a [^[lib/A] x] x) (defn only-b [^[lib/B] x] x)"
                      "(defn f1 [^[lib/Obj] o] (when (lib/a? o) (only-a o)))"
                      "(defn f2 [^[lib/Obj] o] (if (lib/a? o) (only-a o) (only-b o)))"
                      "(defn f3 [^[lib/Obj] o] (if (lib/a? o) (only-b o) (only-a o)))"
                      "(defn f4 [^[lib/Obj] o] (and (lib/a? o) (only-a o)))"
                      "(defn f5 [^[lib/Obj] o] (when (lib/kind? o :a) (only-a o)))"
                      "(defn f6 [^[lib/Obj] o] (when (lib/kind? o :b) (only-a o)))"
                      "(defn f7 [^[lib/Obj] o] (when-not (lib/a? o) (only-a o)))"
                      "(defn f8 [^[lib/Obj] o] (cond (lib/a? o) (only-a o) (lib/kind? o :b) (only-b o) :else nil))"
                      "(defn f9 [^[lib/Obj] o] (only-a o))"
                      "(defn bad? ^[is lib/A] [^[lib/Obj] o] (:data o))"
                      "(defn f10 [^[lib/Obj] o] (when (lib/a? o) (lib/a? o)))"
                      "(defn f11 [^[lib/Obj] o] (when (lib/tagged-a? o) (only-a o)))"
                      "(defn f12 [^[lib/Obj] o] (when (lib/kind? o lib/ka) (only-a o)))"
                      "(defn f13 [^[lib/Obj] o ^[lib/Kind] k] (if (lib/kind? o k) nil (only-a o)))"
                      "(defn takes-num-fn [^[fn [number] string] f] f) (defn f14 [] (takes-num-fn lib/a?))"
                      "(defn f15 [x] (if (lib/absent? x) nil x))"
                      "(defn f16 [^[lib/Obj] o x] (when (and (lib/a? o) x) (only-a o)))"
                      "(defn f17 [^[lib/Obj] o x] (when (and (lib/a? o) x (:k x)) (only-b o)))"
                      "(defn f18 [^[lib/Obj] o x] (and (lib/a? o) (:k x) (only-a o)))"
                      "(defn f19 [^[lib/Obj] o] (cond-> o (lib/a? o) only-a))"
                      "(defn f20 [^[lib/Obj] o] (cond-> o (lib/a? o) only-b))"
                      "(defn f21 [^[lib/Obj] o] (cond-> o (lib/kind? o :b) (only-b) (lib/a? o) only-a))"
                      "(defn f22 [^[lib/Obj] o] (cond-> o (= :a (lib/kind o)) only-a))"
                      "(defn f23 [^[lib/Obj] o ^[lib/Obj] p] (cond-> o (lib/a? p) only-a))"
                      "(defn f24 [o] (cond-> o (lib/a? o) only-b))"
                      "(defn f25 [^[lib/Obj] o] (cond-> o true lib/reset (lib/a? o) only-a))"
                      "(defn f26 [^[lib/Obj] o] (cond-> o true (lib/touch) (lib/a? o) only-a))"
                      "(defn f27 [^[lib/Obj] o x] (when (and (not (nil? x)) (lib/a? o) (:k x)) (only-a o)))"
                      "(defn f28 [^[lib/Obj] o x] (when (and (not (nil? x)) (lib/a? o) (:k x)) (only-b o)))"
                      "(defn f29 [^[lib/Obj] o x] (let [ok? (not (nil? x))] (when (and ok? (lib/a? o) (:k x)) (only-a o))))"])
          warnings (atom [])]
      (binding [esm/*generated-sources* (into {} [(write-source! src 'test.tg uses (System/currentTimeMillis))
                                                  (write-source! src 'test.tg-lib lib (System/currentTimeMillis))])
                ana/*cljs-warning-handlers* [(fn [type env extra]
                                               (when (= :ts-check type)
                                                 (swap! warnings conj [(:line env) (:message extra)])))]]
        (esm/build {:main 'test.tg :output-dir (str (io/file dir "out")) :watch-dirs [(str src)]
                    :ts-check {:tsc test-tsc}}))
      (testing "a fn whose params vector's tag is [is T], or a generic signature's result is, is a type guard of its
                first param: an if's or when's test calling it narrows its argument, a local, to a T in the then
                branch and to the rest in the else branch, and an and's in the forms after it. Its body returns a
                boolean. A tagged first param narrows too, a generic one's only of exact keywords (of a value of
                the union, its false branch isn't narrowed), [is nil] is a guard, and a guard passed as a value is
                its predicate. An and of a guard's call and other forms, booleans or not, narrows in them and as a
                when's test, in its body, as does one whose boolean tests come before the call. A cond-> test
                calling a guard of its expression, a local, narrows the threaded value in its step while the steps
                before it return their argument's type (a generic [fn [T] T]), not a test of another local or one
                that isn't a guard's call; an untagged value is narrowed to the guard's type"
        (is (= [[5 "TS1360"] [5 "TS1360"] [8 "TS1360"] [9 "TS1360"] [11 "TS1360"] [12 "TS2322"] [12 "TS2322"]
                [16 "TS1360"] [17 "TS1360"] [20 "TS1360"] [23 "TS1360"] [25 "TS1360"] [26 "TS1360"] [27 "TS1360"]
                [28 "TS1360"] [31 "TS1360"]]
               (mapv (fn [[line message]] [line (re-find #"TS\d+" message)]) (sort @warnings)))
            (pr-str @warnings))))))

(deftest ts-check-case-narrowing
  (if-not test-tsc
    (println "ts-check-case-narrowing skipped: no TypeScript (set CLJF_TEST_NODE_MODULES)")
    (let [dir      (temp-dir)
          src      (doto (io/file dir "src") .mkdirs)
          lib      (str "(ns test.cn-lib (:require [cljf.ext :refer [defalias defunion defunion-by extend-union]]))\n"
                        "(defunion Kind) (extend-union Kind :a :b :c)\n"
                        "(defalias Base {:data {:kind Kind & any} & any}) (defunion-by Obj [:data :kind] Base)\n"
                        "(defalias A [and Base {:data {:kind :a :size number}}]) (defalias B [and Base {:data {:kind :b :name string}}])\n"
                        "(defalias C [and Base {:data {:kind :c}}]) (extend-union Obj A B C)\n"
                        "(defn kind ^[Kind] [^[Obj] o] (get-in o [:data :kind]))\n"
                        "(defn a? ^[is A] [o] (= :a (kind o)))\n")
          uses     (string/join "\n"
                     ["(ns test.cn (:require [test.cn-lib :as lib]))"
                      "(defn only-a [^[lib/A] x] x) (defn only-b [^[lib/B] x] x) (defn a-or-b [^[or lib/A lib/B] x] x)"
                      "(defn f1 [^[lib/Obj] o] (case (lib/kind o) :a (only-a o) :b (only-b o) nil))"
                      "(defn f2 [^[lib/Obj] o] (case (lib/kind o) :a (only-b o) nil))"
                      "(defn f3 [^[lib/Obj] o] (case (lib/kind o) (:a :b) (a-or-b o) :c (a-or-b o) nil))"
                      "(defn f4 [^[lib/Obj] o] (case (get-in o [:data :kind]) :a (only-a o) nil))"
                      "(defn f5 [^[lib/Obj] o] (case (-> o :data :kind) :b (only-a o) nil))"
                      "(defn f6 [o] (case (get-in o [:data :kind]) :b (only-a o) nil))"
                      "(defn f7 [o] (case (lib/kind o) :b (only-a o) nil))"
                      "(defn f8 [^[lib/Obj] o] (case (lib/kind o) :a nil (only-a o)))"
                      "(defn f9 [^[lib/Obj] o] (case (lib/kind o) :a (fn [] (only-a o)) :b (let [o 1] o) nil))"
                      "(defn f10 [^[lib/Obj] o] (loop [o o] (case (lib/kind o) :a (recur (only-a o)) nil)))"
                      "(defn f11 [^[lib/Obj] o] (case (lib/kind o) :c nil (a-or-b o)))"
                      "(defn f12 [^[lib/Obj] o] (case (lib/kind o) :a nil (a-or-b o)))"
                      "(defn f13 [o] (case (lib/kind o) :c nil (only-a o)))"
                      "(defn f14 [^[lib/Obj] o] (case (get-in o [:data :kind]) (:a :c) nil (only-b o)))"
                      "(defn f15 [^[? lib/Obj] o] (case (lib/kind o) :c nil (a-or-b o)))"
                      "(defn needs-extra [^[and lib/A {:extra string & any}] x] x)"
                      "(defn f16 [^[and lib/Obj {:extra string & any}] o] (case (lib/kind o) :a (needs-extra o) nil))"
                      "(defn f17 [^[lib/Obj] o] (when-not (lib/a? o) (case (lib/kind o) :c nil (only-b o))))"
                      "(deftype T [^:mutable ^[lib/Obj] x ^:unsynchronized-mutable ^[lib/Obj] y] Object (f [_] (case (lib/kind x) :a (set! x nil) nil)) (g [_] (case (lib/kind y) :a (set! y nil) nil)))"
                      "(defn f18 [^[lib/Obj] o] (when-not (lib/a? o) (case (lib/kind o) :c nil (only-a o))))"])
          warnings (atom [])]
      (binding [esm/*generated-sources* (into {} [(write-source! src 'test.cn uses (System/currentTimeMillis))
                                                  (write-source! src 'test.cn-lib lib (System/currentTimeMillis))])
                ana/*cljs-warning-handlers* [(fn [type env extra]
                                               (when (= :ts-check type)
                                                 (swap! warnings conj [(:line env) (:message extra)])))]]
        (esm/build {:main 'test.cn :output-dir (str (io/file dir "out")) :watch-dirs [(str src)]
                    :ts-check {:tsc test-tsc}}))
      (testing "case on a dispatch fn's read of a defunion-by union's path of a local, or on a read of the path of a
                local tagged with the union, narrows the local in each branch to its keywords' variants, and in the
                default branch a tagged local to the others: not an untagged one's, nor a local of the name a branch
                binds. Of the local's type there, so what its tag says of a variant stays and an earlier guard's
                narrowing isn't undone, and not of a deftype's mutable field, which a branch may set!"
        (is (= [[4 "TS1360"] [5 "TS1360"] [7 "TS1360"] [9 "TS1360"] [10 "TS1360"] [14 "TS1360"] [22 "TS1360"]]
               (mapv (fn [[line message]] [line (re-find #"TS\d+" message)]) (sort @warnings)))
            (pr-str @warnings))
        (is (some (fn [[line message]] (and (= 10 line) (string/includes? message "'B | C'"))) @warnings)
            (pr-str @warnings))))))

(deftest ts-check-watch-by-unions
  (if-not test-tsc
    (println "ts-check-watch-by-unions skipped: no TypeScript (set CLJF_TEST_NODE_MODULES)")
    (let [dir    (temp-dir)
          src    (doto (io/file dir "src" "v") .mkdirs)
          now    (System/currentTimeMillis)
          file   #(io/file src (str % ".cljs"))
          write! (fn [n source ms] (spit (file n) source) (.setLastModified (file n) ms))
          ;; v.b uses a variant of v.a's union that v.c defines, requiring v.a only
          c-src  #(str "(ns v.c (:require [v.a :as a] [cljf.ext :refer [defalias extend-union]]))\n"
                       "(defalias V {:k :v :n " % "}) (extend-union a/U V)\n")
          events (atom [])
          wait   (fn [pred]
                   (loop [n 0]
                     (or (some #(when (pred %) %) @events)
                         (when (< n 1800) (Thread/sleep 100) (recur (inc n))))))]
      (write! "a" "(ns v.a (:require [cljf.ext :refer [defunion-by]]))\n(defunion-by U [:k])\n" (- now 60000))
      (write! "b" "(ns v.b (:require [v.a :as a]))\n(defn g ^[string] [^[a/U :v] o] (:n o))\n" (- now 60000))
      (write! "c" (c-src "string") (- now 60000))
      (write! "main" "(ns v.main (:require [v.b] [v.c]))\n" (- now 60000))
      (with-redefs [esm/event! (fn [type m] (swap! events conj (assoc m :type type)))]
        (let [watch (future
                      (binding [esm/*generated-sources* (into {} (map (fn [n] [(symbol (str "v." n)) (file n)])) ["a" "b" "c" "main"])
                                *err* (java.io.StringWriter.)]
                        (esm/watch {:main 'v.main :output-dir (str (io/file dir "out"))
                                    :watch-dirs [(str (io/file dir "src"))] :esm-repl false
                                    :ts-check {:tsc test-tsc}})))
              lines #(sort (map (juxt :line (comp (partial re-find #"TS\d+") :message)) (:problems %)))]
          (try
            (is (= [] (lines (wait #(= "ts-check" (:type %))))))
            (testing "a recompile changing a cljf.ext/defunion-by variant's type checks every namespace, which may
                      use it without requiring its namespace"
              (reset! events [])
              (write! "c" (c-src "number") now)
              (let [checked (wait #(= "ts-check" (:type %)))]
                (is (= 4 (:checked checked)))
                ;; of the lookup's two branches, its protocol method's and get's
                (is (= [[2 "TS2322"] [2 "TS2322"]] (lines checked)) (pr-str (:problems checked)))))
            (finally
              (future-cancel watch))))))))

(deftest ts-check-watch-by-union-methods
  (if-not test-tsc
    (println "ts-check-watch-by-union-methods skipped: no TypeScript (set CLJF_TEST_NODE_MODULES)")
    (let [dir    (temp-dir)
          src    (doto (io/file dir "src" "u") .mkdirs)
          now    (System/currentTimeMillis)
          file   #(io/file src (str % ".cljs"))
          write! (fn [n source ms] (spit (file n) source) (.setLastModified (file n) ms))
          ;; u.x's methods are typed by u.a's union through u.r's reader and u.m's defmulti, requiring neither
          a-src  #(str "(ns u.a (:require [cljf.ext :refer [defalias defunion-by extend-union]]))\n"
                       "(defunion-by U " % ") (defalias V {:k :v :j :v :n string}) (extend-union U V)\n")
          events (atom [])
          wait   (fn [pred]
                   (loop [n 0]
                     (or (some #(when (pred %) %) @events)
                         (when (< n 1800) (Thread/sleep 100) (recur (inc n))))))]
      (write! "a" (a-src "[:k]") (- now 60000))
      (write! "r" "(ns u.r (:require [u.a :as a]))\n(defn k ^[keyword] [^[a/U] o] (:k o))\n" (- now 60000))
      (write! "m" "(ns u.m (:require [u.r :as r]))\n(defmulti m r/k)\n" (- now 60000))
      (write! "x" "(ns u.x (:require [u.m :as m]))\n(defn num ^[number] [^[number] x] x) (defmethod m/m :v [o] (num (:n o)))\n"
        (- now 60000))
      (write! "main" "(ns u.main (:require [u.x]))\n" (- now 60000))
      (with-redefs [esm/event! (fn [type m] (swap! events conj (assoc m :type type)))]
        (let [watch (future
                      (binding [esm/*generated-sources* (into {} (map (fn [n] [(symbol (str "u." n)) (file n)])) ["a" "r" "m" "x" "main"])
                                *err* (java.io.StringWriter.)]
                        (esm/watch {:main 'u.main :output-dir (str (io/file dir "out"))
                                    :watch-dirs [(str (io/file dir "src"))] :esm-repl false
                                    :ts-check {:tsc test-tsc}})))
              lines #(sort (map (juxt :line (comp (partial re-find #"TS\d+") :message)) (:problems %)))]
          (try
            (is (= [[2 "TS1360"]] (lines (wait #(= "ts-check" (:type %))))))
            (testing "a recompile changing a cljf.ext/defunion-by's path recompiles the namespaces with methods of
                      multimethods dispatching on a reader of the old one, whose params it no longer types"
              (reset! events [])
              (write! "a" (a-src "[:j]") now)
              (let [checked (wait #(= "ts-check" (:type %)))]
                (is (= [] (lines checked)) (pr-str (:problems checked)))))
            (finally
              (future-cancel watch))))))))

(deftest ts-check-watch
  (if-not test-tsc
    (println "ts-check-watch skipped: no TypeScript (set CLJF_TEST_NODE_MODULES)")
    (let [dir    (temp-dir)
          src    (doto (io/file dir "src" "w") .mkdirs)
          a      (io/file src "a.cljs")
          now    (System/currentTimeMillis)
          alias  "(defalias Mode [or :x])\n"
          b-src  "(ns w.b (:require [w.a :as a]))\n(defn g [^[a/Mode] m] [m (.setAttribute (.createElement js/document \"a\") \"role\" :b)])\n"
          events (atom [])
          ;; f with source, last modified at ms, appearing in one move: written in
          ;; place and then dated, a watcher event in between would compile it twice
          ;; and the second compile's ts-check event would reach the next step
          write! (fn [^File f source ms]
                   (let [tmp (io/file dir (str (.getName f) ".tmp"))]
                     (spit tmp source)
                     (.setLastModified tmp ms)
                     (Files/move (.toPath tmp) (.toPath f)
                       (into-array java.nio.file.CopyOption [java.nio.file.StandardCopyOption/REPLACE_EXISTING
                                                             java.nio.file.StandardCopyOption/ATOMIC_MOVE]))))
          wait   (fn [pred]
                   (loop [n 0]
                     (or (some #(when (pred %) %) @events)
                         (when (< n 1800) (Thread/sleep 100) (recur (inc n))))))]
      (spit a (str "(ns w.a (:require [cljf.ext :refer [defalias]]))\n(defn f [] (.querySelectr js/document \"a\"))\n" alias))
      (.setLastModified a (- now 60000))
      (spit (io/file src "b.cljs") b-src)
      (with-redefs [esm/event! (fn [type m] (swap! events conj (assoc m :type type)))]
        (let [watch (future
                      ;; the sources aren't on the classpath
                      (binding [esm/*generated-sources* {'w.a a 'w.b (io/file src "b.cljs")}
                                *err* (java.io.StringWriter.)]
                        (esm/watch {:main 'w.b :output-dir (str (io/file dir "out"))
                                    :watch-dirs [(str (io/file dir "src"))] :esm-repl false
                                    :ts-check {:tsc test-tsc}})))
              lines #(sort (map (juxt :line (comp (partial re-find #"TS\d+") :message)) (:problems %)))
              checked-lines #(sort (map (juxt :line (comp (partial re-find #"TS\d+") :message)) (:checked-problems %)))]
          (try
            (testing "the first build checks every namespace, after its compiled event, which has no TypeScript
                      warnings to hold back hot reload"
              (let [checked (wait #(= "ts-check" (:type %)))]
                (is (= 2 (:checked checked)))
                (is (:full checked))
                (is (= [[2 "TS2345"] [2 "TS2551"]] (lines checked)))
                (is (= ["compiled" "ts-check"] (filterv #{"compiled" "ts-check"} (map :type @events))))
                (is (empty? (:outstanding (wait #(= "compiled" (:type %))))))))
            (testing "a recompile checks the namespaces it wrote, the others' problems stay, apart from its own"
              (reset! events [])
              (write! a (str "(ns w.a (:require [cljf.ext :refer [defalias]]))\n(defn f [] (.querySelector js/document \"a\"))\n" alias) now)
              (let [checked (wait #(= "ts-check" (:type %)))]
                (is (= 1 (:checked checked)))
                (is (not (:full checked)))
                (is (= [[2 "TS2345"]] (lines checked)))
                (is (= [] (checked-lines checked)))
                (is (empty? (:outstanding (wait #(= "compiled" (:type %))))))))
            (testing "the problems of a namespace that left the build go"
              (reset! events [])
              (write! a (str "(ns w.a (:require [cljf.ext :refer [defalias]]))\n(defn f [] (.querySelectr js/document \"a\"))\n" alias) (+ now 2000))
              (is (= [[2 "TS2345"] [2 "TS2551"]] (lines (wait #(= "ts-check" (:type %))))))
              (testing "checking a namespace alone doesn't report the errors of another's its alias types import"
                (reset! events [])
                (let [b (io/file src "b.cljs")]
                  (write! b (str b-src ";\n") (+ now 3000)))
                (let [checked (wait #(= "ts-check" (:type %)))]
                  (is (= 1 (:checked checked)))
                  (is (= [[2 "TS2345"] [2 "TS2551"]] (lines checked)))
                  (is (= [[2 "TS2345"]] (checked-lines checked)))))
              (testing "a recompile changing a cljf.ext/defunion's keywords checks every namespace, which may use
                        them, not only those it wrote"
                (let [a-src #(str "(ns w.a (:require [cljf.ext :refer [defalias defunion extend-union]]))\n"
                                  "(defn f [] (.querySelector js/document \"a\"))\n" alias "(defunion U)\n" %)
                      b     (io/file src "b.cljs")]
                  (reset! events [])
                  (write! a (a-src "(extend-union U :u)\n") (+ now 3500))
                  (is (= [[2 "TS2345"]] (lines (wait #(= "ts-check" (:type %))))))
                  (reset! events [])
                  (write! b (str b-src "(defn h [^[a/U] u] u)\n(h :u)\n") (+ now 3600))
                  (is (= [[2 "TS2345"]] (lines (wait #(= "ts-check" (:type %))))))
                  (reset! events [])
                  (write! a (a-src "(extend-union U :v)\n") (+ now 3700))
                  (let [checked (wait #(= "ts-check" (:type %)))]
                    (is (= 2 (:checked checked)))
                    (is (= [[2 "TS2345"] [4 "TS1360"]] (lines checked))))))
              (reset! events [])
              (let [b (io/file src "b.cljs")]
                (write! b "(ns w.b)\n(defn g [] (.setAttribute (.createElement js/document \"a\") \"role\" \"b\"))\n" (+ now 4000)))
              (is (= [] (lines (wait #(= "ts-check" (:type %)))))))
            (finally
              (future-cancel watch))))))))
