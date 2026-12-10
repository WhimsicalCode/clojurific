<br/>
<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="./resources/clojurific-light-60.svg">
    <source media="(prefers-color-scheme: light)" srcset="./resources/clojurific-dark-60.svg">
    <img alt="vite logo" src="./resources/clojurific-dark-60.svg" height="60">
  </picture>
</p>
<p align="center">
  <a href="https://clojars.org/com.whimsical/clojurific"><img src="https://img.shields.io/clojars/v/com.whimsical%2Fclojurific?color=2BB89A" alt="Clojars version"></a>
  <a href="https://npmjs.com/package/clojurific"><img src="https://img.shields.io/npm/v/clojurific.svg?color=2BB89A" alt="npm package"></a>
  <a href="https://clojurians.slack.com/archives/C0C7W7LTA4D"><img src="https://img.shields.io/badge/clojurians-%23clojurific-2BB89A?style=flat&logo=slack&logoColor=white" alt="#clojurific on Clojurians Slack"/></a>
</p>
<br/>

# Clojurific

Clojurific is a fork of the [ClojureScript](https://github.com/clojure/clojurescript) compiler by [Whimsical](https://whimsical.com), optimized for interoperability with modern JavaScript tooling, runtime performance and build speed.

* Compiles ClojureScript to ES modules, without the Closure Compiler
* Based on ClojureScript 1.12.145, compatible with existing ClojureScript libraries
* Runs as a Vite plugin, no need for shadow-cljs
* Browser and backend support
* Integrated REPL in dev for both browser and backend
* Doesn't need extern definitions
* 3.5–5x faster production builds than shadow-cljs (5x with warm caches), dev server starts in seconds and hot reloads in ~90ms ([Build speed](#build-speed-and-bundle-size))
* About 40% less time on runtime benchmarks ([Runtime](#runtime))
* Bundle sizes comparable to the classic compiler with advanced optimizations ([Bundle size](#build-speed-and-bundle-size))

This is a new project and the fork's changes are mostly written by agents. Whimsical uses Clojurific in production for both frontend and backend services, but it hasn't yet been extensively tested in other environments.

[`CHANGELOG.md`](CHANGELOG.md) lists the changes in each release.

## Contents

- [Getting started](#getting-started)
- [Why Clojurific](#why-clojurific)
- [Usage](#usage)
- [Interop](#interop)
- [Performance](#performance)
- [Known gaps](#known-gaps)
- [Design](#design)
- [Development](#development)
- [Questions and feedback](#questions-and-feedback)
- [License](#license)

## Getting started

```sh
npm create clojurific@latest
```

This scaffolds a Vite project based on one of the following templates:
* Vanilla
* [React](https://react.dev/), with [`#x` literals](#jsx-literals)
* [Reagent](https://reagent-project.github.io/)
* [UIx](https://uix-cljs.dev/)
* [Hono](https://hono.dev/) (backend)

It needs Node.js 20 and Java 17 or later, and offers to download Java when there's none.

## Why Clojurific

Compared to other language ecosystems, Clojure and ClojureScript have a well-deserved reputation for being stable and backwards compatible. You can pick a codebase that hasn't been touched for 10 years and it will typically build with the latest compiler version. This is rare among modern programming languages and a worthy goal to keep pursuing.

It does come at the cost of being more conservative:
- New host platform features take a while to be adopted (e.g. async/await in ClojureScript)
- Fast-shifting host platform ecosystem trends are generally avoided (consider how many go-to bundlers and package managers the JavaScript ecosystem has churned through in the last 10 years)
- There is higher risk-aversion for introducing non-functional changes, such as performance optimizations (as those come with more complexity and therefore risk of breakage)

Clojurific's intent is to optimize ClojureScript for the specific needs of Whimsical's product while choosing different tradeoffs:
- Integrate with the current state of the art in JavaScript tooling with the goal of better developer experience for using internal and external JS/TS libraries and faster build times
- Aggressive performance optimizations with the help of coding agents and automated techniques such as autoresearch, which does come at a cost of increased risk of functional regressions
- Aim to maintain but not guarantee 100% compatibility with the classic compiler and existing libraries
- (Maybe) Explore leveraging TypeScript static typing in ClojureScript code, at least for host platform APIs and TypeScript libraries

## Usage

### Dependencies

Clojure deps.edn, from [Clojars](https://clojars.org/com.whimsical/clojurific):

```clojure
com.whimsical/clojurific {:mvn/version "0.12.16"}
```

Clojurific is based on ClojureScript 1.12.145, and replaces it: stock ClojureScript has the same namespaces, so it mustn't be on the classpath too. The `cljf` launcher (and the Vite plugin, which runs it) removes it for you; with the Clojure CLI, exclude it from the library that brings it in with `:exclusions [org.clojure/clojurescript]`, or from the whole dependency tree with an alias overriding it with the empty project in `no-clojurescript/`:

```clojure
:aliases {:cljs {:override-deps {org.clojure/clojurescript {:git/url "https://github.com/WhimsicalCode/clojurific"
                                                            :git/tag "v0.12.7" :git/sha "ef958e6"
                                                            :deps/root "no-clojurescript"}}}}
```

The artifact doesn't depend on the Closure Compiler. It has no classic compiler: ClojureScript's `goog.provide` output, the Closure Compiler's optimizations (`:advanced`) and the namespaces running them (`cljs.closure`, `cljs.build.api`, `cljs.main`, the classic REPLs and their servers, self-hosted `cljs.js`) aren't in it, so tools calling them (figwheel, piggieback) don't work with it (see [Known gaps](#known-gaps)).

JavaScript package.json, from [npm](https://npmjs.com/package/clojurific):

```sh
npm install clojurific
```

### Compiling

```sh
clojure -M -m cljf.esm build '{:main my.app :output-dir "out"}'  # build
clojure -M -m cljf.esm watch @cljs.edn                            # watch, hot reload
```

or without the Clojure CLI, with the npm package's launcher (see [Launcher](#launcher)): `npx cljf build …`, `npx cljf watch …`.

Options are EDN maps, `@file.edn` to read them from a file, and `:profile` keywords (`cljf.esm/load-options`). Profiles are maps under `:profiles`, deep merged over the rest; the profile names the build's `:mode`. `watch` defaults to the `:dev` profile, `build` to `:release`:

```clojure
;; cljs.edn
{:main [my.app]
 :build-hooks [[my.build/hook {:some :arg}]]
 :profiles {:dev {:preloads [my.dev]}
            :release {:optimize-constants true}}}
```

`cljf.esm/build` and `cljf.esm/watch` take the usual compiler options plus:

| option | |
|---|---|
| `:main` | a namespace or a collection of them, e.g. the app plus lazily loaded entries, optional with `:js-entries` |
| `:extra-main` | namespaces added to `:main`, e.g. by the Vite plugin, the namespaces of the pages' `.cljs` scripts |
| `:js-entries` | `{name {:exports {jsName my.ns/var}}}`, generated entry modules (`cljs-esm-entries/<name>.js`) exporting vars under JavaScript names, for libraries and workers; an undefined var fails the build |
| `:preloads` | namespaces the main namespaces import first |
| `:jsx-import-source` | the JSX runtime of [`#x` literals](#jsx-literals), `<source>/jsx-runtime`: `"preact"`, `"hono/jsx"`; default `"react"` |
| `:parallel-build` | compiles namespaces in parallel once their dependencies are compiled |
| `:npm-interop :shadow` | `["pkg" :as x]` binds CommonJS packages' `module.exports`, like shadow-cljs; needs the Vite plugin |
| `:closure-defines {goog.DEBUG false}` | `goog.DEBUG` and `goog-define`s are compile time constants. `goog.DEBUG` is `false` in `:release` builds (the `:release` profile, and `build` without a profile), like shadow-cljs' release mode, unless `:closure-defines` sets it |
| `:build-hooks` | `[[fn-sym & args]]`, called with the build (`:compiler-env`, `:namespaces` in dependency order, `:mode`, `:options`, `:trigger` and `:changed-namespaces`) after a build (`:trigger :build`), every watch recompile (`:watch`) and REPL forms changing a namespace's analysis (`:repl-eval`) |
| `:warnings` | a map of warning types (`true`, `false`, `:warning`, `:error`, `:off`), or one of them for the undeclared var warnings, as ClojureScript's `:warnings` |
| `:warnings-as-errors true` | every enabled warning fails the compile, like shadow-cljs |
| `:optimize-constants true` | keyword and symbol constants are exports of one module, `cljs/core/constants.js`, instead of allocated at each use (`cljs.core` keeps its own) |
| `:checked-set-literals false` | set literals of runtime values collapse duplicates instead of throwing (before CLJS-3415) |
| `:esm-hmr` | hot reloading code, enabled by `watch` |
| `:esm-repl` | modules register themselves for the REPL, which main namespaces load first, enabled by `watch` with `:esm-hmr` |
| `:repl` | `{:nrepl-port 0 :nrepl-host "127.0.0.1" :port-files [".nrepl-port"] :middleware []}`, `watch` starts an nREPL server (`0` picks a port), writes its port to the port files no other live server's port is in, and deletes them on exit; needs nREPL on the classpath. `:middleware` adds nREPL middleware (names of vars holding middleware fns, or collections of names), as does the `:middleware` of the project's `.nrepl.edn`, whose other keys don't apply (see [Editors](#editors)) |
| `:self-host true` | the ClojureScript compiler in the runtime (`cljf.selfhost`): with `:esm-repl`, `cljs_selfhost_eval("(+ 1 2)")` compiles and evaluates without the watcher (see [Self-hosted REPL](#self-hosted-repl)) |
| `:esm-dts false` | don't write `.d.ts` files |
| `:ts-check true` | experimental: type checks the JavaScript interop of the project's namespaces with TypeScript after a build, see [Type checking interop](#type-checking-interop); `{:tsc \"path/to/tsc\"}` names the `tsc`, else the nearest `node_modules/.bin/tsc`; `{:tsconfig \"tsconfig.ts-check.json\"}` extends the check's tsconfig; `{:strict-null true}` (or a set of namespaces) checks for null; `{:no-js-hints true}` reports `^js` hints |
| `:esm-after-load` / `:esm-before-load` | fns run around hot reloads, like `^:dev/after-load` |
| `:watch-dirs` | source directories, defaults to the classpath directories without the compiler's own |
| `:aot-macros true` | macro namespaces (Clojure) load from classes compiled by an earlier build, kept in the per-user cache's `macro-classes/` (see [Launcher](#launcher)) until a Clojure source on the classpath (or a jar) changes, shared by output directories: starting a watch loads them several times faster |

The output directory has one module per namespace (`out/my/app.js`), plus `goog.js` and `goog/*.js` shims, `goog-lib/`, the parts of the Closure Library the build uses (see below), and `cljs-esm.json`, the main namespaces' modules (the bundle's entry points).

`cljs.core`'s output is kept in the per-user cache's `cljs-core/` (see [Launcher](#launcher)) under a key of the compiler, `cljs.core`'s source and the options its output depends on, and copied into an output directory that lacks it: a cold build then reads `cljs.core`'s analysis instead of compiling it. `:core-cache false` disables it.

A build reuses the output of the previous one: a namespace is recompiled when its source changed, and so are the namespaces requiring it when its API (its vars, their arities) changed, which their output may depend on (`:static-fns` arity calls, `cljs.test`'s lists of tests). Macros changed since the previous build aren't detected: remove the output directory after changing a macro library between builds. A running `watch` does detect them, and recompiles the namespaces using them (see [Hot reloading](#hot-reloading)).

Macros reading classpath resources call `cljf.esm/watch-resource!`, and the watcher then recompiles the namespace when the resource changes. `shadow.resource` is provided for code written for shadow-cljs.

### Vite

`npm create clojurific@latest` scaffolds a project with the plugin (Vanilla, Reagent, UIx, or a Hono backend).

The plugin needs Vite 8, which the templates use and the plugin is tested with. Its production bundle pass (`prune`) uses the oxc parser and minifier that ship with Vite 8's Rolldown; with `prune: false`, earlier versions can build too, but they aren't tested.

The plugin (`clojurific/vite`) runs the compiler: a one-shot build for `vite build` (the main namespaces are the bundle's entry points) and watch mode for `vite`. Compile errors go to Vite's error overlay. In watch mode Vite's file watcher reports changed sources to the compiler, and hot updates wait for the compile and its build hooks to finish. Like shadow-cljs, compiler warnings are shown in the overlay too, and hot reloading pauses while any namespace has warnings: the output held back is reloaded once they're fixed. Pages loaded meanwhile show the overlay of the current error or warnings. The `ignoreWarnings` option switches the pause off, like shadow-cljs' `:devtools {:ignore-warnings true}`: the warnings then go to the terminal only. The `ssrEntries` run once they're compiled either way, a warning is no error: the HTML pages a server entry serves (those loading `@vite/client`) show the overlay, its other responses (i.e. JSON) only the terminal's line.

Like shadow-cljs' HUD, the dev server's pages show its status in their bottom left corner: the modules a page is loading (with a percentage of the last load's count), a compile in progress with its seconds, a hot reload's modules applied, and the dev server or its compiler gone. It shows after 300ms, so quick hot reloads don't flash it. It's a module (`hud.js`) the plugin adds before the pages' scripts, in `index.html` and in the dev manifest; the `hud: false` option leaves it out.

```ts
// vite.config.ts
import { defineConfig } from 'vite';
import cljf from 'clojurific/vite';

export default defineConfig({
  plugins: [cljf({ aliases: ['cljs'], config: 'cljs.edn', outputDir: 'out' })],
});
```

The plugin has TypeScript types (`vite-plugin-cljs/index.d.ts`): a `vite.config.ts` type checks its options, including the common compiler options of `compilerOptions`, and editors complete them in a `vite.config.mjs` too.

| option | |
|---|---|
| `outputDir` | the compiler's output directory, relative to `cwd`, required. Pages load namespaces from it: `'out'` serves `my.app` as `/out/my/app.js`. Not in Vite's `build.outDir`, which builds empty |
| `aliases` | `deps.edn` aliases of the classpath the compiler runs with, e.g. `['cljs']` |
| `command` | starts Clojure with the compiler on the classpath instead of the launcher, e.g. `['clojure', '-M:cljs']` |
| `cwd` | the compiler's working directory, with the project's `deps.edn`, defaults to Vite's root |
| `config` | compiler options file (EDN, see [Compiling](#compiling)), relative to `cwd` |
| `profile` | the config file's profile, defaults to `dev` when serving and `release` when building |
| `compilerOptions` | more compiler options, an EDN string or an object, e.g. `{ npmInterop: ':shadow' }`: keys are keywords, camelCase ones in kebab-case (`nreplPort` is `:nrepl-port`), except the names under `closureDefines` and `jsEntries`; strings starting with `:` are keywords, with `'` symbols |
| `entries` | the `:js-entries` a build bundles, defaults to all |
| `ssrEntries` | `:js-entries` the dev server runs in its ssr environment once they're compiled |
| `manifest` | the file in Vite's `outDir` the entry points' scripts and preloads are written to, for server rendered pages, defaults to `'manifest.json'`; `false` doesn't write it |
| `prune` | removes unused protocol implementations and shortens ClojureScript property names in production bundles, defaults to `true` |
| `replSocket` | the REPL in bundles of `vite build --watch`, i.e. a Node.js server's worker threads: `true` or `{ port, host }`, see [Worker threads](#worker-threads), defaults to `false` |
| `replRemoteConsole` | accepts `cljs_eval` from pages on other machines too, defaults to `false` |
| `ignoreWarnings` | hot reloads despite compiler warnings, which then go to the terminal only (the compiled line counts all namespaces' outstanding warnings), defaults to `false` |
| `hud` | the dev server's pages show its status (loading, compiling, hot reloading), defaults to `true` |

The plugin starts the compiler with the launcher, on the classpath of the project's `deps.edn` with `aliases`. `command` starts it with another command instead, e.g. the Clojure CLI's `['clojure', '-M:cljs']`; cljf.esm's arguments follow it.

The project's directory is Vite's root, and its `index.html` is the dev server's page and an input of builds. Like TypeScript files in a Vite project, pages load ClojureScript sources, and the plugin compiles their namespaces as main namespaces (`:extra-main`), so `:main` is optional:

```html
<!-- index.html -->
<script type="module" src="/src/my/app.cljs"></script>
```

The dev server serves the page with the compiled module's URL instead (`/out/my/app.js`, which pages can load directly too), and builds bundle it. JavaScript and TypeScript modules can import sources as well (`import './my/app.cljs'`), which loads the namespace; its vars aren't exports, but `:js-entries` export them under JavaScript names. The plugin finds those sources by following the pages' modules (and JavaScript inputs) through relative and root-absolute imports, not packages or aliases: list namespaces imported otherwise in `:main`. A source's namespace comes from its `ns` form. The pages and their imports are read when Vite starts, so restart it after adding a source.

Builds of more pages list them in `build.rollupOptions.input` (`build.rolldownOptions.input` in Vite 8), and the plugin adds the main namespaces and `:js-entries` to them. The project's `package.json` needs `"type": "module"` (or no type). With `"type": "commonjs"`, which `npm init` writes, the bundler treats the project's `.js` files as CommonJS and wraps the ClojureScript they import in initializers, which production bundles can't prune. The plugin warns about it.

`:js-entries` are bundle inputs too, with their exports kept: a build of a library or a Node service's worker (`build.ssr`) is one module exporting what the entry names. The plugin's `entries` option picks the ones a build bundles. Its `ssrEntries` option runs entries in the dev server's ssr environment once they're compiled, e.g. a server's entry, which a plugin like `@hono/vite-dev-server` imports from the same module runner, so the REPL can evaluate in it before its first request. `vite build --watch` runs the compiler's watch, and rebundles when it recompiles.

For server rendered pages the plugin writes `manifest.json` to Vite's `outDir`, with each main namespace's module scripts and the chunks they import (to preload): the Vite dev server's modules when serving, and the hashed chunks of a build.

### Backend

A Node.js backend is a `:js-entries` module exporting the server, which the dev server runs and `vite build` bundles. `npm create clojurific@latest my-app -- --template hono` scaffolds one with [Hono](https://hono.dev/):

```ts
// vite.config.ts
import { defineConfig } from 'vite';
import cljf from 'clojurific/vite';
import devServer from '@hono/vite-dev-server';
import build from '@hono/vite-build/node';

const entry = 'target/cljs/cljs-esm-entries/server.js';

export default defineConfig({
  plugins: [
    cljf({
      outputDir: 'target/cljs',
      compilerOptions: {
        jsEntries: { server: { exports: { default: "'my.server/app" } } },
        repl: { nreplPort: 0 },
      },
      ssrEntries: ['server'],
      manifest: false,
    }),
    devServer({
      entry,
      loadModule: async (server, entry) => (await server.environments.ssr.runner.import(entry)).default,
    }),
    build({ entry, emptyOutDir: true, minify: false }),
  ],
});
```

- `vite` runs the entry in the dev server's ssr environment as soon as it's compiled (`ssrEntries`), so the [REPL](#repl) evaluates in the server before its first request. `@hono/vite-dev-server` serves the app from the same module runner (`loadModule`), which hot reloads changed namespaces in place: `defonce` keeps its value. Its default, `ssrLoadModule`, would re-run a changed module and its importers instead.
- `vite build` bundles the server: `@hono/vite-build/node` writes `dist/index.js`, a Node.js server that doesn't need `node_modules`, run with `node dist/index.js`. Its `minify: false` leaves minifying to the cljf plugin, which minifies after pruning (`prune`).
- A backend has no pages, so `manifest: false` skips the manifest of their scripts.

#### Cloudflare Workers

`@cloudflare/vite-plugin` runs a Worker in workerd under `vite`, in an environment of its own whose module runner imports the compiled namespaces from the dev server and hot reloads them in place, and bundles it under `vite build`. `npm create clojurific -- --template cloudflare` scaffolds one. Its `main` is a JavaScript file re-exporting the `:js-entries` module, which needs to exist when Vite starts, before the first compile:

```js
// worker.js
export { default, MyDurableObject } from './target/cljs/cljs-esm-entries/worker.js';
```

```js
// vite.config.js
cljf({ outputDir: 'target/cljs', compilerOptions: { jsEntries: { worker: { exports: { default: "'my.worker/handler", MyDurableObject: "'my.worker/MyDurableObject" } } } }, manifest: false, entries: [] }),
cloudflare({ config: { main: 'worker.js' } }),
```

- workerd imports `main` as Vite starts, to read its exports: the dev server resolves a server environment's imports of the compiler's output once a compile succeeded. After a failed first compile it waits for the fix rather than exiting, and listens once it compiled.
- `entries: []` leaves bundling to the Cloudflare plugin, from `main`: the `:js-entries` would otherwise be inputs of every environment's build, the client's too. The Worker's build has source maps, which the plugin composes with `@jridgewell/remapping`, a dependency of the project.
- The Worker is a runtime of the [REPL](#repl). workerd doesn't evaluate code from strings (`new Function`), so the dev server sends it each form as a module, which its module runner loads.

#### Worker threads

A server run by the dev server (`ssrEntries`, or a script importing it with the ssr environment's runner) starts worker threads of a `:js-entries` entry with `createWorker` of `clojurific/worker`, which takes `new Worker`'s options:

```clojure
(ns my.server
  (:require ["clojurific/worker" :refer [createWorker]]))

(defonce worker (createWorker "worker" #js {:name "render worker" :workerData #js {:n 1}}))
```

- Under the dev server each thread runs the entry through a Vite module runner of an environment of the dev server's own, `cljf_worker` (the plugin's `workers` option, on with `ssrEntries`), which resolves as the ssr environment (`ssr.noExternal`, `ssr.external`, its conditions). Its transport is a MessagePort to the dev server's process, through Vite's public `HotChannel` interface: each thread is a client of the environment's channel. It hot reloads changed namespaces in place, as the server does (`defonce` keeps its value), and is a runtime of the [REPL](#repl), titled by `name`. Its modules see the `workerData` given; `import { workerData }` too.
- A change it can't hot update (no module accepts it, i.e. a TypeScript entry's own code) re-runs the entry in the thread, unless `createWorker`'s `onFullReload(worker, payload)` is given, i.e. to replace the thread.
- In a bundle (`vite build`, `build.ssr`) `createWorker` is `new Worker` of the entry's module next to the bundle, `./<entry>.js` (the entry's `entryFileNames`, i.e. `[name].js`), or `url`.
- The thread lives as long as the entry keeps it alive (listeners on `parentPort`, servers, timers), as a plain Worker does: not its runner's port. `CLJF_DEBUG_WORKER=1` logs its hot updates.
- An entry name not in `:js-entries` is a module under Vite's root (i.e. a TypeScript worker), transformed by the dev server too.
- In the dev server's server environments (ssr, `cljf_worker`) CommonJS npm modules load with Node.js' `require`, their `module.exports` the default export and its keys named exports, rather than Vite running them as ES modules.
- For a script that creates the dev server itself (`createServer`, i.e. in middleware mode without a websocket) and imports its server entry afterwards, the plugin's `api.ready()` resolves once the first compile is done (`true` if it succeeded), and `api.compiled()` once a compile succeeded, which a failed first one waits for.

A service that runs its ClojureScript in threads it starts itself, outside the dev server, bundles it with `vite build --watch`, a `:js-entries` module each thread imports. The plugin's `replSocket` option connects those threads to the [REPL](#repl):

```js
cljf({
  outputDir: 'target/cljs',
  compilerOptions: { jsEntries: { worker: { exports: { render: "'my.worker/render" } } }, repl: { nreplPort: 0 } },
  replSocket: true, // or { port: 7888 }
})
```

- The watch compiles with `:esm-repl`, and the plugin listens on a free port of 127.0.0.1 (or `replSocket.port`), defined in the bundle (`__CLJF_REPL__`). `CLJF_REPL_PORT` in a runtime's environment overrides the port. As the dev server's websocket, it accepts `cljs_eval` (whose forms' macros run in the compiler's JVM) only from this machine, and a `host` other than loopback needs `replRemoteConsole`. Without the plugin listening the bundle runs as before: its socket doesn't keep a thread alive, and connects again when the watch restarts.
- Every thread importing the bundle is a runtime: `(repl/runtimes)` lists `main thread (pid 123)`, `worker thread 2 (pid 123)` (`globalThis.CLJF_REPL_TITLE`, set before the bundle runs, names one), and `{:runtime-id n}` evaluates in that thread. `def` redefines a var for the thread's code.
- A bundle doesn't hot reload: it's rebuilt, and the process (or its threads) restarted. `load-file` evaluates the file's forms in the runtime instead, and only the namespaces bundled can be required.
- Production builds (`vite build`) don't have the REPL.

### Launcher

The npm package `clojurific` has the `cljf` command, the Vite plugin (`clojurific/vite`) and the Karma adapter (`clojurific/karma`). It has no compiler: the launcher gets the Clojars artifact of the package's version. It needs Java and Node.js, not the Clojure CLI:

```sh
npx cljf build '{:main my.app :output-dir "out"}'
npx cljf -A:test watch @cljs.edn :test
npx cljf classpath      # like clojure -Spath
npx cljf repl           # a ClojureScript REPL into the dev server's pages, see REPL
npx cljf setup-java     # downloads Eclipse Temurin, for machines without Java
```

It resolves the project's `deps.edn` (and the user's, as the Clojure CLI does) with tools.deps, adding the compiler (`com.whimsical/clojurific` from Clojars, unless the project lists it itself, e.g. as a git dependency) and replacing every `org.clojure/clojurescript` with `no-clojurescript/`, then runs `clojure.main -m cljf.main` with the aliases' `:jvm-opts`. Dependencies are downloaded into the local Maven repository (`~/.m2/repository`, or `:mvn/local-repo`), shared with the Clojure CLI. The classpath is cached in the project's `.cljf/cpcache` until a `deps.edn` it was resolved from changes; `--force` resolves it again.

tools.deps can't download itself: the launcher downloads the jars of its locked resolver with their SHA-256 (from Maven Central, or `CLJF_MAVEN_REPO`), then runs the resolver with them. tools.deps' S3 transporter is left out, so `s3://` repositories aren't supported. Git dependencies need `git` on `PATH`.

Java 17 or later comes from `CLJF_JAVA`, `JAVA_HOME`, `PATH`, then the runtimes `cljf setup-java [version]` installed into the per-user cache (`~/Library/Caches/cljf`, `$XDG_CACHE_HOME/cljf`, `%LOCALAPPDATA%\cljf`, or `CLJF_CACHE_DIR`). Without one, the launcher explains how to install it and offers to run `setup-java` in a terminal; `CLJF_INSTALL_JDK=1` runs it without asking. `setup-java` gets Temurin's JRE (the latest LTS by default) from the Adoptium API, checking the archive's SHA-256 against the API's.

Class data sharing (CDS) archives would load Clojure's classes faster, but the JVM doesn't create them while the classpath has non-empty directories, which the compiler's and the project's sources are.

The launcher and the Vite plugin start the compiler with `cljf.main`, `cljf.esm`'s command line, which loads the compiler (and `cljs.core`'s macros) from classes compiled on its first run: loading its Clojure sources is most of a start's time. The classes are kept in the per-user cache's `compiler-classes/` (`CLJF_CACHE_DIR`, see above), under a key of the classpath, the Clojure and Java versions and the compiler's sources, and are deleted after a week unused. `CLJF_COMPILER_CLASSES=false` loads the sources.

### REPL

`watch` evaluates forms in the pages running the build (runtimes): browser tabs, the Electron window, servers run by the dev server's ssr environment (or another of its server environments, i.e. a Cloudflare Worker's, see [Cloudflare Workers](#cloudflare-workers)) and their worker threads (`createWorker`), and the threads running a bundle of `vite build --watch` with the plugin's `replSocket` (see [Worker threads](#worker-threads)). Messages go through Vite's websocket (the ssr environment's module runner's hot channel, in the dev server's process) and the plugin's pipe to the compiler. Nothing else listens on a port but the optional nREPL server (`:repl`), which runs in the watcher's JVM:

```clojure
(require '[cljf.esm.repl :as repl])

(repl/runtimes)            ;=> [{:runtime-id 3 :url "..." :title "..." :visible true ...}]
(repl/cljs-eval "(+ 1 2)") ;=> {:results ["3"] :out "" :err "" :warnings [] :ns cljs.user :runtime-id 3}
(repl/cljs-eval "(foo)" {:ns 'my.app :runtime-id 3 :await true :timeout 10000})
(repl/load-file "src/my/app.cljs")
(repl/tag! 3 "A")          ; target with {:tag "A"}, survives reloading the page
(repl/repl)                ; this nREPL session evaluates ClojureScript, :cljs/quit to leave
```

`cljf repl` is that REPL in a terminal (`npm run repl` in `create-clojurific`'s projects). It's an nREPL client, without Java, of the server whose port is in `.nrepl-port` (or `--port`), and waits for the dev server to write it. It switches its session with `(repl/repl)`, reads forms over several lines until they're closed, keeps a history in `.cljf/repl-history`, and interrupts the evaluation on Ctrl-C. In a terminal with colours (not with `NO_COLOR` or `TERM=dumb`), it highlights the syntax of the line being typed and of the values it prints. Tab completes the symbol before the cursor with cider-nrepl's `complete` (see [Editors](#editors)): the build's namespaces and vars, and the runtime's JavaScript properties (`js/document.getE`, `(.-inner js/window`), in the namespace of the last form; without cider-nrepl's middleware on the server, Tab completes nothing. The Vite plugin's projects start the server with `compilerOptions: { repl: { nreplPort: 0 } }` and `nrepl/nrepl` in `deps.edn`; `create-clojurific`'s add cider-nrepl and its middleware.

- Forms are analyzed with the build's compiler environment and evaluated in the runtime focused last (visible ones first) unless `:runtime-id` or `:tag` pick one. The interactive REPL notes changes of its runtime.
- `def` redefines a namespace's var for the namespace's own code and its importers, as a hot reload does. Vars only defined at the REPL, and namespaces only created at the REPL (`in-ns`, `ns`), are the runtime's.
- `require` loads namespaces into the runtime. Namespaces outside the build are compiled by the watcher from then on, and `:reload` recompiles and hot reloads them. npm modules can't be required at the REPL; a namespace's forms use the npm modules it requires.
- `load-file` compiles the file with the watcher and returns once the runtime applied the hot reload (or the warnings holding it back). A file outside the source directories, or an editor buffer differing from the file, is evaluated form by form instead.
- A form with compiler warnings isn't evaluated, unless `:warnings-ok`: the result has `:error` and `:warnings`, `:results` ends with `:cljf.esm.repl/failed`, and the forms after it aren't evaluated. The nREPL middleware replies with an `eval-error`.
- In the browser's console, `cljs_eval("(+ 1 2)")` and `cljs_eval("(foo)", {ns: "my.app", await: true, print: true})` evaluate in its page, compiled by the REPL. They return a promise of the last form's value (printed with `print`), rejected for an error or warnings. The console keeps the namespace of its last `in-ns`. Compiling forms runs their macros in the compiler's JVM, so the Vite plugin accepts `cljs_eval` only from pages on the dev server's machine, unless its `replRemoteConsole` option is set. A proxy in front of the dev server has to set `X-Real-IP` to the client's address.
- The interactive REPL has `*1`, `*2`, `*3` and `*e`, and `doc`, `source`, `dir` and `apropos` are answered from the compiler environment. Output printed during a form is its `:out` / `:err`, and still goes to the console. `:await true` waits for a promise's value. Errors' `:stack` is mapped to the ClojureScript sources (`my/app.cljs:12:3`, `<cljs repl>:1:2` for the forms evaluated) with the output's source maps.

#### Self-hosted REPL

With `:self-host true`, a build also compiles the ClojureScript compiler (`cljf.selfhost`, with `cljs.analyzer`, `cljs.compiler` and tools.reader) and the macros of `cljs.core` and of [`#x` literals](#jsx-literals) as ClojureScript (`cljs/core$macros.js`, `cljf/jsx$macros.js`, loaded with the first form that needs them). In a watched build (`:esm-repl`), `cljs_selfhost_eval(code, {ns, await, print})` in the console compiles and evaluates forms in the page itself, as `cljs_eval` does but without the watcher's JVM, and returns a promise of the last form's value. Its modules load on first use.

A build that requires `cljf.selfhost` evaluates without the REPL: `(cljf.selfhost/eval-str code opts)` returns a promise of `{:value :ns :warnings :error}`. The compiler fetches analysis caches from the output directory, or from `(cljf.selfhost/set-analysis-root! url)`'s for a bundle. Bundles need `:esm-repl` (namespaces register themselves for the compiler) and the Vite plugin's `prune: false`: forms compiled in the page use ClojureScript's property names and may call any protocol method. That's how [clojurific.dev/play](https://clojurific.dev/play/) works (`web/`).

- Forms compile as the REPL's do (views of the namespaces they reference, `def` as a hot reload). The analysis of the build's namespaces comes from their analysis caches in the output directory, fetched as forms need them.
- `ns`, `require` and `in-ns` work for namespaces of the build.
- npm modules can't be loaded in the page. A form requires those the page provides with `(cljf.selfhost/provide-module! "react" react)`, i.e. `(ns app (:require ["react" :as react]))`. It reaches the modules a namespace of the build requires through that namespace.
- `#x` literals work: a namespace without `cljf.jsx` requires it for them, as the JVM REPL does.
- Only the macros of `cljs.core` and `cljf.jsx` are available. Other macro namespaces are Clojure, which a page can't run, so their macros don't expand: `cljf.ext`'s (`!`, `defclass`, `defalias`, `defmap`, `extend-map`, `defunion`, `defunion-by`, `extend-union`) neither, required or not.
- A form with warnings isn't evaluated.
- A namespace's analysis is read once: vars a hot reload adds to the build's namespaces are undeclared to the self-hosted compiler until the page reloads.

##### Tools for agents in the browser (WebMCP)

`(cljf.webmcp/register! opts)` registers the self-hosted compiler's tools with [WebMCP](https://developer.chrome.com/docs/ai/webmcp) (`document.modelContext`), for agents in the browser, as the [MCP server](#coding-agents-mcp) does through the watcher in development:

| Tool | |
|---|---|
| `cljs_eval` | `eval-str`: `code`, `ns`, `await`, `warnings_ok`, `print_length`, `print_level`. Returns the value, the output printed (`out`, `err`), the warnings and the error |
| `cljs_doc` | a var's, macro's, special form's or namespace's arglists and docstring |
| `cljs_apropos` | the public vars whose name contains a string |
| `cljs_ns_info` | a namespace's docstring, publics with their arglists, and requires |
| `cljs_macroexpand` | `macroexpand-1`, `macroexpand` or `all` |
| `cljs_namespaces` | the namespaces in the page |

- `:prefix` names them (default `cljs_`), `:ns` is the namespace they default to, `:tools` adds a page's own tools (maps of `:name`, `:description`, `:inputSchema`, `:annotations` and `:execute`), `:before-eval` and `:after-eval` show the agent's forms in the page, and `:on-call` is called with a tool's name and input whenever an agent calls one. `(cljf.webmcp/tool-names opts)` returns the names it registers.
- It returns a function unregistering them. Without WebMCP it does nothing and returns `nil`.
- WebMCP is a proposed standard: Chrome has it behind an [origin trial](https://developer.chrome.com/origintrials/#/register_trial/4163014905550602241) (a token in the page's `<meta http-equiv="origin-trial">`), or `chrome://flags/#enable-webmcp-testing` locally.
- `cljs_eval` runs any code in the page, with its origin's access. Register it where the page has nothing an agent acting for its user shouldn't reach.
- There's no build in the page: the watcher's tools (`build_status`, `wait_for_reload`, `load_file`, `console_logs`) and `source` have no counterpart.

#### Coding agents (MCP)

The REPL's MCP server gives coding agents the REPL's tools: `:repl {:mcp-port 0}` (`compilerOptions: { repl: { mcpPort: 0 } }`, with `nreplPort` too or alone) starts it in the watcher's JVM. It's MCP's Streamable HTTP on `127.0.0.1`, and its port goes in `.cljf/mcp-port`. `cljf mcp` connects an agent to it over stdio:

```json
{ "mcpServers": { "clojurific": { "command": "npx", "args": ["--no", "cljf", "mcp"] } } }
```

- **Tools:**
  - `runtimes` and `build_status`: the build's last compile, its error or warnings, and the runtimes;
  - `eval`, `load_file` and `tag_runtime`;
  - `wait_for_reload`: after editing files, waits until the runtime runs their hot reload, or reports the error or warnings holding it back;
  - `console_logs`: the runtime's console output, uncaught errors and unhandled rejections, their stacks mapped to the sources;
  - `vite_errors`: the dev server's own errors, i.e. of TypeScript or CSS;
  - `namespaces`, `ns_info`, `doc`, `source`, `apropos` and `macroexpand`.
- **Every tool of a runtime takes its `runtime_id`, an id or a tag:** agents can't see which tab is focused. A browser tab keeps its id when it's reloaded.
- **Session start:** the server's instructions list the build's status and the runtimes connected when the agent starts.
- **Dev server not running:** `cljf mcp` still lists the tools, and their calls say how to start it.
- **An agent started elsewhere,** i.e. at a monorepo's root: `cljf mcp --dir app` reads `app/.cljf/mcp-port`, and passes the files the agent names relative to its own directory (`app/src/...`) as absolute paths.
- **Security:** the server accepts only this machine's clients, with a loopback `Host`, and JSON requests without an `Origin`: browsers' pages can't use it, those of this machine included. Requests carry a token of the server's run, which `.cljf/mcp-port` (written owner-only) has after the port: other users' processes can't use it.

`create-clojurific`'s projects start it and have `.mcp.json` and an `AGENTS.md` explaining its tools. See [`docs/mcp.md`](docs/mcp.md) for the design.

#### Editors

Editors connect to the nREPL server in `.nrepl-port`, then evaluate `(cljf.esm.repl/repl)` in a session to switch it to ClojureScript. For CIDER, add `cider/cider-nrepl` to `deps.edn` and its middleware to the server, in the Vite plugin's options, in `cljs.edn`, or in the project's `.nrepl.edn` (`{:middleware [cider.nrepl/cider-middleware]}`), of which only `:middleware` applies. The user's `nrepl.edn` (`~/.nrepl/nrepl.edn`) isn't read: its middleware is for their Clojure projects, which the compiler's classpath may not have:

```js
compilerOptions: { repl: { nreplPort: 0, middleware: ["'cider.nrepl/cider-middleware"] } }
```

```clojure
;; cljs.edn
{:repl {:nrepl-port 0 :middleware [cider.nrepl/cider-middleware]}}
```

Middleware that doesn't load, or isn't a fn, is left out with a warning, as is a `.nrepl.edn` that can't be read. With cider-nrepl 0.61 or later, a session switched to ClojureScript completes and looks up (`info`, `eldoc`) ClojureScript namespaces and vars from the build's compiler environment, through clj-suitable. Completions of JavaScript properties (`js/document.getE…`, CIDER's `cider-enhanced-cljs-completion-p`) are clj-suitable's too: its piggieback and shadow-cljs support doesn't cover these sessions, so they evaluate its completion forms with `cljf.esm.repl/cljs-eval`, after requiring `suitable.js-introspection` in each runtime: like a namespace required at the REPL, it's compiled with the build from then on, until the watch restarts. The require runs in the background (up to 30s on a cold dev server), and again 30s after a failure, which is warned about unless it's the error warned about last; until it's loaded, completions leave out the runtime's properties. The runtime is asked while cider completes from the compiler environment, and its properties are left out when they aren't there within 1s of the request (i.e. a page paused in the debugger) or while the watcher recompiles. cider-nrepl 0.63 or later is recommended: the clj-suitable of earlier releases requires it again for every completion. Cider's ops see a copy of the compiler environment taken while no recompile is changing it, so they neither see a half recompiled build nor change the build's (macroexpansion analyzes).

Experimental: with the Vite plugin's `tsCompletions: true` (or `{ tsconfig: 'tsconfig.app.json' }`), JavaScript completions come from a TypeScript language service first, the runtime's when it has none. The compiler translates the form at the cursor into a TypeScript snippet (`cljf.esm.repl.ts`): `js/` globals and their properties (`js/document.getE…`), `(.-ver js/process)`, `(.getCo (js/document.createElement "canvas"))` and `(.. js/document -body -cl…)` chains, with literal arguments picking overloads, and the exports of string requires (`react/useSt…` for `["react" :as react]`, `.ts` files relative to the namespace, `:refer` names). The plugin completes it over the project's tsconfig (Vite's root's `tsconfig.json`: its compiler options and `.d.ts` files, a solution-style one's first reference's, or defaults with the installed `@types`), reading the files it imports again when they change, and `node_modules`, so completions need no connected page, evaluate nothing, cover modules not loaded yet, and carry signatures and docs when the editor asks for them (`extra-metadata`). Locals, ClojureScript fns and values TypeScript types as `any` (`#js {}`, untyped libraries) get the runtime's. It needs TypeScript's JavaScript API, `typescript` 5 or 6 in the project, or `@typescript/typescript6` next to TypeScript 7, which has none; without one, the plugin warns once and completions are the runtime's. The language service starts when a session switches to ClojureScript (1–3s, 100–300 MB with `lib.dom`) in a worker thread of the dev server, so it doesn't hold up serving modules or hot reloads; requests whose deadline passed while it started are skipped, and when the worker exits, the REPL warns and completions are the runtime's until the first one 30s later starts another.

### Migrating from shadow-cljs

Vite replaces shadow-cljs' build and dev server: `npm install -D clojurific vite`, then move `shadow-cljs.edn` over:

- `:source-paths` and `:dependencies` go to `deps.edn`'s `:paths` and `:deps`. The Vite plugin resolves it with the `cljf` launcher; the Clojure CLI isn't needed.
- The build's `:compiler-options` (`:closure-defines`, `:warnings-as-errors`, …) go to `cljs.edn`, the plugin's `config`, or its `compilerOptions`. `:dev`/`:release` settings are the `:dev` and `:release` profiles.
- `:modules`' `:init-fn` becomes a script in `index.html` (`<script type="module" src="/src/my/app.cljs"></script>`), whose namespace calls its init fn at the top level. `:output-dir` is the plugin's `outputDir`, and `:dev-http` is Vite's dev server.
- Add `:npm-interop :shadow` to keep shadow-cljs' bindings of CommonJS packages (`["pkg" :as x]` is `module.exports`).

```ts
// vite.config.ts
import { defineConfig } from 'vite';
import cljf from 'clojurific/vite';

export default defineConfig({
  plugins: [cljf({ config: 'cljs.edn', outputDir: 'target/cljs',
                   compilerOptions: { npmInterop: ':shadow' } })],
});
```

In the code, `^:dev/before-load` / `^:dev/after-load`, `shadow.resource` and symbol requires of npm packages work as they are. `shadow.cljs.modern`'s `defclass` is `cljf.ext`'s ([Classes](#classes)), `shadow.lazy` is `cljf.esm.lazy`, and lazily loaded namespaces are `:main` entries split by the bundler instead of `:modules` ([Lazy loading](#lazy-loading)). `:test` builds become a `:test-runner` ([Tests](#tests)). See also the [known gaps](#known-gaps).

## Interop

### npm packages and JavaScript / TypeScript files

String requires are plain imports, which the bundler resolves:

```clojure
(ns my.app
  (:require ["react" :as react]                ; npm package
            ["react-markdown" :default Markdown] ; default export
            ["./chart.ts" :as chart]           ; relative to this .cljs file
            ["/my/lib.js" :as lib]             ; on the classpath
            [rbush :as rbush]))                ; npm, like shadow-cljs
```

TypeScript is compiled by Vite. A TypeScript file or workspace package changed in development is hot reloaded into the running app, with no separate `tsc` process.

TypeScript imports ClojureScript modules like any other ES module, and the compiler writes `.d.ts` declarations next to them (fns with their arities and docstrings):

```ts
import { describe } from '../out/app/state.js';
describe(1, 2); // error TS2554: Expected 1 arguments, but got 2.
```

### Type checking interop

Experimental: with `:ts-check true`, a build type checks its namespaces' JavaScript interop with the project's TypeScript (`tsc`, of the `node_modules` nearest to the output directory, or `:ts-check {:tsc "..."}`), and reports TypeScript's errors as `:ts-check` warnings at the ClojureScript line:

```clojure
(.setTimeoutInterval (XhrIo.) "1s")
;; WARNING: TypeScript: TS2345 Argument of type 'string' is not assignable to parameter of type 'number'. at line 9 src/app/net.cljs
```

It checks the compiled modules of the namespaces in the source directories (`:watch-dirs`'s, not libraries'), copied into `<output-dir>/.ts-check/` with every ClojureScript value typed `any`: imports of other namespaces and top-level vars, but a var defined as a keyword (`(def mode-light :light)`, or as another such var), which is of its keyword's literal type, a var defined as a set literal of keywords and such vars (`(def modes #{:light mode-dark})`), which is a set of their types, and a var defined as an npm module's, a JavaScript file's or a global's value (`(def create-layer unicanvas/createLayer)`, of an `:as`, `:default` or `"pkg$sub"` require, not a `^js` one), which is of the value's type and whose calls' arguments are checked, in its namespace and others, unless it's dynamic, `set!` in its namespace, declared before its def or defined again (a `set!` from another namespace isn't seen: declare such a var `^:dynamic`). Except for `cljs.core`'s values: keywords, symbols, UUIDs, the persistent collections, seqs and atoms are types of their own, which aren't strings, numbers or plain objects, so `(.setAttribute el "role" :button)` or an options map (`{:passive true}`) where an API takes a `#js` object fails. Collections are iterables, `ex-info`s are `Error`s, and `cljs.core` functions with known results are typed: `str`, `name` and `pr-str` are strings, `count` a number, predicates booleans, `keys`, `map` and `filter` seqs, `assoc`, `conj` and `merge` collections. Functions whose result is what a collection holds (`get`, `first`, `nth`, destructuring) are of the collection's elements when it's typed, a `[vector T]`, `[seq T]` or `[set T]` tag's or a vector or set literal's (of its elements, a set of constants' when they're all keywords), and so are the functions keeping them (`filter`, `filterv`, `rest`, `sort`, `vec`), and `map` and `mapv` collect their function's results; other collections' elements are `any`. The project's single-arity, non-variadic functions are of their results inferred from their bodies (`(defn label [x] (str x))` is a string to its callers, in any namespace; see below), else `any`, unless a tag gives their result. What's typed is what TypeScript knows: `js/` globals (`lib.dom`), npm modules (their packages' types), the goog shims (their `.d.ts`), `#js` literals passed to them, and locals bound to their results. Errors about properties ClojureScript adds (`cljs$core$IFn$_invoke$arity$2`, protocol methods) are left out. A `^js` local (`(let [^js el (.querySelector js/document \"#x\")] ...)`, `(.-name ^js this)`) is `any`, for values TypeScript types more narrowly than the code uses them; `:ts-check {:no-js-hints true}` reports the sources' `^js` and `^js/Type` hints, outside strings, comments, `#_` forms, `(comment ...)` bodies and the reader conditional branches ClojureScript doesn't read, as warnings, for a project that writes every hint as a type tag (`^[any]` for an untyped value). `:npm-interop :shadow` requires are typed as they bind: an ES module's namespace (its default export if that's all it exports), a CommonJS module's `export =`. TypeScript isn't strict here: no null checks, but with `:strict-null`.

A type tag, `^[...]` (Clojure 1.12's syntax for `:param-tags`), gives a local a TypeScript type instead: where it's bound or used, the check casts it to the type. The vector is the type:

| Tag | TypeScript |
|---|---|
| `^[HTMLCanvasElement]`, `^[js/HTMLCanvasElement]` | `HTMLCanvasElement` |
| `^[pako/Inflate]`, of `(:require ["pako" :as pako])` | `import("pako").Inflate` |
| `^[Map string number]` | `Map<string, number>` |
| `^[Array [Map string number]]` | `Array<Map<string, number>>` |
| `^[or string number nil]` | `string \| number \| null` |
| `^[? string]` | `string \| null`, a string or nil |
| `^[or :light :dark]` | the keyword `:light` or `:dark` |
| `^[keyword]` | any keyword |
| `^[uuid]` | a UUID (`#uuid`, `random-uuid`) |
| `^[inst]` | `Date` (`#inst`, `js/Date`) |
| `^[regex]` | `RegExp` (`#"..."`, `js/RegExp`) |
| `^[array]`, `^[array number]` | `Array<any>`, `Array<number>` (a JavaScript array) |
| `^[vector string]`, `^[seq number]`, `^[set :a]` | a collection of those elements |
| `^[tuple FileType ItemType]` | a vector of a `FileType` then an `ItemType`: a vector literal is checked position by position, another vector as a collection of either |
| `^[map uuid Item]` | a ClojureScript map of `uuid` keys and `Item` values: a lookup is an `Item` or nil, and `assoc` checks the key and the value |
| `^[ret items]` | the result type of the function `items`, a single-arity one's tag's or inferred result's (`any` if it has none, and in `items`'s own tags) |
| `^[{:mode [or :light :dark] :size [? number]}]` | a ClojureScript map of those keywords' values |
| `^[{:x [opt number]}]` | the same, whose `:x` may be left out but isn't nil |
| `^[{:mode [or :light :dark] & any}]` | the same, and any other keys |
| `^[and Item {:item-type :file :data FileData}]` | `Item & {...}`: `Item`'s keys and these, narrowed where they share one |
| `^[goog.date/UtcDateTime]` | an export of a goog shim, typed by its `.d.ts` |
| `^[fn]` | `Function`, any function |
| `^[fn [MouseEvent] void]` | `(p0: MouseEvent) => void` |
| `^[js {:x number :y [? string] "a-b" true}]` | `{x: number, y?: string \| null, "a-b": true}`, a JavaScript object |
| `^[for [T any] [fn [[Array T]] T]]` | `<T>(p0: Array<T>) => T`, a generic function, on a params vector |
| `^[if-nil R nil Pos]` | `nil` when `R` is nil, `Pos` when it can't be, either when it may be (as `any` and `unknown` may) |
| `^[ts "Record<string, number>"]` | TypeScript as is |

The operators are symbols (`or`, `fn`, `ts`, `?`, `opt`, `js`, `for`, `if-nil`, `map`, `ret`), so keywords in a tag are always literal types, as strings, numbers and booleans are: `^[:light]` is the keyword `:light` (`cljs.core.Keyword<"light">` to TypeScript). `case` on a local of a union of keywords checks its branches' keywords, so a misspelled one (`:drak`) fails. A keyword the code makes (`(keyword s)`) is any keyword, which isn't one of a tag's. Like a `^js` local, a tagged one is trusted: a cast, of a value it overlaps with (a `string` can't be cast to `number`), not checked against what's bound to it. A `let` local's or a param's tag is its type where it's bound (a cast of its init, a param's JSDoc type), so its uses are plain variables, which TypeScript narrows like its own: `(when (some? s) (.toUpperCase s))` of a `^[or string nil]` `s` is a `string` there. A tag where it's used overrides its binding's; a `loop` local's, which `recur` reassigns, is a cast at each use, which doesn't narrow. A `fn` local is called directly (`f(x)`, not through `.call` and `IFn`'s arities), with or without `:ts-check`, so its calls' arguments are checked: tag only JavaScript functions or ClojureScript `fn`s, not keywords, maps or other callable values, `fn`. An invalid tag fails a `:ts-check` compile; without `:ts-check`, type tags are otherwise ignored. Tags go on locals (where bound or used) and params vectors; on another expression, such as a `fn` literal, a tag is ignored, not kept as metadata.

A params vector's tag is the function's return type: `(defn label ^[string] [x] ...)`, `(fn ^[number] [] ...)`, or per arity, `(defn f (^[number] [a] ...) (^[HTMLElement] [a b] ...))`. The check checks the body's returns against it, and casts calls of that arity to it, in other namespaces too (from the function's analysis), so callers' interop with the result is typed. Names in it resolve in the function's namespace; a call from another namespace isn't cast when they include a relative require's (`"./shapes.js"`). An `async` function's is its `Promise`'s type: `^[Promise string]`.

A single-arity, non-variadic function's untagged result is inferred from its body when every form it may return is typed: a string, number, boolean or keyword literal, nil, a tagged local, an untagged `let` local of such a value, a call of a function with a return tag (another namespace's too), a `#x` literal's element (its JSX runtime's `JSX.Element`, as TSX's, `any` of a runtime the check can't import or whose types don't export `JSX`), or a lookup in a typed value, by keyword (`(:items db)`), `get`, `get-in` or destructuring, of its key's type (of a `[map K V]`, a `V` or nil), through `do`, `let`, `loop`, `if` and the macros of them (`when`, `cond`, `when-let`), whose branches' types it's the union of (but the local an `if` tests isn't nil in its true branch, so `(or (maybe-rect o) zero-rect)` and `if-let`'s aren't either), but not `throw` or `recur`, which return none. A `^js` local, a local tagged with a generic function's or a guard's type, and a call of the function itself or of a var its namespace defines after it leave it `any`. `(defn mode [dark?] (if dark? :dark :light))` returns `[or :dark :light]` to its calls, and `(defn bounds [o] (when (visible? o) (rect o)))` a `[? Rect]` of a `^[Rect]` `rect`. Otherwise, as of a form calling an untagged function, the result is `any`.

A map is a ClojureScript map's type, as a map literal is a ClojureScript map (and `[js {...}]` a JavaScript object's, as `#js {...}` is one), giving its keywords' values types (namespaced keywords too): its lookups, by keyword (`(:mode m)`), `get` or destructuring, are typed, so `case` on `(:mode m)` checks its branches and interop with a value is checked, and looking up a key the tag doesn't name fails, unless it's open: `& any` allows other keys, typed `any`, for wide maps of which a function reads a few keys. A tag on a destructured param types its locals: `(defn theme [^[{:mode [or :light :dark]}] {:keys [mode]}] ...)`. Map literals are typed by their keywords' values too, so a literal passed for a tagged param is checked: a wrong value, a missing key (unless its value is `[? T]`, a T or nil, which a map may also leave out, so `{}` and `{:size nil}` are both of `{:size [? number]}`, or `[opt T]`, a T a map may leave out, which isn't nil: `{}` is of `{:size [opt number]}`, `{:size nil}` isn't, with `:strict-null`), `{}` or a vector fails; other keys are allowed, as they are in another tag's map passed for one. `assoc`, `dissoc` and `update` of a tagged map check the keys against the tag, unless it's open, and the values against their keys' types: `(assoc m :mode :drak)`, `(assoc m :moed :light)`, `(dissoc m :moed)` and `(update m :mode str)` fail, as do the keys and values of an `assoc` of more pairs, and a key of a union of keywords (`^[or :a :b]`) fails when any of them does. Their result is of the tag's type, Immutable.js `Record`'s `set`: a key it may leave out that's assoc'ed is required in the result, as is another key assoc'ed to an open map (of its value's type widened: `:a` any keyword, `1` any number, nil any, so another assoc may change it), and a key dissoc'ed is one it may leave out, so returning `(dissoc m :mode)` for a tag whose `:mode` is required fails. Of a map literal (or nil), they add and remove its keys: `(assoc {:mode :light} :mode :drak)` is `{:mode :drak}`, which a tagged param or return checks. Of a map that may be nil, the result is either the map's type or nil's literal of the keys assoc'ed, so `(assoc (:rect m) :width 1)` of a `[? Rect]` isn't a `Rect`: assert it isn't nil with `!` first. Other maps (`merge`'s, a function's, `assoc`'s of an untyped map) are untyped, as are a literal's keys it doesn't have, and passing one for a map type isn't checked. `assoc-in` and `update-in` of a vector literal path (`(assoc-in m [:rect :x] 1)`) check and type each of its keys as `assoc` does, so a misspelled key at any level of tagged maps, a value they'd go on in that's a string, number, boolean or keyword, or a value of the wrong type for the last one, fails, and the result is typed. An inner map they create in nil is a literal of the keys assoc'ed, so `(assoc-in m [:rect :x] 1)` of a `[? Rect]` key isn't of `m`'s type, though its other keys are still checked; of a path that's either of two literals (`(if x [:a :b] [:c :b])`), each is checked. Other paths (a var, `(conj path k)`) aren't checked, and their result is a tagged map's type or untyped. A `loop` local is typed by its init's and its `recur`s' values.

`cljf.ext/defalias` names a tag, so that one type can be written once and used in many: `(defalias Mode [or :light :dark])`, `(defalias Theme {:mode Mode :size [? number]})`. `[and A B]` is an intersection, TypeScript's `A & B`, as a map type extending another: `(defalias File [and Item {:item-type :file :data FileData}])` has `Item`'s keys and its own, and is a subtype of `Item`, so a `File` passes for an `Item`. A key both have is of both types, so its own narrows `Item`'s (`[or :file :folder]` to `:file`), and one they give types with nothing in common, as `:file` and `:folder`, is `never`, which no map is of. It's closed when one of them is: open only when both are (`& any`). `^[Theme]` is the tag in the namespace, `^[theme/Theme]` where it's required `:as theme`; naming one a namespace doesn't define fails the compile. It emits no code: with `:ts-check`, the namespace's module has a JSDoc `@typedef` of each, and changing one rechecks the namespaces naming it (a namespace using it through another's tags, or another alias, is rechecked once it's recompiled). A namespace outside the checked source directories exports its aliases as `any`, from its `.d.ts`. In a `.cljc` file, Clojure ignores it.

`cljf.ext/defmap` defines a map type whose keys the namespaces of the build add with `extend-map`, as TypeScript merges an interface's declarations, for a state map that each namespace keeps its own keys in: `(defmap AppDb)` in one namespace, `(extend-map db/AppDb {::items [map uuid Item] ::loading? [? boolean]})` in another, and a `^[db/AppDb]` value's `(::items db)` is a `[map uuid Item]` everywhere, also in namespaces that don't require the extending one. `(defmap Name base)` starts from a base map type's keys: whether other keys may be looked up is the base's, so `(defmap AppDb)`, of `{& any}`, allows them, typed `any`, and `(defmap Config {:env string})` doesn't. A namespace extending a map more than once adds each's keys. Naming a map that isn't a `defmap`'s, or keys with `&`, which only the base decides, fails the compile. Both emit no code, and do nothing without `:ts-check` or, in a `.cljc` file, in Clojure.

`cljf.ext/defunion` defines an open union of keywords, a tag name as an alias is, whose keywords the namespaces of the build add with `extend-union`, each its own (any keyword when the build loads none that adds one, as its keywords are in those it doesn't), as their `defmethod`s add to a multimethod: `(defunion ObjectType)` in one namespace, `(extend-union object/ObjectType :link)` in another (a keyword, a var defined as one, `(def ot-link :link)`, or another union, whose keywords are this one's too). Naming a union that isn't one, or a member that's neither, fails the compile. A function returning one (`(defn object-type ^[or nil ObjectType] [object] ...)`) is the multimethods' dispatch fn it's often for, and a `defmulti` whose dispatch fn is a var with a return type tag, a `fn` calling one or a `fn` whose params vector has one checks the dispatch values of its `defmethod`s, in any namespace, against that type or its default: of a union, a keyword the union doesn't have, a misspelled one, fails. A generic dispatch fn's (`[for ...]`) is its return type as of its bounds. A `defmulti` with a `:hierarchy`, whose dispatch values may be its parents, isn't checked. `=` and `not=` of two keyword types with no keyword in common, which are never equal, fail too (but not when both may be nil, which only `:strict-null` tells), as do `(condp = k ...)`'s tests, whose pred `condp` calls rather than binding it to a local when it's a local or a `cljs.core` function, as `case` on a value of the union does for its branches' keywords, and so do `contains?`, calling a set (`(#{:link :icon} t)`) and a set as `some`'s, `every?`'s, `not-any?`'s, `not-every?`'s, `filter`'s, `remove`'s or `filterv`'s predicate (of the collection's elements' type): a set literal for its keywords the key's type never is (bound to a local too: bind one that keys of different types look up with `def`), a var defined as one, which other code may share, a literal of a value whose type is a union of keywords (`#{k}`) or one of several sets (`(if c #{:a} #{:b})`), when the key's type is never any of them. The union's keywords are those of every namespace the build compiles, so a namespace no longer extending it rechecks the others' uses of its keywords. In a `.cljc` file, Clojure ignores both, as `defalias`.

`cljf.ext/defunion-by` defines an open union of map types told apart by the keyword at a key path of their own, as TypeScript's discriminated unions are: `(defunion-by Object [:data :object-type] ObjectBase)`, whose variants are the aliases the namespaces add with `extend-union` (`(defalias Shape [and object/ObjectBase {:data {:object-type :shape}}])`, `(extend-union object/Object Shape)`), each with one keyword at the path. The optional fallback, an alias of a map type, is the union's type of the keywords at the path that no variant has (its own type there, without the variants' keywords), so that a union of many keywords can get its variants a few at a time. Type the fallback's keyword as a finite union of keywords (a `defunion`'s): TypeScript can't take the variants' keywords out of `keyword`, so a fallback of any keyword would take any variant's maps too. A variant in a namespace outside the checked source directories, whose type TypeScript doesn't see, is the fallback's. A watch's recompile changing a variant's type, or the types it's made of, checks every namespace, as those using the union needn't require the variant's. `^[Object]` is any of them, and `^[Object :shape]` the variants of a keyword or a union of them (of a keyword no variant has, the fallback with it at the path), as TypeScript's `Extract` picks one: passing an `Object` where an `[Object :shape]` is taken fails, as does a variant where another's is. A generic's type param selects one too (`[for [T ObjectType] [fn [T [Object T]] [Object T]]]`), but TypeScript infers it from another argument, not from the map. A variant that isn't an alias, or whose tag doesn't have one keyword at the path, fails the compile. A `defunion-by` is another's variant too, all its variants of its fallback's keyword at the other's path: `(extend-union Item Object)` makes `[Item :object]` an `Object`. A `defmethod`'s param is its dispatch value's variant when the `defmulti` dispatches on a function that only reads the union's path of its param tagged with it (`(defn object-type ^[ObjectType] [^[Object] o] (get-in o [:data :object-type]))`, or `(get o :k)`, `(:k o)`, `(-> o :data :object-type)`, of `cljs.core`'s `get`, `get-in` and `->`; or of its param tagged with it or nil, `^[? Object]`, as a nil one dispatches on `nil`), or on a `fn` calling one with a param of its own (`(fn [_db o] (object-type o))`). A dispatch function that reads, for one keyword at the union's path whose variant is a `defunion-by` too, that variant's path instead (`(if (= :file (:item-type x)) (get-in x [:data :file-type]) (:item-type x))`, of `^[Item]`, whose `:file` variant is `File`) types a method of a keyword at the union's path as the union's variant, and another as the nested union's (`[File :board]`), as does a `case` reading several (`(case (:item-type x) :file (get-in x [:data :file-type]) :object (get-in x [:data :object-type]) (:item-type x))`); a keyword several of the unions have is any of their variants. A dispatch function passing such a function a key of a map param it destructures (`(defn dispatch [{:keys [item]}] (item-kind item))`, or a `fn` doing so) types a method's param as a map whose key is the variant, as React's props are: `(defmethod render :shape [o] ...)` takes an `[Object :shape]`, unless the param has a tag, the dispatch value is the default or isn't a keyword (or a var of one), or the `defmulti` has a `:hierarchy`. `case` on such a function's call with a local (`(case (object-type o) :shape ...)`), or on a read of the union's path of a local tagged with it, `^[Object]` or `^[? Object]` where it's bound or used (`(case (get-in o [:data :object-type]) ...)`), narrows the local in each branch to its keywords' variants, as TypeScript narrows a discriminated union in a `switch`'s cases: the branch binds it again, cast to them, so a `:shape` branch takes it as an `[Object :shape]` (nested unions' too, as a method's param), and its default branch to the other variants, TypeScript's `Exclude` (an untagged local's, which is `any`, isn't narrowed there). Each is of the local's type where the `case` is, as TypeScript has narrowed it (by a nil check or a guard), so what its tag says of a variant (`[and Object {:extra string}]`) stays. A deftype's mutable field, which a branch may `set!`, isn't narrowed. `=` doesn't narrow: test it with a type guard (`[is T]`, below), or select the variant with a tag.

A param's tag also types the function's calls: `(defn theme [^[or :light :dark] mode] ...)` checks the arguments of `(theme :drak)` and every other call of the arity, in other namespaces too, against the params' tags, so passing a wrong keyword, a number for a `string` or an options object missing a required property fails. A variadic arity's rest param tagged `^[seq T]` checks each rest argument against `T`: `(defn kind? [x & ^[seq Kind] kinds] ...)`. Untagged params, a rest param with another tag and arguments TypeScript types `any` aren't checked.

A single-arity, non-variadic function with tags (its params', its result's or a generic signature) or a result inferred from its body, passed by its var as an argument to a call, is of its function type there (untagged params and results `any`), so `(map label xs)` is a collection of `label`'s results and a `^[fn ...]` param checks it, as do a JavaScript function's, method's or constructor's (`(.addEventListener el "keydown" on-key)`, `(js/ResizeObserver. on-resize)`) and a `^[fn ...]` local's. A multi-arity or variadic function whose arities all have one return tag (`(defn item (^[? Item] [m id] ...) (^[? Item] [m p id] ...))`) is a function of any arguments returning it there; its params aren't checked. Not a dynamic var, nor `cljs.core`'s functions, which its declarations type.

A params vector's `[for [T bound ...] [fn [params] ret]]` tag is the function's generic signature, its type params' names paired with their bounds (`any` for none), for a result whose type depends on the arguments': each call infers the type params from its arguments, checks them against the bounds and is of the result's type. `[if-nil T a b]` is `a` when `T` is nil, `b` when it can't be and either when it may be, for a function that returns nil only for nil:

```clojure
(defalias Rect {:x number :y number :width number :height number})
(defalias Pos {:x number :y number})

(defn center ^[for [R [or Rect nil]] [fn [R] [if-nil R nil Pos]]] [rect]
  (when rect {:x (+ (:x rect) (/ (:width rect) 2)) :y (+ (:y rect) (/ (:height rect) 2))}))
```

`(center r)` of a `^[Rect]` `r` is a `Pos`, of a `^[or Rect nil]` one a `Pos` or nil, which `:strict-null` reports where it's used as a `Pos`; without `:strict-null`, which can't tell, `if-nil` is either. The body is checked as of the bounds (`rect` is a `Rect` or nil, the result a `Pos` or nil); a `[ts "..."]` type in it can name the type params. A param's own tag wins over its type in the signature, whose params must be as many as the arity's, a variadic arity's rest param included. A call is inferred only when it's direct (with `:static-fns`, of a var that isn't `^:dynamic`, of an arity that isn't variadic): other calls are of the result's type as of the bounds, their arguments unchecked. A local tagged with one (`^[for ...]`, or an alias of it) is called directly, as a `[fn ...]` one is. Type params are named as aliases are, and are the signature's only.

A params vector's `[is T]` tag makes the function a type guard of its first param, as TypeScript's `x is T`: it returns a boolean (its body's returns are checked as one), true when its first argument is a `T`. A test of `if`, `when`, `when-not`, `cond` or `and` calling it narrows a local passed as that argument to a `T` in the branch where it's true, and to the rest of its type in the other, so `(when (note? o) ...)` checks the body's uses of `o` as a note's. A generic signature's result may be one too, for a guard whose type depends on another argument:

```clojure
(defn note? ^[is [Object :note]] [o] (object-type? o :note))

(defn object-type? ^[for [K ObjectType] [fn [any [or K [set K]]] [is [Object K]]]] [o type]
  (if (set? type) (contains? type (object-type o)) (= type (object-type o))))
```

`(object-type? o #{:note :link})` narrows `o` to a note or a link. A generic guard narrows only when the arguments its type params are inferred from are exact keywords: a keyword, a set literal of them or a var defined as either. Of a value of a union of keywords (`(object-type? o t)` of a `^[ObjectType]` `t`), TypeScript would infer the whole union, of which the false branch would leave none, so such a call is just a boolean. TypeScript trusts a guard: tag only a function that's true exactly for its type's values, as its false branch excludes them. A guard's calls are tested as JavaScript booleans, without `truth_`, so its narrowing reaches the branches, and `and` tests a guard's call itself rather than a temporary bound to it, so `(and (note? o) (:title o))` narrows `o` in the forms after the call, and `(when (and (note? o) x) ...)` in the body, whatever `x` is. Boolean tests before the call are tested themselves too, so `(when (and (not (locked? o)) (note? o) x) ...)` narrows `o` in the body as well (a test of another type, such as a seq or `(:k m)`, is still bound to a temporary, which stops it there). A guard passed as a value (`(filter note? objects)`) is its predicate's type.

A `cond->` test calling a guard of the `cond->`'s expression, a local, narrows the value threaded into its step as it narrows the local: `(cond-> o (note? o) (set-color :blue))` passes a note to `set-color`. The guard tests the local, not the value the steps before made of it, so a clause narrows only while each step before it calls a function whose tag returns its first argument's type (`[for [T Object] [fn [T any] T]]`), as setters can: after another step, such as one of a `^[Object]` result, the value isn't narrowed. The value is cast: of its type, the members of the narrowed local's (`Extract`), or its own type when none are. A test of another value (`(= t :note)`) doesn't narrow. A step whose result is of another type than the value threaded into it (a call of a function whose return tag isn't its argument's type, nor its type or nil), when both are known (a tagged local's or a call's of a var with a return tag), makes the value threaded after it `any`, as it's either, and the next steps' tests, rather than its type, tell which it is.

```clojure
(defn draw [^[or HTMLCanvasElement OffscreenCanvas] canvas ^[js {:color string :width [? number]}] opts]
  (let [ctx (.getContext canvas "2d")]
    (set! (.-strokeStyle ctx) (.-color opts))))
```

`#x` literals' props are checked as TypeScript checks JSX's: a tag's against its JSX runtime's `JSX.IntrinsicElements` (the namespace's `:jsx-import-source`, else the build's), a function component's against its first parameter's type (a generic component's inferred from its props), and a ClojureScript one's against its props param's map tag (`(defn Button [^[{:label string :size [opt number]}] {:keys [label size]}] ...)`), as the JavaScript object `#x` passes it, whose values are as they're written (keywords, ClojureScript maps), closed unless the tag is open (`& any`), and a ClojureScript component without params (`(defn NeedLogin [] ...)`) against no props, as TSX's, but `data-*` and `aria-*`. A component that isn't a function's var, such as React's `memo` of one, is checked as that function when its var is marked with the `^[...]` type tags of the function's params, as they're read: `^{:cljf.jsx/params [[{:label string}]]}`, of a props param `^[{:label string}]`, against its props param's, `^{:cljf.jsx/params []}` against no props, and an untagged param's `nil` not at all (a generic component's against its type params' bounds, so props sharing a type param aren't related), so a misspelled prop (`:onClik`) or tag (`:divv`), a missing required prop or a value of the wrong type fails. Hyphenated attributes an element doesn't declare (`data-*`, `hx-*`) go anywhere, as in JSX. Not checked: ClojureScript components without a props tag, or that aren't a var (a local, a multimethod's result), whose props are `any` to the check, class components (whose `defaultProps` and `ref` JSX would account for), components with overloaded signatures (polymorphic ones, such as MUI's), custom elements, tags of a runtime whose types don't export `JSX`, and values `#x` converts at runtime (`:className` values that aren't literals, `:style` values that aren't map literals or conditionals of them (`if`, `when`, `cond`, `do`, `let`), maps spread with `:&`). A function component's errors are TypeScript's "No overload matches this call" (TS2769), with the props' error below it.

In a watch (the Vite plugin's dev server, with `tsCheck` in its `compilerOptions`), the check runs after the first build and after each recompile, over the namespaces the recompile wrote (about 0.1–0.2s with TypeScript 7's native `tsc`), on a thread of its own, holding the build only while it copies the output: neither the compile's hot reload nor the next compile waits for `tsc`, and its errors don't pause hot reload as compiler warnings do. The plugin logs them, and shows those of the namespaces a recompile checked on Vite's error overlay (not other namespaces' older ones, which it counts), which the next hot reload clears (the first build's are logged only: Vite reloads a page whose first hot update finds the overlay open). A namespace's errors stand until it's checked again or leaves the build. A watch never fails on them, whatever `:warnings`.

`:warnings {:ts-check :error}` (or `:warnings-as-errors true`) fails the build after reporting every error, for CI to keep new interop errors out. It also fails when the check can't run: no `tsc`, or a `tsc` that fails without diagnostics.

`:ts-check {:strict-null true}` checks for null too (TypeScript's `strictNullChecks`): a DOM result that may be `null` (`.querySelector`), or a `[or T nil]` tag's value, fails where it's used as a `T` without a check. A check narrows it, as in TypeScript: `if`, `when` and `when-let` of a local (their test, `cljs.core/truth_`, is a type guard: the local is of its types but `nil` and `false`, and in the other branch `nil` or `false`; a `loop` local's only leaves out `nil`), `nil?` and `some?`. `and` of a local narrows it in its other forms (`(and el (.-id el))`), and as an `if`'s or `when`'s test, its body: it tests the local itself rather than a temporary. `cljf.ext/!` asserts a value isn't nil, as TypeScript's `expr!` does: `($geom/pad (! (rect object)) 4)` is of the value's type without `null`, and throws when it's nil, unless asserts are elided (`:elide-asserts true`, where it's just the value; Clojure asserts in a `.cljc` file too). A lookup in a map that may be nil (`(:x m)`, `get`, destructuring) may be nil, as `first`, `nth` and `peek` of a collection that may be: a default (`(:x m 0)`, `:or`) or a check of the map narrows it. A default (`:or`, `(:x m 0)`) applies only to a missing key, so a `[? T]` key's value may still be nil, and an `[opt T]` key's is a T; `nil` is a tag's prop left out, as React takes it (its optional props and `:style` values take it; a function component's props are as it declares them, since React passes it the `nil`), and a `defonce`'s var isn't reported used before it's assigned. `{:strict-null #{app.core app.views}}` checks only those namespaces, so that a project can opt in one namespace at a time, and those matching its symbols with a `*`, which matches any characters, dots too (`app.*.views`), and those whose sources are in the directories its strings name (`"../lib/src"`, from the build's working directory); they're checked by a second `tsc` program, run alongside the first. A collection's protocol methods the compiler calls, which the types declare optional, and assignments to a property initially `nil` (`#js {:v nil}`) aren't reported.

`:ts-check {:tsconfig "tsconfig.ts-check.json"}` extends the check's tsconfig with a project's, for what the bundler and the pages provide that TypeScript can't see: `paths` of packages Vite aliases, and declarations of globals pages load with script tags in its `include` (its `files` are replaced by the checked modules):

```json
{
  "compilerOptions": { "paths": { "@acme/ui": ["../packages/ui/src/index.ts"] } },
  "include": ["src/globals.d.ts"]
}
```

```ts
// src/globals.d.ts
declare const Sentry: { captureException(e: unknown): void };
```

Its other compiler options apply too, except those the check sets (`strict`, `lib`, `checkJs`, the module options).

### JavaScript objects

Keywords, `get`, `get-in`, `contains?`, `find`, `select-keys` and map destructuring read the own properties of plain JavaScript objects (whose prototype is `Object.prototype` or `null`: `#js {}`, `JSON.parse`'s, object literals of JavaScript code, React's props), a keyword key as its namespace/name (`:x/y` as `"x/y"`), a string key as it is:

```clojure
(let [{:keys [user]} (js/JSON.parse s)]
  (get-in user [:address :city]))
```

Map destructuring's `:excess` of such an object is a new plain object of its other own properties, as JavaScript's object rest (`const {a, ...rest} = o`) is, or `nil` when there are none. A React component passes on the props it doesn't use:

```clojure
(defn Submit [{:keys [label busy?] :excess attrs}]
  #x [:button {:& attrs :type "submit" :disabled busy?} label])
```

Other objects (class instances) aren't read, nor inherited properties (`(:toString #js {})` is `nil`). Writes (`assoc`, `update`) and `keys`, `vals` and `seq` don't take JavaScript objects. ClojureScript reads none, see [Known gaps](#known-gaps).

### Classes

`cljf.ext/defclass` (like shadow-cljs' `shadow.cljs.modern/defclass`) defines a JavaScript class, for APIs constructing one with `new` or needing a subclass, e.g. a Cloudflare Durable Object:

```clojure
(ns my.room
  (:require ["cloudflare:workers" :refer [DurableObject]]))

(defclass Room
  (extends DurableObject)
  (constructor [this ctx env]
    (super ctx env)
    (set! (.-sessions this) #js []))
  Object
  (fetch [this request] ...))
```

`this` is bound once `(super ...)` has called the base class' constructor, which a constructor without a `(super ...)` call does first with its params. The methods and protocol implementations are `extend-type`'s.

`cljf.ext`'s macros (`defclass`, `defalias`, `defmap`, `extend-map`, `defunion`, `defunion-by`, `extend-union`, `!`) need no require, as `cljs.core`'s don't (except in the [self-hosted compiler](#self-hosted-repl), which doesn't have them): a namespace that refers, renames or defines a var of the name uses that instead. A `.cljc` file still requires `cljf.ext` (`[cljf.ext :refer [defalias]]`) for Clojure, which has no implicit macros. The jar exports a clj-kondo config that lints them, bare in `.cljs` files too (a `.cljc` file's `#?(:cljs ...)` branch still needs the require for clj-kondo, whose config can't tell its branches apart), which `clj-kondo --lint "$(clojure -Spath)" --dependencies --copy-configs --skip-lint` imports.

### JSX literals

`#x` (or `#jsx`, as in [squint](https://github.com/squint-cljs/squint#jsx)) is a React element: hiccup compiled to calls of the JSX runtime (`react/jsx-runtime`), with no hiccup interpreted at runtime:

```clojure
(ns my.app
  (:require ["react" :as react]))

(defn Counter [{:keys [label]}]
  (let [[n set-n!] (react/useState 0)]
    #x [:div.counter {:style {:fontSize 14}}
        [:button {:onClick #(set-n! inc)} label " " n]
        (when (pos? n)
          #x [:ul (for [i (range n)] #x [:li {:key i} i])])]))

(.render root #x [Counter {:label "Clicks"}])
```

```js
jsxs("div", {className: "counter", style: {fontSize: 14}, children: [jsxs("button", {onClick: ..., children: [label, " ", n]}), ...]})
```

- A props map literal is a JavaScript object built where the element is, its keys the JavaScript names as written, never renamed: `:className`, `:htmlFor`, `:onClick`, `:data-x`, `:aria-label`; a qualified keyword's is its namespace/name (`:ui/variant` as `"ui/variant"`). A `:style` map literal is a JavaScript object too, its keys the DOM's names (`:fontSize`, custom properties `:--gap`), as are those the branches of `if`, `when` and `cond` and the bodies of `do` and `let` evaluate to (`(when moving? {:visibility "hidden"})`), unless their keys are computed. Such a map's keyword literals are their names, its other values passed as they are: a value that evaluates to a keyword (`(if open? :block :none)`) is a keyword, which isn't CSS, so `name` it. A component gets the props under the names it was passed, the same keys its destructuring reads. Only the values are evaluated at runtime.
- `:className` (or `:class`, Preact's and Hono's name) takes a string, keyword or collection: a vector literal of strings is joined when compiling, other collections at runtime (nested ones too, `nil` and `false` left out), joined after the tag's classes. A DOM element's keyword values (`{:type :submit}`) are their names; a component gets keywords as they are (`[Button {:variant :primary}]`).
- Values the compiler can't see into are converted at runtime: `{:& props}` spreads `props` (a map converted once per map and cached, or a JavaScript object), with the map's other props overriding it, and a `:style` that isn't a map literal, or an `if`, `when`, `cond`, `do` or `let` of them, is converted the same way. A `#js` literal, or a value tagged `^js`, isn't converted.
- Children vectors are elements. Other forms are ClojureScript, whose elements need `#x` again, as in squint: `(for [i xs] #x [:li i])`. Strings, numbers, elements and JavaScript values are children as they are; other values are checked at runtime, sequences and vectors of elements (of `for`, `map`, `mapv`) becoming arrays. Hiccup vectors and maps reaching a child at runtime throw: the props are a map literal after the tag, or `{:& m}`.
- `:key` is the runtime's key argument, from the props or a map they spread (`{:& m}`), never a prop; a `nil` key is no key, as in Reagent. `[:<> ...]` is a fragment, `[:div#id.a.b]` sets `id` and `className`, `[Component {...}]` passes the props object to a component. It's a JavaScript object, which keywords, `get`, `get-in` and map destructuring read (see [JavaScript objects](#javascript-objects)), as does `.-`.
- A namespace whose source file has `#x` literals requires `cljf.jsx` implicitly, and the REPL requires it in the namespace of a form with `#x` literals (i.e. from an editor's unsaved buffer, or a namespace only defined at the REPL).
- The elements are the JSX runtime's of `:jsx-import-source`, as TypeScript's `jsxImportSource`: `<source>/jsx-runtime`, `react/jsx-runtime` by default. Preact (`"preact"`), Hono (`"hono/jsx"`, which `c.html` renders on the server) and other runtimes exporting `jsx`, `jsxs` and `Fragment` work the same way. A namespace's metadata overrides it, i.e. a server's pages in a build of a React app:

  ```clojure
  (ns ^{:jsx-import-source "hono/jsx"} my.server)
  ```

  Props are written with the runtime's names: React's `className` and `htmlFor` work in Preact and Hono too.
- Source maps point the elements, their props and children to their place in the literal.

### `^:export`

Exported vars are also installed as globals (`my.app.init`), for scripts calling into the build.

### Lazy loading

`cljf.esm.lazy` follows `shadow.lazy`'s API. `(lazy/loadable my.ns/var)` loads the namespace with a dynamic `import()`, and bundlers split it, with what only it requires, into a separate chunk. Lazily loaded namespaces are additional `:main` entries.

### Tests

`:test-runner {:ns my.test-runner :ns-regexp "-test$" :runner my.test/start}` generates namespace `my.test-runner`, requiring the test namespaces of the source directories matching `:ns-regexp`, and compiles it as a main namespace. It calls `(my.test/start run-tests)`, where `run-tests` runs the tests given a `cljs.test` env, and optionally a function of the `cljs.test` block (the seq of functions `cljs.test/run-block` runs) returning the block to run, i.e. with steps added. `watch` regenerates it as test namespaces are added and removed. Two runners come with the compiler:

- `cljf.esm.node-test/run`: runs the tests under Node.js; the process exits with 1 when any failed.
- `cljf.esm.karma/start`: reports to Karma, one result per test var. It yields the event loop between tests once a second, so that Karma doesn't drop the browser for missing its socket's ping while synchronous tests run. It doesn't yield inside a namespace with map fixtures, nor between namespaces, and a namespace with function fixtures runs its tests in one step, without yielding. Karma loads the bundle through the npm package's adapter (`clojurific/karma`), which imports the entry module named by Karma's `client.args`:

  ```js
  // karma.conf.js
  files: [require.resolve('clojurific/karma'),
          { pattern: 'build/ci-test/**/*', included: false }],
  client: { args: ['/base/build/ci-test/my.test-runner.js'] },
  ```

## Performance

### Runtime

ClojureScript's own [benchmarks](benchmark/cljs/benchmark_runner.cljs) (185 benchmarks of `cljs.core`'s collections, sequences, protocol dispatch, printing and the reader), compared with a shadow-cljs release build:

| | shadow-cljs 3.5.7 release (Closure advanced, ClojureScript 1.12.145) | Clojurific (`d9cf6345`) + Vite 8, pruned and minified |
|---|---|---|
| total time | 8.2s | 4.7s (−42%) |
| geometric mean of time ratios (the 99 benchmarks taking 10ms or more) | 1 | 0.64 |
| faster benchmarks | | 88 of those 99 |

Clojurific's build uses `:optimize-constants` and `:static-fns`, shadow-cljs's its release defaults (with `:static-fns`). Both ran under Node.js 26 on an Apple M1 Max, 7 runs each, interleaved; the times are each benchmark's median. The largest gains are in sequential destructuring (0.13), keyword lookups in hash maps (0.22–0.32), variadic `=` (0.32) and `last` of a vector (0.36). Sorting by keyword `compare` (1.16) and `reduce` over lazy sequences (up to 1.33) are slower, and `cljs.reader` is even (1.01).

On the Whimsical app's performance suite (rendering, layout, text editing, syntax highlighting and data validation of its boards and docs), the ES module build takes about 30% less time than its shadow-cljs build (Closure advanced): the geometric mean of the median time ratios is 0.70, down from 1.04 before the optimizations below. The two builds run interleaved on the same machine.

The main changes (see [`CHANGELOG.md`](CHANGELOG.md) for all of them):

- `let` and `do` in expression position are comma expressions with locals hoisted to the start of the function instead of IIFEs. The app's output had about 14,000 IIFEs (shadow-cljs's about 70), which caused most of the original gap and extra garbage collection.
- Call site dispatch: `get`, keyword invokes, `nth`, `seq` / `first` / `next`, `count`, `=`, `empty?`, `not-empty`, `vector?`, `map?` and map destructuring of a local call the protocol method at the call site when the value has it, instead of going through one megamorphic shared dispatcher. Anything else goes through the function as before.
- Array map lookups of a keyword first check the index the keyword was last found at, before scanning the keys (about 4%).
- `cljs.core` fast paths: keyword and string paths in `hash`, `=`, `str` and `compare`, a one-entry cache in multimethods, fixed arities of `merge` and `assoc`, and vector walks by index in `some`, `every?`, `get-in`, `last` and `second`.

Call site dispatch adds code: about 5% more minified and 3% more gzipped JavaScript on the Whimsical app.

### Build speed and bundle size

Measured on the 400K LOC Whimsical app (~3,100 namespaces) on an 18-core Apple Silicon laptop, fastest of three runs:

| | shadow-cljs release (Closure advanced) | Clojurific + Vite 8, `:optimize-constants` |
|---|---|---|
| production build | 62–64s | 11–12s (compile and bundle), 17s with empty per-user caches |
| dev server, cold start (no output directory) | | 7.3s |
| dev server, restart with nothing changed | | 2.6s |
| hot reload | | ~90ms per save |
| total JS, minified | 25.8 MB | 27.0 MB |
| total JS, gzip / brotli | 5.93 / 4.72 MB | 6.04 / 4.82 MB |
| initial page load, gzip / brotli | 4.17 / 3.32 MB | 4.55 / 3.65 MB |

The shadow-cljs build is of three-week-older code (2,693 vs 2,732 source files), so the comparison is approximate. The first build after a compiler or Clojure source change fills the per-user caches (see [Launcher](#launcher)) and is slower. On Linux CI (16 vCPUs) the app compiles in ~26s with empty caches and ~15s with the per-user cache restored.

Hello world: 177 KB / 35 KB gzipped (Closure advanced: 110 KB / 23 KB).

## Known gaps

- ES modules are strict mode and ClojureScript under Closure isn't: writes to frozen objects or deleting non-configurable properties throw instead of silently doing nothing, and `this` in a plain function call is `undefined`. `goog.getUid` (used by `hash` for JavaScript objects) gives frozen objects stable ids from a `WeakMap` rather than failing.
- REPL: npm modules can't be required at the REPL.
- FlowStorm: ClojureStorm instruments through its own build of the compiler, which doesn't have `cljf.esm`.
- `cljs.core` references `goog.math.Long` / `goog.math.Integer` for `integer?`, which keeps them in every bundle.
- Closure Library files run whole: `goog.i18n`'s locale data (i.e. from `goog.i18n.DateTimeFormat`) has every locale, which Closure's advanced compilation reduces to `goog.LOCALE`'s, about 340 KB of a bundle.
- Closure's `:modules` aren't supported; lazy loading uses `import()`.
- There's no classic compiler (`goog.provide` output, Closure's `:advanced` optimizations): `cljs.closure`, `cljs.build.api`, `cljs.compiler.api`, `cljs.main`, the classic REPLs (`cljs.repl/repl`, `cljs.repl.node`, `cljs.repl.browser`, `cljs.server.*`), `cljs.module-graph` and `cljs.loader` were removed, and so was self-hosted ClojureScript's `cljs.js`, which emits classic code (`:self-host`'s `cljf.selfhost` compiles in the page, see [Self-hosted REPL](#self-hosted-repl)). Tools calling them (figwheel, piggieback, `cljs.main` scripts) fail with a missing namespace; `cljs.repl` keeps its `doc`, `source`, `dir`, `apropos` and `find-doc` macros.
- Keywords, `get` and map destructuring read plain JavaScript objects ([JavaScript objects](#javascript-objects)): a library relying on `(:k js-obj)` being `nil`, as in ClojureScript, sees the property.

## Design

### Namespaces as modules

```js
import * as cljs$core from "../cljs/core.js";
import * as my$util from "./util.js";
var my$app$greet = (function my$app$greet(name){
return my$util.format(name);
});
export { my$app$greet as greet };
```

- A namespace's vars are module-local bindings (`my$app$greet`), and references to other namespaces' vars go through namespace imports (`my$util.format`). Bundlers resolve these statically, tree-shake unused vars and rename them.
- All of the emitter's naming goes through `munge`: a var of another namespace becomes `ns$alias.name`, a var of the namespace being compiled `ns$alias$name`. Namespaces only referenced by fully qualified names (macroexpansions) are imported at the end of the module (imports are hoisted).
- Imported bindings are read-only. `set!` of another namespace's var (e.g. by `binding` and `with-redefs`) calls a setter the owning module exports: `$set$name` for dynamic vars and `$$set` for any var.
- `def`s nested in functions are hoisted as `var` declarations.
- Multi-arity and variadic fns are `/*@__PURE__*/` annotated.
- `js/my.ns.foo` references to namespaces as JavaScript globals, and fields read from them (`(.. js/my -ns -foo)`), are rewritten to module references, and `(exists? my.ns/foo)` checks the binding. `(exists? react/useEffectEvent)` checks the property of the npm module's binding.
- `js/eval` is an indirect eval: a direct one defeats tree shaking and renaming of the whole module.

### Closure Library

`cljs.core` uses little of the Closure Library. `src/main/cljs/cljf/esm/goog*` are ES module versions of what it uses (`goog.typeOf`, `goog.object`, `goog.string`, `goog.math.Long`, ...) and of what ClojureScript code commonly uses (`goog.crypt`, `goog.crypt.base64`, `goog.crypt.Sha256`, `goog.async.nextTick`, `goog.events`, `goog.dom`, cljs-time's `goog.date`, cljs-http's `goog.net.XhrIo`, cljs-http's and reitit's `goog.Uri`, ...). A class's namespace (`goog.math.Long`, `goog.crypt.Sha256`) is its parent's shim's when the shim exports the class.

transit-js, which transit-cljs uses, has a shim too (`com/cognitect/transit-js.js`): its sources run against the `goog.math.Long` and `goog.object` shims, so the large integers it reads are `cljs.core`'s `goog.math.Long`.

`goog/date.js`, `goog/net.js`, `goog/Uri.js` and `com/cognitect/` are converted from the libraries' sources by `script/gen-goog-shims` (`script/gen_goog_shims/`), which reads them from the jars `deps.edn` resolves; run it after updating the Closure Library or transit-cljs. The other shims are hand written.

The shims have TypeScript declarations (`.d.ts`), which builds put next to them (unless `:esm-dts false`), so TypeScript importing them type checks its use (`parse(s).getPort()` is a `number | null`, `new XhrIo().send` takes a URL and an optional method, content and headers). `script/gen-goog-shims` writes the converted shims' from the sources' Closure JSDoc: Closure types become their TypeScript counterparts, `?T` `T | null`, a constructor a class and an `@enum` a namespace of constants and the union of their values; what the JSDoc leaves out (most of transit-js' parameters) or names from outside the shim is `any`. The other shims' declarations are hand written; `vite-plugin-cljs/test/goog-shim-types.test.js` checks that each declares the values its shim exports.

Other code using the Closure Library and other Closure style libraries gets the real thing: Closure Library files are wrapped as ES modules (`goog-lib/`) run by Closure Library's `base.js` with the debug loader disabled, and dependencies are imports. Members are resolved per reference: a shim is used if it exports the member, otherwise the Closure Library. Its direct `eval` calls (`goog.json.parse`, base.js' module loader) are made indirect, since a direct eval keeps minifiers from renaming the top level of the chunk it's in.

### Externs

Externs aren't needed: `:externs` and `:infer-externs` aren't used. The analyzer still reads the types of JavaScript's standard and browser APIs from Closure's default externs, e.g. that `isNaN` returns a boolean, so `(if (js/isNaN x) ...)` compiles to `if(isNaN(x))` rather than a `cljs.core.truth_` call. It reads them from `cljs/externs/default.edn` (see [Default externs](#default-externs)), the map `cljs.externs/externs-map` parses, without docs and source locations (`cljs.analyzer.api/resolve-extern`'s `:info` has no `:doc`, and `(doc js/isNaN)` prints no JSDoc text).

### Hot reloading

Modules accept their own updates (`import.meta.hot`). Importers keep the bindings of the module instance they imported. A reloaded instance updates the bindings of all previous ones through their `$$set`, so callers see new definitions, like reloading a namespace under goog. A reloaded instance first restores the previous instance's values, so `defonce` keeps its value. In pages the plugin sends the hot updates of compiled modules itself: Vite would give the importers of an updated module its timestamp too, and a module importing one of them later (i.e. a namespace gaining a require) would load a second instance of it. `^:dev/before-load` / `^:dev/after-load` fns run around updates. Changing `cljs.core` reloads the page.

The watcher recompiles changed namespaces, their dependents when a namespace's API (arities, macros) changed, and namespaces using changed macros. The Vite plugin hot updates the namespaces a compile wrote together, from its compiled event, rather than as Vite's file watcher reports them: an output file keeps its source's modification time, so the rewrite of a dependent whose source didn't change goes unnoticed by the watcher. The namespaces a compile wrote before failing, which its error event reports, are hot updated with the next compile that succeeds, like the output compiler warnings hold back.

### REPL internals

Under `:esm-repl` each module registers its namespace object, the setters of all its instances (hot reloads keep the earlier ones, see above) and the npm modules it imports with `globalThis.$CLJS_ESM`. The REPL compiles a form as the body of a function the runtime (`cljf.esm.repl-runtime`) calls with the namespaces it references: views reading the module's bindings, where assigning a var (`def`, `set!`, `binding`) calls the setters of all instances, or adds it to an overlay if the module doesn't define it. Closure Library shims are passed as modules. Forms carry an inline source map to the text they were read from. Releases aren't compiled with `:esm-repl`, since the REPL needs `eval`.

### Production bundles

Bundlers treat `Type.prototype.cljs$core$ISeq$_first$arity$1 = ...` as a side effect, which keeps every protocol implementation of a used type. The Vite plugin removes those of protocol methods never invoked in the bundle (and the code only they reference), across chunks. Chunks are parsed and summarized in worker threads, and removed statements are blanked, which keeps the bundler's source maps valid. oxc then minifies the chunks in parallel, renaming `cljs$...` properties with one mapping for the whole bundle (`mangleProps`). Source maps (`build.sourcemap`) are composed through these steps to the ClojureScript sources, which the compiler's maps embed (`sourcesContent`). On the Whimsical app bundling takes ~4.8s in all.

Minifying and composing the source maps run in worker threads. The statement summaries pruning needs come from a native summarizer when one is built for the platform (`script/build-native-prune`, Rust with oxc's parser, in `src/main/rust/prune`, needs cargo): it parses and summarizes the chunks in parallel without turning their ASTs into JavaScript objects. Without it (or with `CLJF_NATIVE_PRUNE=false`) the chunks are summarized in JavaScript, with the same result.

## Development

The npm package `clojurific` is `src/main/js`: the launcher (`src/main/js/cljf`), the Vite plugin (`src/main/js/vite-plugin-cljs`) and the Karma adapter (`src/main/js/karma-esm`). `script/package-npm` packs it with `no-clojurescript/`. Run from this repository, the launcher uses the fork's sources instead of the Clojars artifact. `create-clojurific` and its templates are in `src/main/js/create-clojurific`. [`AGENTS.md`](AGENTS.md) describes the rest of the layout and the test suites.

### Closure compiler

`deps.edn` has the fork's dependencies, which don't include the Closure Compiler (`com.google.javascript/closure-compiler`): the compiler doesn't use it. Only `script/gen-default-externs` does, with the `:closure` alias, which also adds the externs parser `cljs.externs` (`script/gen_default_externs/`).

### Resolver lock

The jars of the launcher's resolver (`clojurific.resolve`, run with tools.deps) are listed in `src/main/js/cljf/resolver.lock.json`. `script/lock-resolver` writes it from `src/main/js/cljf/resolver/deps.edn`; run it after changing that file.

### MCP tools

`src/main/js/cljf/mcp-tools.json` is the launcher's copy of the MCP server's tools (`cljf.esm.mcp/tools`), which `cljf mcp` lists before the dev server is up. `script/gen-mcp-tools` writes it; run it after changing the tools.

### Default externs

`script/gen-default-externs` regenerates `src/main/clojure/cljs/externs/default.edn`; run it after updating the Closure Compiler in the `:closure` alias. CI's `default-externs` suite (`.github/workflows/test.yaml`) fails when the file is out of date.

## Questions and feedback

Please point all of your questions and feedback to the [#clojurific](https://clojurians.slack.com/archives/C0C7W7LTA4D) Slack channel.

Bug reports and feature requests can be opened as issues in the [GitHub repo](https://github.com/WhimsicalCode/clojurific/issues).

## License

Clojurific is licensed under Eclipse Public License 1.0 (https://opensource.org/license/epl-1-0/), same as ClojureScript.

Copyright © Whimsical, Inc.

Copyright © Rich Hickey
