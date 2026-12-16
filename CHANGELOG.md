# Changelog

Changes since Clojurific was forked from ClojureScript. For ClojureScript's own
releases, see its [changelog](https://github.com/clojure/clojurescript/blob/master/changes.md).

## 0.12.17 [Next]

### Added

- The Vite plugin's REPL evaluates in every server environment of the dev server, i.e. a Cloudflare Worker run in workerd by `@cloudflare/vite-plugin`, not only the ssr environment and worker threads. A runtime that can't evaluate code from strings, as workerd can't, gets each form as a module its module runner loads, and runtimes whose hello was lost before the environment's channel listened are asked for it again once the dev server listens.
- `create-clojurific`'s `cloudflare` template: a Hono app on Cloudflare Workers with a Durable Object, which `@cloudflare/vite-plugin` runs in workerd under `vite` and bundles for `wrangler deploy`.
- Experimental: the Vite plugin's `tsCompletions` completes JavaScript interop in nREPL sessions (`js/document.getE…`, `(.. js/document -body -cl…)`, `react/useSt…` of a string require) with a TypeScript language service over the project's tsconfig and `node_modules`, without a connected page and with signatures and docs, before clj-suitable's runtime introspection, which completes what TypeScript doesn't type. It needs TypeScript 5 or 6 in the project.

- Experimental: `:ts-check true` type checks the JavaScript interop of a build's namespaces with the project's TypeScript after the build (`js/` globals, npm modules, goog shims, `#js` literals passed to them), reporting TypeScript's errors as `:ts-check` warnings at their ClojureScript lines. `:ts-check {:tsconfig "..."}` extends its tsconfig with a project's, for `paths` of aliased packages and declarations of globals. `:ts-check {:strict-null true}` checks for null too, or only in a set's namespaces (`#{app.core}`, `#{app.*.views}`, whose `*` matches any characters, or a source directory's, `#{"../lib/src"}`), for opting in one at a time. A tagged `let` local or param is of its type where it's bound, rather than cast at each use, and `if`, `when` and `when-let` tests are type guards, so a nil check narrows a value as it does in TypeScript. `and` tests a local itself rather than a temporary bound to it, so it narrows the local in its other forms, and as an `if`'s test, its body. `cljf.ext/!` asserts a value isn't nil, as TypeScript's `expr!`: it's of the value's type without null and throws on nil unless asserts are elided. With `:strict-null`, a lookup in a map that may be nil may be nil, as an element of a collection that may be nil is, `nil` is a tag's prop left out, and a `defonce` isn't reported used before it's assigned. `^js` locals are `any` to it. `cljs.core`'s keywords, collections and functions with known results are typed, so a keyword or map passed where JavaScript takes a string or a `#js` object fails. A watch checks the namespaces each recompile writes, in the background, and the Vite plugin shows the checked namespaces' errors on its overlay without pausing hot reload. `:warnings {:ts-check :error}` fails the build after reporting all of them, or when the check can't run.
- Experimental: `:ts-check` type tags, `^[...]` (read as `:param-tags`, as tools.reader 1.5 and Clojure 1.12 read them), cast a local to a TypeScript type: a name (`^[HTMLCanvasElement]`, `^[pako/Inflate]` of an npm require, `^[goog.date/UtcDateTime]` of a goog shim), a generic (`^[Map string number]`), a union (`^[or string nil]`, or `^[? string]`, a string or nil, whose key a map may also leave out), a map key a map may leave out but that isn't nil (`{:x [opt number]}`), a function (`^[fn]`, `^[fn [MouseEvent] nil]`), a JavaScript object's type (`^[js {:x number :y [? string]}]`) or TypeScript as is (`^[ts "..."]`). `cljf.ext/defalias` names a tag (`(defalias Mode [or :light :dark])`), for `^[Mode]` in its namespace and `^[alias/Mode]` where it's required (its `.d.ts` exports it as `any`). Keywords are literal types (`^[or :light :dark]`), `keyword` any keyword, as are vars defined as one (`(def mode-light :light)`), a var defined as a set literal of them is a set of their types, and `uuid` a UUID, `inst` a `Date`, `regex` a `RegExp`, `array` and `[array T]` a JavaScript `Array`, and `case` on such a local checks its branches' keywords. `[vector T]`, `[seq T]` and `[set T]` are collections of T, whose elements `first`, `nth`, `get` and destructuring are of, as are a vector or set literal's. `assoc`, `dissoc` and `update` of a tagged map check its keys and values against the tag and keep its type, of a map literal add and remove its keys (of a map that may be nil, the map's type or nil's literal), and `assoc-in` and `update-in` do so for each key of a vector literal path. `[tuple A B]` is a vector of A or B whose literals are checked position by position (a multimethod's `[a b]` dispatch value against its dispatch function's tag too), and other vectors as collections of either. A var defined as an npm module's (of its namespace, its default export or a `"pkg$sub"` require), a JavaScript file's or a global's value (`(def create-layer unicanvas/createLayer)`) is of the value's type, in other namespaces too, and its calls' arguments are checked (`^js` on the def keeps it `any`). A `loop` local is typed by its init's and its `recur`s' values. A map, `^[{:mode [or :light :dark]}]`, is a ClojureScript map's type of its keywords' values (open to other keys with `& any`), and `[and A B]` an intersection, as TypeScript's `A & B`: of map types, the keys of both, narrowed where they share one, closed when one of them is, for its lookups (keyword, `get`, destructuring, of a destructured param too) and the map literals passed for it, which are typed by their keywords' values. A `^[fn ...]` local, or one of an alias of a function's type, is called directly, so its calls are checked. A params vector's tag (`(defn label ^[string] [x] ...)`) is its return type: the body's returns are checked against it and calls of the arity, in any namespace, are cast to it. A params vector's `[for [T bound] [fn [params] ret]]` tag is its generic signature, whose type params each call infers from its arguments, and `[if-nil T a b]` a result that's nil only when `T` may be. Calls of a function, in any namespace, check their arguments against its params' tags (and its rest arguments against a `^[seq T]` rest param's `T`), and a single-arity, non-variadic function's var passed as an argument (`(map label xs)`, to a JavaScript function, method or constructor too) is of its function type when it's tagged or its result is inferred, and a multi-arity or variadic function's whose arities have one return tag is a function of any arguments returning it. A single-arity, non-variadic function's untagged result is inferred from its body when every form it may return is typed (a literal, nil, a tagged local or a `let` local of a typed value, or a call of a function with a return tag, through `do`, `let`, `loop` and `if`, of a union of the branches, the local an `if` tests not nil in its true branch), and is of that type to its calls. A `cond->` step whose result is of another known type than its argument's makes the value threaded after it `any`.
- Experimental: a params vector's `[is T]` `:ts-check` tag, or a generic signature's result's, makes the function a type guard of its first param, as TypeScript's `x is T`: an `if`, `when`, `when-not`, `cond` or `and` test calling it narrows its argument, a local, to a `T` where it's true and to the rest of its type where it isn't. Its body returns a boolean, and its calls are tested without `truth_`, so an `and` starting with one, or with boolean tests before one, narrows the forms after it, and as a `when`'s test its body, of any other forms. A generic guard narrows only of exact keywords (a keyword, a set literal of them, or a var of either), a tagged first param doesn't stop it narrowing, `[is nil]` and `[is false]` are guards too, and a guard passed as a value is of its predicate's type. A `cond->` test calling one of the `cond->`'s expression, a local, narrows the value threaded into its step while the steps before it return their argument's type (`[for [T Object] [fn [T any] T]]`): `(cond-> o (note? o) (set-color :blue))`.
- Experimental: `cljf.ext/defunion` defines an open union of keywords for `:ts-check`, a tag name whose keywords any namespace adds with `extend-union` (any keyword when the build loads none that adds one) (`(extend-union object/ObjectType :link)`, or a var defined as a keyword). A `defmulti` whose dispatch fn has a return type tag (a var's, a `fn`'s, or a `fn` calling such a var) checks its `defmethod`s' dispatch values against it, unless it has a `:hierarchy`, so a keyword the union doesn't have fails, and `=` and `not=` of keyword types that are never equal fail too (`condp`'s tests too, as it calls a local's or a `cljs.core` function's pred rather than binding it) (unless, with `:strict-null`, both may be nil), as do `contains?`, calling a set and a set as `some`'s, `every?`'s, `filter`'s or `remove`'s predicate (and `not-any?`'s, `not-every?`'s, `filterv`'s), for a set literal's keywords the key's type never is, or when it's never any of a var's, a literal's of a value of a union of keywords or one of several sets'. `cljf.ext/defunion-by` defines an open union of map types told apart by the keyword at a key path (`(defunion-by Object [:data :object-type] ObjectBase)`), whose variants are aliases `extend-union` adds in any namespace and whose optional fallback is of the keywords no variant has; `^[Object :shape]` selects a keyword's variants. A `defmethod`'s param is its dispatch value's variant when its `defmulti` dispatches on a function that only reads the union's path of its param tagged with the union, or with it or nil (or a `fn` calling one with that param), and a `defunion-by` is another's variant of its fallback's keyword. A dispatch function that reads a nested `defunion-by` variant's path for its keyword (`(if (= :file (:item-type x)) (get-in x [:data :file-type]) (:item-type x))`, or a `case` for several) types a method of another keyword as the nested union's variant, of a keyword several of the unions have as any of their variants, and one passing such a function a key of a map param it destructures (`(defn dispatch [{:keys [item]}] (item-kind item))`) as a map of the variant at the key. `case` on such a function's call with a local, or on a read of the union's path of a local tagged with it, narrows the local in each branch to its keywords' variants, and in the default branch a tagged local to the other variants of its type, of its type as TypeScript has narrowed it there.
- Experimental: `:ts-check`'s `cljf.ext/defmap` defines a map type whose keys any namespace adds with `extend-map`, as TypeScript merges an interface's declarations (`(defmap AppDb)`, `(extend-map db/AppDb {::items [map uuid Item]})`), open to other keys unless a base map type closes it. A `[map K V]` tag is a map of K keys and V values, whose lookups are a V or nil and whose `assoc` checks the value, and `[ret f]` is the result type of a function var. An untagged function's result is inferred through lookups in typed values too (by keyword, `get`, `get-in` and destructuring).
- Experimental: `:ts-check {:no-js-hints true}` reports the `^js` and `^js/Type` hints of the checked namespaces' sources, which are `any` to the check, as warnings, so that they're written as type tags (`^[any]` for a value that stays untyped).
- Experimental: `:ts-check` checks a ClojureScript component's `#x` props against its props param's map tag, as a JavaScript object of the tag's keys, closed unless the tag is open (`& any`). A component without params takes no props but `data-*` and `aria-*`, as a TSX component without params does. A component that isn't a function's var, such as a `memo` of one, is checked as the function when its var is marked with the `^[...]` tags of the function's params, `^{:cljf.jsx/params [[{:label string}]]}` (or `[]`).
- Experimental: `:ts-check` infers a function returning a `#x` literal's element to return its JSX runtime's `JSX.Element`, as TSX types a JSX expression, so its callers' uses of the element are checked.
- Map destructuring's `:excess` of a plain JavaScript object, such as React's props, is a new plain object of its other own properties, as JavaScript's object rest (`{a, ...rest}`) is, instead of throwing.
- `#x` compiles a `:style`'s map literals that the branches of `if`, `when` and `cond`, and the bodies of `do` and `let`, evaluate to (`(when moving? {:visibility "hidden"})`) to JavaScript objects, as it does a `:style` map literal, so `:ts-check` checks them; their values are passed as they are, so a value that evaluates to a keyword is no longer converted to its name. A `:style` map with computed keys is converted at runtime instead of failing the compile.
- Experimental: `:ts-check` checks `#x` literals' props as TypeScript checks JSX's: a tag's against its JSX runtime's intrinsic elements, a function component's against its props' type.
- The Closure Library and transit-js shims have TypeScript declarations, written next to them in a build (unless `:esm-dts false`): TypeScript importing `goog.Uri`, `goog.net.XhrIo`, `goog.date.DateTime`, `goog.math.Long`, `goog.string`, transit or any other shim type checks its calls, and editors complete them. The converted shims' (`goog/Uri.js`, `goog/net.js`, `goog/date.js`, `com/cognitect/`) are generated from their Closure JSDoc by `script/gen-goog-shims`, the others' are hand written.
- clj-kondo config, exported from the jar, for `cljf.ext`'s macros: their calls lint as definitions and type tags, including bare calls in ClojureScript namespaces that don't require `cljf.ext`.

### Changed

- `cljf.x` is renamed `cljf.ext`, and its macros (`defclass`, `defalias`, `!`) need no require in ClojureScript, as `cljs.core`'s don't, unless a namespace refers, renames or defines a var of the name. The self-hosted compiler (`:self-host`) doesn't have them, as before.
- `cljs.core` and code using `goog.crypt`, `goog.crypt.base64`, `goog.crypt.Sha256`, `goog.async.nextTick`, `goog.events`, `goog.events.EventType`, `goog.dom`, `goog.i18n.uChar` and `goog.userAgent` no longer load the Closure Library: they have ES module shims, and requiring a class's namespace (`goog.math.Long`, `goog.string.StringBuffer`) uses its parent's shim. A build using only shimmed namespaces has no `goog-lib/`, which took about 180 KB of a minified bundle of `cljs.core` alone. The `goog.events.EventType` shim's animation and transition events are the unprefixed ones, not WebKit's. `set!` and `with-redefs` of a shim's members work as they did on the Closure Library's namespace objects, except for its constants. The `goog.dom` shim's `getViewportSize` returns a plain `{width, height}`, not a `goog.math.Size`, and the `goog.net` shim's `XhrIo` isn't an instance of the Closure Library's `goog.events.EventTarget`.
- `goog.date`, `goog.date.Date`, `goog.date.DateTime`, `goog.date.UtcDateTime`, `goog.date.Interval` (cljs-time) and `goog.date.duration` have ES module shims, converted from the Closure Library's sources. The Closure Library's loaded every locale's date and number symbols, about 700 KB of a minified bundle, for the en locale's week settings and duration messages, which the shims hold.
- `goog.net.XhrIo` (cljs-http), `goog.net.Cookies` (reagent.cookies), `goog.net.EventType`, `goog.net.ErrorCode`, `goog.net.HttpStatus`, `goog.net.XmlHttp` and `goog.net.Jsonp` have an ES module shim (`goog/net.js`), converted from the Closure Library's sources with the `goog.events.EventTarget` `XhrIo` extends. References under `goog.net`, which isn't a Closure Library namespace, reach the shim's exports. `goog.net.Jsonp` takes URL strings, which the Closure Library's no longer did (it threw for anything but a `TrustedResourceUrl`).
- `goog.Uri` and `goog.Uri.QueryData` (cljs-http, reitit) have an ES module shim (`goog/Uri.js`), converted from the Closure Library's sources. `uri?` is true for the shim's instances, and for the Closure Library's when other code loads it.
- transit-js (`com.cognitect.transit`, `.types`, `.eq`, used by transit-cljs) has an ES module shim (`com/cognitect/transit-js.js`), its sources run against the `goog.math.Long` and `goog.object` shims instead of the Closure Library's `base.js`. A build using only shimmed namespaces, such as one with transit-cljs and cljs-http, has no `goog-lib/`.
- `script/gen-goog-shims` regenerates the shims converted from the Closure Library's and transit-js' sources (`goog/date.js`, `goog/net.js`, `goog/Uri.js`, `com/cognitect/`) from the jars `deps.edn` resolves.
- The Vite plugin's dev server links compiled namespaces' source maps (`//# sourceMappingURL=<module>.js.map`) instead of the base64 copies Vite inlines, which embed the ClojureScript sources and were about half of what a page loaded. DevTools fetches them only when open. Namespaces without a map of their own (Closure Library shims) get none rather than Vite's placeholder, a copy of their code.

### Fixed

- The Vite plugin minifies production bundles for the environment's `build.target` (or `rolldownOptions.transform.target`), as Rolldown's own minifier does. It minified for `esnext`, so `a = a || b` became ES2021's `a ||= b` even with `target: 'es2020'`, and browsers the target covers but that lack logical assignment (such as Chrome 80 to 84) failed to parse the bundle with `SyntaxError: Unexpected token '='`.
- The Vite plugin's release pruning dropped property assignments made through a top-level binding of an existing value, such as `(let [^js p (.-prototype goog.date.DateTime)] (set! (.-toJSON p) ...))`, which compiles to `const p = goog$date.DateTime.prototype; p.toJSON = ...`. Nothing reads the binding, so the assignment was removed with it, although it changes the object the binding refers to. The assignment is now always kept.
- Integers above 2^53 that transit-cljs reads compared unequal to equal ones: transit-js made them the Closure Library's `goog.math.Long`, not the shim's `cljs.core` extends `IEquiv` and `IHash` to.
- The Vite plugin's dev server resolves a server environment's imports of the compiler's output once a compile succeeded (the pages' once the first compile finished). A server environment importing its entry as Vite starts, as `@cloudflare/vite-plugin` does a Worker's `main` to read its exports, failed to start because the entry wasn't written yet, or after a failed first compile, instead of waiting for the fix.
- The Vite plugin's `ssrEntries` sometimes failed to start with `Namespace "goog.math.Long" already declared`: a late file event of the first compile's Closure Library modules (`goog-lib`) made Vite invalidate them while the entry was first imported, and the ssr environment's runner ran them a second time in the same `goog` global. The dev server no longer watches `goog-lib`, whose files are generated from the classpath and never change.
- A build bundling no pages or entries (`entries: []`) leaves Vite's input unset rather than empty, which `@cloudflare/vite-plugin` took for a client build without inputs.
- `#x` passes a `:key` that is a call of `cljs.core/str`, such as `(str "item-" id)`, to the JSX runtime as it is, without the `?? undefined` that turns a nil key into none. A `str` call is never nil, and `:ts-check` reported the check unreachable (TS2869) for the string concatenation `str` compiles to, so such a key needed a `^js` local.
- `:ts-check` lost the types of values flowing through the temporaries the compiler declares uninitialized and assigns in an expression, such as `some->`'s, `doto`'s or `or`'s in a `let` binding: TypeScript typed `let G__1;` `any`, so `(let [f (some-> e .-dataTransfer .-files)] ...)` of an `^[Event]` local wasn't reported. Its tsconfig turns on `noImplicitAny`, which types such a temporary by what's assigned to it, and drops the implicit-any diagnostics of untyped ClojureScript values.
- `:ts-check {:strict-null true}` reported a namespace the code names without requiring it, such as a macro's expansion does, as used before it's assigned (TS2454): its import follows the code, which ES modules' hoisted imports allow.
- A type hinted call of a protocol method named as a JavaScript reserved word, such as `(delete ^Store s k)` of a `deftype` implementing it, threw `... $delete$$arity$2 is not a function`: with `:static-fns`, which builds always use, the call site munged the method's name alone to `delete$`, while `deftype` and `extend-type` name the property with it unmunged. The call site munges the whole property name, as they do. ClojureScript has the same bug with `:static-fns true`.

## 0.12.16 [2026-11-24]

### Added

- `:self-host true` compiles the ClojureScript compiler into the build (`cljf.selfhost`, with `cljs.core`'s macros compiled as ClojureScript). `cljf.selfhost/eval-str` compiles and evaluates forms in the page, without the watcher's JVM, reading the build's analysis caches as forms need them; in a watched build, `cljs_selfhost_eval` does it from the console. `#x` literals work too (`cljf.jsx`'s macros, now `.cljc`, compiled as ClojureScript), and forms can require npm modules the page provides (`cljf.selfhost/provide-module!`).

- `cljf.webmcp/register!` registers the self-hosted compiler's tools (`cljs_eval`, `cljs_doc`, `cljs_apropos`, `cljs_ns_info`, `cljs_macroexpand`, `cljs_namespaces`) with WebMCP, for agents in the browser, and a page's own tools; `cljf.selfhost` has the lookups (`doc`, `apropos`, `ns-info`, `macroexpand-str`, `namespaces`).

- The generated `:test-runner`'s `run-tests` takes an optional function of the `cljs.test` block it runs, letting runners add steps between tests.

- The Vite plugin's dev server pages show its status in their bottom left corner, like shadow-cljs' HUD: the modules a page is loading, a compile in progress, a hot reload's modules applied, and the dev server or its compiler gone. `hud: false` turns it off.

### Fixed

- `cljf.esm.karma/start` yields the event loop between tests once a second. `cljs.test` only yields when an async test waits, so a long run of synchronous tests kept the browser from answering Karma's socket ping, and Karma dropped it (`Disconnected reconnect failed before timeout ... (ping timeout)`).
- A page could load a second instance of namespaces it already ran, i.e. when a hot reloaded namespace gained a require, whose top level ran again without the first instance's values: `defmulti`s came back empty and record types were redefined until the page was reloaded. Vite gave the importers of a hot updated namespace the update's timestamp, which later imports of them used, though the page keeps running their instances. The Vite plugin now hot updates compiled namespaces in pages itself, stamping only the updated namespace.
- The dependents the watch recompiled after a namespace's API changed often weren't hot reloaded: their output keeps its unchanged source's modification time, so Vite's file watcher didn't report the rewrite, and pages kept running code compiled against the old API (i.e. a direct call of an arity that no longer exists). The Vite plugin now hot updates the namespaces a compile wrote from its compiled event, together in one update. Those a compile wrote before failing (its error event reports them) are held back until a compile succeeds.

## 0.12.15 [2026-11-04]

### Added

- The REPL's MCP server for coding agents: with `:repl {:mcp-port 0}` the watcher serves MCP on `127.0.0.1` (port in `.cljf/mcp-port`), and `cljf mcp` connects agents to it over stdio. Its tools evaluate in a runtime given by id or tag, wait for edits to be compiled and hot reloaded, report the build's status, read a runtime's console log and the dev server's own errors, and look up namespaces and vars and expand macros. Browser tabs keep their runtime id when reloaded. `create-clojurific`'s projects start it, with `.mcp.json` and an `AGENTS.md`. `cljf mcp --dir <dir>` connects an agent started in another directory, i.e. a monorepo's root. Its clients authenticate with a token of the server's run, in the owner-only port file.

### Changed

- `create-clojurific` lists the Vanilla template last and adds uni.style to the React, Reagent and UIx templates unless declined.

### Fixed

- `:closure-defines` didn't set `goog-define` vars in ES module output: they kept their default, as the compiler looked for a `@define` jsdoc the macro doesn't attach to the var.

## 0.12.14 [2026-11-04]

### Added

- Keywords, `get`, `get-in`, `contains?`, `find` and map destructuring read the own properties of plain JavaScript objects (`#js {}`, `JSON.parse`'s, React's props) in ES module output, a keyword key as its namespace/name. `find` also returns the entry of an index of a JavaScript array or string, as `get` and `contains?` read them, rather than `nil`.
- The REPL evaluates in bundles of `vite build --watch`, i.e. a Node.js server and its worker threads: with the Vite plugin's `replSocket` option the watch compiles with `:esm-repl`, and every thread running the bundle connects to the plugin's socket as a runtime of its own (its address defined in the bundle, `CLJF_REPL_PORT` overrides the port). Bundled runtimes don't hot reload: `load-file` evaluates the file's forms in them, and requiring a namespace outside the bundle fails with an explanation.
- `createWorker` (`clojurific/worker`) starts a worker thread of a `:js-entries` entry: under the dev server it runs through a Vite module runner of an environment of its own (`cljf_worker`, with Vite's public environment API), so it hot reloads in place (`defonce` keeps its value) and is a runtime of the REPL; `onFullReload` replaces a thread on a change it can't hot update. In a bundle it's a plain `Worker` of the entry's module next to the bundle.
- `create-clojurific`'s browser templates (Vanilla, React, Reagent, UIx) depend on cljs-devtools and preload it in the dev server's pages: Chrome's and Firefox's consoles format ClojureScript values (with custom formatters enabled in the browser's DevTools settings). Bundles don't include it.
- `create-clojurific` asks whether to add [uni.style](https://github.com/WhimsicalCode/uni.style) to a React, Reagent or UIx project (`--unistyle`): the app is styled with its compile-time atomic CSS, which its build hook writes to `public/css/bundle.css`, with light and dark themes following the system's.
- For scripts running the dev server themselves, the Vite plugin's `api.ready()` resolves once its first compile is done (with whether it succeeded), and `api.compiled()` once a compile succeeded.
- `cljf repl` highlights the syntax of the line being typed (strings, keywords, numbers, comments, special forms, unmatched brackets) and of the values it prints, in a terminal with colours (not with `NO_COLOR` or `TERM=dumb`).
- Node.js runtimes say which process and thread they are: `(cljf.esm.repl/runtimes)` lists them with a `node://<pid>/<threadId>` URL and a title (`main thread (pid …)`, `worker thread 2 (pid …)`, or `globalThis.CLJF_REPL_TITLE`), instead of no URL. Worker threads aren't visible, so the REPL evaluates in their process' main thread (or a page) by default.

### Changed

- **BREAKING CHANGE:** ES modules are the only output: the classic compiler (`goog.provide` output, the Closure Compiler's optimizations, `cljs.build.api`, `cljs.main`, the classic REPLs) and self-hosted `cljs.js` were removed, see the README's known gaps.
- **BREAKING CHANGE:** `#x` props aren't renamed, their keys are the JavaScript names as written (`:className`, `:onClick`, `:style {:fontSize 12}`), so components destructure the keys they're passed, and keyword values reach components as keywords: rename `:class`, `:for` and kebab-case keys to React's names.

### Fixed

- A cold build with `cljs.core`'s output restored from the per-user cache lacked the Closure Library modules only `cljs.core` imports (`goog-lib/ns/goog.math.Integer.js`, `goog.Uri`), so the output failed to load with `ERR_MODULE_NOT_FOUND`: the build analyzed `cljs.core`'s source from the compiler's jar, whose entry is modified at another time than the restored analysis cache, instead of reading the cache, and lost what compiling had recorded in it. It reads the cache of the copy it compiles, as for every other namespace; a build whose `cljs.core` output is up to date no longer analyzes its source again either.
- In the dev server's server environments (ssr, worker threads), CommonJS npm modules the compiled namespaces import load with Node.js' `require` instead of running as ES modules, where they had no exports (i.e. highlight.js' languages).
- Closure Library files run again by a module runner (a dev server's full reload of a server entry) threw `Namespace "…" already declared`: `goog.provide` checks the namespaces its own `base.js` instance provided, not the global objects an earlier instance left.
- A `js/goog.foo.bar` reference to a Closure Library namespace without a shim (i.e. `js/goog.async.nextTick.setImmediate_` in cljs-devtools) imported a `goog/async/nextTick.js` shim that doesn't exist: it now references the namespace run by the compatibility layer, as `goog.async.nextTick/setImmediate_` does.
- Sequential destructuring of a `#js []` literal kept an element that is `undefined` as `nil`, as `(v?.[i] ?? null)` read it: it now reads `(v?.length > i ? v[i] : null)`, `undefined` within the array's bounds and `nil` past them, as `nth`.
- Locals named alike once munged where only one is named as a namespace's first segment (i.e. a `file-meta` param with a `file-meta.*` namespace in the build, and a `file_meta` local shadowing it) were both renamed `file_meta__$1`, a `SyntaxError` in ES module output: a local's shadow depth now counts a namespace's first segment at every local it shadows, not only the outermost.
- A function with nested functions whose body held a NUL outside a string constant (a `#js {}` key, `js*`, a comment) failed to compile with a `NumberFormatException`, or could get another function's declarations: the placeholders of hoisted locals' declarations start with a random marker instead of a bare NUL.
- The watcher reloads a batch of changed macro namespaces in dependency order, rather than in the order the changes were reported: a macro namespace using a var just added to one it requires, both changed at once (i.e. by a rebase or a pull), no longer fails with `No such var`. A batch whose macro namespaces fail to reload is retried with the watcher's next change, rather than leaving them and the namespaces using their macros stale until they change again.

## 0.12.13 [2026-10-30]

### Added

- `#x` (or `#jsx`) literals, React elements of hiccup compiled to `react/jsx-runtime` calls (`cljf.jsx`, which namespaces using them require implicitly): props map literals become JavaScript objects at compile time, with React's prop names, and only spread props and children the compiler can't see into are converted at runtime. `:jsx-import-source` picks the JSX runtime (i.e. `"preact"`, `"hono/jsx"`), as TypeScript's `jsxImportSource`, for the build or, as metadata, a namespace. `create-clojurific` has a React template using them, and its Hono template renders a page with them.

### Changed

- ES module output declares the locals of functions with `const`, or `let` where they're assigned (loop locals, the locals hoisted from expressions, which are now declared at the start of the function, and `case` results), instead of `var`, and puts each `case` clause in a block. Tools such as React Compiler reject functions with `var`. Module level vars stay `var`; classic output is unchanged.
- In ES module output, sequential destructuring of a `let` local certain to hold a JavaScript array (a `#js []` literal) reads it with `(v?.[i] ?? null)` instead of `nth`, about 2.5 times as fast.

### Fixed

- `vite build` failed with `Cannot read properties of null (reading 'main')` when the Vite plugin's `outputDir` was in Vite's `build.outDir`, which Vite empties before writing the bundle, deleting the compiler's output; such an `outputDir` is now an error, unless `build.emptyOutDir` is `false` ([#19](https://github.com/WhimsicalCode/clojurific/issues/19)).
- Locals whose names munge to the same JavaScript identifier (i.e. `board_id` and `board-id`) are renamed apart instead of one overwriting the other, in `let`, `loop`, `letfn`, fn params, destructuring and `catch` (CLJS-2461, CLJS-3426). `letfn` bindings shadowing a local of the same name are renamed apart too.
- The REPL reported errors raised while macroexpanding (i.e. a macro's `ex-info`) without their message.
- The watcher recompiles a batch of changed namespaces in dependency order, rather than in the order the changes were reported: a namespace using a var just added to one it requires, both changed at once (i.e. by a rebase or branch switch), no longer warns of an undeclared var, holding back hot reloads until it changes again.

## 0.12.12 [2026-10-28]

### Added

- The nREPL server takes middleware from `:repl`'s `:middleware` (`middleware` in the Vite plugin's types) and from the project's `.nrepl.edn`, e.g. `cider.nrepl/cider-middleware`. Middleware or a `.nrepl.edn` that doesn't load is left out with a warning.
- With cider-nrepl (0.61 or later), nREPL sessions switched to ClojureScript complete and look up the build's namespaces and vars, and complete JavaScript properties in the runtime, through clj-suitable.
- `cljf repl` (`npm run repl`) completes the symbol before the cursor on Tab, with cider-nrepl's middleware on the server: the build's vars and the runtime's JavaScript properties. `create-clojurific`'s projects have cider-nrepl and its middleware.
- Builds keep `cljs.core`'s output in the per-user cache (`cljs-core/`, keyed by the compiler, `cljs.core`'s source and the options its output depends on) and copy it into output directories that lack it: a cold build reads `cljs.core`'s analysis instead of compiling it, about 1s faster on the Whimsical app. `:core-cache false` disables it.
- `cljf.main`, `cljf.esm`'s command line loading the compiler from classes compiled on its first run (kept in the per-user cache until the classpath or the compiler's sources change): the launcher and the Vite plugin start the compiler about 0.6s faster.
- `:aot-macros true` loads macro namespaces from classes compiled by an earlier build (in the per-user cache, shared by output directories, recompiled when a Clojure source or jar on the classpath changes): a watch restarting with nothing to recompile starts about 35% faster on the Whimsical app.
- The Vite plugin's `ignoreWarnings` option hot reloads despite compiler warnings, like shadow-cljs' `:devtools {:ignore-warnings true}`: they go to the terminal only, where the compiled line counts the namespaces' outstanding warnings.

### Changed

- The per-user caches of compiler classes, macro classes and `cljs.core`'s output key the Clojure sources by content instead of modification time, and their classes count as current for sources not changed since: a cache restored onto a fresh checkout (i.e. by CI) or sources checked out again are reused instead of compiled again. Jars are still keyed by modification time and size.
- Less redundant work and lock contention in parallel builds: the set of analyzed namespaces' first segments (which munging locals checks) is kept up to date incrementally, by one thread at a time, instead of every munging thread recomputing it whenever a namespace is added (33 million calls per Whimsical app build down to 3 thousand); reading a cached namespace no longer takes the analyzer's load lock to require `cljs.spec.alpha` once it's loaded; and `requires-compilation?` looks up `cljs/core.aot.js` on the classpath only for `cljs.core`.
- Production builds: the Vite plugin composes the source maps of Vite's preload rewrites of dynamic imports (`__VITE_PRELOAD__`) in its minify workers, with the rest of each chunk's map, instead of Vite composing them one chunk after another. The minify workers also prepare each chunk's map while the minifier runs, and compute the preload edits' maps directly rather than with MagicString and remapping. Same bundle and source maps byte for byte; bundling the Whimsical app takes about 3s less. A rewrite the plugin doesn't recognize exactly is left to Vite as before.
- Analysis caches are serialized in memory and written to their file in one go, rather than transit writing to the file as it serializes: parallel builds spent most of their system time in these writes. The Whimsical app's release compile takes about a third less time.
- The Vite plugin minifies chunks and composes their source maps in worker threads, and uses a native summarizer for pruning when `script/build-native-prune` built one (Rust, oxc): bundling the Whimsical app takes about 15% less time, with the same output.
- `:parallel-build` compiles a namespace as soon as its dependencies are compiled, on threads that never wait for each other, parses the namespaces' `ns` forms in parallel and loads macro namespaces while `cljs.core` compiles. Macro namespaces loaded already, and classpath lookups of namespaces' sources, no longer go through the analyzer's global lock or the class loader on every use: the Whimsical app's release build compiles about 35% faster.

### Fixed

- The dev server didn't run its `ssrEntries` while any namespace had a compiler warning, a browser namespace's too: a server entry never started, with one line in the terminal and no page to show the overlay on. The entries run once compiled regardless; the HTML pages a server serves (those loading `@vite/client`) show the warnings' overlay, other responses don't.
- The dev server's hot reload stayed paused for good by the warnings of a namespace removed from the build, or raised outside the namespaces compiled (i.e. in `cljs.user`): the watcher's compiled events report the build's outstanding warnings (`outstanding`), which the plugin holds back hot updates by.
- The output held back by warnings was released only in the dev server's client environment: a server entry (the ssr environment) kept the old code once they were fixed. It's released in every environment, and the plugin compares the compiler's paths with Vite's on Windows too.
- The dev server ran its `ssrEntries` once per compile without waiting for the previous run: quick compiles could import an entry twice. The runs are one at a time.
- The Vite plugin's `compilerOptions` object writes `null` as `nil` and leaves out keys whose value is `undefined`, instead of writing them as the (truthy) symbols `null` and `undefined`: `repl: dev ? { nreplPort: 0 } : undefined` no longer sets `:repl`, and `null` overrides a config file profile's option (`repl: null` disables it there).
- A `nil` value in `:closure-defines` (the Vite plugin's `null`) doesn't set the define: `goog.DEBUG` set to `nil` was emitted as `nil`, a build throwing a `ReferenceError` on load, rather than its default (`false` in a `:release` build).
- A `:test-runner` without `:ns` or a namespace-qualified `:runner` fails the build with a message saying so, rather than a `NullPointerException`.
- Namespaces compiled against an analysis read from the analysis cache emit the same code as against a fresh one: the cache keeps the metadata of vars' arglists (i.e. `{:pre ...}`, which sci's `copy-var` copies) and the reader's Integer source positions, which it turned into Longs (emitted in parens).
- `(cljf.esm.repl/repl)` switches an nREPL session to ClojureScript again after `:cljs/quit` in it. The session kept evaluating Clojure.

## 0.12.11 [2026-10-27]

### Added

- The Vite plugin has TypeScript types (`clojurific/vite`'s `index.d.ts`): a `vite.config.ts` type checks the plugin's options and the common compiler options of `compilerOptions` (camelCase), and editors complete them in JavaScript configs too. `create-clojurific`'s templates have a `vite.config.ts`.

## 0.12.10 [2026-10-26]

### Changed

- `:release` builds (the `:release` profile, `cljf.esm build` without a profile, and the Vite plugin's `vite build`) define `goog.DEBUG` false unless `:closure-defines` sets it, like shadow-cljs' release mode: code under `goog.DEBUG` is left out of production bundles without configuration. Set `:closure-defines {goog.DEBUG true}` to keep it.

## 0.12.9 [2026-10-26]

### Added

- The Vite plugin's `compilerOptions` object accepts camelCase keys, written as kebab-case keywords (`{ repl: { nreplPort: 0 } }` is `{:repl {:nrepl-port 0}}`). The names under `closureDefines` and `jsEntries` (defines, entries and their exports) are kept as they are. `create-clojurific`'s templates and the docs use camelCase keys.

## 0.12.8 [2026-10-26]

### Changed

- The Vite plugin is named `cljf` instead of `cljs`: its log lines start with `[cljf]`, and `create-clojurific`'s projects and the docs import it as `cljf` (`import cljf from 'clojurific/vite'`).

### Fixed

- `:parallel-build` compile errors name their file, line, column and the macro whose expansion failed instead of only the innermost message, the watcher no longer stops (and stops recompiling) when an error's data can't be written as JSON, and a failed namespace's queued emits no longer print a `Stream closed` trace each nor keep the JVM from exiting.

## 0.12.7 [2026-10-11]

### Added

- `npm create clojurific@latest` scaffolds a [Hono](https://hono.dev/) backend (`--template hono`): its app is a `:js-entries` export the dev server runs and hot reloads with `@hono/vite-dev-server`, `npm run build` bundles it into a Node.js server, `npm run repl` evaluates in it. The framework prompt links to each framework's site.
- The REPL evaluates in servers the Vite dev server's ssr environment runs: under `:esm-repl`, `:js-entries` modules import the REPL runtime first, which connects through the module runner's hot channel. The plugin's `ssrEntries` option runs entries in the ssr environment once compiled, so the REPL has a runtime before the server's first request.

### Fixed

- The REPL stopped answering a runtime whose REPL runtime module was hot reloaded (i.e. by a late file event of the dev server's first compile): Vite drops the listeners of the module's previous instance, the new instance now connects again.

## 0.12.6 [2026-10-10]

### Changed

- Array map lookups of a keyword first check the index the keyword was last found at (a new `_idx` field of `Keyword`), and scan the keys only when it doesn't hold that keyword: maps made by the same code share the order of their keys (about 4% faster on the Whimsical app's benchmarks). Keyword constants are emitted with the field initialized in ES module output; classic builds' emitted code is as before.
- The call site dispatch below (protocol methods called at the call site of `get`, keyword invokes, `nth`, `seq`, `first`, `next`, `count`, `=`, `empty?`, `not-empty`, `vector?`, `map?` and map destructuring) is in ES module output only: classic builds' code size is as before.
- In fn bodies, `let`s in expression position (`or`, `and`, higher order calls binding their arguments, ...) assign their locals in a comma expression instead of binding them in an IIFE, and `do`s in expression position are comma expressions: their functions allocate less and V8 optimizes them better (about 4% faster on the Whimsical app's benchmarks).
- In fn bodies, a `let` binding initialized by a `loop`, `case`, `try` or `letfn` (or an `if`, `do` or `let` ending in one) is assigned from statements instead of an IIFE. At a namespace's top level it keeps the IIFE: its statements would run in module scope, where a loop over module variables is several times slower than over a function's locals.
- `hash` of a keyword reads the hash the keyword caches (computing it once through its `-hash` method when it isn't cached yet), and of other `IHash` values calls their `-hash` method directly instead of through `-hash`'s dispatch: hash maps with keyword keys are faster.
- `mapv`, `filterv`, `vec` and `into` a vector add to their transient vector through its method rather than `-conj!`, which dispatches on every kind of transient collection.
- `merge` of up to two maps and `assoc` of two key/value pairs have fixed arities: their calls don't build a seq of their arguments.
- `assoc` of more than two key/value pairs reads the remaining pairs from its arguments' array by index instead of walking them with `first`, `second` and `nnext` (about 1.4% faster on the Whimsical app's benchmarks).
- A multimethod remembers the method of its last dispatch value, used while its method cache is unchanged and the next dispatch value is identical: repeated dispatch skips the cache lookup.
- Multimethods read their method cache and hierarchy atoms directly instead of through `deref`'s protocol dispatch, and look up the method cache with `get`: dispatch is faster.
- `random-uuid` formats its hex digits from a table, about 2.5 times faster, with the same UUIDs for the same `Math.random` numbers.
- `compare` of two strings skips the `IComparable` lookup when `IComparable` isn't extended to strings: sorted maps and sorts with string keys are faster.
- Map destructuring of a local tests at the call site whether it's a seq (keyword arguments) and only then calls `--destructure-map`, anything else is the value itself (about 0.7% faster on the Whimsical app's benchmarks, about 0.15% more compressed JavaScript).
- `(= x y)` of a local `x` and a local or constant `y` is true when they're identical, else calls `x`'s `-equiv` method at the call site when it has one, anything else through `=` as before (about 0.8% faster on the Whimsical app's benchmarks, about 0.1% more JavaScript).
- `(empty? x)`, `(not-empty x)`, `(vector? x)` and `(map? x)` of a local `x` call the protocol method their checks use at the call site when `x` has it: `empty?` is `(zero? (-count x))`, `not-empty` is `x` when `(-seq x)` isn't nil, `vector?` and `map?` are true; anything else through the function as before (about 1% faster on the Whimsical app's benchmarks, about 0.1% more JavaScript).
- `(count x)` of a local `x` calls `x`'s `-count` method at the call site when it has one, as `seq` below (about 1.4% faster on the Whimsical app's benchmarks, about 0.2% more JavaScript).
- `(seq x)`, `(first x)` and `(next x)` of a local `x` call `x`'s `-seq`, `-first` or `-next` method at the call site when it has one, as `get` below, anything else through the function as before (about 1.4% faster on the Whimsical app's benchmarks, about 0.5% more gzipped JavaScript, slightly less with brotli).
- `(nth v i)` and `(nth v i not-found)` of a local `v` and a constant number `i` (as sequential destructuring compiles to) or a local `i` that is a number, call `v`'s `-nth` method at the call site when it has one, as `get` below (about 0.8% faster on the Whimsical app's benchmarks, about 0.3% more gzipped JavaScript).
- `(get-in m [k1 k2 ...])` with a literal path of constant keys compiles to the `get`s it makes, each a call site lookup of a local as `get`'s below, without building the path vector (about 1% faster on the Whimsical app's benchmarks, +0.15% unminified JavaScript). Other `get-in` calls are unchanged.
- `str` of a single string returns it without calling its `toString` through a call site every type goes through: `str` with string arguments is faster (about 2% on the Whimsical app's benchmarks).
- `key-test` (hash map key comparison) doesn't test `keyword-identical?` before `=`, which compares keywords the same way.
- `=` of a keyword and another value compares them as the keyword's `-equiv` does without dispatching `-equiv` on every type.
- A `defn` of one fixed arity calls itself directly in its body, as other code calls it once it's defined, rather than through the higher order invoke.
- A fn created in a loop is wrapped to capture only the loop's locals it refers to, and not wrapped when it refers to none: less JavaScript.
- In ES module output, the call site lookups of `get` and keyword invokes below test for the method with optional chaining (`m?.method`), about 2% less unminified JavaScript.
- `(get m k)` and `(get m k not-found)` of a local `m` and a constant or local `k`, as map destructuring compiles to, call `m`'s `-lookup` method at the call site when it has one, like keyword invokes below (about 2% faster on the Whimsical app's benchmarks, about 1.5% more gzipped JavaScript).
- A keyword invoked on a local, `(:k m)` and `(:k m not-found)`, calls the local's `-lookup` method at the call site when it has one, as `get` would, so each call site's lookups are only as polymorphic as its maps (about 2% faster on the Whimsical app's benchmarks, about 1% more gzipped JavaScript).
- The `goog.string` shim's `startsWith` and `endsWith` (`clojure.string/starts-with?`, `ends-with?`) use the native string methods for string arguments, about twice as fast.
- `last` and `second` of a persistent vector read it by index instead of walking a seq: `last` of a vector is no longer linear.
- `some`, `every?` and `get-in` walk persistent vectors by index instead of allocating a seq per element (about 5% faster on the Whimsical app's benchmarks).
- `aclone` clones arrays with `.slice()`, about twice as fast for the 32 element nodes transients and hash maps clone, and `persistent!` of a transient vector trims its tail with it. Its result is still inferred as an array.

### Fixed

- `cljf repl` waited forever when the nREPL server closed the connection before the REPL had switched to ClojureScript (the server stopping or restarting while it connects): it now fails, saying the server closed the connection.

## 0.12.5 [2026-10-09]

### Changed

- The fork's namespaces moved from `cljs.*` to `cljf.*`: `cljs.esm` is `cljf.esm` (`clojure -M -m cljf.esm`), and so are its REPL (`cljf.esm.repl`, `(cljf.esm.repl/repl)`), `cljf.esm.lazy` and the test runners `cljf.esm.node-test` and `cljf.esm.karma`.
- `defclass` moved from `cljs.core` to `cljf.x`: require it with `[cljf.x :refer [defclass]]`.

## 0.12.4 [2026-10-08]

### Added

- `npm create clojurific@latest` (the npm package `create-clojurific`) scaffolds a Vite project, Vanilla, Reagent or UIx, with its namespace named after the project, then installs it and starts the dev server, offering to download Java when there's none. Its projects' dev server starts an nREPL server, and `npm run repl` evaluates in their pages.
- `cljf repl`, a ClojureScript REPL in the terminal evaluating in the pages running a watched build: an nREPL client of the watcher's nREPL server (`.nrepl-port`), with multi-line forms and history.

### Fixed

- `exists?` of an npm module's property (`(exists? react/useEffectEvent)`, in UIx) checked globals that don't exist under ES modules, so it was always false, and Vite warned of the import.
- Namespaces loaded by pages' scripts or JavaScript imports (`:extra-main`) didn't import the `:preloads` or, when watched, the REPL runtime, so the REPL found no runtime to evaluate in.
- Namespaces read as fields of JavaScript globals (`(.. js/cljs -core -PersistentArrayMap -EMPTY)`, in cljs-bean) weren't rewritten to module references, and threw `cljs is not defined`.

## 0.12.3 [2026-10-08]

### Fixed

- ClojureScript sources imported only from JavaScript or TypeScript modules weren't compiled. The Vite plugin now follows the pages' modules through relative and root-absolute imports to find them.
- Released compilers (0.12.2 from npm and Clojars) recompiled every namespace on every build: output compiled by a version like `1.12.clojurific-0.12.2` wasn't recognised as up to date.
- Page scripts loading ClojureScript sources with a query or fragment (`/src/app.cljs?v=1`) weren't compiled or rewritten in dev.
- Builds of several pages with the same file name in different directories (`index.html`, `about/index.html`) kept only one of them.
- The Vite dev server no longer serves ClojureScript sources outside Vite's root and `server.fs.allow`.
- `cljf watch` and its JVM kept running after a SIGINT sent only to `cljf`, i.e. by an IDE or a process supervisor.

## 0.12.2 [2026-10-08]

### Added

- The Clojars artifact `com.whimsical/clojurific`, for the Clojure CLI and Leiningen.

### Changed

- The npm package gets the compiler from Clojars (`com.whimsical/clojurific` of its version) instead of including its sources, which makes it 35 KB instead of 650 KB.
- Released compilers report their version as ClojureScript's major and minor version with Clojurific's release, i.e. `1.12.clojurific-0.12.2`, in compiled files' headers and `cljs.core/*clojurescript-version*`, instead of a hash of their sources.

## 0.12.1 [2026-10-08]

### Added

- Forked from ClojureScript's master at [0142b46589](https://github.com/clojure/clojurescript/commit/0142b465892517c9f530ec180792443266dcbcb7), 26 commits after the 1.12.145 release.
- `:module-format :esm` compiles every namespace to an ES module without the Closure Compiler, leaving bundling, minification, npm packages and TypeScript to Vite. `cljs.esm` builds and watches with options files, profiles, build hooks and preloads, and builds reuse their previous output, recompiling the namespaces that depend on a changed API ([README.md](README.md)).
- A Vite plugin compiles for `vite build` and `vite build --watch` and watches for the dev server, which hot reloads changed namespaces. It shows compiler errors and warnings in Vite's overlay and pauses hot reloading while there are warnings, like shadow-cljs. Production bundles drop unused protocol implementations, shorten ClojureScript's property names and are minified, with source maps and licence comments kept. A project's `index.html` is the dev server's page and an input of builds, its scripts and JavaScript modules can load ClojureScript sources (`<script type="module" src="/src/my/app.cljs">`) whose namespaces are compiled without listing them in `:main`, and the plugin writes a manifest of the entry points' scripts for server-rendered pages.
- `:js-entries` generate entry modules exporting vars under JavaScript names, for libraries and workers.
- Generated test runners (`:test-runner`), run in Node.js or with Karma. Watching regenerates them as tests are added and removed.
- `:extra-main` adds namespaces to `:main`, as the Vite plugin does with the pages' scripts.
- `:optimize-constants` puts keyword and symbol constants in one shared module, `:warnings-as-errors` fails the compile on any warning, and `:checked-set-literals false` lets set literals collapse duplicates, as before CLJS-3415.
- shadow-cljs compatibility: `:npm-interop :shadow` binds CommonJS packages as shadow-cljs does, and `shadow.resource`, `shadow.lazy`'s API (`cljs.esm.lazy`) and `defclass` work as in shadow-cljs.
- A REPL into the pages running a watched build, with an nREPL server, `cljs_eval` in the browser's console (only from the dev server's machine unless `replRemoteConsole` is set) and error stacks mapped to ClojureScript sources.
- `cljs.esm` fails at startup, naming both locations, when stock ClojureScript (`org.clojure/clojurescript`) is on the classpath too. `no-clojurescript/` is an empty project that replaces it in a whole dependency tree through `:override-deps`.
- The npm package `clojurific`, with the `cljf` command, the Vite plugin (`clojurific/vite`) and the Karma adapter (`clojurific/karma`). `cljf` needs only Java and Node.js: it resolves `deps.edn` with tools.deps, adds the compiler, removes stock ClojureScript, and caches the classpath. Without Java 17 or later it explains how to install it, or downloads Eclipse Temurin with `cljf setup-java`.

### Changed

- The coordinate is `com.whimsical/clojurific`. Namespaces stay `cljs.*`, so libraries written for ClojureScript work unchanged.
- The Closure Compiler is optional: only the classic compiler (`cljs.closure`, `cljs.build.api`, `cljs.main` and its REPLs) needs it, through the `:closure` alias. The analyzer reads the default externs' types from `cljs/externs/default.edn`.

### Fixed

- `cljs.analyzer.api/resolve-extern`, compiled to JavaScript, no longer expands the JVM's `with-compiler-env`, which warned of `cljs.core/class`.
