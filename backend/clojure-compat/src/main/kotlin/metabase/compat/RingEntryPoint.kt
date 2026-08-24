/*
 * backend/clojure-compat/src/main/kotlin/metabase/compat/RingEntryPoint.kt
 *
 * The one value the retained Clojure application holds, and the composer of everything else
 * in `metabase.compat`.
 *
 * WHY THIS FILE EXISTS
 * -------------------------------------------------------------------------------------
 * AAP 0.9.1.3 lists nine disposal steps for this pilot and calls two of them load-bearing:
 * the route and the classpath. This file is the endpoint of both -- the value
 * `src/metabase/api_routes/routes.clj:182` holds, and the class the
 * `metabase.backend/clojure-compat` coordinate in `deps.edn` has to make resolvable. The
 * route map's `"/bookmark"` entry becomes, per AAP 0.5.2:
 *
 *   "/bookmark"  (+auth (if (= "clojure" (System/getProperty "mb.bookmarks.impl"))
 *                         'metabase.bookmarks.api
 *                         (metabase.compat.RingEntryPoint/ringHandler "/bookmark")))
 *
 * Nothing else in the retained tree changes, and nothing else in `backend/` is named from
 * Clojure. Everything the port does at runtime is reached through the single static method
 * below.
 *
 * THE CONSTRAINT THAT DECIDES THE FILE: IT IS EVALUATED AT BUILD TIME
 * -------------------------------------------------------------------------------------
 * `route-map` is an unconditional top-level `(def ^:private route-map ...)`
 * (`src/metabase/api_routes/routes.clj:172`), so [RingEntryPoint.ringHandler] is evaluated
 * every time that namespace loads. That includes the release AOT sweep --
 * `bin/build/src/build/uberjar.clj:116-127` runs `b/compile-clj` with `:ns-compile` over
 * every namespace in the basis, and unlike that file's own EE/dev handlers (guarded with
 * `(not *compile-files*)` at `:271`/`:275`) the route map is NOT guarded -- as well as
 * `clojure -M:run`, `bun run generate-openapi`, `bin/test-agent`, `./bin/mage` and every
 * test JVM. At AOT time there is no application database, and the uberjar-embedded module
 * jar does not exist yet: `bin/build.sh` inserts it only after `uberjar` completes
 * (AAP 0.6.3).
 *
 * So `ringHandler` is cheap and total. It creates three objects and returns. It performs no
 * `ServiceLoader` discovery, creates no classloader, reads no manifest, opens no connection,
 * touches no file, and does NOT throw when the module jar is absent. Everything expensive
 * happens on first use, behind the two-stage lazy mount below. The rollback arm makes the
 * same point from the other direction: the class is named in the `if` expression whichever
 * arm is taken, so with `-Dmb.bookmarks.impl=clojure` this class must load, contribute
 * nothing and cost nothing -- which is also why nothing here can fail during class
 * initialization. A throwing `<clinit>` would break the very path that exists to recover
 * from a failure of this port.
 *
 * THE ONE CLOJURE CALL `ringHandler` CANNOT DEFER, AND WHY IT IS STILL TOTAL
 * -------------------------------------------------------------------------------------
 * It resolves and invokes `metabase.api.open-api/handler-with-open-api-spec`
 * (`src/metabase/api/open_api.clj:317-324`). That is unavoidable rather than convenient:
 * the value returned MUST satisfy the `OpenAPISpec` protocol (see the next section), the
 * protocol's interface is generated when that namespace loads, and Kotlin cannot implement
 * a type that does not exist at compile time. It is nevertheless total in the sense that
 * matters here. The namespace is already loaded whenever this method runs, because
 * `routes.clj`'s own `ns` form requires `[metabase.api.open-api :as open-api]` and evaluates
 * `route-map` afterwards; it reads no configuration, touches no database and does not need
 * the module jar; and `ClojureRuntime` memoizes the handle. Notably it is NOT
 * `metabase.app-db.connection`, whose `*application-db*` is built with `:create-pool? true`
 * (`src/metabase/app_db/connection.clj:91-94`) -- requiring THAT from here would open a
 * c3p0 connection pool inside a build step that has no database.
 *
 * THE `+auth` CHAIN PINS TWO INDEPENDENT REQUIREMENTS
 * -------------------------------------------------------------------------------------
 * Both were read out of the retained source rather than assumed:
 *
 *  1. A NON-SYMBOL ROUTE-MAP VALUE IS ACCEPTED AS IS. `routes.clj:154-156` defines
 *     `(defn- ->handler [x] (cond-> x (simple-symbol? x) api.macros/ns-handler))` and `:158`
 *     the local `+auth` over it, and `prepare-route-map`
 *     (`src/metabase/api/util/handlers.clj:42-46`) applies `ns-handler` only to a
 *     `simple-symbol?`. A handler OBJECT therefore passes through untouched, which is why
 *     mounting this way needs no change to `handlers.clj`.
 *  2. THE RETURNED VALUE MUST IMPLEMENT `OpenAPISpec`. `routes.common/+auth`
 *     (`src/metabase/api/routes/common.clj:109-111`) is
 *     `(wrap-middleware-for-open-api-spec-generation enforce-authentication)`, and that
 *     wrapper (`:15-22`) builds
 *     `(handler-with-open-api-spec (middleware handler) (fn [prefix] (open-api-spec handler prefix)))`
 *     -- its specification function calls `open-api-spec` on OUR value directly. Return a
 *     bare `AFn` and the protocol's `Object` extension throws "Handler does not implement
 *     OpenAPISpec: did you forget to wrap it in ...?" (`src/metabase/api/open_api.clj:27-31`)
 *     the first time anything asks for the document. Hence the wrapper, not the handler, is
 *     what leaves this file.
 *
 * Two further facts from the same chain are worth stating because they shape what has to be
 * tested and what does not. `enforce-authentication` is `mu/defn- ... :- ifn?` with
 * `[handler :- ifn?]` (`src/metabase/api/routes/common.clj:87-93`), Malli-instrumented in
 * dev and test, so the value must satisfy `ifn?` -- `HandlerWithOpenAPISpec` does, since it
 * implements `clojure.lang.IFn`. And that same middleware responds
 * `api.response/response-unauthentic` (401) when the request carries no `:metabase-user-id`,
 * so an unauthenticated request never reaches the module at all: `BoundaryFacade`'s
 * `currentUserId()` returning `null` is a test-only scenario in production terms.
 *
 * COMPOSITION ORDER (AAP 0.5.2, 0.7.4)
 * -------------------------------------------------------------------------------------
 *   module `handle`
 *     <- dispatch handler          (this file: Ring <-> SPI via RingTypes, module TCCL)
 *     <- ScopeGuard                (re-applies `ensure-scopes-checked` per matched operation)
 *     <- handler-with-open-api-spec (the host's own wrapper; supplies the document)
 *     <- +auth                     (applied by routes.clj -- NOT here)
 *
 * Nothing else is wrapped: the session middleware is already upstream, and adding a layer
 * here would change observable behaviour for an endpoint whose wire format is frozen.
 *
 * WHERE THIS SITS RELATIVE TO THE SEAM (AAP 0.4.1, 0.2.4)
 * -------------------------------------------------------------------------------------
 * One of exactly five sources in this module permitted to NAME a host-runtime type -- with
 * `ClojureRuntime.kt`, `RingTypes.kt`, `BoundaryFacadeImpl.kt` and `ScopeGuard.kt` -- and it
 * uses that permission for two `clojure.lang` types: `IFn`, which is in the public return
 * type by design, and `AFn`, the base class of the handlers it builds. Every Clojure
 * function it calls is resolved through `ClojureRuntime`.
 *
 * Absent by rule and not by accident: no Spring, Jakarta servlet, Exposed or Jackson type
 * (none is on this module's compile classpath -- the servlet adapters and the Spring context
 * live in `backend/bookmarks`, both because the seam rule keeps servlet types out of compat
 * and because Servlet 6.1 exists only inside the child loader, AAP 0.4.5); and no
 * `metabase.bookmarks` type, because discovery goes through `ServiceLoader` over the SPI, so
 * this file never names an implementation. Ring maps are neither read nor built here beyond
 * handing the request object through: that belongs to `RingTypes`, which is also the only
 * place `respond` or `raise` is invoked.
 *
 * RULES POSITION
 * -------------------------------------------------------------------------------------
 * No user-specified rules were provided for this project -- `review_rules` reports exactly
 * that -- so no rule governs this file, and its absence is not licence to lower the bar.
 * What binds instead is the AAP: 0.9.2's verbatim MUST-NOTs ("MUST NOT break the public
 * REST/OpenAPI contract for /api/bookmark"; "no change to any endpoint outside
 * /api/bookmark") and its Interop Boundary clause, which this file honours by CONSTRUCTING
 * the facade and handing it to the module as a value; 0.2.4's one seam, frozen security
 * controls and synchronous-dispatch prohibition; and 0.10's REST-parity and differential
 * gates, which compose this exact value behind the same middleware as the retained handler.
 */

package metabase.compat

import clojure.lang.AFn
import clojure.lang.IFn
import java.net.URL
import java.util.ServiceConfigurationError
import java.util.ServiceLoader

/**
 * Diagnostic log, resolved on first use.
 *
 * `by lazy` rather than an eager `val` for the reason the file header gives: this file is
 * touched during build steps, and a logging provider lookup is work those steps should not
 * pay for. It is used for the two things worth a line and nothing else -- a best-effort
 * namespace warm-up that did not warm, and a successful mount.
 */
private val logger: System.Logger by lazy { System.getLogger("metabase.compat.RingEntryPoint") }

/**
 * Mounts a ported Kotlin module as a Ring handler the retained route map can hold.
 *
 * ## The whole public surface
 *
 * One method. `metabase.compat.RingEntryPoint.ringHandler(String)` -- see [ringHandler] for
 * the JVM ABI contract, which is stated there because Kotlin does not emit a Java static or
 * a Clojure-callable arity implicitly.
 *
 * ## What it composes
 *
 * The module SPI implementation is discovered by [ModuleHandler.routePrefix] through
 * `ServiceLoader` over a child-first [ModuleClassLoader] (AAP 0.4.4), handed a
 * [HostServices] built HERE from [BoundaryFacadeImpl] and [AppDbDataSource], guarded by
 * [ScopeGuard] per matched operation, and wrapped in the host's own
 * `handler-with-open-api-spec`. That the host constructs the facade -- rather than the
 * module reaching for one -- is what makes AAP 0.4.5's claim true: "the module therefore
 * never constructs a compat-internal class, and compat never names a bookmarks type."
 *
 * ## Two stages of laziness, not one
 *
 * Discovery and initialization are separated deliberately, because two consumers need
 * different amounts of the module:
 *
 *  * The OPENAPI DOCUMENT needs discovery only. [ModuleHandler.openApiSpec] is specified
 *    total and answerable "at any point after discovery and possibly before any request has
 *    been served", so asking for the document never starts a Spring context and never needs
 *    a database. `bun run generate-openapi` runs `clojure -M:run:ee generate-openapi-spec`
 *    (`package.json:531`) as a blocking gate, in a process that has served no request; that
 *    gate must not become a reason to have an application database.
 *  * SERVING A REQUEST needs initialization as well: the scope guard over the published
 *    operations, and one [ModuleHandler.init] with the host's capabilities.
 *
 * Both stages happen at most once, on the first caller that needs them, and only success is
 * remembered. See [ModuleMount] for the state machine and for what a failure does.
 *
 * ## Threading
 *
 * Every request is served SYNCHRONOUSLY on the calling thread. No executor, no future, no
 * asynchronous servlet and no thread pool appears anywhere in this file, and that is a
 * contract rather than an implementation detail (AAP 0.2.4, 0.7.3): the acting principal
 * lives in Clojure dynamic bindings that the session middleware established for this
 * request on this thread, and [BoundaryFacade] reads them from there. Handing the work to
 * another thread compiles cleanly, throws nothing, and decides permissions for an anonymous
 * caller. The thread context classloader swap around the module's own code is a property of
 * that same single thread rather than an exception to the rule.
 *
 * @see ModuleHandler for the five-member SPI this class discovers and drives.
 * @see ScopeGuard for the security control the port would otherwise drop in silence.
 * @see RingTypes for the Ring conversion and the single `respond`/`raise` invocation.
 */
public object RingEntryPoint {

    // -----------------------------------------------------------------------------------
    // The retained surface this file touches: one var, in one namespace.
    // -----------------------------------------------------------------------------------

    /** Namespace holding the host's OpenAPI protocol and its handler wrapper. */
    private const val OPEN_API_NAMESPACE: String = "metabase.api.open-api"

    /**
     * The wrapper every mounted handler must pass through
     * (`src/metabase/api/open_api.clj:317-324`).
     *
     * `[handler spec-fn]`, returning a `HandlerWithOpenAPISpec` that forwards
     * `invoke(request, respond, raise)` to `handler` and answers `open-api-spec` from
     * `(spec-fn prefix)`. The file header records why returning the unwrapped handler
     * instead is not an option.
     */
    private const val HANDLER_WITH_OPEN_API_SPEC_VAR: String = "handler-with-open-api-spec"

    /**
     * Mounts the module registered under [prefix] and returns the value the route map holds.
     *
     * ### JVM ABI contract
     *
     * Every clause here is load-bearing, and three of the four fail at RUNTIME rather than
     * at compile time if they are got wrong:
     *
     *  * `@JvmStatic` on a member of this `object` is what produces the Java-visible
     *    `metabase.compat.RingEntryPoint.ringHandler(String)` that Clojure's
     *    `(RingEntryPoint/ringHandler "/bookmark")` form requires. Kotlin does not emit a
     *    Java static implicitly; without the annotation the only accessible form is
     *    `RingEntryPoint.INSTANCE.ringHandler(...)` and the route map fails to compile.
     *  * The RETURN TYPE is [IFn], and the value returned is the
     *    `handler-with-open-api-spec` wrapper -- itself an `IFn` -- so it satisfies both
     *    `ifn?` for `enforce-authentication` and the `OpenAPISpec` protocol for the
     *    documentation walk.
     *  * The handler inside it overrides `invoke(Object, Object, Object)` ONLY: the
     *    three-arity `[request respond raise]` shape the host's dispatching handler calls
     *    (`src/metabase/api/util/handlers.clj:19-23`) and the wrapper forwards
     *    (`src/metabase/api/open_api.clj:41-42`). A two-arity or varargs-only
     *    implementation compiles and then fails on the first request.
     *  * The specification function overrides `invoke(Object)` for the same reason:
     *    `HandlerWithOpenAPISpec` calls `(spec-fn prefix)`.
     *
     * ### `clojure.lang.AFn` rather than `clojure.lang.Fn`, decided rather than defaulted
     *
     * The handlers below extend [AFn] and carry no `clojure.lang.Fn` marker, so
     * `clojure.core/fn?` -- which is `(instance? clojure.lang.Fn x)` and is satisfied by
     * `AFunction`, not by `AFn` -- answers false for them. That is sufficient, verified
     * rather than assumed. Neither raw handler is ever a value anything applies `fn?` to:
     * the dispatch handler is wrapped here before it is returned, and
     * `root-open-api-object`'s `[handler :- [:=> [:cat :map fn? fn?] any?]]` argument schema
     * (`src/metabase/api/open_api.clj:330`) constrains the ROOT routes handler rather than
     * the leaves it walks. `AFn` is also what `ScopeGuard.GuardedHandler` extends, so the
     * two handlers in the chain have deliberately identical shape. Implementing
     * `clojure.lang.Fn` as well would cost nothing and remove the risk class; it is not done
     * because the marker would then be the only thing in this file with no call site to
     * justify it, and the choice is recorded here so a later reader changes it on purpose.
     *
     * ### `(meta handler)` is `nil`, and that is correct
     *
     * `handler-with-open-api-spec` calls `(meta handler)` (`:324`) to carry metadata onto
     * the wrapper. `clojure.core/meta` is guarded by `(instance? clojure.lang.IMeta x)` and
     * `AFn` is not `IMeta`, so it yields `nil` -- the same value the retained
     * `not-found-handler` produces for its own metadata-free handler
     * (`src/metabase/api_routes/routes.clj:147-152`). Nothing consults it. Do not "fix" this
     * by implementing `IObj`: metadata this file could invent would be metadata no caller
     * asked for.
     *
     * ### Cost
     *
     * Three object allocations and one memoized var lookup. Nothing is discovered, located,
     * read, connected or initialized; see the file header for why that is a requirement
     * rather than an optimization. A malformed [prefix] is deliberately NOT rejected here
     * either: it cannot be judged without the module manifest, and the mount-time failures
     * name the prefix, the coordinate and every location searched, which is more use than an
     * eager complaint that would also have to fire during a build.
     *
     * @param prefix the route-map key this module is mounted at, `"/bookmark"` for this
     *   pilot. It is matched against [ModuleHandler.routePrefix] for discovery and, with its
     *   leading slash stripped, is the module manifest key (AAP 0.6.3).
     * @return the `handler-with-open-api-spec` wrapper: a three-arity Ring handler that also
     *   answers the host's documentation protocol.
     * @throws IllegalStateException if `metabase.api.open-api` cannot be loaded or its
     *   wrapper returns something other than an `IFn`. Both mean the retained namespace has
     *   changed shape, and both are reported here rather than as a mystery on first request.
     */
    @JvmStatic
    public fun ringHandler(prefix: String): IFn {
        val mount = ModuleMount(prefix)
        val wrapper: IFn = ClojureRuntime.fn(OPEN_API_NAMESPACE, HANDLER_WITH_OPEN_API_SPEC_VAR)
        val wrapped: Any? = wrapper.invoke(MountingRingHandler(mount), OpenApiSpecFunction(mount))
        return wrapped as? IFn
            ?: error(
                "$OPEN_API_NAMESPACE/$HANDLER_WITH_OPEN_API_SPEC_VAR returned " +
                    "${wrapped?.javaClass?.name ?: "nil"} rather than a Ring handler. It is expected " +
                    "to return a HandlerWithOpenAPISpec, which implements clojure.lang.IFn; the " +
                    "retained definition must have changed shape.",
            )
    }
}

// =================================================================================================
// The mount: two stages, at most once each, only success remembered
// =================================================================================================

/**
 * Everything discovery establishes, published as one immutable value.
 *
 * The loader and the module travel together because neither is usable without the other: the
 * loader is what the module's own classes came from, and it is the loader that must be the
 * thread context classloader whenever the module's code runs.
 *
 * @property loader the child-first loader over this module's single artifact.
 * @property module the SPI implementation whose [ModuleHandler.routePrefix] matched.
 */
private class DiscoveredModule(val loader: ModuleClassLoader, val module: ModuleHandler)

/**
 * The lazily mounted module behind one route prefix: discover, then start, each at most once.
 *
 * ## The state machine
 *
 * Three fields, one monitor, and a deliberate asymmetry in what is cached:
 *
 * | Field        | Set when                        | Cleared when            |
 * |--------------|---------------------------------|-------------------------|
 * | `loader`     | first mount attempt             | never                   |
 * | `discovered` | discovery succeeds              | `init` throws           |
 * | `started`    | `init` returns                  | never                   |
 *
 * The loader is cached unconditionally because building one is total -- it reads no manifest
 * and locates no jar (`ModuleClassLoader.forRoutePrefix`) -- so there is no failure to
 * remember, and reusing it keeps "one child loader per artifact" (AAP 0.9.1.3) true across
 * retries instead of leaking a loader per attempt.
 *
 * ## Failures are not cached, and that is the point
 *
 * A mount failure leaves the mount cold, so the next request tries again. The common case
 * this serves is concrete: the module jar has not been published yet, and the fix is `bb
 * backend-publish` -- which should not also require restarting the server. `ModuleClassLoader`
 * takes the same position for artifact resolution ("a failure stays retryable, which is what
 * lets a caller publish the jar ... and try again"), and this class matches it rather than
 * inventing a second policy one layer up.
 *
 * The exception to what is retried is `init`, which the SPI specifies is called EXACTLY ONCE
 * per instance. So when `init` throws, the discovered instance is discarded along with the
 * failure: a later attempt re-runs `ServiceLoader`, gets a fresh provider instance, and calls
 * `init` once on THAT. No instance is ever initialized twice, and no half-initialized
 * instance is kept -- `ModuleHandler.init` is specified to "throw to signal a fatal
 * configuration error" rather than return degraded, so there is nothing to nurse.
 *
 * ## Nothing is cached process-wide
 *
 * Each [RingEntryPoint.ringHandler] call owns its own mount; there is no static registry
 * keyed by prefix. On the production path the route map is built once per process, so the
 * distinction is invisible. Where it shows is a REPL reload of `metabase.api-routes.routes`,
 * which yields an independent mount rather than mutating a shared one -- the honest outcome
 * for a function whose result the caller owns, at the cost of leaving a previously started
 * module's context orphaned until the process exits. Process-global state that no test could
 * reset would be the worse trade, and it would make "each call is independent" untrue for the
 * tests that rely on it.
 *
 * ## Threading
 *
 * Concurrent first requests are the normal case, not an edge case, so both stages are
 * double-checked reads of `@Volatile` fields with the slow path re-checked under one monitor.
 * `synchronized` is re-entrant on the JVM, which is what lets [handlerChain] call
 * [discovered] while already holding the monitor. Two threads therefore cannot both discover,
 * and -- the one that matters -- cannot both call `init`.
 *
 * @param routePrefix the prefix this mount serves; matched against
 *   [ModuleHandler.routePrefix] and, less its leading slash, the module manifest key.
 */
private class ModuleMount(val routePrefix: String) {

    /**
     * Guards both stage transitions. A dedicated object rather than `this`, so the monitor
     * cannot be taken by anything outside this class.
     */
    private val mountLock = Any()

    /**
     * The child-first loader, created on the first mount attempt and reused for every later
     * one. Never closed: its lifetime is the host process's, and closing it would unload the
     * classes of a module the route map still points at.
     */
    @Volatile
    private var loader: ModuleClassLoader? = null

    /** Stage 1 -- loader plus the matched SPI implementation. Discarded if `init` throws. */
    @Volatile
    private var discoveredModule: DiscoveredModule? = null

    /** Stage 2 -- the scope-guarded, initialized Ring chain. Written once. */
    @Volatile
    private var startedChain: IFn? = null

    /**
     * Stage 1: the module, discovered but NOT initialized.
     *
     * Enough for the OpenAPI document and for nothing else. [ModuleHandler.openApiSpec] is
     * specified answerable before `init`, so the documentation gate stays free of a Spring
     * context and a database; [ModuleHandler.handle] is not, and is reached only through
     * [handlerChain].
     *
     * @throws ModuleArtifactNotFoundException if the module jar cannot be located; its own
     *   message names the manifest key, the coordinate and both locations searched.
     * @throws IllegalStateException if no provider, or more than one, claims [routePrefix].
     */
    fun discovered(): DiscoveredModule =
        discoveredModule ?: synchronized(mountLock) {
            discoveredModule ?: discover().also { resolved -> discoveredModule = resolved }
        }

    /**
     * Stage 2: the Ring chain that serves requests -- scope guard over module dispatch, with
     * [ModuleHandler.init] already completed.
     *
     * @throws Throwable whatever discovery or the module's own initialization raises; the
     *   caller hands it to the host's Ring `raise` continuation so the request fails with the
     *   real reason rather than with a synthesized status.
     */
    fun handlerChain(): IFn =
        startedChain ?: synchronized(mountLock) {
            startedChain ?: start().also { chain -> startedChain = chain }
        }

    /**
     * Locates the artifact, then selects the provider that claims [routePrefix].
     *
     * ### Why the artifact is resolved explicitly, before `ServiceLoader`
     *
     * [ModuleClassLoader] answers resource lookups EMPTY when it cannot locate its jar rather
     * than throwing, so a missing artifact would otherwise present as "no provider found" --
     * a message that describes a symptom and names neither the coordinate nor the two places
     * that were searched. Resolving first means the actionable failure is the one reported,
     * and `ModuleArtifactNotFoundException` is deliberately allowed to propagate unwrapped:
     * its message already names the manifest key, the coordinate, the embedded-jar resource
     * and the local Maven repository, and re-wrapping a complete message in another one buys
     * nothing (AAP 0.6.3).
     *
     * ### Keyed discovery
     *
     * `ServiceLoader.load(ModuleHandler::class.java, loader)` over the module's OWN loader,
     * iterating every provider and selecting by exact [ModuleHandler.routePrefix] equality.
     * A single provider is not assumed: AAP 0.9.1.3 requires that two modules coexist without
     * ambiguity, `ModulePackagingTest` proves it with two shaded provider jars, and iterating
     * is also what lets a no-match failure list the prefixes that WERE offered -- which turns
     * a typo in a module's `routePrefix` from a silent 404 into a message that names it.
     *
     * Two providers claiming the same prefix is a packaging error rather than a preference to
     * resolve, so it is rejected with both class names instead of being settled by iteration
     * order. `ModuleHandler.routePrefix` is specified constant and readable on an
     * uninitialized instance, which is what makes selecting before `init` legitimate.
     *
     * The whole loop runs with the module loader installed as the thread context classloader:
     * `ServiceLoader` reads `META-INF/services/...` and instantiates providers, and the
     * calling thread arrives carrying the parent (AAP 0.4.4).
     */
    private fun discover(): DiscoveredModule {
        val moduleLoader: ModuleClassLoader =
            loader ?: ModuleClassLoader.forRoutePrefix(routePrefix).also { created -> loader = created }
        val artifact: URL = moduleLoader.resolveArtifactUrl()
        val candidates: List<ModuleHandler> = moduleLoader.withContextClassLoader { providersIn(moduleLoader) }
        val matches: List<ModuleHandler> = candidates.filter { candidate -> candidate.routePrefix == routePrefix }
        return when (matches.size) {
            1 -> DiscoveredModule(moduleLoader, matches.single())
            0 -> error(noProviderMessage(artifact, candidates))
            else -> error(ambiguousProviderMessage(artifact, matches))
        }
    }

    /**
     * Instantiates every provider the module artifact declares.
     *
     * `ServiceConfigurationError` is caught and re-reported because the raw form names the
     * service interface and the class that could not be loaded, but not the artifact it came
     * from -- and with a shaded jar behind a child-first loader, the artifact is the first
     * thing a reader needs. It is an `Error` rather than an `Exception` only because the JDK
     * classes configuration problems that way; it is a configuration problem, and catching
     * exactly it (never `Throwable`) leaves every genuine JVM error to propagate.
     */
    private fun providersIn(moduleLoader: ModuleClassLoader): List<ModuleHandler> =
        try {
            ServiceLoader.load(ModuleHandler::class.java, moduleLoader).toList()
        } catch (malformed: ServiceConfigurationError) {
            throw IllegalStateException(
                "Cannot read the ${ModuleHandler::class.java.name} providers declared by " +
                    "${moduleLoader.artifactDescription}. The provider descriptor " +
                    "META-INF/services/${ModuleHandler::class.java.name} must name one implementing " +
                    "class per line, and that class must be present in the same artifact with a " +
                    "public no-argument constructor.",
                malformed,
            )
        }

    /**
     * Builds the request-serving chain: guard first, then `init`.
     *
     * ### Order, and why the guard is built first
     *
     * [ScopeGuard.wrap] validates the published operations eagerly -- it rejects an empty list
     * and a malformed entry, because either would silently leave an operation unguarded -- and
     * [ModuleHandler.operations] is specified constant and readable before `init`. Validating
     * first means a module that publishes a malformed operation is rejected without a Spring
     * context having been built, and with no half-started context to abandon. Getting the
     * order the other way round is not wrong so much as more expensive to be wrong in.
     *
     * ### Namespace warm-up happens BEFORE the loader becomes the context classloader
     *
     * `init` runs with the module's loader installed as the thread context classloader, and
     * `ClojureRuntime`'s note records the belt-and-braces measure that belongs here: warm the
     * boundary's namespaces first, on the default context loader, so no Metabase namespace is
     * ever loaded for the first time under a non-default one. Clojure resolves namespace
     * resources through `RT.baseLoader()`, which consults the context loader, and the
     * child-first loader delegates `clojure.**` and every unknown package to its parent -- so
     * this is a precaution rather than a fix for a known break, and it is cheap.
     *
     * ### The facade is constructed here
     *
     * [HostServices] is assembled from [BoundaryFacadeImpl] and [AppDbDataSource] and handed
     * in. Neither of those two classes is on the eight-type SPI allow-list, so a module cannot
     * name either, cannot construct either, and therefore cannot assemble a `HostServices` of
     * its own: the host decides what a module gets, and the decision is taken before the
     * module runs (AAP 0.4.5, 0.9.1.1). Both are cheap to construct -- every Clojure handle
     * inside them is lazy -- so building them here costs nothing a build step would notice,
     * and this code path is only reached by a request in any case.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun start(): IFn {
        // Re-entrant: `handlerChain` already holds `mountLock`, so this either reuses stage 1
        // or completes it under the same monitor.
        val ready: DiscoveredModule = discovered()
        val guarded: IFn = ScopeGuard.wrap(
            ready.module.operations,
            ModuleDispatchHandler(ready.loader, ready.module),
        )
        warmBoundaryNamespaces()
        val host = HostServices(BoundaryFacadeImpl(), AppDbDataSource())
        try {
            ready.loader.withContextClassLoader { ready.module.init(host) }
        } catch (failure: Throwable) {
            // Deliberately broad and immediately rethrown: nothing is handled here, and the
            // only action taken is to forget the instance whose `init` failed so that a retry
            // discovers a fresh one. Keeping it would mean either initializing it twice --
            // which the SPI forbids -- or serving requests from a module that never started.
            discoveredModule = null
            throw failure
        }
        logger.log(
            System.Logger.Level.INFO,
            "Mounted module \"$routePrefix\" from ${ready.loader.artifactDescription}: " +
                "${ready.module.javaClass.name}, ${ready.module.operations.size} operation(s)",
        )
        return guarded
    }

    /**
     * Loads the boundary's Clojure namespaces ahead of first use, best effort.
     *
     * The namespaces this module resolves a var from on a served request -- AAP 0.5.2's
     * production allow-list plus the two the seam itself needs (the host's JSON encoder for
     * an already-decoded request body, and toucan2's ambient-connection var) -- less the two
     * entries that do not belong here:
     * `metabase.api.open-api` is already loaded by the time [RingEntryPoint.ringHandler] runs,
     * and `metabase.app-db.connection` is deliberately NOT warmed, because requiring it
     * constructs `*application-db*` with `:create-pool? true`
     * (`src/metabase/app_db/connection.clj:91-94`). Nothing in this file needs that namespace;
     * [AppDbDataSource] requires it on its first connection acquisition, which is the moment a
     * pool is actually wanted. (Some of the namespaces below will load it transitively anyway
     * -- warming is reached only from a served request, where the host's own pool is long since
     * open, so that is a no-op rather than a contradiction.)
     *
     * FAILURES ARE LOGGED, NOT PROPAGATED. This is an optimization plus the context-classloader
     * precaution above; it is not the authoritative resolution. `ClojureRuntime.fn` and
     * `.deref` require the namespace they need at the point of use and report the same failure
     * there, attached to the request that actually needed it -- so failing a whole mount here
     * would convert a problem affecting one boundary operation into a dead endpoint, and would
     * report it against a warm-up rather than against a call.
     */
    private fun warmBoundaryNamespaces() {
        for (namespace in BOUNDARY_NAMESPACES) {
            try {
                ClojureRuntime.require(namespace)
            } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
                logger.log(
                    System.Logger.Level.DEBUG,
                    "Could not warm the boundary namespace $namespace while mounting \"$routePrefix\"; " +
                        "it will be required again at the point of use, where the failure belongs",
                    failure,
                )
            }
        }
    }

    /** No provider claimed the prefix: name what was asked for, and what was on offer. */
    private fun noProviderMessage(artifact: URL, candidates: List<ModuleHandler>): String {
        val offered =
            if (candidates.isEmpty()) {
                "none -- the artifact declares no provider at all"
            } else {
                candidates.joinToString { candidate -> "\"${candidate.routePrefix}\" (${candidate.javaClass.name})" }
            }
        return "No ${ModuleHandler::class.java.name} provider claims route prefix \"$routePrefix\". " +
            "Searched META-INF/services/${ModuleHandler::class.java.name} in the module artifact " +
            "$artifact, located for ${loader?.artifactDescription ?: "route prefix \"$routePrefix\""}. " +
            "Prefixes offered: $offered. A module's routePrefix must equal the route-map key it is " +
            "mounted at, exactly and including the leading slash -- \"bookmark\", \"/bookmark/\" and " +
            "\"/api/bookmark\" all fail to match \"/bookmark\"."
    }

    /** Two providers claiming one prefix is a packaging error, not a preference. */
    private fun ambiguousProviderMessage(artifact: URL, matches: List<ModuleHandler>): String =
        "${matches.size} ${ModuleHandler::class.java.name} providers claim route prefix " +
            "\"$routePrefix\" in the module artifact $artifact: " +
            "${matches.joinToString { match -> match.javaClass.name }}. Discovery selects by exact " +
            "routePrefix equality and one prefix mounts one module, so this is rejected rather than " +
            "settled by iteration order -- which module served a request would otherwise depend on " +
            "the order entries appear in the provider descriptor."

    private companion object {

        /**
         * The namespaces [warmBoundaryNamespaces] loads: the boundary's own, `ScopeGuard`'s
         * one, and the ones the request seam itself resolves a var from, in the order the
         * request path first needs them. It is AAP 0.5.2's production allow-list as this
         * checkpoint left it (see `ClojureRuntime`'s inventory), less the two entries that
         * deliberately do not belong here -- `metabase.api.open-api`, already loaded by the
         * time [RingEntryPoint.ringHandler] runs, and `metabase.app-db.connection`, whose
         * load constructs the pool.
         */
        val BOUNDARY_NAMESPACES: List<String> = listOf(
            // *current-user-id* -- identity, read per call.
            "metabase.api.common",
            // can-read? / can-write? -- the permission decision itself.
            "metabase.models.interface",
            // select-one -- establishes existence and supplies the dispatch instance.
            "toucan2.core",
            // publish-event! -- the audit event the facade republishes on the deny path,
            // reproducing what `api/read-check` does (`src/metabase/api/common.clj:337-346`).
            "metabase.events.core",
            // *current-connectable* -- the host's ambient connection, which AppDbDataSource
            // joins when one is bound. Loaded transitively by `toucan2.core` above; named
            // here so the warmed list is the resolved surface rather than a subset of it.
            "toucan2.connection",
            // check-allowed-content -- the collection content validation.
            "metabase.collections.models.collection",
            // ensure-scopes-checked -- the OAuth scope control the guard re-applies.
            "metabase.api.macros.scope",
            // encode -- RingTypes re-encodes a body the host's JSON middleware decoded.
            "metabase.util.json",
        )
    }
}

// =================================================================================================
// The two Ring handlers and the specification function
// =================================================================================================

/**
 * The outermost handler inside the OpenAPI wrapper: mount on first use, then delegate.
 *
 * ## Why the composition is lazy in the middle rather than at the top
 *
 * The chain AAP 0.5.2 specifies is dispatch handler -> [ScopeGuard] -> `handler-with-open-api-spec`,
 * and `ScopeGuard.wrap` needs the module's published operations -- which are only known after
 * discovery, which `ringHandler` must not perform. So the guard is built inside the mount, and
 * this handler stands where it would otherwise have been constructed:
 *
 *   wrapper -> THIS -> ScopeGuard -> dispatch handler -> module.handle
 *
 * The order of the layers is exactly the specified one; only the moment the middle layer is
 * built differs. Once mounted, this handler is a single volatile read and one virtual call.
 *
 * ## A mount failure goes to `raise`
 *
 * Anything discovery or initialization throws is handed to the host's Ring failure
 * continuation, which is how a Ring handler reports a fault and is what
 * `metabase.server.middleware.exceptions` turns into a logged 500. The alternatives were both
 * rejected: a synthesized 404 would claim the endpoint does not exist -- indistinguishable from
 * a genuinely unknown path, and precisely the "silent" failure AAP 0.6.3 warns about -- and a
 * synthesized 500 body would replace the host's error response, the one the differential parity
 * suite compares against, with a different one. Nothing is logged here either, for the same
 * reason: the host's error middleware logs what it is handed, and a second copy of the same
 * stack trace makes the real one harder to find.
 *
 * Because the mount does not remember failures, a later request retries. That is the intended
 * behaviour and the reason it is worth stating: publishing the module jar with `bb
 * backend-publish` fixes a cold start without a restart.
 *
 * @param mount the lazily mounted module this handler serves.
 */
private class MountingRingHandler(private val mount: ModuleMount) : AFn() {

    /**
     * Serves one request: `(handler request respond raise)`.
     *
     * Three-argument `invoke` only, for the reason [RingEntryPoint.ringHandler] documents: it
     * is the one arity the host calls, and inheriting every other arity from [AFn] means an
     * unexpected one raises Clojure's own `ArityException`, naming the arity attempted, rather
     * than being served by a code path that never considered it.
     *
     * Returns whatever the chain returns, and on the mount-failure path whatever `raise`
     * returned. The retained chain propagates this value and Metabase's test client uses the
     * outermost one as the response (`test/metabase/test/http_client.clj:407`), so it is passed
     * through here rather than replaced with `null`.
     */
    @Suppress("TooGenericExceptionCaught")
    override fun invoke(request: Any?, respond: Any?, raise: Any?): Any? {
        // Narrowed BEFORE the mount is attempted, deliberately. Doing it inside the catch
        // would mean that on the one path where both go wrong -- a mount failure and a host
        // that passed a non-function -- the cast's complaint would replace the mount's, and
        // the actionable message would be the one that got lost. An `instanceof` per request
        // is not a cost worth trading that for.
        val raiseContinuation: IFn = ringContinuation(raise, ROLE_RAISE)
        val chain: IFn =
            try {
                mount.handlerChain()
            } catch (failure: Throwable) {
                // Deliberately broad: a mount can fail with a missing artifact, a provider
                // problem, a malformed operation list or anything the module's own
                // initialization raises, and every one of those must reach the host's failure
                // channel intact rather than be narrowed away or swallowed here.
                return raiseContinuation.invoke(failure)
            }
        return chain.invoke(request, respond, raise)
    }

    /** Names the mount this handler fronts, for diagnostics and REPL inspection. */
    override fun toString(): String = "RingEntryPointHandler[${mount.routePrefix}]"
}

/**
 * The innermost handler: Ring in, SPI out, on this thread.
 *
 * ## What it does, in one sentence
 *
 * Hands the request to [RingTypes.dispatch] with the module's [ModuleHandler.handle] as the
 * work, so the Ring conversion and the single `respond`/`raise` invocation stay in the one
 * place the port keeps them (AAP 0.2.4) and this class contributes only the classloader
 * bracket.
 *
 * ## The context-classloader bracket is around `handle`, and nothing more
 *
 * The swap is installed inside the dispatch lambda rather than around the whole `invoke`,
 * which is deliberate and is the narrowest correct scope:
 *
 *  * The module's code needs it. Framework resource loading and the Jakarta Validation
 *    provider lookup consult the thread context classloader rather than the classloader of
 *    the calling class, and the request thread arrives carrying the PARENT -- so without the
 *    swap a child-only validation provider or a child-only `application.properties` is
 *    invisible (AAP 0.4.4).
 *  * Nothing else does. The Ring conversions are compat's own work against host types, and
 *    `respond` continues the host's middleware chain outward: running either under the module
 *    loader would put host code in a classloader context it never asked for, for no benefit.
 *
 * The previous loader is restored in a `finally` inside
 * `ModuleClassLoader.withContextClassLoader`, whatever the module does -- including throwing.
 *
 * ## Synchronous, on the calling thread
 *
 * One virtual call, no queue, no executor, no future. See [RingEntryPoint] for why that is a
 * correctness contract rather than a performance choice.
 *
 * @param loader the module's own child-first loader, installed as the context classloader for
 *   the duration of the module call.
 * @param module the discovered and initialized SPI implementation.
 */
private class ModuleDispatchHandler(
    private val loader: ModuleClassLoader,
    private val module: ModuleHandler,
) : AFn() {

    /**
     * Serves one request: `(handler request respond raise)`.
     *
     * Both continuations are checked to be [IFn] before use rather than cast blindly, so a
     * host that ever called a different shape is reported by [ringContinuation] with the type
     * it actually passed -- instead of as a `ClassCastException` from inside the conversion.
     *
     * Returns whatever the single invoked continuation returned, which [RingTypes.dispatch]
     * propagates. A three-arity Ring handler's return value is not the response to a real
     * adapter -- Jetty reads the response off `respond` -- so returning `null` here is
     * invisible under HTTP and still wrong: every handler in the retained chain ends in its
     * inner call, and Metabase's test client takes the outermost return value AS the response
     * (`test/metabase/test/http_client.clj:407`). Dropping it makes a mounted module answer
     * `nil` to the entire Clojure API suite while raising nothing. Propagating it is what makes
     * this handler substitutable for the `defendpoint` namespace it replaces under BOTH callers.
     */
    override fun invoke(request: Any?, respond: Any?, raise: Any?): Any? =
        RingTypes.dispatch(
            request,
            ringContinuation(respond, ROLE_RESPOND),
            ringContinuation(raise, ROLE_RAISE),
        ) { hostRequest -> loader.withContextClassLoader { module.handle(hostRequest) } }

    /** Names the module and where it was loaded from. */
    override fun toString(): String =
        "ModuleDispatch[${module.routePrefix} -> ${module.javaClass.name} @ ${loader.artifactDescription}]"
}

/**
 * The specification function `handler-with-open-api-spec` calls: `(spec-fn prefix)`.
 *
 * ## Discovery only -- never initialization
 *
 * [ModuleHandler.openApiSpec] is specified total, side-effect free, safe to call repeatedly
 * and concurrently, and answerable "at any point after discovery and possibly before any
 * request has been served". This function therefore asks the mount for stage 1 alone. The
 * consequence is the one worth protecting: `bun run generate-openapi`
 * (`clojure -M:run:ee generate-openapi-spec`, `package.json:531`) is a BLOCKING gate for the
 * whole repository and runs in a process that has served no request, so it must not need a
 * Spring context and must not need an application database. Reaching for the started chain
 * here would have made the documentation gate depend on both.
 *
 * ## Why it must answer at all
 *
 * The host's protocol is extended to `Object` with a throw
 * (`src/metabase/api/open_api.clj:27-31`) and `root-open-api-object` walks EVERY handler in
 * the route map, so a mounted handler with no specification does not merely omit its own
 * paths: it makes `GET /api/docs/openapi.json` throw and breaks `generate-openapi` and
 * `lint-openapi` for endpoints that have nothing to do with bookmarks (AAP 0.7.4).
 *
 * ## The prefix is passed through untouched
 *
 * It arrives FULLY CONCATENATED -- `"/api/bookmark"`, not `"/bookmark"` -- because the
 * generator descends the route map calling each handler with `(str prefix next-prefix)`
 * (`src/metabase/api/util/handlers.clj:31`) from a root of `"/api"`
 * (`src/metabase/api/open_api.clj:332`). Nothing here concatenates, strips or normalises it:
 * a document assembled from the wrong half would describe endpoints at an address that does
 * not exist, and would lint cleanly while doing it.
 *
 * @param mount the lazily mounted module whose description is asked for.
 */
private class OpenApiSpecFunction(private val mount: ModuleMount) : AFn() {

    /**
     * Answers `(spec-fn prefix)` with the module's contribution as Clojure data.
     *
     * One-argument `invoke` only, matching what `HandlerWithOpenAPISpec` calls
     * (`src/metabase/api/open_api.clj:44-45`); any other arity raises `ArityException` from
     * [AFn]. The conversion from the module's plain `String`-keyed maps to the host's
     * position-dependent keyword/string keying belongs to [RingTypes.toRingOpenApiSpec] and is
     * not restated here.
     *
     * The module call runs with the module loader installed as the thread context classloader,
     * for consistency with dispatch: the descriptors are static today, but a module that read
     * its description from a packaged resource would otherwise fail only in documentation
     * generation, which is the least-watched of the paths that reach it.
     */
    override fun invoke(prefix: Any?): Any? {
        val mountPoint: String = prefix?.toString()
            ?: throw IllegalArgumentException(
                "The OpenAPI specification function was called with no prefix. The host always " +
                    "supplies the fully concatenated mount point -- \"/api/bookmark\" for this module, " +
                    "assembled as (str prefix next-prefix) in " +
                    "src/metabase/api/util/handlers.clj:31 -- and the documented paths are built from " +
                    "it, so there is no defensible document to return without one.",
            )
        val ready: DiscoveredModule = mount.discovered()
        val contribution: Map<String, Any?> =
            ready.loader.withContextClassLoader { ready.module.openApiSpec(mountPoint) }
        return RingTypes.toRingOpenApiSpec(contribution)
    }

    /** Names the mount this function describes. */
    override fun toString(): String = "RingEntryPointOpenApiSpec[${mount.routePrefix}]"
}

// =================================================================================================
// Shared helpers
// =================================================================================================

/** Role name used in the diagnostic for Ring's success continuation. */
private const val ROLE_RESPOND: String = "respond"

/** Role name used in the diagnostic for Ring's failure continuation. */
private const val ROLE_RAISE: String = "raise"

/**
 * Narrows a Ring continuation to [IFn], reporting what it actually was if it is not one.
 *
 * A three-arity Ring handler is called as `(handler request respond raise)`
 * (`src/metabase/api/util/handlers.clj:19-23`), so both continuations are functions and this
 * cannot fail on the production path. It is checked rather than cast because the alternative
 * is a `ClassCastException` raised from inside the conversion machinery, which reports the
 * failed cast and says nothing about which continuation was wrong or what the host passed.
 *
 * @param value the continuation as it arrived, untyped, from `invoke(Object, Object, Object)`.
 * @param role `"respond"` or `"raise"`, for the message.
 * @return the continuation as an [IFn].
 * @throws IllegalArgumentException if [value] is not an [IFn].
 */
private fun ringContinuation(value: Any?, role: String): IFn =
    value as? IFn
        ?: throw IllegalArgumentException(
            "The Ring \"$role\" continuation is ${value?.javaClass?.name ?: "nil"} rather than a " +
                "clojure.lang.IFn. A mounted handler is called as (handler request respond raise) " +
                "(src/metabase/api/util/handlers.clj:19-23), so both continuations are functions.",
        )
