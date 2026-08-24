/*
 * backend/clojure-compat/src/main/kotlin/metabase/compat/ClojureRuntime.kt
 *
 * The one Clojure-interop primitive of the `:clojure-compat` module.
 *
 * WHAT THIS FILE IS
 * -------------------------------------------------------------------------------------
 * Every call the compat module makes into the retained Clojure application goes through
 * this object: it resolves a Var, invokes a function or reads a dynamic binding, and it
 * does nothing else. It holds no Metabase knowledge -- no var names, no namespace names,
 * no permission or identity logic -- because that knowledge belongs to the call sites,
 * which is where the AAP documents it per operation.
 *
 * That single-chokepoint arrangement is what makes AAP 0.5.2's allow-lists auditable:
 * because every interop call funnels through `fn`, `deref` and `require` here, the whole
 * sanctioned Clojure surface can be checked by reading this object's call sites. The
 * PRODUCTION list is exhaustive and short, and shipped code may reach nothing else. It is
 * written below as namespace, then var, then operation -- rather than in Clojure's usual
 * qualified form -- because an earmuffed var name written directly after the qualifying
 * slash would open a nested block comment and Kotlin's block comments nest:
 *
 *   metabase.api.common                        *current-user-id*         deref
 *   metabase.models.interface                  can-read?                invoke
 *   metabase.models.interface                  can-write?               invoke
 *   toucan2.core                               select-one               invoke
 *   metabase.events.core                       publish-event!           invoke, on deny
 *   metabase.app-db.connection                 *application-db*         deref, per use
 *   toucan2.connection                         *current-connectable*    deref, per use
 *   metabase.util.json                         encode                   invoke, per body
 *   metabase.api.open-api                      handler-with-open-api-spec  invoke, once
 *   metabase.api.macros.scope                  ensure-scopes-checked    invoke, per op
 *   metabase.collections.models.collection     check-allowed-content    invoke
 *   clojure.core                               require                  invoke, here
 *
 * Three of those entries are additions this checkpoint made to AAP 0.5.2's original list,
 * and each exists because the seam could not be closed without it. `publish-event!`
 * reproduces the audit side effect `read-check` performs on the deny path
 * (`src/metabase/api/common.clj:337-346`), which the facade had been dropping.
 * `*current-connectable*` is read on every connection acquisition so the module joins the
 * host's ambient transaction when one is bound, exactly as the retained module's own SQL
 * does -- see `AppDbDataSource`. `encode` re-encodes a request body the host's JSON
 * middleware has already decoded (`src/metabase/server/middleware/json.clj:93-103`), using
 * the host's own encoder so the bytes the module parses are the bytes the host would have
 * produced. All three are compat-INTERNAL: none widens the module-facing SPI, which stays
 * the eight allow-listed types the bytecode gate enforces.
 *
 * A separate TEST-ONLY list (`do-with-current-user` in `metabase.request.session`, the
 * `test_bridge.clj` wrappers, the `metabase.test-runner` fixtures) is reached only from
 * `src/test` and `:module-verification`, never from shipped code.
 *
 * WHERE THIS SITS RELATIVE TO THE SEAM (AAP 0.2.4, 0.4.1)
 * -------------------------------------------------------------------------------------
 * `ClojureRuntime.kt` is one of exactly five sources in this module permitted to NAME a
 * Clojure type -- with `RingTypes.kt`, `BoundaryFacadeImpl.kt`, `RingEntryPoint.kt` and
 * `ScopeGuard.kt`. It is INSIDE the seam, so it may hold Clojure values; the rule it must
 * still honour is that it does not force one on a caller that is forbidden to name one.
 * Hence the return types below: `deref` gives back `Any?` and `keyword` gives back `Any`,
 * never `Var`, `IDeref` or `Keyword`. That is not a style preference. `AppDbDataSource.kt`
 * is NOT one of the five, yet it must read `*application-db*` on every connection
 * acquisition; returning a Clojure type from `deref` would push a seam violation into a
 * file forbidden to commit one. `fn` is the one exception, and a deliberate one: `IFn` is
 * the invocation handle itself, and only the five may call it.
 *
 * This object is deliberately NOT `internal`. Internal visibility would be the tighter
 * choice if compat's own five sources were the only consumers, but `:module-verification`
 * takes `testImplementation(project(":clojure-compat"))` -- an ordinary, non-friend
 * project dependency -- and its tests have to drive retained Clojure (the `test_bridge`
 * callbacks, the `metabase.test-runner` fixtures, `bookmarks-for-user` for the
 * golden-dataset comparison). `internal` would be invisible there and would mangle these
 * function names in the bytecode besides. Nothing is lost by being public: what stops the
 * ported `:bookmarks` module from touching this type is not Kotlin visibility but the
 * root build's bytecode reference check, which fails on ANY `metabase.compat.*` reference
 * outside the eight SPI types -- and `ClojureRuntime` is not one of them.
 *
 * COMPILE-ONLY CLOJURE
 * -------------------------------------------------------------------------------------
 * `backend/clojure-compat/build.gradle.kts` declares `org.clojure:clojure` `compileOnly`,
 * so this file compiles against Clojure but never publishes it: at runtime the one and
 * only Clojure instance is the host's own, pinned at 1.12.3 by `deps.edn`. Two
 * consequences. Only the STABLE interop surface may be used -- `clojure.java.api.Clojure`
 * plus `clojure.lang.IFn`, `Var`, `Keyword` and `Symbol` -- because everything else in
 * `clojure.lang` is documented as implementation detail and could move under the host
 * without warning; in particular `clojure.lang.RT` is not used here even though
 * `Clojure.var` delegates to it. And nothing may assume a Clojure version newer than the
 * host's, since the compile-time jar is not the one that will be loaded.
 *
 * INVOCATION ARITY, for the call sites
 * -------------------------------------------------------------------------------------
 * `IFn` publishes fixed arities from `invoke()` to `invoke(...)` with twenty arguments,
 * plus a variadic overload and `applyTo(ISeq)`. Pick the fixed arity that matches the
 * Clojure form and nothing else:
 *
 *   (require 'metabase.api.common)          -> 1-arg invoke, handled inside this file
 *   (can-read? instance)                    -> 1-arg invoke   [models/interface.clj:620]
 *   (can-read? model id)                    -> 2-arg invoke   (both arities exist)
 *   (t2/select-one model :id id)            -> 3-arg invoke
 *   (check-allowed-content content-type id) -> 2-arg invoke
 *
 * `applyTo` with a Clojure sequence is for a genuinely variadic form, of which the
 * production allow-list contains none. No argument marshalling lives here beyond what
 * these generic helpers need: a call site that has to build a Clojure collection does so
 * itself, in one of the five files permitted to name the type.
 */
package metabase.compat

import clojure.java.api.Clojure
import clojure.lang.IFn
import clojure.lang.Keyword
import clojure.lang.Symbol
import clojure.lang.Var
import java.util.concurrent.ConcurrentHashMap

/**
 * Lazy, memoized access to the retained Clojure runtime: `require` a namespace, resolve a
 * Var to an [IFn], or read a Var's current value.
 *
 * ### Nothing happens when this class is initialized
 *
 * Loading this class must not load a Clojure namespace, must not resolve a Var and must
 * not throw. Every eagerly-initialized member below therefore holds a plain string, an
 * empty collection or a bare monitor, and every Clojure name is confined to a function
 * body or to [RequireFnHolder]. Merely *referencing* [clojure.java.api.Clojure]
 * initializes Clojure's runtime and loads `clojure.core`, which is why even that reference
 * is kept out of eagerly-initialized state -- and why the one unavoidable reference lives
 * in a nested holder the JVM initializes only on first access, for the reason recorded
 * there. The guarantee is strong enough to be testable: this class initializes cleanly on
 * a classpath with no Clojure on it at all.
 *
 * The reason is concrete rather than stylistic. `src/metabase/api_routes/routes.clj:172`
 * is an unconditional top-level `(def ^:private route-map ...)` whose `"/bookmark"` entry
 * at `:182` names `RingEntryPoint`, so this package is touched every time that namespace
 * loads -- during the release AOT sweep, `clojure -M:run`, `bun run generate-openapi`,
 * `bin/test-agent`, `./bin/mage` and every test JVM. And
 * `src/metabase/app_db/connection.clj:91-94` constructs `*application-db*` with
 * `:create-pool? true`, so loading THAT namespace opens a c3p0 connection pool. Requiring
 * a Metabase namespace from a static initializer here would therefore open a database
 * connection pool during a build step that has no database.
 *
 * The same line of the route map explains why initialization must not throw either: the
 * class is named on both arms of the `-Dmb.bookmarks.impl=clojure` rollback switch, so a
 * failing static initializer would break the very path that exists to recover from a
 * failure of this port.
 *
 * ### Handles are cached, values never are
 *
 * A Var handle is stable for the life of the process, so [fn] and [deref] memoize the Var
 * they resolve. A Var's *value* is not stable and is never cached: reading
 * `*current-user-id*` yields whatever is bound on the calling thread for the current
 * request, and caching one such read would freeze one request's principal into a
 * process-wide constant -- an authorization bug wearing a performance optimization.
 *
 * ### Thread safety
 *
 * Requests run concurrently, so both caches are safe for concurrent use and first-time
 * namespace loading is serialized by one monitor. Clojure's own `require` is already
 * thread-safe in 1.12; the monitor here protects *this* object's invariant (a namespace is
 * published as loaded only after its load has actually completed), not Clojure.
 *
 * ### Thread context classloader
 *
 * `RingEntryPoint` installs the module's child-first classloader as the thread context
 * classloader around `init` and around every dispatch, and the facade's Clojure calls
 * happen during dispatch -- so a first-time [require] can run while the context loader is
 * the child. That is safe because Clojure resolves namespace resources through
 * `RT.baseLoader()`, which consults the context loader, and the child-first loader
 * delegates `clojure.**` and every unknown package -- `.clj` resource lookups included --
 * to its parent. The belt-and-braces measure belongs to `RingEntryPoint` rather than here:
 * it can warm the facade's namespaces during its own lazy initialization, BEFORE installing
 * the module loader, so that no Metabase namespace is ever first loaded under a
 * non-default context loader.
 */
public object ClojureRuntime {

    /** Clojure's own core namespace, from which `require` itself is resolved. */
    private const val CLOJURE_CORE: String = "clojure.core"

    /** Name of the `clojure.core/require` var. */
    private const val REQUIRE_VAR: String = "require"

    /**
     * Separator between namespace and name, both in Clojure's own `ns/name` rendering and
     * in this object's cache keys. It is also rejected *inside* either argument, which
     * catches the classic mistake of passing a whole qualified name as one string.
     */
    private const val QUALIFIER: Char = '/'

    /**
     * Namespaces already loaded in this process.
     *
     * Seeded with `clojure.core`, which needs no `require`: Clojure's runtime loads it
     * during its own initialization, and no [IFn] could be obtained before it had. Seeding
     * is a plain string insertion -- it touches no Clojure class -- and it keeps [require]
     * from depending on the subtlety that `(require 'clojure.core)` happens to be a no-op
     * only because the shipped `clojure.core__init` class is already initialized.
     */
    private val loadedNamespaces: MutableSet<String> =
        ConcurrentHashMap.newKeySet<String>().apply { add(CLOJURE_CORE) }

    /** Serializes first-time namespace loading. See the class-level thread-safety note. */
    private val namespaceLoadMonitor: Any = Any()

    /** Resolved Var handles, keyed `namespace/name`. Handles only -- never values. */
    private val varHandles: ConcurrentHashMap<String, Var> = ConcurrentHashMap()

    /**
     * Initialization-on-demand holder for `clojure.core/require`.
     *
     * A nested object rather than a `by lazy` property on [ClojureRuntime], and the
     * difference is observable rather than stylistic. A `private val requireFn: IFn by
     * lazy { ... }` puts an `invokedynamic` in [ClojureRuntime]'s own static initializer,
     * and bootstrapping that call site resolves the lambda's return type -- so
     * `clojure.lang.IFn` has to be loadable before this class can initialize, even though
     * the lambda body never runs. Measured, not assumed: with that shape, initializing this
     * class on a classpath without Clojure failed with
     * `NoClassDefFoundError: clojure/lang/IFn` from `<clinit>`.
     *
     * The JVM initializes a nested class only on first access to it, so hoisting the
     * reference here leaves [ClojureRuntime]'s `<clinit>` free of every Clojure name and
     * moves the first Clojure contact into the function body that needs it. Two things this
     * buys, both of which the class-level note explains why we want: the static initializer
     * cannot fail, which matters because `route-map` names this package on both arms of the
     * `-Dmb.bookmarks.impl=clojure` rollback switch; and the guarantee is *testable* --
     * loading this class with Clojure absent entirely now succeeds, which is the sharpest
     * available proof that nothing is resolved at class-initialization time.
     *
     * Thread safety is the JVM's class-initialization lock, which is exactly the
     * once-and-only-once guarantee wanted here and costs nothing after the first read.
     *
     * The backticks around `var` are required, not decorative: `var` is a Kotlin keyword,
     * so the Java method of that name can only be called as an escaped identifier.
     * Resolution goes through `Clojure.var` directly rather than through [fn], which keeps
     * resolving `require` itself independent of the cache that [require] maintains.
     */
    private object RequireFnHolder {
        val handle: IFn = Clojure.`var`(CLOJURE_CORE, REQUIRE_VAR)
    }

    /**
     * Loads a Clojure namespace, once per process.
     *
     * Equivalent to `(require 'namespace)`. Idempotent, memoized and safe to call from
     * several threads: the second and later calls for the same namespace return without
     * touching Clojure. Every namespace must be required before any Var in it is
     * resolved, which [fn] and [deref] do on the caller's behalf -- so calling this
     * directly is only needed to warm a namespace ahead of time, as `RingEntryPoint` does
     * before installing the module classloader as the thread context loader.
     *
     * @param namespace fully-qualified namespace name, for example `metabase.api.common`.
     * @throws IllegalArgumentException if [namespace] is blank or contains `/`.
     * @throws IllegalStateException if the namespace cannot be loaded, with the underlying
     *   Clojure failure as the cause.
     */
    public fun require(namespace: String) {
        ensureLoaded(checkedSegment(namespace, "namespace"))
    }

    /**
     * Resolves `namespace/name` to its invocation handle, loading the namespace first.
     *
     * The returned [IFn] is memoized, so repeated calls are a map lookup. Invoke it with
     * the fixed arity matching the Clojure form -- see the arity notes in this file's
     * header.
     *
     * @param namespace fully-qualified namespace name, for example `toucan2.core`.
     * @param name the var's name as it appears in Clojure, for example `select-one`.
     * @return the resolved var, as the [IFn] the call site invokes.
     * @throws IllegalArgumentException if either argument is blank or contains `/`.
     * @throws IllegalStateException if the namespace cannot be loaded, or if it defines no
     *   var by that name.
     */
    public fun fn(namespace: String, name: String): IFn = resolveVar(namespace, name)

    /**
     * Reads the current value of `namespace/name`, loading the namespace first.
     *
     * The value returned is the one visible **on the calling thread**: [Var.deref] reads a
     * thread-local binding when one is in effect and the root value otherwise. That is the
     * whole point of this function rather than an implementation detail of it. The var
     * `*current-user-id*` in `metabase.api.common` is `^:dynamic` with a root value of `nil`
     * (`src/metabase/api/common.clj:104-106`) and is bound per request, on the request
     * thread, by `wrap-current-user-info` and `bind-current-user`
     * (`src/metabase/server/middleware/session.clj:366-400`). Reading the root instead of
     * the thread binding would return `nil` for every authenticated caller -- a fault that
     * presents as "the facade thinks everyone is unauthenticated" rather than as a bug
     * here, which is why the binding-aware read is stated as a contract.
     *
     * The result is deliberately typed [Any] rather than a Clojure type, so that a caller
     * outside the five files permitted to name `clojure.lang` -- `AppDbDataSource`, which
     * reads `*application-db*` on every connection acquisition -- can cast it to the JDK
     * type it wants without naming a Clojure one. The value itself is never cached.
     *
     * @param namespace fully-qualified namespace name, for example `metabase.api.common`.
     * @param name the var's name as it appears in Clojure, for example `*current-user-id*`.
     * @return the var's current value, which may legitimately be `null`.
     * @throws IllegalArgumentException if either argument is blank or contains `/`.
     * @throws IllegalStateException if the namespace cannot be loaded, or if it defines no
     *   var by that name.
     */
    public fun deref(namespace: String, name: String): Any? = resolveVar(namespace, name).deref()

    /**
     * Interns a Clojure keyword, for example `:model/Card`, `:id` or `:user_id`.
     *
     * Interning is used in preference to reading `":model/Card"` through Clojure's reader:
     * the reader is unnecessary work and an avoidable parsing risk for a value the caller
     * already knows. Keywords are interned and cheap, and no keyword cache is kept here.
     *
     * Returned as [Any] for the same seam reason as [deref] -- a caller permitted to name
     * `clojure.lang.Keyword` may cast, and a caller that is not may pass the value
     * straight back into [fn] as an argument.
     *
     * @param namespace the keyword's namespace, or `null` for an unqualified keyword such
     *   as `:id`. Must not be blank or contain `/` when supplied.
     * @param name the keyword's name, for example `Card`.
     * @return the interned keyword.
     * @throws IllegalArgumentException if [name] is blank or contains `/`, or if a
     *   supplied [namespace] does.
     */
    public fun keyword(namespace: String?, name: String): Any =
        Keyword.intern(optionalSegment(namespace), checkedSegment(name, "name"))

    /**
     * Interns a Clojure symbol, for example `metabase.api.common` or `select-one`.
     *
     * Present because [require] needs one internally and a call site occasionally needs to
     * pass a symbol as an argument. Returned as [Any] for the same reason as [keyword].
     *
     * @param namespace the symbol's namespace, or `null` for a simple symbol -- which is
     *   what a namespace name such as `metabase.api.common` is.
     * @param name the symbol's name.
     * @return the interned symbol.
     * @throws IllegalArgumentException if [name] is blank or contains `/`, or if a
     *   supplied [namespace] does.
     */
    public fun symbol(namespace: String?, name: String): Any =
        Symbol.intern(optionalSegment(namespace), checkedSegment(name, "name"))

    /**
     * Fast path over [loadNamespace]: an already-loaded namespace costs one set lookup and
     * never enters the monitor. Callers pass an already-validated namespace name.
     */
    private fun ensureLoaded(namespace: String) {
        if (namespace in loadedNamespaces) {
            return
        }
        loadNamespace(namespace)
    }

    /**
     * Invokes `(require 'namespace)` under the load monitor and publishes the result.
     *
     * Three properties of this shape are deliberate.
     *
     * The membership check is repeated inside the monitor, so two threads racing on the
     * same namespace load it once.
     *
     * The namespace is added to [loadedNamespaces] only AFTER `require` returns. Publishing
     * it first, or on the way in, would let a second thread proceed against a namespace
     * whose load had failed or was still in progress -- and the resulting
     * `Unbound`-var failure would surface far from its cause.
     *
     * A single explicit monitor is used rather than
     * [ConcurrentHashMap.computeIfAbsent]. `require` runs arbitrary Clojure, which may
     * transitively require further namespaces and so re-enter this object on the same
     * thread; a recursive update inside `computeIfAbsent` on the same map risks a deadlock
     * or an `IllegalStateException`, whereas `synchronized` is reentrant on the owning
     * thread and simply proceeds. The cost is that concurrent first-time loads of
     * *different* namespaces serialize, which is irrelevant: the production allow-list
     * holds eight namespaces and each is loaded once per process.
     *
     * There is no cross-thread deadlock either. This monitor is only ever acquired before
     * Clojure's own load lock, never after, because retained Clojure code has no path back
     * into this object -- compat calls Clojure, not the reverse.
     */
    private fun loadNamespace(namespace: String) {
        synchronized(namespaceLoadMonitor) {
            if (namespace in loadedNamespaces) {
                return
            }
            try {
                RequireFnHolder.handle.invoke(Symbol.intern(null, namespace))
            } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
                // Deliberately broad: Clojure's load path throws a mix of unchecked
                // compiler exceptions and sneaky-thrown checked ones -- a namespace that is
                // not on the classpath arrives as a bare java.io.FileNotFoundException,
                // which says nothing about what was being loaded or why. Wrapping restores
                // that context and keeps the cause attached. `Error` is deliberately NOT
                // caught: a LinkageError or an out-of-memory condition is not a
                // namespace-resolution problem and must propagate untouched.
                throw IllegalStateException(
                    "Could not load the Clojure namespace \"$namespace\". Either it is absent from the " +
                        "host classpath -- this module is loaded into the retained Metabase JVM and does not " +
                        "supply Clojure code of its own -- or loading it threw. Only namespaces on the " +
                        "sanctioned interop surface documented in this file may be required.",
                    failure,
                )
            }
            loadedNamespaces.add(namespace)
        }
    }

    /**
     * Resolves and memoizes the Var behind `namespace/name`, loading the namespace first.
     *
     * The existence check is not defensive decoration. `Clojure.var` delegates to an
     * interning lookup, so a misspelled namespace or var name yields a freshly interned,
     * *unbound* Var instead of an error -- verified against Clojure 1.12.3, where both a
     * never-defined name and a wholly absent namespace intern silently. Left unchecked,
     * the mistake would surface later as an obscure failure to invoke `Unbound`, at a call
     * site that looks correct. [Var.isBound] is the right test and does not over-reject: a
     * dynamic var whose root value is `nil` -- exactly the shape of `*current-user-id*` in
     * `metabase.api.common` -- still reports bound, because it has a root.
     *
     * Publishing with [ConcurrentHashMap.putIfAbsent] after resolving outside the map keeps
     * the loading step out of a map-mutating callback, for the reason [loadNamespace]
     * records. A race here is harmless: Var interning is idempotent, so both threads
     * resolve the identical instance and the loser's `putIfAbsent` is a no-op.
     */
    private fun resolveVar(namespace: String, name: String): Var {
        val checkedNamespace = checkedSegment(namespace, "namespace")
        val checkedName = checkedSegment(name, "var name")
        val cacheKey = checkedNamespace + QUALIFIER + checkedName
        varHandles[cacheKey]?.let { return it }

        ensureLoaded(checkedNamespace)
        // `var` is escaped because it is a Kotlin keyword; see the note on [RequireFnHolder].
        val resolved = Clojure.`var`(checkedNamespace, checkedName) as? Var
            ?: error(
                "Resolving \"$cacheKey\" produced something other than a clojure.lang.Var. The host's " +
                    "Clojure runtime does not match the stable interop surface this module compiles against.",
            )
        check(resolved.isBound()) {
            "The Clojure namespace \"$checkedNamespace\" loaded but defines no var named \"$checkedName\" " +
                "(resolving it interned an unbound var). Check the spelling against the sanctioned interop " +
                "surface documented in this file."
        }
        varHandles.putIfAbsent(cacheKey, resolved)
        return resolved
    }

    /**
     * Validates one namespace or name segment and returns it unchanged.
     *
     * Rejecting [QUALIFIER] inside a segment turns the most likely caller mistake -- passing
     * a whole qualified name such as `toucan2.core/select-one` as a single argument -- into
     * an immediate, self-explaining failure instead of a silently interned unbound var.
     *
     * `kotlin.require` is qualified explicitly because this object declares its own
     * [require], and an unqualified call would read ambiguously to a human even though the
     * compiler resolves it by signature.
     */
    private fun checkedSegment(value: String, role: String): String {
        kotlin.require(value.isNotBlank()) { "A Clojure $role must not be blank." }
        kotlin.require(!value.contains(QUALIFIER)) {
            "A Clojure $role must not contain '$QUALIFIER', but was \"$value\". Pass the namespace and the " +
                "name as separate arguments."
        }
        return value
    }

    /** [checkedSegment] for an optional segment: `null` passes through, blank does not. */
    private fun optionalSegment(value: String?): String? =
        value?.let { checkedSegment(it, "namespace") }
}

