// :ts-check's types of cljs.core and its constants module (cljf.esm.ts-check),
// for ClojureScript values where they reach JavaScript: keywords, symbols and
// the persistent collections are classes TypeScript tells apart from strings,
// numbers and plain objects, so that passing one where a JavaScript API takes
// those fails. Functions whose results are JavaScript values are typed
// (str is a string). Everything else is any, as the rest of the check's
// ClojureScript values are.

// a function, called directly or by the compiler's arity methods
type Arities<R> = { [k: `cljs$core$IFn$_invoke$arity$${string}`]: (...args: any[]) => R };
export type CljsFn<R> = ((...args: any[]) => R) & Arities<R> & { [k: string]: any };
// a seq function, whose 1-arity (a transducer) is a function
type SeqFn = ((...args: any[]) => any) & Arities<Seq> & {
  cljs$core$IFn$_invoke$arity$1: (...args: any[]) => any;
  [k: string]: any;
};

// what the compiler sets and reads on ClojureScript values: protocol methods
// and masks, arity methods. Each class has its statics (EMPTY, fromArray, …),
// which an index signature of this one wouldn't give it.
declare class CljsValue {
  private __cljs: true;
  // its fields (state, key, meta, cnt, …), protocol methods and masks: any,
  // which doesn't make a value a string or an options object
  [k: string]: any;
  // collections and keywords called as functions
  call(...args: any[]): any;
  apply(...args: any[]): any;
  // JavaScript methods cljs.core defines on them
  toString(): string;
  equiv(other: any): boolean;
  indexOf(...args: any[]): number;
  lastIndexOf(...args: any[]): number;
}

// collections, which are ES6 iterables (Promise.all takes a vector)
declare class CljsColl extends CljsValue {
  [Symbol.iterator](): Iterator<any>;
}
// collections other than maps, which map types don't take (an untyped
// collection, a collection function's, may be a map)
declare class CljsNotMap extends CljsColl {
  __cljsNotMap: true;
}

// a keyword's type is its literal one, Keyword<"a"> of :a (as the compiler
// constructs it, new Keyword(ns, name, fqn, hash)), which type tags name with
// CljfKeyword<"a">: of a union of them, case (switching on fqn) checks the
// branches' keywords
export declare class Keyword<F extends string = string> extends CljsValue {
  constructor(ns: string | null, name: string, fqn: F, ...args: any[]);
  static [k: string]: any;
  ns: string | null;
  name: string;
  fqn: F;
  // (:k m), of a typed map its value's type (of this, so that a union of
  // keywords, whose signatures would differ in F, can be called)
  cljs$core$IFn$_invoke$arity$1<K, M>(this: K, m: M): LookupK<M, K>;
  cljs$core$IFn$_invoke$arity$2<K, M, D>(this: K, m: M, nf: D): LookupD<M, K, D>;
}
declare global {
  type CljfKeyword<F extends string> = Keyword<F>;
  type CljfUUID = UUID;
  // a tag's, whose keys are all of the map's: looking up another fails
  type CljfMap<T> = CljsMap<T> & { __cljsClosed?: true; __cljsTag?: true };
  // an open one's (& any), whose other keys may be looked up, typed any
  type CljfOpenMap<T> = CljsMap<T> & { __cljsTag?: true };
  // a [map K V] tag's: a map of keys K (not keywords' literal types: UUIDs,
  // numbers, strings) to values V, whose lookups are a V or nil and whose
  // assoc checks the value and keeps the type
  type CljfMapOf<K, V> = CljsMap<any> & { __cljsMapOf?: [K, V] };
  // the value at keyword key F (an fqn) of map M, as a lookup's: nil when M
  // may be nil or may leave F out (a body's inferred result,
  // cljs.analyzer/ts-body-tag)
  type CljfGet<M, F extends string> = Lookup<M, F>;
  // the value at another key of map or collection M (a [map K V]'s V)
  type CljfGetVal<M> = LookupOther<M, null>;
  // a [vector T], [seq T] or [set T] tag's: a collection of T. Any untyped
  // collection is one (its elements are any), a typed one of other
  // elements isn't
  type CljfColl<T> = CljsColl & Elems<T>;
  // a [tuple A B] tag's: a vector of A or B, whose literals (which keep their
  // elements' positions) are checked position by position; other vectors,
  // which don't, are checked as collections of either
  type CljfTuple<T extends any[]> = CljfColl<T[number]> & { __cljsTuple?: T };
  // a var defined as a set literal of keywords: a set of their types, which
  // a key fails only when it can't be any of (SetMember)
  type CljfSet<T> = LooseSet<T>;
  // a cljf.ext/defunion union of the keywords of interface I's properties, or
  // any keyword when the build loads no namespace extending it: its keywords
  // are in those it doesn't load
  type CljfUnion<I> = [keyof I] extends [never] ? Keyword<string> : I[keyof I];
  // a cljf.ext/defmap's extensions, the map types of interface I's
  // properties, all of them (unknown, which its base intersected with is,
  // for none)
  type CljfMerged<I> = [keyof I] extends [never] ? unknown : AllOfTypes<I[keyof I]>;
  // the type at key path P (fqns) of map type M (of each of a union's maps)
  type CljfAtPath<M, P extends string[]> = AtPath<M, P>;
  // a cljf.ext/defunion-by union: the map types of interface I, the
  // variants keyed by the fqn of their keyword at key path P, and fallback B
  // (never for none) of the keywords at P no variant has. Of keyword K, the
  // variants of K's keywords (B of a keyword none has, with it at P)
  type CljfByUnion<I, B, P extends string[], K = never> = IsAny<K> extends true ? CljfByUnion<I, B, P>
    : [K] extends [never] ? I[keyof I] | ([B] extends [never] ? never : Fallback<B, P, Exclude<AtPath<B, P>, KeywordOf<keyof I>>>)
    : K extends Keyword<infer F>
      ? (string extends F ? CljfByUnion<I, B, P>
        : F extends keyof I ? I[F]
        : [B] extends [never] ? never : B & Overlay<P, K>)
      : never;
}
// the intersection of union U's members
type AllOfTypes<U> = (U extends any ? (x: U) => void : never) extends (x: infer R) => void ? R : never;
// the type at key path P (fqns) of map type M, never where it has none
type AtPath<M, P extends string[]> = P extends [infer F extends string, ...infer R extends string[]]
  ? (M extends { __cljsMap?: infer T }
    ? (F extends keyof Exclude<T, undefined> ? AtPath<Exclude<Exclude<T, undefined>[F], undefined>, R> : never)
    : never)
  : M;
// an open map type with V at key path P, which a map type intersected with
// it has there (its own type's and V's)
type Overlay<P extends string[], V> = P extends [infer F extends string, ...infer R extends string[]]
  ? CljfOpenMap<{ [_ in F]: Overlay<R, V> }>
  : V;
type KeywordOf<F> = F extends string ? Keyword<F> : never;
// fallback B with keywords R at key path P, none when no keyword is left (an
// intersection with never at a map's optional key isn't never)
type Fallback<B, P extends string[], R> = [R] extends [never] ? never : B & Overlay<P, R>;
// a typed collection's elements, and the protocol methods returning one,
// which the compiler calls before cljs.core's function (first, nth, get)
interface Elems<T> {
  __cljsElems?: T;
  cljs$core$ISeq$_first$arity$1?(_: any): T;
  cljs$core$IIndexed$_nth$arity$2?(_: any, i: any): T;
  // a nil default (destructuring's) is null, which inference would widen to any
  cljs$core$IIndexed$_nth$arity$3?: { (_: any, i: any, nf: null): T; <D>(_: any, i: any, nf: D): T | D };
  cljs$core$ILookup$_lookup$arity$2?(_: any, k: any): T;
  cljs$core$ILookup$_lookup$arity$3?: { (_: any, k: any, nf: null): T; <D>(_: any, k: any, nf: D): T | D };
  cljs$core$IStack$_peek$arity$1?(_: any): T;
}
// the type of collection C's elements: a typed one's (a tag's, a vector
// literal's, a function's keeping them), any for others (the index signature).
// nil has none: a nilable collection's are its collection's (vec of nil is [])
type Elem<C> = C extends null | undefined ? never : C extends { __cljsElems?: infer T } ? T : any;
// an element of C taken out of it (first, nth, a vector's get): of nil, nil
type ElemOrNil<C> = Elem<C> | Extract<C, null | undefined>;
// the result of function F, any for a non-function (a keyword, a map)
type Ret<F> = F extends (...args: any[]) => infer R ? (unknown extends R ? any : R) : any;

// a ClojureScript map's type of its keywords' values, by their fqn: a map
// literal's, of its keyword keys ({:mode :dark} is CljsMap<{mode:
// Keyword<"dark">}>), or a ^[{...}] tag's (CljfMap). Looking up a key
// a tag's doesn't have fails (of a union of maps, of all of them tags'); a
// literal's has the keys of its value, which assoc (Assoc) and recur add
// to. Other maps (merge's, a function's, assoc's of an untyped map) are
// untyped, CljsMap<any>, which any map type takes: its members are optional.
export declare class CljsMap<T = any> extends CljsColl {
  // the values' types, which assigning a map to a map type compares
  __cljsMap?: T;
  // which other collections, of CljsNotMap, don't take
  __cljsNotMap?: undefined;
  // of this rather than T, so that a union of maps can be looked up in
  cljs$core$ILookup$_lookup$arity$2?<M, K>(this: M, _: any, k: K & CheckKey<M, K>): LookupK<M, K>;
  cljs$core$ILookup$_lookup$arity$3?<M, K, D>(this: M, _: any, k: K & CheckKey<M, K>, nf: D): LookupD<M, K, D>;
}
// the [key, value] types of a [map K V] tag's map, never for other maps
type MapOfKV<M> = M extends { __cljsMapOf?: infer P } ? (unknown extends P ? never : Exclude<P, undefined>) : never;
// the type of key F's value in M, any but in a typed map, nil in nil (a
// nilable map's lookup may be nil); an optional key left out is Missing, nil
// (not undefined), or nothing with a default
type Lookup<M, F extends string, Missing = null> = M extends null | undefined ? M
  : [MapOfKV<M>] extends [never] ? LookupTyped<M, F, Missing>
  : MapOfKV<M>[1] | Missing;
type LookupTyped<M, F extends string, Missing> = M extends CljsMap<infer T>
    ? (F extends keyof T ? ({} extends Pick<T, F> ? Exclude<T[F], undefined> | Missing : T[F]) : any)
    : any;
// of key K: a keyword's value in a typed map, else an element of a typed
// collection (a vector's index), else any
// (of a [map K V] tag's, its V or Missing for any key)
type LookupK<M, K, Missing = null> = K extends Keyword<infer F> ? Lookup<M, F, Missing> : LookupOther<M, Missing>;
type LookupOther<M, Missing> = M extends null | undefined ? M
  : [MapOfKV<M>] extends [never] ? ElemOrNil<M> : MapOfKV<M>[1] | Missing;
// with a default (:or), an optional key's value isn't undefined, nor a nil
// map's: a key a map doesn't have is the default ([? T]'s nil value isn't)
type LookupD<M, K, D> = Exclude<LookupK<NonNullable<M>, K, never>, undefined> | D;
// the keys a lookup in M may name: any but a tag's, those of its values' type
// (a type with __cljsClosed, which other values' index signatures make any)
type MapKeys<M> = M extends null | undefined ? never
  : M extends { __cljsClosed?: infer C; __cljsMap?: infer T }
  ? (unknown extends C ? string : keyof Exclude<T, undefined> & string)
  : string;
// a requirement a keyword key M doesn't have fails, naming its keys
type CheckKey<M, K> = [MapOfKV<M>] extends [never]
  ? (K extends Keyword<infer F>
    ? (string extends F ? unknown : F extends MapKeys<M> ? unknown : { "is a key of the map, whose keys are": MapKeys<M> })
    : unknown)
  // a [map K V] tag's: of its keys' type, of each of a union's
  : AllOf<M extends any
      ? ([MapOfKV<M>] extends [never] ? never
        : [K] extends [MapOfKV<M>[0]] ? never
        : { "is a key of the map, whose keys' type is": MapOfKV<M>[0] })
      : never>;
// a tag's map type (CljfMap or CljfOpenMap, which assoc checks values for
// and keeps), never for other maps (a literal's, whose keys assoc adds to)
type TagOf<M> = M extends { __cljsTag?: infer G; __cljsMap?: infer T }
  ? (unknown extends G ? never : Exclude<T, undefined>)
  : never;
// tagged map M's tag with values T, closed as M's is
type Retag<M, T> = M extends { __cljsClosed?: infer C }
  ? (unknown extends C ? CljfOpenMap<T> : CljfMap<T>)
  : CljfOpenMap<T>;
type IsAny<T> = 0 extends 1 & T ? true : false;
// whether a map's values' type is untyped: any, or unknown (inferred from
// an untyped collection, which isn't a map literal's object type)
type Untyped<T> = IsAny<T> extends true ? true : [Exclude<T, undefined>] extends [object] ? false : true;
// the value assoc may give key F of tagged map M (its key's type, but
// undefined: nil is null), unknown for other maps and keys
type AssocVal<M, F extends string> = [TagOf<M>] extends [never] ? unknown
  : F extends keyof TagOf<M> ? Exclude<TagOf<M>[F], undefined> : unknown;
// a requirement a value V for key K of a tagged map M isn't of its key's
// type fails, naming it: of a key of a union of keywords, what any of them
// fails
type CheckVal<M, K, V> = IsAny<M> extends true ? unknown
  // a [map K V] tag's: of its values' type, whatever the key
  : [MapOfKV<NonNullable<M>>] extends [never] ? CheckTypedVal<M, K, V>
  // of each map of a union, which the value may go in
  : AllOf<NonNullable<M> extends infer N ? (N extends any
      ? ([MapOfKV<N>] extends [never] ? Failing<CheckTypedVal<N, K, V>>
        : [V] extends [MapOfKV<N>[1]] ? never
        : { "is a value of the map, whose values' type is": MapOfKV<N>[1] })
      : never) : never>;
type CheckTypedVal<M, K, V> = AllOf<K extends Keyword<infer F>
    ? (string extends F ? never
      : [V] extends [AssocVal<NonNullable<M>, F>] ? never
      : { "is the value of a key whose type is": AssocVal<NonNullable<M>, F> })
    : never>;
// map M with key F's value V: a tagged map's type (of a key it may leave
// out, with that key now required; an open one's with a key it doesn't
// have, F of V's widened type, which another assoc of F may change), a
// literal's with F of type V, any other map untyped. A value that isn't of
// its key's type (an inner map assoc-in creates in nil) makes the key's
// type its own or the value's, which isn't the tag's, but keeps the tag's
// other keys checked
type Assoc1<M, F extends string, V> = M extends CljsMap<any> & { __cljsMap?: infer T }
  ? ([TagOf<M>] extends [never]
    ? (Untyped<T> extends true ? M : PersistentArrayMap<Flat<Omit<Exclude<T, undefined>, F> & { [P in F]: V }>>)
    : F extends keyof TagOf<M>
      ? ([V] extends [AssocVal<M, F>]
        ? ({} extends Pick<TagOf<M>, F>
          ? Retag<M, Flat<Omit<TagOf<M>, F> & { [P in F]-?: Exclude<TagOf<M>[F], undefined> }>>
          : M)
        : Retag<M, Flat<Omit<TagOf<M>, F> & { [P in F]: TagOf<M>[F] | V }>>)
      : Retag<M, Flat<TagOf<M> & { [P in F]: Widen<V> }>>)
  : Coll;
// a value's type without its literal: nil's any (first: without
// strictNullChecks, it's of any type), a keyword's any keyword, a string's,
// number's or boolean's theirs
type Widen<V> = IsAny<V> extends true ? any : V extends null | undefined ? any : V extends Keyword<any> ? Keyword<string>
  : V extends string ? string : V extends number ? number : V extends boolean ? boolean : V;
// a tagged map's type, any other map's untyped: of an assoc of keys
// that aren't keywords' literals (or more than :ts-check follows)
type Loosen<M> = M extends null | undefined ? CljsMap<any>
  : [MapOfKV<M>] extends [never] ? (M extends CljsMap<any> ? ([TagOf<M>] extends [never] ? CljsMap<any> : M) : Coll)
  : M;
// (assoc m k v): nil's a literal's of the key, a nilable map's the map's
// or that
type Assoc<M, K, V> = IsAny<M> extends true ? Coll
  : [M] extends [null | undefined] ? AssocTo<PersistentArrayMap<{}>, K, V>
  : AssocTo<NonNullable<M>, K, V> | (MayBeNil<M> extends true ? AssocTo<PersistentArrayMap<{}>, K, V> : never);
type AssocTo<M, K, V> = K extends Keyword<infer F> ? (string extends F ? Loosen<M> : Assoc1<M, F, V>) : Loosen<M>;
// map M without key F: of a tagged map's, F may be left out (as it may be
// assoc'ed again); a literal's without F; nil's nil
type Dissoc1<M, F extends string> = M extends null | undefined ? M
  : M extends CljsMap<any> & { __cljsMap?: infer T }
    ? ([TagOf<M>] extends [never]
      ? (Untyped<T> extends true ? M : PersistentArrayMap<Flat<Omit<Exclude<T, undefined>, F>>>)
      : F extends keyof TagOf<M>
        ? ({} extends Pick<TagOf<M>, F> ? M : Retag<M, Flat<Omit<TagOf<M>, F> & { [P in F]?: TagOf<M>[F] }>>)
        : M)
    : Coll;
type Dissoc<M, K> = IsAny<M> extends true ? Coll
  : K extends Keyword<infer F> ? (string extends F ? Loosen<M> : Dissoc1<M, F>)
  : Loosen<M>;
// a requirement a key K of map M, which may be nil (any key of nil), fails
// as CheckKey: of a union of keywords, when any of them does
type CheckMapKey<M, K> = [M] extends [null | undefined] ? unknown
  : AllOf<K extends any ? Failing<CheckKey<NonNullable<M>, K>> : never>;
// a variadic call's rest args (prim_seq of an array of them), which keep
// their types for assoc's and dissoc's rest keys and values
type RestArgs<A extends any[]> = IndexedSeq & { __cljsArgs?: A };
// rest keys and values kvs of an assoc to M: M with each of them
type AssocAll<M, A> = A extends [infer K, infer V, ...infer R] ? AssocAll<Assoc<M, K, V>, R> : M;
type DissocAll<M, A> = A extends [infer K, ...infer R] ? DissocAll<Dissoc<M, K>, R> : M;
type KeyName<K> = K extends Keyword<infer F> ? `:${F}` : "key";
// a requirement a rest key or value of an assoc to M fails as CheckMapKey
// or CheckVal, under its key's name
type CheckPairs<M, A> = A extends [infer K, infer V, ...infer R]
  ? ((CheckMapKey<M, K> & CheckVal<M, K, V>) extends infer E
    ? (unknown extends E ? CheckPairs<M, R> : { [P in KeyName<K>]: E })
    : never)
  : unknown;
type CheckKeys<M, A> = A extends [infer K, ...infer R]
  ? (CheckMapKey<M, K> extends infer E ? (unknown extends E ? CheckKeys<M, R> : { [P in KeyName<K>]: E }) : never)
  : unknown;
// path KS's keys: a vector literal's or [tuple ...] tag's, by position (of
// a union of them, each's), else none (any[]: a vector that isn't a literal,
// a seq, nil), which assoc-in and update-in don't check or type
type PathKeys<KS> = IsAny<KS> extends true ? any[]
  : KS extends { __cljsTuple?: infer P } ? (unknown extends P ? any[] : Exclude<P, undefined>) : any[];
// the map at key K of map M, where assoc-in and update-in go on: nil of nil
// and of a key a literal's map doesn't have (which they create a map for)
type Inner<M, K> = [M] extends [null | undefined] ? null
  // a [map K V] tag's value, whatever the key
  : [MapOfKV<NonNullable<M>>] extends [never] ? InnerTyped<M, K>
  : LookupK<NonNullable<M>, K>;
type InnerTyped<M, K> = K extends Keyword<infer F>
  ? (NonNullable<M> extends CljsMap<any> & { __cljsMap?: infer T }
    ? ([TagOf<NonNullable<M>>] extends [never]
      ? (Untyped<T> extends true ? any : F extends keyof Exclude<T, undefined> ? Exclude<T, undefined>[F] : null)
      : LookupK<NonNullable<M>, K>)
    : LookupK<NonNullable<M>, K>)
  : LookupK<NonNullable<M>, K>;
// map M with value V at path P (assoc-in): each map on the path assoc'ed
type AssocIn<M, P, V> = P extends [infer K] ? Assoc<M, K, V>
  : P extends [infer K, ...infer R] ? AssocInEach<M, K, R, V>
  : IsAny<M> extends true ? Coll : Loosen<M>;
// of each map of a union M (a cljf.ext/defunion-by's), with its own inner
// map's, rather than with any of theirs
type AssocInEach<M, K, R, V> = M extends any ? Assoc<M, K, AssocIn<Inner<M, K>, R, V>> : never;
// a requirement a key of path P of map M fails as CheckMapKey, under its
// key's name, as does a value on it that isn't a map's, which assoc-in
// can't go on in
type CheckPath<M, P> = P extends [infer K, ...infer R]
  ? (CheckMapKey<M, K> extends infer E
    ? (unknown extends E
      ? (R extends [] ? unknown
        : Scalar<Inner<M, K>> extends true ? { [Q in KeyName<K>]: { "is not a map, its type is": Inner<M, K> } }
        : CheckPath<Inner<M, K>, R>)
      : { [Q in KeyName<K>]: E })
    : never)
  : unknown;
// whether a value, nil aside, is a string, number, boolean or keyword
type Scalar<T> = IsAny<T> extends true ? false : [NonNullable<T>] extends [never] ? false
  : [NonNullable<T>] extends [string | number | boolean | bigint | symbol | Keyword<string>] ? true : false;
// a requirement value V at path P of map M fails as CheckVal of its last key
type CheckPathVal<M, P, V> = P extends [infer K] ? CheckVal<M, K, V>
  : P extends [infer K, ...infer R] ? CheckPathVal<Inner<M, K>, R, V>
  : unknown;
// assoc-in and update-in, whose paths' keys are checked and typed as
// assoc's are, key by key
// of a union of paths (KS of either of two literals), what any of them fails
type Failing<E> = unknown extends E ? never : E;
type AllOf<E> = [E] extends [never] ? unknown : E;
type CheckPaths<M, PU> = AllOf<PU extends any ? Failing<CheckPath<M, PU>> : never>;
type CheckPathVals<M, PU, V> = AllOf<PU extends any ? Failing<CheckPathVal<M, PU, V>> : never>;
type AssocInFn = (<M, KS, V>(m: M, ks: KS & CheckPaths<M, PathKeys<KS>>,
  v: V & CheckPathVals<M, PathKeys<KS>, V>) => AssocIn<M, PathKeys<KS>, V>) & Arities<Coll> & { [k: string]: any };
type UpdateInArity = <M, KS, G>(m: M, ks: KS & CheckPaths<M, PathKeys<KS>>,
  f: G & CheckPathVals<M, PathKeys<KS>, Ret<G>>, ...args: any[]) => AssocIn<M, PathKeys<KS>, Ret<G>>;
type UpdateInFn = ((...args: any[]) => Coll) & {
  cljs$core$IFn$_invoke$arity$3: UpdateInArity;
  cljs$core$IFn$_invoke$arity$4: UpdateInArity;
  cljs$core$IFn$_invoke$arity$5: UpdateInArity;
  cljs$core$IFn$_invoke$arity$6: UpdateInArity;
  cljs$core$IFn$_invoke$arity$variadic: UpdateInArity;
  [k: string]: any;
};
// assoc, dissoc and update, whose keys a tagged map must have (CheckMapKey)
// and values be of their keys' types (CheckVal, of update's function's
// result), and whose results are typed (Assoc, Dissoc); their calls of more
// keys than these arities take are of a tagged map's type, else untyped
type AssocFn = ((...args: any[]) => Coll) & {
  cljs$core$IFn$_invoke$arity$3<M, K, V>(m: M, k: K & CheckMapKey<M, K>, v: V & CheckVal<M, K, V>): Assoc<M, K, V>;
  cljs$core$IFn$_invoke$arity$5<M, K, V, K2, V2>(m: M, k: K & CheckMapKey<M, K>, v: V & CheckVal<M, K, V>,
    k2: K2 & CheckMapKey<M, K2>, v2: V2 & CheckVal<M, K2, V2>): Assoc<Assoc<M, K, V>, K2, V2>;
  cljs$core$IFn$_invoke$arity$variadic<M, K, V, K2, V2, A extends any[]>(m: M, k: K & CheckMapKey<M, K>, v: V & CheckVal<M, K, V>,
    k2: K2 & CheckMapKey<M, K2>, v2: V2 & CheckVal<M, K2, V2>, kvs: RestArgs<A> & CheckPairs<M, A>): AssocAll<M, [K, V, K2, V2, ...A]>;
  [k: string]: any;
};
type DissocFn = ((...args: any[]) => Coll) & {
  cljs$core$IFn$_invoke$arity$1<M>(m: M): M;
  cljs$core$IFn$_invoke$arity$2<M, K>(m: M, k: K & CheckMapKey<M, K>): Dissoc<M, K>;
  cljs$core$IFn$_invoke$arity$variadic<M, K, A extends any[]>(m: M, k: K & CheckMapKey<M, K>, ks: RestArgs<A> & CheckKeys<M, A>): DissocAll<M, [K, ...A]>;
  [k: string]: any;
};
type UpdateFn = ((...args: any[]) => Coll) & {
  cljs$core$IFn$_invoke$arity$3<M, K, G>(m: M, k: K & CheckMapKey<M, K>, f: G & CheckVal<M, K, Ret<G>>): Assoc<M, K, Ret<G>>;
  cljs$core$IFn$_invoke$arity$4<M, K, G>(m: M, k: K & CheckMapKey<M, K>, f: G & CheckVal<M, K, Ret<G>>, x: any): Assoc<M, K, Ret<G>>;
  cljs$core$IFn$_invoke$arity$5<M, K, G>(m: M, k: K & CheckMapKey<M, K>, f: G & CheckVal<M, K, Ret<G>>, x: any, y: any): Assoc<M, K, Ret<G>>;
  cljs$core$IFn$_invoke$arity$6<M, K, G>(m: M, k: K & CheckMapKey<M, K>, f: G & CheckVal<M, K, Ret<G>>, x: any, y: any, z: any): Assoc<M, K, Ret<G>>;
  cljs$core$IFn$_invoke$arity$variadic<M, K, G>(m: M, k: K & CheckMapKey<M, K>, f: G & CheckVal<M, K, Ret<G>>, ...more: any[]): Assoc<M, K, Ret<G>>;
  [k: string]: any;
};
// what a literal's values infer as, keeping literal types ("box", 1, true)
type Literal = string | number | boolean | bigint | symbol | null | undefined | object;
type Flat<T> = { [K in keyof T]: T[K] } & {};
// a literal's keys and values, [k1, v1, k2, v2, ...] or [k1, k2, ...] and
// [v1, v2, ...], as a map type, any when a key isn't a keyword's literal
type FromPairs<A extends any[], R = {}> =
  A extends [] ? Flat<R> :
  A extends [infer K, infer V, ...infer Rest] ?
    (K extends Keyword<infer F> ? (string extends F ? any : FromPairs<Rest, R & { [P in F]: V }>) : any) :
  any;
// the keywords of a map type's keys, as a set literal's of constants is
type KeywordsOf<M> = 0 extends 1 & M ? any : { [F in keyof M]: Keyword<F & string> }[keyof M];
type FromArrays<K extends any[], V extends any[], R = {}> =
  K extends [] ? Flat<R> :
  K extends [infer K1, ...infer KR] ?
    (V extends [infer V1, ...infer VR] ?
      (K1 extends Keyword<infer F> ? (string extends F ? any : FromArrays<KR, VR, R & { [P in F]: V1 }>) : any) :
    any) :
  any;
export declare class CljsSymbol extends CljsValue {
  constructor(...args: any[]);
  static [k: string]: any;
  ns: string | null;
  name: string;
  str: string;
}
export declare class UUID extends CljsValue {
  constructor(...args: any[]);
  static [k: string]: any;
  uuid: string;
}
export declare class PersistentArrayMap<T = any> extends CljsMap<T> {
  constructor(...args: any[]);
  // {}
  static EMPTY: PersistentArrayMap<{}>;
  static [k: string]: any;
}
export declare class PersistentHashMap<T = any> extends CljsMap<T> {
  constructor(...args: any[]);
  static EMPTY: PersistentHashMap<{}>;
  // a literal of more than 8 entries
  static fromArrays<K extends any[], V extends Literal[]>(ks: [...K], vs: [...V]): PersistentHashMap<FromArrays<K, V>>;
  static [k: string]: any;
}
export declare class PersistentTreeMap extends CljsColl {
  constructor(...args: any[]);
  static EMPTY: PersistentTreeMap;
  static [k: string]: any;
}
export interface PersistentVector<T = any> extends Elems<T> {}
export declare class PersistentVector<T = any> extends CljsNotMap {
  constructor(...args: any[]);
  // [], a literal of no elements
  static EMPTY: PersistentVector & { __cljsTuple?: [] };
  // a literal of more than 32 elements
  static fromArray<T>(a: T[], ...args: any[]): PersistentVector<T>;
  static [k: string]: any;
}
export interface PersistentHashSet<T = any> extends Elems<T> {}
export declare class PersistentHashSet<T = any> extends CljsNotMap {
  constructor(...args: any[]);
  // a set's elements, which contains? and calling it check keys against
  __cljsSet?: T;
  // (of this, a var's set too)
  cljs$core$IFn$_invoke$arity$1<S, K>(this: S, k: K & SetMember<S, K>): any;
  cljs$core$IFn$_invoke$arity$2<S, K>(this: S, k: K & SetMember<S, K>, nf: any): any;
  static EMPTY: PersistentHashSet;
  // a literal of runtime values (#{a b}), of its elements: loose unless
  // each is one keyword
  static createWithCheck<A extends any[]>(a: [...A]): RuntimeSet<A>;
  static createAsIfByAssoc<A extends any[]>(a: [...A]): RuntimeSet<A>;
  static [k: string]: any;
}
export declare class PersistentTreeSet extends CljsNotMap {
  constructor(...args: any[]);
  static EMPTY: PersistentTreeSet;
  static [k: string]: any;
}
export declare class PersistentQueue extends CljsNotMap {
  constructor(...args: any[]);
  static EMPTY: PersistentQueue;
  static [k: string]: any;
}
export declare class List extends CljsNotMap {
  constructor(...args: any[]);
  static EMPTY: List;
  static [k: string]: any;
}
export declare class EmptyList extends CljsNotMap {
  constructor(...args: any[]);
  static EMPTY: EmptyList;
  static [k: string]: any;
}
export declare class Cons extends CljsNotMap {
  constructor(...args: any[]);
  static EMPTY: Cons;
  static [k: string]: any;
}
export declare class LazySeq extends CljsNotMap {
  constructor(...args: any[]);
  static EMPTY: LazySeq;
  static [k: string]: any;
}
export declare class IndexedSeq extends CljsNotMap {
  constructor(...args: any[]);
  static EMPTY: IndexedSeq;
  static [k: string]: any;
}
export declare class MapEntry extends CljsNotMap {
  constructor(...args: any[]);
  static EMPTY: MapEntry;
  static [k: string]: any;
}
// ex-info's, an Error
export declare class ExceptionInfo extends Error {
  constructor(...args: any[]);
  data: any;
  cause: any;
  [k: `cljs$${string}`]: any;
}
export declare class Atom extends CljsValue {
  constructor(...args: any[]);
  static EMPTY: Atom;
  static [k: string]: any;
}
export declare class Volatile extends CljsValue {
  constructor(...args: any[]);
  static EMPTY: Volatile;
  static [k: string]: any;
}
export declare class Delay extends CljsValue {
  constructor(...args: any[]);
  static EMPTY: Delay;
  static [k: string]: any;
}
export declare class Var extends CljsValue {
  constructor(...args: any[]);
  static EMPTY: Var;
  static [k: string]: any;
}
export declare class MultiFn extends CljsValue {
  constructor(...args: any[]);
  static EMPTY: MultiFn;
  static [k: string]: any;
}

type IsAny<T> = 0 extends (1 & T) ? true : false;
type IsUnion<T, U = T> = T extends any ? ([U] extends [T] ? false : true) : never;
// a set whose elements' type may name keywords it doesn't hold (a var's,
// which other code may share, or one of a value of a union of keywords),
// which a key fails only when it can't be any of (SetMember)
type LooseSet<T> = PersistentHashSet<T> & { readonly __cljsLooseSet: true };
// whether each of a set literal's elements' types is one keyword's, so that
// the set holds each of them
type AllOneKeyword<A extends any[]> =
  A extends [infer H, ...infer R] ?
    (IsAny<H> extends true ? false : [H] extends [Keyword<infer F>] ?
      (string extends F ? false : IsUnion<F> extends true ? false : AllOneKeyword<R>) : false) :
  true;
type RuntimeSet<A extends any[]> = AllOneKeyword<A> extends true ? PersistentHashSet<A[number]> : LooseSet<A[number]>;
type KwFqn<T> = T extends Keyword<infer F> ? F : never;
// whether T may be nil: without strictNullChecks ([null] extends [true]),
// which drops null from unions, that's unknown, taken as not
type MayBeNil<T> = [null] extends [true] ? false : [Extract<T, null | undefined>] extends [never] ? false : true;
// of = of A and B: unknown, unless they're both keyword types of literal fqns
// (unions of them, nil aside) none of which they have in common, which are
// never equal, but when both may be nil
type CljfEq<A, B> =
  IsAny<A> extends true ? unknown : IsAny<B> extends true ? unknown :
  [MayBeNil<A>, MayBeNil<B>] extends [true, true] ? unknown :
  [NonNullable<A>] extends [never] ? unknown : [NonNullable<B>] extends [never] ? unknown :
  [NonNullable<A>] extends [Keyword<any>] ? [NonNullable<B>] extends [Keyword<any>] ?
    (string extends KwFqn<NonNullable<A>> ? unknown : string extends KwFqn<NonNullable<B>> ? unknown :
     [Extract<KwFqn<NonNullable<A>>, KwFqn<NonNullable<B>>>] extends [never] ? { __cljfNeverEqual: [A, B] } : unknown)
  : unknown : unknown;
// of looking up a key of type K in a set of T: unknown, unless K is a keyword
// type of literal fqns (nil aside) that some of T's keywords of literal fqns
// never are, or of a loose set's (Loose, see LooseSet), all of them
type CljfMember<T, K, Loose = false> =
  IsAny<T> extends true ? unknown : IsAny<K> extends true ? unknown :
  [NonNullable<K>] extends [never] ? unknown :
  [NonNullable<K>] extends [Keyword<any>] ?
    (string extends KwFqn<NonNullable<K>> ? unknown : string extends KwFqn<Extract<T, Keyword<any>>> ? unknown :
     [Loose] extends [true] ?
       ([Extract<KwFqn<Extract<T, Keyword<any>>>, KwFqn<NonNullable<K>>>] extends [never] ?
          { __cljfNeverMember: KwFqn<Extract<T, Keyword<any>>> } : unknown) :
     [Exclude<KwFqn<Extract<T, Keyword<any>>>, KwFqn<NonNullable<K>>>] extends [never] ? unknown :
     { __cljfNeverMember: Exclude<KwFqn<Extract<T, Keyword<any>>>, KwFqn<NonNullable<K>>> })
  : unknown;
// of looking up a key of type K in S: CljfMember of a set, unknown otherwise
// (of a set that may be nil too; of one of several sets, as of their
// elements, loosely)
type SetMember<S, K> =
  IsAny<S> extends true ? unknown :
  [NonNullable<S>] extends [never] ? unknown :
  [NonNullable<S>] extends [{ __cljsSet?: infer T }] ?
    CljfMember<T, K, IsUnion<NonNullable<S>> extends false ? IsLoose<NonNullable<S>> : true> :
  unknown;
type IsLoose<S> = S extends { __cljsLooseSet: true } ? true : false;
// of predicate F over collection C's elements: when F is a set (a literal or
// a var defined as one), SetMember of them
type SetPred<F, C> = SetMember<F, Elem<C>>;
// some, every?, … (called directly), of a set predicate checked as SetPred
// (without CljsFn's call signature, which would take the call instead)
type PredFn<R> = (<F, C>(f: F, c: C & SetPred<F, C>) => R) & Arities<R> & { [k: string]: any };
// = and not=, whose 2-arity fails for keywords that are never equal
type EqFn = ((...args: any[]) => boolean) & {
  cljs$core$IFn$_invoke$arity$2<A, B>(a: A, b: B & CljfEq<A, B>): boolean;
  [k: string]: any;
};

// what seq functions return (nil for an empty one, which TypeScript doesn't
// check here) and what collection functions return given a collection
type Seq = CljsColl;
type Coll = CljsColl;
// a seq function whose 2-arity keeps its collection's elements (filter, take)
type KeepingFn = SeqFn & { cljs$core$IFn$_invoke$arity$2<X, C>(x: X, c: C & SetPred<X, C>): CljfColl<Elem<C>> };

export type Core = {
  Keyword: typeof Keyword;
  Symbol: typeof CljsSymbol;
  UUID: typeof UUID;
  // a literal of up to 8 entries: new PersistentArrayMap(null, n, [k1, v1, ...], null)
  PersistentArrayMap: { new <A extends Literal[]>(meta: any, cnt: number, arr: [...A], hash: any): PersistentArrayMap<FromPairs<A>> } &
    typeof PersistentArrayMap;
  PersistentHashMap: typeof PersistentHashMap;
  PersistentTreeMap: typeof PersistentTreeMap;
  // a literal: new PersistentVector(null, n, 5, EMPTY_NODE, [x1, ...], null)
  // (its elements' positions too, which a [tuple ...] tag compares)
  PersistentVector: { new <T extends any[]>(meta: any, cnt: number, shift: number, root: any, tail: [...T], hash: any): PersistentVector<T[number]> & { __cljsTuple?: T } } &
    typeof PersistentVector;
  // a literal of constants: new PersistentHashSet(null, new PersistentArrayMap(null, n, [k1, null, ...], null), null),
  // of its keywords (any when one isn't a keyword's literal)
  PersistentHashSet: { new <M>(meta: any, m: CljsMap<M>, hash: any): PersistentHashSet<KeywordsOf<M>> } &
    typeof PersistentHashSet;
  PersistentTreeSet: typeof PersistentTreeSet;
  PersistentQueue: typeof PersistentQueue;
  List: typeof List;
  EmptyList: typeof EmptyList;
  Cons: typeof Cons;
  LazySeq: typeof LazySeq;
  IndexedSeq: typeof IndexedSeq;
  MapEntry: typeof MapEntry;
  Atom: typeof Atom;
  Volatile: typeof Volatile;
  Delay: typeof Delay;
  Var: typeof Var;
  MultiFn: typeof MultiFn;
  ExceptionInfo: typeof ExceptionInfo;

  name: CljsFn<string>;
  namespace: CljsFn<string>;
  str: CljsFn<string>;
  subs: CljsFn<string>;
  pr_str: CljsFn<string>;
  prn_str: CljsFn<string>;
  print_str: CljsFn<string>;
  count: CljsFn<number>;
  bounded_count: CljsFn<number>;
  inc: CljsFn<number>;
  dec: CljsFn<number>;
  compare: CljsFn<number>;
  hash: CljsFn<number>;
  max: CljsFn<number>;
  min: CljsFn<number>;
  abs: CljsFn<number>;
  _PLUS_: CljsFn<number>;
  _: CljsFn<number>;
  _STAR_: CljsFn<number>;
  _SLASH_: CljsFn<number>;
  quot: CljsFn<number>;
  rem: CljsFn<number>;
  mod: CljsFn<number>;
  rand: CljsFn<number>;
  rand_int: CljsFn<number>;
  // the test of if, when and when-let; of a local's, cast to CljfTruthy
  truth_: CljsFn<boolean> & CljfTruthy & CljfTruthyLoop;
  not: CljsFn<boolean>;
  _EQ_: EqFn;
  not_EQ_: EqFn;
  identical_QMARK_: CljsFn<boolean>;
  boolean: CljsFn<boolean>;
  // of a set, fails as SetMember (without
  // CljsFn's call signature, which would take the call instead)
  contains_QMARK_: (<C, K>(coll: C, k: K & SetMember<C, K>) => boolean) &
    Arities<boolean> & { [k: string]: any };
  // of a typed map its value's type (not checking the key, which the
  // -lookup the compiler tries first does)
  get: {
    cljs$core$IFn$_invoke$arity$2<M, K>(m: M, k: K): LookupK<M, K>;
    cljs$core$IFn$_invoke$arity$3<M, K, D>(m: M, k: K, nf: D): LookupD<M, K, D>;
  } & CljsFn<any>;
  // an element of a typed collection (a vector destructured calls nth)
  first: (<C>(c: C) => ElemOrNil<C>) & CljsFn<any>;
  second: (<C>(c: C) => ElemOrNil<C>) & CljsFn<any>;
  last: (<C>(c: C) => ElemOrNil<C>) & CljsFn<any>;
  peek: (<C>(c: C) => ElemOrNil<C>) & CljsFn<any>;
  nth: {
    cljs$core$IFn$_invoke$arity$2<C>(c: C, i: any): ElemOrNil<C>;
    cljs$core$IFn$_invoke$arity$3<C>(c: C, i: any, nf: null): ElemOrNil<C>;
    cljs$core$IFn$_invoke$arity$3<C, D>(c: C, i: any, nf: D): Elem<C> | D;
  } & CljsFn<any>;
  // a map destructured, which a seq of keys and values (& {:keys [...]}) becomes
  __destructure_map<M>(m: M): M;
  empty_QMARK_: CljsFn<boolean>;
  every_QMARK_: PredFn<boolean>;
  not_any_QMARK_: PredFn<boolean>;
  not_every_QMARK_: PredFn<boolean>;
  some: PredFn<any>;
  nil_QMARK_: CljsFn<boolean>;
  some_QMARK_: CljsFn<boolean>;
  true_QMARK_: CljsFn<boolean>;
  false_QMARK_: CljsFn<boolean>;
  string_QMARK_: CljsFn<boolean>;
  number_QMARK_: CljsFn<boolean>;
  integer_QMARK_: CljsFn<boolean>;
  boolean_QMARK_: CljsFn<boolean>;
  keyword_QMARK_: CljsFn<boolean>;
  symbol_QMARK_: CljsFn<boolean>;
  uuid_QMARK_: CljsFn<boolean>;
  fn_QMARK_: CljsFn<boolean>;
  ifn_QMARK_: CljsFn<boolean>;
  coll_QMARK_: CljsFn<boolean>;
  map_QMARK_: CljsFn<boolean>;
  vector_QMARK_: CljsFn<boolean>;
  set_QMARK_: CljsFn<boolean>;
  seq_QMARK_: CljsFn<boolean>;
  sequential_QMARK_: CljsFn<boolean>;
  chunked_seq_QMARK_: CljsFn<boolean>;
  zero_QMARK_: CljsFn<boolean>;
  pos_QMARK_: CljsFn<boolean>;
  neg_QMARK_: CljsFn<boolean>;
  even_QMARK_: CljsFn<boolean>;
  odd_QMARK_: CljsFn<boolean>;
  distinct_QMARK_: CljsFn<boolean>;
  keyword: CljsFn<Keyword>;
  symbol: CljsFn<CljsSymbol>;
  gensym: CljsFn<CljsSymbol>;
  uuid: CljsFn<UUID>;
  random_uuid: CljsFn<UUID>;
  vector: CljsFn<PersistentVector>;
  vec: (<C>(c: C) => PersistentVector<Elem<C>>) & CljsFn<PersistentVector>;
  // of a function of the elements, its result (inferred for a generic
  // function), else Ret's
  mapv: {
    cljs$core$IFn$_invoke$arity$2<C, R>(f: (x: Elem<C>) => R, c: C): PersistentVector<R>;
    cljs$core$IFn$_invoke$arity$2<F, C>(f: F, c: C): PersistentVector<Ret<F>>;
  } & CljsFn<PersistentVector>;
  filterv: (<F, C>(f: F, c: C & SetPred<F, C>) => PersistentVector<Elem<C>>) & Arities<PersistentVector> & { [k: string]: any };
  subvec: CljsFn<PersistentVector>;
  hash_map: CljsFn<PersistentHashMap>;
  array_map: CljsFn<PersistentArrayMap>;
  hash_set: CljsFn<PersistentHashSet>;
  set: CljsFn<PersistentHashSet>;
  list: CljsFn<List>;
  atom: CljsFn<Atom>;
  volatile_BANG_: CljsFn<Volatile>;
  seq: (<C>(c: C) => CljfColl<Elem<C>>) & CljsFn<Seq>;
  rest: (<C>(c: C) => CljfColl<Elem<C>>) & CljsFn<Seq>;
  next: (<C>(c: C) => CljfColl<Elem<C>>) & CljsFn<Seq>;
  cons: CljsFn<Seq>;
  keys: CljsFn<Seq>;
  vals: CljsFn<Seq>;
  map: SeqFn & {
    cljs$core$IFn$_invoke$arity$2<C, R>(f: (x: Elem<C>) => R, c: C): CljfColl<R>;
    cljs$core$IFn$_invoke$arity$2<F, C>(f: F, c: C): CljfColl<Ret<F>>;
  };
  filter: KeepingFn;
  remove: KeepingFn;
  keep: SeqFn;
  mapcat: SeqFn;
  concat: CljsFn<Seq>;
  map_indexed: SeqFn;
  range: CljsFn<Seq>;
  take: KeepingFn;
  drop: KeepingFn;
  take_while: KeepingFn;
  drop_while: KeepingFn;
  sort: { cljs$core$IFn$_invoke$arity$1<C>(c: C): CljfColl<Elem<C>>; cljs$core$IFn$_invoke$arity$2<F, C>(f: F, c: C): CljfColl<Elem<C>> } & CljsFn<Seq>;
  sort_by: { cljs$core$IFn$_invoke$arity$2<F, C>(f: F, c: C): CljfColl<Elem<C>> } & CljsFn<Seq>;
  distinct: SeqFn & { cljs$core$IFn$_invoke$arity$1<C>(c: C): CljfColl<Elem<C>> };
  reverse: (<C>(c: C) => CljfColl<Elem<C>>) & CljsFn<Seq>;
  partition: CljsFn<Seq>;
  partition_all: SeqFn;
  interleave: CljsFn<Seq>;
  interpose: SeqFn;
  into: CljsFn<Coll>;
  conj: CljsFn<Coll>;
  // a variadic call's rest args
  prim_seq: { cljs$core$IFn$_invoke$arity$2<A extends Literal[]>(a: [...A], i: any): RestArgs<A> } & CljsFn<Seq>;
  assoc: AssocFn;
  dissoc: DissocFn;
  merge: CljsFn<Coll>;
  merge_with: CljsFn<Coll>;
  update: UpdateFn;
  assoc_in: AssocInFn;
  update_in: UpdateInFn;
  select_keys: CljsFn<Coll>;
  zipmap: CljsFn<Coll>;
  group_by: CljsFn<Coll>;
  frequencies: CljsFn<Coll>;
  ex_info: CljsFn<ExceptionInfo>;
  [k: string]: any;
};

// #x literals' props, as TypeScript checks JSX's. Hyphenated attributes
// (data-*, aria-*, hx-*) the element doesn't declare go anywhere, as in JSX;
// unknown keeps a declared one's type.
type HyphenatedAttributes = { [k: `${string}-${string}`]: unknown };
// a tag T's of the runtime's JSX.IntrinsicElements I: never for a tag it
// doesn't have (a misspelled one), any for a custom element (hyphenated)
type JsxTagProps<I, T> =
  T extends keyof I ? Nilable<I[T]> & HyphenatedAttributes :
  string extends T ? any :
  T extends `${string}-${string}` ? any :
  never;
// a tag's props where ClojureScript's nil (null) may stand for a prop or a
// style value left out (undefined), as React takes it
type Nilable<P> = {
  [K in keyof P]: undefined extends P[K]
    ? (K extends "style" ? { [S in keyof Exclude<P[K], undefined>]: Exclude<P[K], undefined>[S] | null } : P[K]) | null | undefined
    : P[K];
};
// a ClojureScript component's props, of its props param's map tag M: the
// JavaScript object #x passes it, of the tag's keys (its keywords' fqns, as
// #x names props) and their values' types, which #x passes as they are; any
// other key too of an open map's (& any); any of an untyped param
type JsxMapProps<M> = IsAny<M> extends true ? any
  : M extends { __cljsMap?: infer T; __cljsClosed?: infer C }
    ? (unknown extends C ? Exclude<T, undefined> & { [k: string]: any } : Exclude<T, undefined>)
    : any;
// the attributes a ClojureScript component's closed props take besides its
// tag's: data-* and aria-*, not every hyphenated key, as its props are
// kebab-case, whose misspellings would go anywhere
type JsxCljsAttributes = { [k: `data-${string}`]: unknown; [k: `aria-${string}`]: unknown };
// whether function type T has more than one call signature: matched
// against two, a single one's are the same
type Overloaded<T> =
  T extends { (...args: infer A): any; (...args: infer B): any }
    ? ([A] extends [B] ? ([B] extends [A] ? false : true) : true)
    : false;

declare global {
  // cljs.core/truth_ testing a local: checked for null (strictNullChecks,
  // where null isn't a {}), a type guard narrowing it as ClojureScript tests
  // it, to its types but nil and false, and to nil or false; else not
  // narrowing it, since what's false has no type left
  type CljfTruthy = null extends {}
    ? (x: any) => boolean
    : <T>(x: T) => x is Exclude<T, null | undefined | false>;
  // of a loop local, not generic: inferring the type of one recur sets from a
  // value computed from it would be circular, which TypeScript resolves
  // typing it its init's (nil). Object narrows any to any, and leaves out
  // false of its else branch's types
  type CljfTruthyLoop = null extends {} ? (x: any) => boolean : (x: any) => x is Object;
  // the hot reload code a watch's output has (:esm-hmr), which Vite provides
  interface ImportMeta { hot?: any }
  // a #x literal's call of its JSX runtime's jsx or jsxs (cljf.jsx/x casts
  // it): CljfJsxTag of a tag's, I the runtime's JSX.IntrinsicElements
  // (CljfJsxRuntimes, which cljf.esm.ts-check declares), CljfJsxComponent
  // of a component's. CljfJsxElements is the runtime's JSX.Element, the
  // type of a function returning one (cljs.analyzer/ts-body-tag)
  interface CljfJsxRuntimes {}
  interface CljfJsxElements {}
  type CljfJsxTag<I> = <const T extends string>(type: T, props: JsxTagProps<I, T>, key?: any) => any;
  interface CljfJsxComponent {
    // a ClojureScript value (any), a class component (its props aren't
    // checked: JSX's are its defaultProps' and ref's too), an overloaded
    // function (polymorphic components: inference takes the last signature,
    // where JSX tries each) or another non-function's: any
    <T extends object | string>(type: T, props: T extends (...args: any[]) => any ? (Overloaded<T> extends true ? any : never) : any, key?: any): any;
    // a function component's of its first parameter, inferred from the props
    // too, for a generic component's
    <P extends object>(type: (props: P, ...rest: any[]) => any, props: P & HyphenatedAttributes, key?: any): any;
  }
  // a #x literal's call with a ClojureScript component of a function type
  // (cljs.compiler casts its var and the call): CljfJsxComponent's, and last,
  // whose error TypeScript reports, one whose props param has a map tag
  interface CljfJsxCljsComponent {
    <T extends object | string>(type: T, props: T extends (...args: any[]) => any ? (Overloaded<T> extends true ? any : never) : any, key?: any): any;
    <P extends object>(type: (props: P, ...rest: any[]) => any, props: P & HyphenatedAttributes, key?: any): any;
    // (or nil: of a ^[? {...}] tag's)
    <M extends CljsMap<any> | null | undefined>(type: (props: M, ...rest: any[]) => any, props: JsxMapProps<NonNullable<M>> & JsxCljsAttributes, key?: any): any;
  }
  // a #x literal's call with a ClojureScript component without params, which
  // takes no props, as TSX's: data-* and aria-* only. Its own type, not an
  // overload of CljfJsxCljsComponent's, whose function of a param a function
  // of none is too. Any type: the compiler tells the component takes no
  // props, which a var marked :cljf.jsx/params [] of a value of a function
  // of props (React's memo of one) can't be cast to
  type CljfJsxCljsNoProps = (type: any, props: JsxCljsAttributes, key?: any) => any;
}
