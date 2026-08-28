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
 * route map's `"/bookmark"` entry becomes, per AAP 0.5.2 and the route error boundary of
 * QA findings P6-1 and P7-1:
 *
 *   "/bookmark"  (+auth (if (= "clojure" (System/getProperty "mb.bookmarks.impl"))
 *                         (RingEntryPoint/errorBoundary (->handler 'metabase.bookmarks.api)
 *                                                       "/bookmark" "clojure")
 *                         (RingEntryPoint/errorBoundary (RingEntryPoint/ringHandler "/bookmark")
 *                                                       "/bookmark" "kotlin")))
 *
 * Nothing else in the retained tree changes, and nothing else in `backend/` is named from
 * Clojure. Everything the port does at runtime is reached through the two static methods
 * below -- [RingEntryPoint.ringHandler], which mounts the ported module, and
 * [RingEntryPoint.errorBoundary], which guards EITHER implementation's failures.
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
 * `errorBoundary` is on the same footing and for the same reason -- it is evaluated on BOTH
 * arms of that `if`, so it is cheap and total too: it resolves two vars in the already-loaded
 * `metabase.api.open-api`, creates two objects and returns. It resolves no logging handle
 * until the first failure it actually has to report (see `logProtectedFailure` below), which
 * is what keeps a build step that never serves a request from touching a logging provider.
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
 *     <- error boundary            (this file: sanitizes a 5xx, logs the throwable once)
 *     <- handler-with-open-api-spec (again -- the boundary's own wrapper, delegating)
 *     <- +auth                     (applied by routes.clj -- NOT here)
 *
 * Nothing else is wrapped: the session middleware is already upstream, and adding a layer
 * here would change observable behaviour for an endpoint whose wire format is frozen. The
 * error boundary is the one exception, and it is a NARROW one -- it touches a 5xx and nothing
 * else, so every contract-defined response of the four operations, including all four error
 * bodies, passes through it byte-identical. Its two documentation wrappers are not redundant
 * layering: each of the two composition steps has to return a value satisfying `OpenAPISpec`,
 * and the outer one answers by DELEGATION so the generated document is unchanged.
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
 * this file never names an implementation. Ring maps are neither read nor built here: every
 * read the error boundary needs (`requestMethod`, `requestPathInfo`, `requestUri`,
 * `responseStatus`) and the one map it builds (`sanitizedErrorResponse`) are `RingTypes`
 * functions, so a Ring key name still appears in exactly one file. `respond` and `raise`
 * themselves are invoked from three places in this module and no others -- `RingTypes.dispatch`
 * for the module's own answer, the mount handler below when discovery fails, and the error
 * boundary below when it substitutes a sanitized response -- and all three narrow the
 * continuation through `ringContinuation` first.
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
import clojure.lang.IExceptionInfo
import clojure.lang.IFn
import java.net.URL
import java.util.ServiceConfigurationError
import java.util.ServiceLoader
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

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
 * Two methods, and they answer different questions:
 *
 *  * `metabase.compat.RingEntryPoint.ringHandler(String)` mounts the ported module -- see
 *    [ringHandler] for the JVM ABI contract, which is stated there because Kotlin does not
 *    emit a Java static or a Clojure-callable arity implicitly.
 *  * `metabase.compat.RingEntryPoint.errorBoundary(IFn, String, String)` guards a route's
 *    failures, and is applied to EITHER implementation of `/api/bookmark` -- the ported one
 *    and the retained one behind the rollback switch. It is here rather than in a file of its
 *    own because it is the second value `routes.clj` holds, so the two live together and
 *    `routes.clj` needs no second import; see [errorBoundary] for what it fixes and why it
 *    could not be fixed in the retained middleware where the leak is produced.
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
 * @see RingTypes for the Ring conversion, and for every Ring key this file needs read or
 *   written on its behalf.
 */
public object RingEntryPoint {

    // -----------------------------------------------------------------------------------
    // The retained surface this file touches: two vars in `metabase.api.open-api` for the
    // documentation protocol and its wrapper, and -- only once a request has actually failed
    // -- four in `clojure.tools.logging` and `clojure.tools.logging.impl` so the error
    // boundary's record reaches the host's own Log4j 2 provider rather than a second one.
    // The logging four are declared with the boundary itself, at the foot of this file,
    // because nothing above needs them and their laziness is part of their contract.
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
     * The host's documentation protocol function, `(open-api-spec handler prefix)`
     * (`src/metabase/api/open_api.clj:14-35`).
     *
     * Resolved only by [errorBoundary], whose specification function DELEGATES to the handler
     * it wraps rather than describing anything itself -- see that method for why delegation
     * is mandatory rather than tidy.
     */
    private const val OPEN_API_SPEC_VAR: String = "open-api-spec"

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

    /**
     * Wraps a `/api/bookmark` handler -- EITHER implementation -- in the route's error boundary.
     *
     * ## What it is for
     *
     * An unhandled throwable on this route currently reaches the retained
     * `metabase.server.middleware.exceptions/api-exception-response`
     * (`src/metabase/server/middleware/exceptions.clj:29-62`), whose last branch is
     * `(merge (Throwable->map e) {:message ...} other-info)` -- the whole stack trace, `via`,
     * `cause` and every ex-data key -- because the throwable carries no `:status-code` and
     * `server.settings/hide-stacktraces` defaults to false. Measured on this route against a
     * live PostgreSQL instance whose app role had lost SELECT on `card_bookmark`: a 19 KB body
     * of 203 trace entries naming `card_bookmark`, `metabase.bookmarks.*`, `jakarta.servlet.*`
     * and the Exposed/PostgreSQL types on the Kotlin leg, and a 72 KB body additionally carrying
     * the generated SELECT, its bound arguments and the uncompiled HoneySQL map on the retained
     * leg. Both server logs held only `ERROR middleware.log :: GET /api/bookmark 500 ...` --
     * `log-api-call` wraps `respond` and sits OUTSIDE `catch-api-exceptions`
     * (`src/metabase/server/handler.clj:83-86`), so by the time it runs the throwable is already
     * a response map, and `api-exception-response` itself never logs. The diagnostics went to the
     * client and nowhere else.
     *
     * This boundary inverts that, for this route only: the client gets a stable generic body and
     * the throwable goes, exactly once, to the protected server log.
     *
     * ## Why it lives here and not in that middleware
     *
     * `api-exception-response` is the error path of EVERY endpoint in the product, and AAP 0.9.2's
     * verbatim MUST-preserve is "no change to any endpoint outside /api/bookmark"; AAP 0.10.2's
     * no-collateral-change gate admits the `backend` tree plus ten named files, and neither middleware
     * file is among them. A route-scoped wrapper is therefore the only correct shape, and it is
     * what the finding itself proposes.
     *
     * ## Why it wraps BOTH implementations
     *
     * The leak is inherited from the retained outer middleware rather than introduced by the port,
     * so it is present on the `-Dmb.bookmarks.impl=clojure` rollback leg too -- with a LARGER body,
     * because Toucan's ex-data adds `sql`, `args` and `uncompiled` and the `SQLException` defmethod
     * appends `sql-exception-chain` (`exceptions.clj:64-68`). Wrapping only the Kotlin arm would
     * fix the smaller half of one defect and make the two legs differ, which the differential
     * parity gate compares. `src/metabase/api_routes/routes.clj` therefore wraps each arm of the
     * rollback switch in its own boundary, and [implementation] is what tells the two apart in the
     * log.
     *
     * ## The OpenAPI wrapper is mandatory here for a second reason
     *
     * As in [ringHandler] the value returned must satisfy the host's `OpenAPISpec` protocol, since
     * `routes.common/+auth` is `wrap-middleware-for-open-api-spec-generation enforce-authentication`
     * and its specification function calls `open-api-spec` on the value the route map holds
     * (`src/metabase/api/routes/common.clj:15-22`), whose `Object` extension throws
     * (`src/metabase/api/open_api.clj:27-31`). But the document must ALSO be unchanged: this
     * boundary adds no path, no operation and no parameter. So the specification function is pure
     * DELEGATION -- `(open-api-spec <the wrapped handler> prefix)` -- which keeps the generated
     * artifact byte-identical for both legs and keeps `bun run generate-openapi` and
     * `lint-openapi`, which are blocking gates for the whole repository, answering exactly what
     * they answered before.
     *
     * ## What it does NOT do
     *
     * It sets no header, invents no status, touches no successful response and does not localize.
     * `wrap-streamed-json-response` serializes and labels the sanitized body and
     * `add-security-headers` runs outside `catch-api-exceptions`, so the ONLY observable change on
     * the wire is the entity of a 5xx. Dispatch stays synchronous on the calling thread: no
     * executor, no future, no queue (AAP 0.2.4, 0.7.3).
     *
     * ## Two consequences, recorded rather than discovered later
     *
     * Answering the sanitized 5xx through `respond` means the throwable no longer reaches
     * `catch-api-exceptions` for this route, so two things it does no longer happen HERE:
     *
     *  * `(analytics/inc! :metabase-api/unhandled-errors)`, which that middleware fires when the
     *    throwable carried no `:status-code` (`exceptions.clj:56-57`). It is not reproduced,
     *    deliberately: `metabase.analytics.core` is not on the narrow retained surface this module
     *    is permitted (AAP 0.5.2), and the failure is not lost -- it is now recorded at ERROR with
     *    its throwable and its stage, which is strictly more than the counter carried. The metric
     *    remains accurate for every other route.
     *  * The retained request log is UNAFFECTED, because `log-api-call` decides its level from the
     *    response status and still sees a 500 -- so `ERROR middleware.log :: GET /api/bookmark 500
     *    ...` continues to appear, now beside the record that names the cause.
     *
     * @param handler the Ring handler to guard: `ringHandler("/bookmark")` on the Kotlin arm, or
     *   `(api.macros/ns-handler 'metabase.bookmarks.api)` on the rollback arm. It must satisfy the
     *   host's `OpenAPISpec` protocol, because the returned wrapper's document delegates to it.
     * @param prefix the route-map key this boundary guards, `"/bookmark"` for this pilot. Recorded
     *   in the log so a record names the route without the reader inferring it from the URI.
     * @param implementation which implementation is behind the boundary -- `"kotlin"` or
     *   `"clojure"`. Free-form and recorded verbatim: it is a diagnostic label, not a switch.
     * @return the `handler-with-open-api-spec` wrapper around the guarded handler: a three-arity
     *   Ring handler that answers the host's documentation protocol by delegation.
     * @throws IllegalStateException if `metabase.api.open-api` cannot be loaded or its wrapper
     *   returns something other than an `IFn` -- the same failure [ringHandler] reports, for the
     *   same reason.
     */
    @JvmStatic
    public fun errorBoundary(handler: IFn, prefix: String, implementation: String): IFn {
        val wrapper: IFn = ClojureRuntime.fn(OPEN_API_NAMESPACE, HANDLER_WITH_OPEN_API_SPEC_VAR)
        val specFn: IFn = ClojureRuntime.fn(OPEN_API_NAMESPACE, OPEN_API_SPEC_VAR)
        val guarded = ErrorBoundaryHandler(handler, prefix, implementation)
        val wrapped: Any? = wrapper.invoke(guarded, DelegatingOpenApiSpecFunction(handler, specFn))
        return wrapped as? IFn
            ?: error(
                "$OPEN_API_NAMESPACE/$HANDLER_WITH_OPEN_API_SPEC_VAR returned " +
                    "${wrapped?.javaClass?.name ?: "nil"} rather than a Ring handler while building the " +
                    "\"$prefix\" error boundary. It is expected to return a HandlerWithOpenAPISpec, which " +
                    "implements clojure.lang.IFn; the retained definition must have changed shape.",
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
 * @property verifiedProvider the class name that was checked against the trust manifest when this
 *   value was built (QA finding S7-1). Carried rather than recomputed so the invariant travels with
 *   the value: anything that constructs a `DiscoveredModule` has to state which class it verified,
 *   and [ModuleDispatchHandler] re-checks the module against it before it will serve a request.
 */
private class DiscoveredModule(
    val loader: ModuleClassLoader,
    val module: ModuleHandler,
    val verifiedProvider: String,
)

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
        val selected: ModuleHandler = when (matches.size) {
            1 -> matches.single()
            0 -> error(noProviderMessage(artifact, candidates, moduleLoader))
            else -> error(ambiguousProviderMessage(artifact, matches))
        }
        verifyProviderIdentity(selected, artifact)
        return DiscoveredModule(moduleLoader, selected, selected.javaClass.name)
    }

    /**
     * Rejects a provider whose class is not the one this build recorded for [routePrefix] -- before
     * `init`, before any `handle`, and before the mount is remembered (QA finding S7-1).
     *
     * ### What this adds, and what it honestly does not
     *
     * Selection above is by [ModuleHandler.routePrefix] equality, which is a value the provider
     * itself supplies: any class that implements the SPI and claims `"/bookmark"` was mounted, which
     * is precisely what QA exploited -- their `qa.tamper.UnexpectedProvider` claimed the prefix and
     * answered HTTP 418. So the selected provider is checked against
     * `ModuleClassLoader.expectedProviderFor`, which reads the expected class out of the trust
     * manifest inside compat's own artifact.
     *
     * This is DEFENCE IN DEPTH and the ordering is worth being precise about, because overstating it
     * would be worse than omitting it: by the time `ServiceLoader` has handed back an instance, that
     * class has been loaded, linked and instantiated, so its static initialiser and constructor have
     * already run. The check that actually prevents a rogue provider from executing is the one
     * `ModuleClassLoader.validateArtifact` performs on the artifact's descriptor as inert zip text,
     * before any loader is given the jar. What THIS check adds is a second, independent gate on a
     * different path: it fails a mount even if the artifact-level check were bypassed or removed, it
     * covers the case where the recorded provider and the artifact's descriptor disagree, and it
     * stops `init` -- which builds a Spring context and takes a database connection -- from running
     * against a class the host did not expect.
     *
     * A [ModuleArtifactUntrustedException] rather than an `IllegalStateException`, so the failure
     * reads the same way at both layers and `RingEntryPointHandler` hands it to the host's `raise`
     * continuation with its cause intact.
     */
    private fun verifyProviderIdentity(selected: ModuleHandler, artifact: URL) {
        // A list, and in production a singleton: the trust manifest records one provider per module
        // key. Membership rather than equality is what keeps this correct for an artifact that
        // legitimately declares several handlers, without weakening the production case at all.
        val expected: List<String> = ModuleClassLoader.expectedProvidersFor(routePrefix)
        val actual: String = selected.javaClass.name
        if (actual in expected) {
            return
        }
        throw ModuleArtifactUntrustedException(
            "The provider claiming route prefix \"$routePrefix\" is $actual, and the provider(s) " +
                "this clojure-compat artifact records for that prefix are " +
                "${expected.joinToString().ifEmpty { "(none)" }}. THE MODULE HAS " +
                "NOT BEEN INITIALIZED: this runs before ModuleHandler.init and before any request is " +
                "dispatched, so no Spring context has been built and no database connection taken -- " +
                "but note that $actual has been loaded and constructed by ServiceLoader, because " +
                "selection by routePrefix requires an instance. The check that keeps an unexpected " +
                "provider from being loaded at all is the artifact-level descriptor comparison in " +
                "ModuleClassLoader, which reads the provider name out of the jar as text; this is the " +
                "second gate on the mount path. Artifact: $artifact. If the module's provider " +
                "descriptor has legitimately changed, republish the backend artifacts so the compat " +
                "trust manifest is regenerated from it: `bb backend-publish` " +
                "(cd backend && ./gradlew publishToMavenLocal)."
        )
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
            // The verified class name travels into the dispatch handler, which refuses to be
            // constructed around a module that is not it (QA finding S7-1).
            ModuleDispatchHandler(ready.loader, ready.module, ready.verifiedProvider),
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

    /**
     * No provider claimed the prefix: name what was asked for, and what was on offer.
     *
     * ### Why the empty case is not simply "declares no provider" (QA finding #7)
     *
     * It used to say exactly that, and it was wrong often enough to matter: a jar whose bytes are
     * corrupt answers every resource lookup empty, so `ServiceLoader` yields nothing and this message
     * blamed the module's provider registration for a bad write. The bytes are now validated when the
     * artifact is resolved -- `ModuleClassLoader` opens the jar, reads every entry and requires the
     * descriptor, throwing `ModuleArtifactCorruptException` if any of that fails -- so by the time
     * discovery runs, corruption has already been reported as corruption and cannot reach here.
     *
     * The empty case is therefore genuinely about registration, and the message says which of the two
     * registration faults it is: no descriptor entry visible through this loader at all, or a
     * descriptor that named no class this loader could instantiate. The descriptor lookup goes
     * through the module loader, so it reports what `ServiceLoader` itself would have seen.
     */
    private fun noProviderMessage(
        artifact: URL,
        candidates: List<ModuleHandler>,
        moduleLoader: ModuleClassLoader,
    ): String {
        val descriptor = "META-INF/services/${ModuleHandler::class.java.name}"
        val offered =
            if (candidates.isEmpty()) {
                val visible = moduleLoader.withContextClassLoader { moduleLoader.getResource(descriptor) }
                if (visible == null) {
                    "none, and the artifact declares no $descriptor visible through this loader. The " +
                        "jar itself was opened, read entry by entry and found intact when it was " +
                        "resolved -- a corrupt artifact fails earlier, with a " +
                        "${ModuleArtifactCorruptException::class.java.simpleName} naming the failing " +
                        "entry -- so this is a packaging fault: the module's own " +
                        "src/main/resources/$descriptor is missing from the shaded jar"
                } else {
                    "none, although $descriptor IS present at $visible. The descriptor named no class " +
                        "this loader could instantiate, so check that every line names a public " +
                        "implementing class with a no-argument constructor, packaged in this same jar"
                }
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
 * ## The provider identity is re-asserted where `handle` is called (QA finding S7-1)
 *
 * This class is the only thing that calls [ModuleHandler.handle], so the invariant "the module that
 * serves requests is the one the trust manifest names" is checked HERE as well as in
 * `ModuleMount.discover`, at construction: a `DiscoveredModule` cannot exist without a verified
 * class name, and this handler cannot exist around a module that is not it. That closes the mount
 * path against a future change that assembles a dispatch chain without going through discovery --
 * the class is constructible, so the guarantee belongs to it rather than to its current caller.
 *
 * It is checked once, at construction, and NOT per request: the module reference is a `val` on an
 * immutable object, so a per-request comparison would compare a field with itself and buy nothing
 * but the appearance of rigour. What a request is protected by is that this object could not have
 * been built around an unverified provider.
 *
 * @param loader the module's own child-first loader, installed as the context classloader for
 *   the duration of the module call.
 * @param module the discovered and initialized SPI implementation.
 * @param verifiedProvider the class name checked against the compat trust manifest during discovery.
 */
private class ModuleDispatchHandler(
    private val loader: ModuleClassLoader,
    private val module: ModuleHandler,
    verifiedProvider: String,
) : AFn() {

    init {
        val actual = module.javaClass.name
        if (actual != verifiedProvider) {
            throw ModuleArtifactUntrustedException(
                "Refusing to serve route prefix \"${module.routePrefix}\" from $actual: the provider " +
                    "verified against this clojure-compat artifact's trust manifest is " +
                    "$verifiedProvider. No request has been dispatched -- this is checked while the " +
                    "handler chain is built, before ModuleHandler.handle can be reached. A mismatch " +
                    "here means a dispatch chain was assembled around a module that discovery did not " +
                    "verify, which is a defect in this file rather than a tampered artifact; the " +
                    "artifact-level checks in ModuleClassLoader are what a tampered artifact fails."
            )
        }
    }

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
// The route error boundary: a sanitized 5xx for the client, the throwable for the protected log
//
// Everything below serves [RingEntryPoint.errorBoundary]. It is written against the retained
// middleware it stands in front of rather than against a general idea of error handling, so the
// branch selection here is a transcription of `api-exception-response`'s own
// (`src/metabase/server/middleware/exceptions.clj:29-68`) and each branch says which one it is.
// =================================================================================================

/**
 * The guarded handler: classify what the wrapped handler did, sanitize a 5xx, log it once.
 *
 * ## Shape
 *
 * `AFn` overriding `invoke(request, respond, raise)` and nothing else, exactly as
 * `MountingRingHandler` above and `ScopeGuard.GuardedHandler` do, and for the same reason: it is
 * the one arity the host calls (`src/metabase/api/util/handlers.clj:19-23`), and inheriting every
 * other arity from [AFn] means an unexpected one raises Clojure's own `ArityException` naming the
 * arity attempted rather than being served by a code path that never considered it.
 *
 * ## Per request, on the calling thread
 *
 * The two continuations are narrowed to [IFn] first -- by [ringContinuation], so a host that passed
 * something else is named rather than surfacing as a `ClassCastException` from inside the
 * interception -- and the delegate is then invoked with INTERCEPTING continuations. No executor, no
 * future, no queue: the whole boundary is one stack frame on the request thread, which AAP 0.7.3
 * requires of everything between the Ring handler and the module because the acting principal lives
 * in that thread's Clojure bindings.
 *
 * ## Three ways a request can fail, and two treatments
 *
 * A failure arrives as an intercepted `raise`, as a synchronous throw out of the delegate, or as a
 * response whose own `:status` is 5xx. The first two are treated IDENTICALLY -- the two legs deliver
 * the same failure differently (the retained handler throws `ex-info` synchronously and
 * `catch-uncaught-exceptions` converts it; `RingTypes.dispatch` calls `raise` directly), so treating
 * them differently would make the two legs diverge for a reason that has nothing to do with the
 * failure. See [GuardedExchange.failed] for the classification and [GuardedExchange.answer] for the
 * 5xx-response case.
 *
 * @param delegate the handler being guarded -- one of the two `/api/bookmark` implementations.
 * @param prefix the route-map key, recorded in every log record this boundary writes.
 * @param implementation `"kotlin"` or `"clojure"`, recorded for the same reason.
 */
private class ErrorBoundaryHandler(
    private val delegate: IFn,
    private val prefix: String,
    private val implementation: String,
) : AFn() {

    /**
     * Serves one request: `(handler request respond raise)`.
     *
     * Returns whatever the single invoked continuation returned -- the delegate's own return value
     * on the ordinary path, `respond`'s on the sanitize path, `raise`'s on the pass-through path.
     * The retained chain propagates that value outward and Metabase's test client takes the
     * outermost one AS the response (`test/metabase/test/http_client.clj:407`), so it is passed
     * through here rather than replaced.
     */
    @Suppress("TooGenericExceptionCaught")
    override fun invoke(request: Any?, respond: Any?, raise: Any?): Any? {
        val exchange = GuardedExchange(
            request = request,
            respondContinuation = ringContinuation(respond, ROLE_RESPOND),
            raiseContinuation = ringContinuation(raise, ROLE_RAISE),
            prefix = prefix,
            implementation = implementation,
        )
        return try {
            delegate.invoke(request, exchange.respond, exchange.raise)
        } catch (failure: Throwable) {
            // Deliberately broad, and identical to the intercepted-raise treatment: a handler that
            // throws synchronously has failed in exactly the way one that calls `raise` has, and the
            // retained wrappers catch `Throwable` here too -- `+check-superuser` is
            // `(catch Throwable e e)` then `(raise e)` (`src/metabase/api/common.clj:320-327`).
            // Narrowing to `Exception` would let an `Error` reach the retained middleware and be
            // rendered into the client's response with its whole stack trace, which is the defect
            // this class exists to close.
            exchange.failed(failure)
        }
    }

    /** Names the route and the implementation behind the boundary, for diagnostics and the REPL. */
    override fun toString(): String = "ErrorBoundary[$prefix -> $implementation]"
}

/**
 * The specification function for the boundary's wrapper: `(open-api-spec <wrapped handler> prefix)`.
 *
 * Pure delegation, and that is the whole point. The boundary contributes no path, no operation and
 * no parameter, so the document must be the wrapped handler's own -- unchanged for the Kotlin leg,
 * where it comes from the module through [OpenApiSpecFunction], and unchanged for the rollback leg,
 * where it comes from `defendpoint`'s own generator. Anything else here would alter a generated
 * artifact that two blocking repository gates lint (`bun run generate-openapi` and
 * `bun run lint-openapi`, `package.json:531-532`), for a wrapper that changes no endpoint.
 *
 * It is also the shape the retained tree uses for exactly this situation: a middleware wrapper that
 * changes no route answers `(fn [prefix] (open-api-spec handler prefix))` over the handler it wraps
 * -- `api/+check-superuser` (`src/metabase/api/common.clj:319-329`) and
 * `routes.common/wrap-middleware-for-open-api-spec-generation`
 * (`src/metabase/api/routes/common.clj:15-22`) both do precisely that.
 *
 * @param inner the handler whose document is answered. It must satisfy the host's `OpenAPISpec`
 *   protocol; a value that does not is reported by the host's own `Object` extension, naming the
 *   wrapper it should have been given (`src/metabase/api/open_api.clj:27-31`).
 * @param openApiSpecFn the resolved `metabase.api.open-api/open-api-spec`. Handed in by
 *   [RingEntryPoint.errorBoundary] rather than resolved here, because that is where the namespace
 *   name and the var name are declared and documented, one line away from the wrapper that consumes
 *   this function. `ClojureRuntime` memoizes the lookup either way, so nothing is repeated per call.
 */
private class DelegatingOpenApiSpecFunction(
    private val inner: IFn,
    private val openApiSpecFn: IFn,
) : AFn() {

    /**
     * Answers `(spec-fn prefix)` by asking [inner] for its own document at the same prefix.
     *
     * One-argument `invoke` only, matching what `HandlerWithOpenAPISpec` calls
     * (`src/metabase/api/open_api.clj:44-45`). The prefix arrives fully concatenated --
     * `"/api/bookmark"` -- and is passed through untouched, for the reason [OpenApiSpecFunction]
     * records: a document assembled from the wrong half would describe endpoints at an address that
     * does not exist, and would lint cleanly while doing it.
     */
    override fun invoke(prefix: Any?): Any? = openApiSpecFn.invoke(inner, prefix)

    /** Names what this function describes. */
    override fun toString(): String = "ErrorBoundaryOpenApiSpec[$inner]"
}

/**
 * One request's boundary state: the two host continuations, the request's identity, answered-once.
 *
 * A per-request object rather than fields on the handler, because the handler is shared by every
 * request on every thread and none of this is: the `answered` flag and the request description
 * belong to one exchange. It is constructed per request and discarded with it, which also means
 * nothing about a request is retained after it.
 *
 * ## `answered` is not a lock
 *
 * It records that the host has been given its one answer, and it exists for exactly one decision:
 * whether a failure arriving NOW arrives after the response has already left. A Ring handler must
 * invoke exactly one of the two continuations exactly once, and a `respond` followed by a second
 * answer corrupts a response the client is already receiving -- so a post-response failure is
 * logged and RETHROWN rather than sanitized into a second `respond`. It is an [AtomicBoolean]
 * because a delegate that hands work to another thread would otherwise make the flag a data race;
 * doing so is prohibited (AAP 0.7.3) and this is the cheap way to be correct if it ever happens.
 *
 * @param request the Ring request, read only for the log description and only through [RingTypes].
 * @param respondContinuation the host's success continuation, already narrowed to [IFn].
 * @param raiseContinuation the host's failure continuation, already narrowed to [IFn].
 * @param prefix the guarded route-map key.
 * @param implementation the label distinguishing the two implementations in the log.
 */
private class GuardedExchange(
    private val request: Any?,
    private val respondContinuation: IFn,
    private val raiseContinuation: IFn,
    private val prefix: String,
    private val implementation: String,
) {

    /** Set the moment the host is given its answer -- see the class note on why it is not a lock. */
    private val answered = AtomicBoolean(false)

    /** The `respond` the delegate sees: [answer] wrapped in the one arity Ring calls. */
    val respond: IFn = object : AFn() {
        override fun invoke(response: Any?): Any? = answer(response)
    }

    /** The `raise` the delegate sees: [failed] wrapped in the one arity Ring calls. */
    val raise: IFn = object : AFn() {
        override fun invoke(failure: Any?): Any? = raised(failure)
    }

    /**
     * A response from the delegate: sanitize a 5xx, pass everything else through untouched.
     *
     * The 5xx rule is deliberately narrow. `RingTypes.responseStatus` answers `null` for a `nil`
     * response -- which is a handler DECLINING the request, and must fall through to the host's own
     * 404 rather than become anything here -- and for a response that is not a map, and every 2xx,
     * 3xx and 4xx passes through as it stands. That last point is the contract half of this
     * boundary: the 400 `"Bookmark already exists"`, the validation 400 envelope, the permission
     * 403, the 404 and the two 204s are the frozen wire format of `/api/bookmark`, they are compared
     * byte-for-byte between the two legs by the differential parity gate, and this boundary must not
     * touch them.
     *
     * A 5xx is a different thing: none of the four operations has one in its contract, so a 5xx map
     * is a failure that reached the client as a response instead of as a throwable. The WHOLE map is
     * replaced rather than its `:body` updated, so that no `Content-Length` or `Content-Type`
     * computed for the original entity can survive next to a shorter one.
     */
    fun answer(response: Any?): Any? {
        val status: Int? = RingTypes.responseStatus(response)
        if (status == null || status < FIRST_SERVER_ERROR_STATUS) {
            answered.set(true)
            return respondContinuation.invoke(response)
        }
        val errorId = newErrorId()
        logProtectedFailure(describeFailure(STAGE_MODULE_RESPONSE, errorId, failure = null), throwable = null)
        answered.set(true)
        return respondContinuation.invoke(RingTypes.sanitizedErrorResponse(status, SANITIZED_MESSAGE, errorId))
    }

    /**
     * The intercepted `raise`, narrowed to a [Throwable] before classification.
     *
     * Ring's failure continuation is specified to receive a `Throwable`, and every caller in the
     * retained chain passes one. A value that is not one cannot be classified at all -- it has no
     * ex-data, no cause chain and no message -- so it is handed to the host untouched rather than
     * turned into a sanitized 500 that would hide the caller's bug behind this boundary's own body.
     */
    fun raised(failure: Any?): Any? =
        when (failure) {
            is Throwable -> failed(failure)
            else -> {
                answered.set(true)
                raiseContinuation.invoke(failure)
            }
        }

    /**
     * Classify one failure and either pass it through or sanitize it.
     *
     * ## After the response, nothing is answered
     *
     * A failure arriving once the host has its answer is a fault in the handler, not a response to
     * be produced: it is logged with its own stage so the record is unmistakable, and RETHROWN.
     * Sanitizing it would mean a second `respond` on a response already in flight.
     *
     * ## The classification, branch for branch
     *
     * The retained `api-exception-response` decides between four bodies and this decides between two
     * treatments, so the transcription is of its BRANCH SELECTION rather than of its bodies:
     *
     *  1. **A client disconnect passes through.** `EofException` has its own retained defmethod,
     *     which logs at INFO and answers 204 (`exceptions.clj:70-76`); a client that hung up must
     *     not become a logged 500. Matched by [isClientDisconnect].
     *  2. **A status other than 500 with no other ex-data passes through.** That is the retained
     *     first branch (`exceptions.clj:34-38`), whose body is the exception's own message as plain
     *     text -- the 404 `"Not found."` and the 403 `"You don't have permissions to do that."`
     *     among them. It discloses nothing and it is contract, so it must survive unchanged.
     *  3. **A status with a truthy `:errors` passes through.** The retained second branch
     *     (`:43-44`), whose body is the ex-data itself: the Malli validation envelope with its
     *     `errors` and `specific-errors` maps, which the frontend reads and the differential gate
     *     compares exactly.
     *  4. **Everything else is sanitized,** which is precisely the set the retained code renders
     *     with `Throwable->map`: no ex-data at all (the P6-1 case -- a `ServletException` wrapping an
     *     Exposed/JDBC failure, or a Toucan `SQLException` carrying `sql`, `args` and `uncompiled`),
     *     an explicit `:status-code 500`, or a 4xx carrying extra ex-data keys. The STATUS is
     *     preserved -- `(or status-code 500)`, as the retained code computes it -- so a 400 whose
     *     ex-data happened to carry an extra key stays a 400 and only its body changes.
     *
     * The two pass-through branches are what keep this boundary invisible to every contract-defined
     * response of the four operations; branch 4 is the one that closes the disclosure.
     *
     * @return whatever the invoked continuation returned.
     * @throws Throwable the original failure, when it arrived after the response.
     */
    fun failed(failure: Throwable): Any? {
        if (answered.get()) {
            logProtectedFailure(
                describeFailure(STAGE_AFTER_RESPONSE, newErrorId(), failure),
                failure,
            )
            throw failure
        }
        if (isClientDisconnect(failure)) {
            answered.set(true)
            return raiseContinuation.invoke(failure)
        }
        val sanitized: SanitizedFailure = sanitizationFor(failure)
            ?: run {
                answered.set(true)
                return raiseContinuation.invoke(failure)
            }
        val errorId = newErrorId()
        logProtectedFailure(describeFailure(STAGE_MODULE_DISPATCH, errorId, failure), failure)
        // Counted BEFORE the response, and only for the branch the retained middleware counts: the
        // boundary is now the last code to see this throwable, so a counter incremented after the
        // caller has been answered is a counter that a `respond` implementation could skip.
        if (sanitized.unhandled) {
            countUnhandledApiError()
        }
        answered.set(true)
        return respondContinuation.invoke(
            RingTypes.sanitizedErrorResponse(sanitized.status, SANITIZED_MESSAGE, errorId),
        )
    }

    /**
     * The log message for this exchange, built from the request and nothing else.
     *
     * The reads go through [RingTypes] -- the file that owns Ring maps -- and each is guarded,
     * because this runs while something has already failed and a reader that threw here would
     * replace the failure being reported with one of its own. `requestMethod` throws on a map with
     * no `:request-method`, which no served request is, so the guard is for a hand-built map rather
     * than for production.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun describeFailure(stage: String, errorId: String, failure: Throwable?): String {
        val method: String? = try {
            RingTypes.requestMethod(request)
        } catch (unreadable: Throwable) {
            null
        }
        val operation: String? = try {
            RingTypes.requestPathInfo(request)
        } catch (unreadable: Throwable) {
            null
        }
        return errorBoundaryLogMessage(
            prefix = prefix,
            implementation = implementation,
            stage = stage,
            method = method,
            uri = RingTypes.requestUri(request),
            operation = operation,
            errorId = errorId,
            failure = failure?.javaClass?.name,
        )
    }
}

/**
 * A fresh correlation identifier, shared by the client's body and the protected log record.
 *
 * A random UUID rather than a host request id, because the host exposes none to a mounted handler:
 * the retained request log identifies a call by method, path, status and duration
 * (`src/metabase/server/middleware/log.clj`) and puts no id in the request map. Inventing a tracing
 * requirement the host does not have would be worse than this: one value, generated where the two
 * outputs that must agree are both produced, and reported to the user so they can quote it.
 */
private fun newErrorId(): String = UUID.randomUUID().toString()

/**
 * True when [failure], or anything in its cause chain, is a Jetty `EofException`.
 *
 * ## Matched by NAME, deliberately
 *
 * `org.eclipse.jetty.io.EofException` is not on this module's compile classpath and must not be:
 * `backend/clojure-compat` declares Clojure and the Kotlin standard library and nothing else, and
 * adding a Jetty dependency to name one class in one comparison would put a servlet-adjacent
 * artifact on the parent classpath for a diagnostic. A string comparison against the fully-qualified
 * name has exactly the reach needed here.
 *
 * ## Why the whole chain
 *
 * The retained defmethod dispatches on the class of the throwable it is handed, so it only ever sees
 * a TOP-LEVEL `EofException`. A wrapped one -- a `ServletException` around a client disconnect, which
 * is what a framework in front of a module produces -- would fall to the `Throwable` method today.
 * Passing the whole chain through therefore preserves the retained outcome in both shapes rather
 * than sanitizing the wrapped one: the client has hung up, so no body reaches anybody, and turning
 * a disconnect into a logged 500 would fill the protected log with records for events that are not
 * failures. That trade is the reason this is a pass-through and not a fourth treatment.
 *
 * The walk is bounded and cycle-guarded: a self-referential cause is legal in the JVM and a naive
 * loop over one would not return.
 */
private fun isClientDisconnect(failure: Throwable): Boolean {
    var current: Throwable? = failure
    var depth = 0
    while (current != null && depth < MAX_CAUSE_DEPTH) {
        if (current.javaClass.name == JETTY_EOF_EXCEPTION) {
            return true
        }
        val cause = current.cause
        current = if (cause === current) null else cause
        depth += 1
    }
    return false
}

/**
 * The status to sanitize [failure] with, or `null` when it must pass through untouched.
 *
 * The transcription of `api-exception-response`'s branch selection; [GuardedExchange.failed]
 * documents each branch and why it is where it is. Three details of the retained code are reproduced
 * exactly rather than approximated:
 *
 *  * ex-data is `(ex-data e)`, i.e. the data of a `clojure.lang.IExceptionInfo` and `nil` for every
 *    other throwable -- which is what makes a plain `ServletException` or `SQLException` fall
 *    straight to the sanitize branch;
 *  * `other-info` is the ex-data less `:status-code`, `:schema`, `:type`, `:toucan2/context-trace`
 *    and `:metabase.util.log/context` -- the exact dissoc set at `exceptions.clj:32`. It is measured
 *    by COUNT rather than by building a map, because the only questions asked of it are "is it
 *    empty" and "does it carry `:errors`", and `IPersistentMap` answers both without an allocation;
 *  * `:errors` is tested for Clojure truth, not for presence, because `(:errors other-info)` is
 *    false for an explicit `nil` or `false` value. It is read off the FULL ex-data rather than off
 *    `other-info`, which is equivalent: `:errors` is not one of the five removed keys, so the two
 *    maps agree on it, and reading the full map avoids building the reduced one.
 */
private fun sanitizationFor(failure: Throwable): SanitizedFailure? {
    val data = (failure as? IExceptionInfo)?.data
        ?: return SanitizedFailure(DEFAULT_ERROR_STATUS, unhandled = true)
    val status: Int = (data.valAt(statusCodeKeyword.value) as? Number)?.toInt()
        ?: return SanitizedFailure(DEFAULT_ERROR_STATUS, unhandled = true)
    val removedKeys: Int = NON_DISCLOSING_EX_DATA_KEYS.value.count { key -> data.containsKey(key) }
    val otherInfoCount: Int = data.count() - removedKeys
    if (status != DEFAULT_ERROR_STATUS && otherInfoCount <= 0) {
        // Retained branch 1: a plain-text message body for a 404, a 403 and their kin.
        return null
    }
    if (isTruthy(data.valAt(errorsKeyword.value))) {
        // Retained branch 2: the validation envelope, returned as the ex-data itself.
        return null
    }
    return SanitizedFailure(status, unhandled = false)
}

/**
 * A failure the boundary answers itself: the status to answer with, and whether the retained code
 * would have counted it as UNHANDLED.
 *
 * @property status `(or status-code 500)`, so a `:status-code` the failure carried is preserved
 *   rather than flattened to 500 -- the boundary changes the entity, never the status.
 * @property unhandled true when the failure carried no `:status-code` at all, which is the exact
 *   condition on which `api-exception-response` increments `:metabase-api/unhandled-errors`
 *   (`src/metabase/server/middleware/exceptions.clj:58-59`). The boundary answers through `respond`,
 *   so that middleware never sees these failures and would silently stop counting them; [SanitizedFailure]
 *   carries the flag so [GuardedExchange.failed] can keep the counter honest. See
 *   [countUnhandledApiError] for why that matters more than it looks.
 */
private class SanitizedFailure(val status: Int, val unhandled: Boolean)

/** Clojure's notion of truth: everything except `nil` and `false`. */
private fun isTruthy(value: Any?): Boolean = value != null && value != false

/**
 * The one line the protected ERROR record carries, assembled from safe fields only.
 *
 * ## What is here, and why each field is
 *
 * P7-1's expected outcome is that the record "identifies the route, operation, bookmark module and a
 * safe failure stage/cause, ideally with a request/error identifier", so each of those is a field:
 * `stage` (`module-dispatch` for a raise or a synchronous throw, `module-response` for a 5xx a
 * handler returned, `module-dispatch-after-response` for a failure that arrived too late),
 * `implementation` (which of the two served the request), `route-prefix`, `method`, `uri`,
 * `operation` (the prefix-relative path, which is what identifies WHICH of the four endpoints), the
 * `error_id` the client was given, and the failure's CLASS NAME -- which is what makes the
 * `ExposedSQLException` / `PSQLException` search in P7-1's own reproduction steps find something.
 *
 * ## What is deliberately absent
 *
 * The query string, any header, the request body, the session key, and the throwable's own message.
 * The first four are the categories a protected log must not accumulate; the last is excluded
 * because a database failure's message legitimately contains SQL, and the throwable is passed to the
 * logger AS a throwable, so its message and stack trace land in the log record's own exception field
 * rather than in a line that also gets grepped, correlated and pasted into tickets.
 *
 * ## Log-forging defence
 *
 * `method`, `uri` and `operation` are client-controlled. Each is run through [logSafeValue], which
 * replaces control characters -- a newline in a URI would otherwise let a caller inject a whole
 * second log line -- and truncates. Jetty rejects such a request long before it reaches here; the
 * defence costs one pass over three short strings and removes the question.
 *
 * `internal` rather than private: it is a pure function of its arguments and it is unit-tested
 * directly, which is worth more than the one declaration's worth of encapsulation.
 */
internal fun errorBoundaryLogMessage(
    prefix: String,
    implementation: String,
    stage: String,
    method: String?,
    uri: String?,
    operation: String?,
    errorId: String,
    failure: String?,
): String =
    "Request failed inside the $prefix route error boundary: " +
        "stage=$stage " +
        "implementation=${logSafeValue(implementation)} " +
        "route-prefix=${logSafeValue(prefix)} " +
        "method=${logSafeValue(method)} " +
        "uri=${logSafeValue(uri)} " +
        "operation=${logSafeValue(operation)} " +
        "error_id=$errorId " +
        "failure=${logSafeValue(failure)}. " +
        outcomeSentence(stage)

/**
 * The closing sentence, which differs by stage because the OUTCOME differs by stage.
 *
 * Two of the three stages end with the client holding a sanitized entity. The third does not: a
 * failure that arrives after the host has already been answered is rethrown to the retained
 * `catch-uncaught-exceptions` (`src/metabase/server/middleware/exceptions.clj:88-104`) rather than
 * answered, because the response has left. Claiming a generic response in that record would send
 * whoever reads it looking for a 500 the client never received, so the record says what actually
 * happened instead. Worth the branch: a diagnostic that misdescribes its own outcome is the failure
 * mode P7-1 exists to close, in miniature.
 */
private fun outcomeSentence(stage: String): String =
    if (stage == STAGE_AFTER_RESPONSE) {
        "The host had already been answered, so this failure was re-thrown to the retained exception " +
            "middleware rather than answered here; the throwable is attached to this record."
    } else {
        "The client received a generic response; the throwable is attached to this record."
    }

/**
 * One field of the log line: control characters replaced, length bounded, absence named.
 *
 * `null` becomes the literal `unknown` rather than an empty field, so a record whose request could
 * not be read is still unambiguous -- an empty `method=` would read as a bug in the logging rather
 * than as a fact about the request.
 */
private fun logSafeValue(value: String?): String {
    if (value == null) {
        return UNKNOWN_FIELD
    }
    val bounded: String =
        if (value.length > MAX_LOGGED_FIELD_LENGTH) value.take(MAX_LOGGED_FIELD_LENGTH) + "..." else value
    return bounded.map { character -> if (character.isISOControl()) '?' else character }.joinToString("")
}

/**
 * Writes one ERROR record through the host's own logging, falling back to compat's [System.Logger].
 *
 * ## Why `clojure.tools.logging` and not this file's `System.Logger`
 *
 * The record has to land where an operator and the product itself already look: Metabase's Log4j 2
 * configuration, and with it the in-memory `metabase-appender` ring buffer that `/api/logger/logs`
 * serves (`src/metabase/logger/core.clj:52-83`). `System.Logger` would not get there. There is no
 * `log4j-jpl` and no `slf4j-jdk-platform-logging` on the host classpath and nothing sets
 * `java.util.logging.manager`, so a `System.Logger` call falls back to `java.util.logging` and out to
 * stderr -- outside the configured layout, outside the ring buffer, and arguably a second logging
 * provider on a checkpoint that verified there is exactly one. Going through
 * `clojure.tools.logging/log*` is byte-for-byte the path the retained request log itself uses:
 * `clojure.tools.logging.factory` is pinned to `impl/log4j2-factory` (`src/metabase/core/bootstrap.clj:28`,
 * `deps.edn:329`), so the event is a Log4j 2 event with the throwable attached, at logger
 * [ERROR_BOUNDARY_LOGGER] -- which inherits the `metabase` logger's level, INFO, in both
 * `resources/log4j2.xml` and `test_config/log4j2-test.xml`.
 *
 * `log*` is a public FUNCTION in tools.logging 1.3.0 with the arglist `[logger level throwable
 * message]`, which matters because everything else in that namespace is a MACRO and Kotlin can only
 * invoke an `IFn`. `impl/enabled?` is consulted first, exactly as the `log` macro does, so a
 * deployment that silenced this logger pays nothing.
 *
 * ## Nothing here may break the response path
 *
 * Logging is the second half of the fix, never a precondition of the first. Every resolution and
 * every call is inside a catch that falls back to compat's [System.Logger] at ERROR, so a host whose
 * logging namespaces cannot be loaded still gets a record somewhere and still gets the sanitized
 * response. And the handles are resolved LAZILY, on first use: this file is evaluated during the
 * release AOT sweep and by every build step that loads the route map, and nothing here may resolve a
 * Var or touch a logging provider at class-initialization time.
 *
 * @param message the assembled line -- see [errorBoundaryLogMessage] for what it may contain.
 * @param throwable the failure, attached to the record so its trace reaches the protected log and
 *   only the protected log. `null` for a 5xx a handler returned as a response, where there is none.
 */
@Suppress("TooGenericExceptionCaught")
private fun logProtectedFailure(message: String, throwable: Throwable?) {
    val logged: Boolean = try {
        clojureErrorLogger.value?.log(message, throwable) ?: false
    } catch (failure: Throwable) {
        // A logging failure must never become the request's failure. It is reported through the
        // fallback below, with the original message, so the record is not lost silently.
        logger.log(
            System.Logger.Level.DEBUG,
            "Could not write the error-boundary record through clojure.tools.logging; " +
                "falling back to System.Logger",
            failure,
        )
        false
    }
    if (!logged) {
        logger.log(System.Logger.Level.ERROR, message, throwable)
    }
}

/**
 * Increments the retained `:metabase-api/unhandled-errors` counter, exactly as the middleware the
 * boundary now answers ahead of would have.
 *
 * ## Why this exists at all
 *
 * `api-exception-response` counts an unhandled API failure before it builds a body
 * (`src/metabase/server/middleware/exceptions.clj:58-59`, `(when (nil? status-code) (analytics/inc!
 * :metabase-api/unhandled-errors))`). The boundary answers those failures through `respond`, so that
 * middleware never sees them -- and without this call the metric would simply stop moving for
 * `/api/bookmark`. That is a silent regression in exactly the domain P7-1 is about: an operator
 * alerting on unhandled API errors would see the route go quiet while it was failing, and the AAP's
 * fidelity mandate (0.2.4) admits no observable change here beyond the sanitized entity itself.
 *
 * ## Why calling it is safe on a failure path
 *
 * `metabase.analytics-interface.core/inc!` is total: it is `(when-let [r @reporter] (-inc! r metric
 * labels amount))` over a `defonce` atom whose initial value is a no-op reporter
 * (`src/metabase/analytics_interface/core.cljc:38-71`), so it neither throws nor blocks whether or
 * not the Prometheus server was started. The handles are resolved lazily -- nothing may load a
 * namespace during class initialization, per this file's header -- and every failure of the call
 * itself is swallowed to a DEBUG line: a broken counter must never turn a handled failure into an
 * unhandled one.
 */
@Suppress("TooGenericExceptionCaught")
private fun countUnhandledApiError() {
    try {
        unhandledErrorCounter.value?.invoke(unhandledErrorsMetric.value)
    } catch (failure: Throwable) {
        logger.log(
            System.Logger.Level.DEBUG,
            "Could not increment $ANALYTICS_NAMESPACE/$INC_VAR for " +
                "$UNHANDLED_ERRORS_METRIC_NAMESPACE/$UNHANDLED_ERRORS_METRIC_NAME; the sanitized " +
                "response is unaffected",
            failure,
        )
    }
}

/**
 * `metabase.analytics-interface.core/inc!`, resolved once and only when a failure first needs it.
 *
 * Nullable for the same reason [clojureErrorLogger] is: resolution may fail -- a host without the
 * analytics interface cannot happen in a Metabase JVM, since the very middleware this boundary
 * mirrors requires it -- and failing to count must not fail the request.
 */
private val unhandledErrorCounter: Lazy<IFn?> = lazy {
    @Suppress("TooGenericExceptionCaught")
    try {
        ClojureRuntime.fn(ANALYTICS_NAMESPACE, INC_VAR)
    } catch (failure: Throwable) {
        logger.log(
            System.Logger.Level.DEBUG,
            "Could not resolve $ANALYTICS_NAMESPACE/$INC_VAR; unhandled /api/bookmark failures will " +
                "not be counted",
            failure,
        )
        null
    }
}

/** `:metabase-api/unhandled-errors` -- the counter registered at `analytics/prometheus.clj:843`. */
private val unhandledErrorsMetric: Lazy<Any> = lazy {
    ClojureRuntime.keyword(UNHANDLED_ERRORS_METRIC_NAMESPACE, UNHANDLED_ERRORS_METRIC_NAME)
}

/**
 * The host's ERROR logger for this boundary, resolved once and only when first needed.
 *
 * `Lazy` for the class-initialization reason [logProtectedFailure] states, and nullable because
 * resolution is allowed to FAIL rather than propagate: the sanitized response is what the client is
 * waiting for, and a host without `clojure.tools.logging` -- which cannot happen in a Metabase JVM,
 * since Metabase itself logs through it -- must not turn a handled failure into an unhandled one.
 */
private val clojureErrorLogger: Lazy<ClojureErrorLogger?> = lazy { ClojureErrorLogger.resolve() }

/**
 * The four host handles one ERROR record needs, resolved together or not at all.
 *
 * Held as one immutable object so there is no half-resolved state to reason about: either every
 * handle is present and [log] can write, or [resolve] answered `null` and the caller uses its
 * fallback. The Log4j 2 logger obtained here stays valid across a configuration change -- Log4j 2
 * caches core loggers per context and re-points them on `updateLoggers()` -- so memoizing it does
 * not pin a stale level.
 *
 * @property logFn `clojure.tools.logging/log*`, `[logger level throwable message]`.
 * @property enabledFn `clojure.tools.logging.impl/enabled?`, `[logger level]`.
 * @property hostLogger the implementation logger for [ERROR_BOUNDARY_LOGGER].
 * @property errorLevel the `:error` keyword `log*` and `enabled?` both take.
 */
private class ClojureErrorLogger private constructor(
    private val logFn: IFn,
    private val enabledFn: IFn,
    private val hostLogger: Any,
    private val errorLevel: Any,
) {

    /**
     * Writes one record through the host, and answers whether the host HANDLED it.
     *
     * `true` in two cases, which the caller treats identically because both mean the record reached
     * its intended destination and the [System.Logger] fallback must not duplicate it: the event was
     * written, or the level is disabled -- a deployment that silenced this logger has decided that,
     * and it is not a failure. The level is consulted first exactly as tools.logging's own `log`
     * macro does, so a silenced logger costs one predicate rather than an event.
     *
     * A genuine failure -- a host whose logging shape has changed under us -- propagates out of here
     * as an exception, and [logProtectedFailure]'s catch is what turns that into the fallback. That
     * split is deliberate: this method does not decide policy, it reports what happened.
     */
    fun log(message: String, throwable: Throwable?): Boolean {
        if (!isTruthy(enabledFn.invoke(hostLogger, errorLevel))) {
            return true
        }
        logFn.invoke(hostLogger, errorLevel, throwable, message)
        return true
    }

    companion object {

        /**
         * Resolves the four handles, or answers `null` with a DEBUG note.
         *
         * The catch is broad because every failure here has the same remedy -- use the fallback --
         * and because the alternative is a logging problem propagating into a request that was
         * already being handled.
         */
        @Suppress("TooGenericExceptionCaught")
        fun resolve(): ClojureErrorLogger? =
            try {
                val factory: Any = ClojureRuntime.deref(TOOLS_LOGGING_NAMESPACE, LOGGER_FACTORY_VAR)
                    ?: error(
                        "$TOOLS_LOGGING_NAMESPACE/$LOGGER_FACTORY_VAR is nil, so no logger can be " +
                            "obtained. It is a `def` with a root value in tools.logging 1.3.0.",
                    )
                val getLogger: IFn = ClojureRuntime.fn(TOOLS_LOGGING_IMPL_NAMESPACE, GET_LOGGER_VAR)
                ClojureErrorLogger(
                    logFn = ClojureRuntime.fn(TOOLS_LOGGING_NAMESPACE, LOG_STAR_VAR),
                    enabledFn = ClojureRuntime.fn(TOOLS_LOGGING_IMPL_NAMESPACE, ENABLED_VAR),
                    hostLogger = getLogger.invoke(factory, ERROR_BOUNDARY_LOGGER)
                        ?: error(
                            "$TOOLS_LOGGING_IMPL_NAMESPACE/$GET_LOGGER_VAR returned nil for " +
                                "\"$ERROR_BOUNDARY_LOGGER\".",
                        ),
                    errorLevel = ClojureRuntime.keyword(null, ERROR_LEVEL_NAME),
                )
            } catch (failure: Throwable) {
                logger.log(
                    System.Logger.Level.DEBUG,
                    "Could not resolve the host's logging handles for \"$ERROR_BOUNDARY_LOGGER\"; " +
                        "error-boundary records will go to System.Logger instead",
                    failure,
                )
                null
            }
    }
}

// -------------------------------------------------------------------------------------------------
// The interned keys and the constants of the classification and the log line
// -------------------------------------------------------------------------------------------------

/** `:status-code` -- the one ex-data key the retained branch selection reads. */
private val statusCodeKeyword: Lazy<Any> = lazy { ClojureRuntime.keyword(null, "status-code") }

/** `:errors` -- present and truthy on the Malli validation envelope. */
private val errorsKeyword: Lazy<Any> = lazy { ClojureRuntime.keyword(null, "errors") }

/**
 * The five ex-data keys `api-exception-response` removes before asking whether anything is left
 * (`src/metabase/server/middleware/exceptions.clj:32`): `:status-code`, `:schema`, `:type`,
 * `:toucan2/context-trace` and `:metabase.util.log/context` -- the last written there as
 * `::log/context`, where `log` aliases `metabase.util.log`.
 *
 * They are the keys the retained code treats as NON-DISCLOSING infrastructure, which is why a
 * failure carrying only these plus a non-500 status is answered with its message as plain text.
 */
private val NON_DISCLOSING_EX_DATA_KEYS: Lazy<List<Any>> = lazy {
    listOf(
        statusCodeKeyword.value,
        ClojureRuntime.keyword(null, "schema"),
        ClojureRuntime.keyword(null, "type"),
        ClojureRuntime.keyword("toucan2", "context-trace"),
        ClojureRuntime.keyword("metabase.util.log", "context"),
    )
}

/**
 * The client-visible text, identical to the retained `hide-stacktraces` branch
 * (`src/metabase/server/middleware/exceptions.clj:46-49`).
 *
 * NOT localized, and that is a recorded consequence rather than an oversight. The retained branch
 * wraps the same words in `(tru ...)`, and `tru`/`deferred-tru` are MACROS -- Kotlin can invoke an
 * `IFn` and cannot expand a macro -- so reproducing the translation would need a new Clojure var on
 * the boundary's retained surface, which is a larger change than this defect warrants. The
 * consequence is that a non-English instance receives this one string in English on a 5xx; every
 * other body on the route, including all four contract-defined error bodies, keeps the retained
 * localization because this boundary passes them through untouched.
 */
private const val SANITIZED_MESSAGE: String = "Something went wrong"

/** The status a failure with no `:status-code` is answered with -- `(or status-code 500)`. */
private const val DEFAULT_ERROR_STATUS: Int = 500

/** The lowest status this boundary treats as a server failure when a handler RETURNS one. */
private const val FIRST_SERVER_ERROR_STATUS: Int = 500

/** A failure delivered through `raise`, or thrown synchronously, before any response. */
private const val STAGE_MODULE_DISPATCH: String = "module-dispatch"

/** A 5xx a handler returned as an ordinary response. */
private const val STAGE_MODULE_RESPONSE: String = "module-response"

/** A failure that arrived after the host had already been answered -- a handler fault. */
private const val STAGE_AFTER_RESPONSE: String = "module-dispatch-after-response"

/** What a log field reads when the request could not supply it. */
private const val UNKNOWN_FIELD: String = "unknown"

/** Longest client-controlled value written into the log line, before truncation. */
private const val MAX_LOGGED_FIELD_LENGTH: Int = 200

/** How far [isClientDisconnect] walks a cause chain before giving up. */
private const val MAX_CAUSE_DEPTH: Int = 32

/** Matched by name because Jetty is deliberately not on this module's compile classpath. */
private const val JETTY_EOF_EXCEPTION: String = "org.eclipse.jetty.io.EofException"

/** The logger name an operator greps for; a `metabase.` prefix so the host's level applies. */
private const val ERROR_BOUNDARY_LOGGER: String = "metabase.compat.error-boundary"

/** The host's logging namespaces and vars -- see [logProtectedFailure] for why these and no others. */
private const val TOOLS_LOGGING_NAMESPACE: String = "clojure.tools.logging"
private const val TOOLS_LOGGING_IMPL_NAMESPACE: String = "clojure.tools.logging.impl"
private const val LOGGER_FACTORY_VAR: String = "*logger-factory*"
private const val LOG_STAR_VAR: String = "log*"
private const val GET_LOGGER_VAR: String = "get-logger"
private const val ENABLED_VAR: String = "enabled?"
private const val ERROR_LEVEL_NAME: String = "error"

/**
 * The host's analytics interface -- see [countUnhandledApiError] for why the boundary touches it.
 *
 * The INTERFACE namespace deliberately, not `metabase.analytics.prometheus`: it is the total,
 * reporter-agnostic front door the retained middleware itself calls, and it no-ops when no reporter
 * is registered.
 */
private const val ANALYTICS_NAMESPACE: String = "metabase.analytics-interface.core"
private const val INC_VAR: String = "inc!"
private const val UNHANDLED_ERRORS_METRIC_NAMESPACE: String = "metabase-api"
private const val UNHANDLED_ERRORS_METRIC_NAME: String = "unhandled-errors"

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
