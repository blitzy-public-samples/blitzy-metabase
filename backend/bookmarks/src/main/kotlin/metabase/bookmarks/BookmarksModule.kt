/*
 * metabase.bookmarks.BookmarksModule
 *
 * The service-provider entry point of the ported `bookmarks` module: the one class the retained
 * host discovers, the owner of the module's Spring context, and the adapter that turns one host
 * request into one host response.
 *
 * WHAT THIS FILE IS
 * -------------------------------------------------------------------------------------------
 * The implementation of `metabase.compat.ModuleHandler` named by the module jar's provider
 * descriptor at `META-INF/services/metabase.compat.ModuleHandler`. AAP §0.5.1 states its whole
 * job in one line -- "`ModuleHandler` implementation: `routePrefix = "/bookmark"`, the four
 * `operations` entries, stores `HostServices`, owns context lifecycle and dispatch" -- and this
 * file does exactly that and nothing else. There is no business logic here: no SQL, no facade
 * call, no data-transfer mapping and no status-code decision. Those belong to the controller,
 * the service, the repositories and the exception handler, each of which this class reaches only
 * by having built the context they live in.
 *
 * SEAM POSITION (AAP §0.2.4)
 * -------------------------------------------------------------------------------------------
 * Four `metabase.compat` types are named below -- `ModuleHandler`, `HostServices`, `HostRequest`
 * and `HostResponse` -- and every one of them is on the eight-type SPI allow-list that
 * `backend/build.gradle.kts` enforces. No other compat type may appear, and the four host-adapter
 * classes a reader might reach for by name are exactly the ones that are forbidden: they are
 * compat internals, they are on this module's compile classpath because
 * `compileOnly(project(":clojure-compat"))` puts every compat class there, and they would compile
 * cleanly here. The gate is not the dependency declaration but the bytecode constant-pool check,
 * which reads compiled output and so catches an import, a fully-qualified reference, a local and a
 * method signature alike, plus a string-literal scan that closes reflective lookup by name.
 *
 * No retained-runtime type appears here either, in any form. That is a property of the SPI rather
 * than of this file's discipline: a `HostRequest` in and a `HostResponse` out is all that crosses,
 * so there is no host value here to hold (AAP §0.2.4, "no Clojure value crosses the seam").
 *
 * STANDARDS IN FORCE
 * -------------------------------------------------------------------------------------------
 * No user-specified rules were provided for this project -- `review_rules` reports exactly that --
 * so no rule governs this file, and its absence is not licence to lower the bar (AAP §0.8,
 * §0.11.2). What binds instead:
 *
 *  - AAP §0.9.2 MUST-NOT: do not break the public REST/OpenAPI contract for `/api/bookmark`. This
 *    class publishes the operation set the scope guard matches against and the OpenAPI fragment
 *    the documentation walk consumes, and it carries every response back untouched -- so all three
 *    of the ways that contract can be broken from here are addressed on the members below.
 *  - AAP §0.9.2 Interop Boundary: the module reaches retained code only through `BoundaryFacade`.
 *    This class does not call the facade at all; identity and authorization are the service
 *    layer's concern, and the facade arrives here only as an opaque member of [HostServices] on
 *    its way into the context.
 *  - AAP §0.2.4: one seam enforced on bytecode; no host value crosses it; the wire format and its
 *    security controls are frozen; synchronous dispatch only; no schema authority.
 *  - AAP §0.7.3: the acting principal lives in thread-local retained state, so dispatch is
 *    synchronous or it is wrong.
 *  - AAP §0.10: REST parity, Interop Boundary fidelity, a fully ported assertion set with CI
 *    green, and no collateral change.
 */

package metabase.bookmarks

import jakarta.servlet.ServletContext
import metabase.bookmarks.config.OpenApiDescriptors
import metabase.bookmarks.servlet.HostServletRequest
import metabase.bookmarks.servlet.HostServletResponse
import metabase.compat.HostRequest
import metabase.compat.HostResponse
import metabase.compat.HostServices
import metabase.compat.ModuleHandler
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.web.servlet.DispatcherServlet

/**
 * The `bookmarks` module, as the retained host sees it.
 *
 * One instance serves the whole process: the host's service loader constructs it, calls [init]
 * once, and then calls [handle] once per request for the life of the JVM. [openApiSpec] is driven
 * by documentation tooling rather than by traffic and is answered from static data at any point,
 * initialized or not.
 *
 * ## Why this is a `class` and not an `object`
 *
 * The host discovers implementations with `ServiceLoader.load(ModuleHandler::class.java, loader)`,
 * and the service loader instantiates a provider **reflectively, through a public no-argument
 * constructor**. A Kotlin `object` has a private constructor, so it would be found and then fail
 * to instantiate -- a failure that reports itself as a service-configuration error and says
 * nothing about the declaration that caused it. Hence a plain class with the implicit public
 * no-argument constructor, and hence also no constructor parameters: there is nowhere for the
 * service loader to get an argument from. Every dependency this class has arrives later, through
 * [init].
 *
 * ## The constructor does no work, deliberately
 *
 * The service loader instantiates **every** provider it finds while iterating, before any
 * [routePrefix] has been compared and long before [init] is called. So nothing here builds a
 * context, reads a resource, touches [HostServices] or opens a connection at construction time,
 * and there is no initializer block at all. The two properties below are assigned from companion
 * constants, which is the whole of what construction costs.
 *
 * ## [routePrefix] and [operations] are readable on an uninitialized instance
 *
 * Both are consumed *before* [init]: discovery reads [routePrefix] to choose between providers,
 * and the host's scope guard reads [operations] to decide which requests carry the authorization
 * scope check. Both are therefore constants -- not lazy values, not values derived from the
 * context, and not values that depend on anything a served request establishes.
 *
 * ## Threading
 *
 * [handle] runs concurrently on every host request thread that arrives, from the moment [init]
 * returns. The single piece of mutable state is the [ModuleRuntime] holder, published through one
 * `@Volatile` field written under [lifecycleLock]; every field inside the holder is a `val`
 * assigned before publication. Dispatch therefore reads one volatile reference and takes no lock:
 * a lock on the request path would serialize every `/api/bookmark` request in the host JVM for no
 * benefit, since nothing after initialization mutates.
 *
 * ## What this class refuses to do
 *
 * It does not reshape a response. It does not add, remove or rewrite a header. It does not
 * translate an exception. It does not hand work to another thread. Each of those refusals is
 * stated on the member it applies to, with the reason, because each of them is a way this pilot
 * could quietly break the frozen `/api/bookmark` contract while every test that exists still
 * passed.
 *
 * @see ModuleHandler for the frozen five-member contract this class implements.
 * @see BookmarksApplication for the Boot bootstrap [init] delegates the context to.
 */
class BookmarksModule : ModuleHandler {

    /**
     * Everything [init] establishes, in one immutable value published as a unit.
     *
     * A single holder rather than four independently volatile fields, so that a request thread
     * either sees a fully built runtime or sees none: with separate fields, a reader could observe
     * a non-null context beside a not-yet-written dispatcher and fail with a null-pointer
     * exception whose stack trace pointed at dispatch rather than at the race. Every member is a
     * `val`, so publishing the holder publishes its contents.
     */
    private class ModuleRuntime(
        /**
         * The host capabilities as handed in, kept because AAP §0.5.1 makes storing them part of
         * this class's job and because [init] compares against it to describe a duplicate call
         * precisely. Deliberately not unpacked here: the facade and the `DataSource` reach the
         * module's collaborators as Spring beans, through the context, and this class reads
         * neither.
         */
        val host: HostServices,
        /** The refreshed, verified Boot context. Never closed by this class while it is usable. */
        val context: ConfigurableApplicationContext,
        /** The sole initialized dispatcher, resolved once so no request performs a bean lookup. */
        val dispatcherServlet: DispatcherServlet,
        /**
         * The context the [dispatcherServlet] was initialized against, taken from its own
         * `ServletConfig`. Every request adapter is built against this instance, so a request sees
         * exactly the servlet context its handler was registered in.
         */
        val servletContext: ServletContext,
    )

    /** Guards [init] so that at most one context is ever built. Never held during dispatch. */
    private val lifecycleLock = Any()

    /**
     * The active runtime, or `null` until [init] has completed.
     *
     * `@Volatile` is what makes the write inside [lifecycleLock] visible to request threads that
     * never take that lock.
     */
    @Volatile
    private var runtime: ModuleRuntime? = null

    /**
     * `"/bookmark"`: where this module mounts, and the key the host discovers it by.
     *
     * Leading slash, no trailing slash, exactly one segment -- it must equal the route-map key the
     * host dispatches on (`src/metabase/api_routes/routes.clj:182`), because discovery is an
     * equality test against this value and a near-miss produces a "no provider" failure that
     * points nowhere near the typo.
     *
     * Not to be confused with the manifest key compat uses to locate this module's artifact, which
     * is the same name *without* the slash. That is compat's surface and it strips the slash from
     * this value itself; both forms are correct in their own place.
     */
    override val routePrefix: String = ROUTE_PREFIX

    /**
     * The four operations this module serves, each as `"<METHOD> <relative-path-pattern>"`.
     *
     * One entry per endpoint of the retained API namespace -- `:get "/"`, `:post "/:model/:id"`,
     * `:delete "/:model/:id"` and `:put "/ordering"` at lines 37, 48, 64 and 80 of
     * `src/metabase/bookmarks/api.clj`. Membership is what matters; order is not significant, and
     * the order used here is the retained source's so the two read side by side.
     *
     * ### What consumes it, and why the granularity is load-bearing
     *
     * `api.macros/defendpoint` does more than route: an endpoint declaring no `:scope` is wrapped
     * automatically with `ensure-scopes-checked` (`src/metabase/api/macros.clj:654,661`), which
     * stops a narrowly-scoped authorization token reaching an endpoint that never said which scope
     * it needs. None of the four retained endpoints declares a `:scope`, so all four carry that
     * protection today, and the host's `+auth` wrapper does not supply it. A handler mounted
     * without it would silently *lose* a security control -- which AAP §0.2.4 freezes along with
     * the wire format -- so compat's scope guard re-applies it from this list.
     *
     * It re-applies it **per matched operation**. The retained middleware runs only after an
     * operation has matched, so today a scoped token asking for an unknown path under the prefix,
     * or a known path with an unsupported method, falls through to the router's own not-found
     * answer rather than being refused for scope. The guard reproduces that by matching against
     * this list segment-wise and passing anything unmatched straight through to [handle], which is
     * why an entry omitted here is not merely undocumented: its endpoint quietly stops being
     * scope-checked, and an entry that is misspelled turns a legitimate 404 into a 403.
     *
     * Because unmatched requests arrive here rather than being answered by the guard, answering
     * them is this module's job -- and it is done by the ordinary dispatch route in [handle], not
     * by a special case. See that member.
     */
    override val operations: List<String> = OPERATIONS

    /**
     * The module's Spring context once [init] has run, or `null` before it -- visible to this
     * module's own tests and to nothing else.
     *
     * `internal`, so it is absent from the module's public surface and unreachable across the
     * seam: no compat type and no retained caller can see it, and it widens no SPI. It exists
     * because two obligations of AAP §0.10.3 are only checkable against the live context -- that
     * all four handler mappings resolve against the *relative* path form, asserted by interrogating
     * the handler mapping directly rather than inferred from a passing request, and that a second
     * [init] builds no second context. A test that had to build its own context to check either
     * would be checking a context this class did not create.
     *
     * Read-only on purpose. A setter would make the runtime replaceable from outside the lifecycle
     * this class owns, which is the one thing [lifecycleLock] exists to prevent.
     */
    internal val applicationContext: ConfigurableApplicationContext?
        get() = runtime?.context

    /**
     * Starts the module: build the context, resolve the dispatcher, publish both. Called once,
     * before the first [handle].
     *
     * ### This method is TOTAL -- it touches no database
     *
     * It opens no JDBC connection, runs no transaction and probes no schema, and neither does
     * anything it calls. That is a hard requirement rather than a preference, because the retained
     * route map reaches compat's entry point from an unconditional top-level definition that is
     * evaluated with no database present: during the release ahead-of-time compilation sweep,
     * before the uberjar-embedded module artifact even exists, and on the
     * `-Dmb.bookmarks.impl=clojure` rollback arm where this handler is never invoked at all. A
     * connection attempt here would turn each of those into a build or boot failure. Exposed's
     * `Database.connect` is lazy by design and belongs to the module's persistence configuration;
     * the `DataSource` this method receives is passed into the context untouched and is first asked
     * for a connection by a served request.
     *
     * Everything else *is* built eagerly, inside the context refresh: the whole object graph, the
     * handler mappings, the message converters, the validator and the exception resolvers. So the
     * first request pays no start-up cost, and a broken bean fails here -- at mount time, naming
     * itself -- rather than mid-request as a 500 on whichever endpoint touched it first.
     *
     * ### Idempotent, and once-only
     *
     * A second call is a no-op that logs at warning level rather than a second context. Calling
     * `init` twice is a host-side contract error, but the damage from quietly honouring it would be
     * severe and hard to attribute: two Boot contexts over one child class loader, two sets of
     * beans, and whichever the last write published serving traffic while the other stayed alive.
     * The message distinguishes a repeat call carrying the same [HostServices] from one carrying a
     * different instance, since the second means a caller genuinely tried to re-point the module.
     *
     * The guard is a plain monitor. No executor, no future, no double-checked locking dance: this
     * runs once per process, so the uncontended cost is irrelevant and the volatile read in
     * [handle] is what keeps dispatch lock-free.
     *
     * ### The thread context class loader is already correct
     *
     * Compat installs the module's child-first loader as the thread context class loader around
     * this call and restores it afterwards, and [BookmarksApplication.start] installs it again
     * around construction and refresh for callers that do not. Neither is assumed here: the loader
     * this method *passes* is taken from this class, which is the one loader guaranteed to be the
     * module's own.
     *
     * @param host the boundary facade and the application-database `DataSource`. Stored, and passed
     *   into the context as a pre-registered singleton; neither member is read here.
     * @throws IllegalStateException if the context refreshes into a state that cannot serve a
     *   request. Reported by [BookmarksApplication.start] for the two start-up invariants it owns,
     *   and by [resolveDispatcherServlet] for the dispatcher this class must hold.
     */
    override fun init(host: HostServices) {
        synchronized(lifecycleLock) {
            val started = runtime
            if (started != null) {
                LOGGER.warn(
                    "ModuleHandler.init was called again for {} and has been ignored; the module was already " +
                        "started and its contract is exactly one init before the first handle. The repeat call " +
                        "carried {} HostServices instance. The running context is unchanged.",
                    ROUTE_PREFIX,
                    if (started.host === host) "the same" else "a DIFFERENT",
                )
                return
            }
            runtime = bootstrap(host)
        }
    }

    /**
     * Answers one request: adapt, dispatch synchronously, carry the result back verbatim.
     *
     * ### Synchronous dispatch, on the calling thread (AAP §0.2.4, §0.7.3)
     *
     * `service` is invoked on the thread the host is already executing, and this method returns on
     * it. No executor, asynchronous servlet, future or thread pool may be introduced between the
     * host's handler and the controller. The reason belongs here rather than in a design note
     * because handing the work to another thread compiles cleanly, throws nothing, and answers
     * *wrongly*: the acting principal is not an argument but thread-local retained state, bound for
     * this request on this thread by the session middleware, and the permission machinery behind
     * the facade reads it from there. On a pooled thread those bindings are absent, so the facade
     * sees the unbound defaults and decides against the wrong principal -- reported as a plausible
     * 403 or, worse, as a success.
     *
     * ### The path arriving here is already prefix-relative (AAP §0.7.4)
     *
     * The host's route map dispatches on the first path segment and rewrites the remainder onto the
     * request before calling the mounted handler (`src/metabase/api/util/handlers.clj:12-25`), so
     * [HostRequest.pathInfo] is `"/"`, `"/card/42"` or `"/ordering"`. It is passed to the request
     * adapter unchanged; nothing here re-prefixes, trims or normalizes it. Handler mappings are
     * written against that same relative form, and getting it wrong is expensive precisely because
     * it is quiet: nothing throws, no mapping reports itself unused, and every endpoint simply
     * answers 404.
     *
     * ### The response is carried, never corrected
     *
     * The status, the headers and the body are whatever [HostServletResponse.toHostResponse]
     * produced. Nothing here adds, removes, renames or rewrites a header; nothing injects a
     * content type; nothing normalizes an empty body into `null` or `null` into an empty body. Each
     * of those would break a frozen part of the wire format:
     *
     *  - The retained fallback labels a body it did not serialize `application/json; charset=utf-8`
     *    unless the body is a string (`src/metabase/server/middleware/misc.clj:36-40`), and this
     *    module answers with bytes -- never a string. So the `text/plain` on the status-only error
     *    bodies has to be set inside the module and has to survive this method untouched.
     *  - `null` and an empty array are different responses. The two 204 paths -- `DELETE` and
     *    `PUT /ordering`, both returning `api/generic-204-no-content`, which is
     *    `{:status 204, :body nil}` (`src/metabase/api/common.clj:310-312`) -- must carry no body at
     *    all, because the frontend client treats a returned entity as a bookmark and would build a
     *    cache tag from it. An empty JSON array, by contrast, is a real two-byte body.
     *
     * ### An unmatched path or method is answered by the dispatch route
     *
     * Compat's scope guard passes anything that matches no published operation straight through to
     * this method, so this module answers it -- and does so through the ordinary dispatch route,
     * from the framework's own no-handler and unsupported-method resolution. There is deliberately
     * no special case here: a hand-written status would be a second, untested answer for the paths
     * the retained router already has an answer for.
     *
     * ### An escaping exception is left to escape
     *
     * The module's own exception handling maps every outcome the endpoints produce. Anything that
     * escapes it escapes this method too, so compat can hand it to the host's Ring error channel.
     * Catching it here to synthesize a 500 would replace the host's error response -- the one the
     * differential parity suite compares against -- with a different one, and would swallow the
     * stack trace that explains it.
     *
     * @param request the inbound request; single-use, and its body is readable once.
     * @return the response exactly as the module produced it.
     * @throws IllegalStateException if called before [init]. Deliberately not a lazy
     *   initialization: building the context on a request thread would start the module at an
     *   unpredictable moment, under whichever bindings that request happened to carry.
     */
    override fun handle(request: HostRequest): HostResponse {
        val active = runtime ?: throw IllegalStateException(
            "The bookmarks module received a request for '${request.method} ${request.pathInfo}' before " +
                "ModuleHandler.init was called, so it has no Spring context to dispatch into. The contract is " +
                "exactly one init, completed before the first handle; the module deliberately does not " +
                "initialize itself on a request thread."
        )
        val servletRequest = HostServletRequest(request, active.servletContext)
        val servletResponse = HostServletResponse()
        active.dispatcherServlet.service(servletRequest, servletResponse)
        return servletResponse.toHostResponse()
    }

    /**
     * Describes this module's three paths and four operations as an OpenAPI fragment.
     *
     * ### Total, and independent of [init]
     *
     * Answered from static descriptors, so it needs no context, no database and no [HostServices],
     * and it is safe to call repeatedly, concurrently, and before the module has ever been
     * initialized. That is not defensive: the host's documentation protocol is extended to `Object`
     * with a throw (`src/metabase/api/open_api.clj:27-31`) and the root document generator walks
     * *every* handler in the route map, so a handler that could not answer would not merely omit
     * its own paths -- it would make `GET /api/docs/openapi.json` throw and break the blocking
     * `generate-openapi` and `lint-openapi` scripts for the whole repository. Generation runs from
     * `clojure -M:run:ee generate-openapi-spec`, in a process that has served no request.
     *
     * ### `paths` is the only top-level key
     *
     * The descriptors' `contribution` is returned as it stands and is *not* wrapped again. Two
     * consequences make that the right shape rather than a convenience. It matches what the
     * retained generator produces for this namespace, whose schemas are all inline, so its
     * `components` branch is empty. And the host merges every handler's fragment into a sorted map
     * (`src/metabase/api/util/handlers.clj:27-38`), which requires the contributed root keys to be
     * mutually comparable -- one key trivially is.
     *
     * ### Plain data, plain string keys
     *
     * A nested tree of maps, lists, strings, numbers and booleans, with `String` keys throughout.
     * Nothing here converts a key or a value into a retained-runtime representation: which keys and
     * which *values* become keywords on the host's side is compat's concern, its conversion is
     * position-aware, and a module that pre-converted anything would corrupt it.
     *
     * @param prefix the fully concatenated mount point, `"/api/bookmark"` in production -- the
     *   generator accumulates prefixes as it descends the route map. Passed straight through so the
     *   documented paths are built from where the module is actually mounted; a hard-coded prefix
     *   here would describe endpoints at an address that does not exist, and would lint cleanly
     *   while doing it.
     * @return the fragment for this module's operations: three paths, four operations, and the four
     *   unchanged operation identifiers `get-api-bookmark`, `put-api-bookmark-ordering`,
     *   `post-api-bookmark-model-id` and `delete-api-bookmark-model-id`.
     */
    override fun openApiSpec(prefix: String): Map<String, Any?> = OpenApiDescriptors.contribution(prefix)

    /**
     * Builds the context and the runtime holder, or leaves nothing behind.
     *
     * The context is closed on a post-refresh failure because the caller never receives a handle to
     * it: [init] rethrows, [runtime] stays `null`, and a refreshed-but-unreachable context would
     * otherwise keep its beans and its class loader alive for the life of the process. This is the
     * only place this class closes a context, and it is not a shutdown path -- a *usable* context's
     * lifetime is the host process's lifetime, the SPI has no shutdown member to close it from, and
     * the bootstrap deliberately registers no shutdown hook so that nothing this module owns can
     * close it at a moment the host did not choose.
     *
     * A close that itself fails is logged and dropped, so a secondary fault cannot mask the primary
     * diagnostic.
     */
    private fun bootstrap(host: HostServices): ModuleRuntime {
        val moduleLoader = moduleClassLoader()
        LOGGER.info(
            "Starting the bookmarks module for prefix {} with class loader {}.",
            ROUTE_PREFIX,
            moduleLoader,
        )
        val context = BookmarksApplication.start(host, moduleLoader)
        return runCatching { runtimeFrom(host, context) }
            .onSuccess {
                LOGGER.info("The bookmarks module is ready to serve {} operation(s).", OPERATIONS.size)
            }
            .getOrElse { failure ->
                runCatching { context.close() }.onFailure { closeFailure ->
                    LOGGER.warn(
                        "The bookmarks module context could not be closed after a failed start; the original " +
                            "failure follows.",
                        closeFailure,
                    )
                }
                throw failure
            }
    }

    /**
     * Assembles the runtime holder from a refreshed context: one dispatcher lookup, one servlet
     * context read, both verified.
     *
     * Separated from [bootstrap] so that everything which can fail *after* a successful refresh is
     * in one expression, which is what lets that method close the context on any of those failures
     * without repeating itself.
     */
    private fun runtimeFrom(host: HostServices, context: ConfigurableApplicationContext): ModuleRuntime {
        val dispatcherServlet = resolveDispatcherServlet(context)
        return ModuleRuntime(host, context, dispatcherServlet, servletContextOf(dispatcherServlet))
    }

    /**
     * Resolves the one `DispatcherServlet` this module dispatches into, and proves it is usable.
     *
     * Resolved once, here, rather than per request: a bean lookup on the request path would add
     * work to every request to answer a question whose answer cannot change.
     *
     * Both conditions are checked even though [BookmarksApplication] verifies them as its own
     * start-up invariants, because this is the class that dereferences the result -- and the failure
     * this guards against is the single most likely obscure one in the design. In a real container,
     * `addServlet` plus a non-negative load-on-startup is what calls `Servlet.init`; a stub context
     * does not, and Boot's default load-on-startup is negative, so the initialization is performed
     * in exactly one place and a regression there would leave a `DispatcherServlet` with no handler
     * mappings, no message converters and no exception resolvers. That servlet does not fail at
     * start-up: it answers the first real request with a 404 or a 500 and sends the reader looking
     * at the controller. Failing loudly at mount time, naming the servlet and the reason, is worth
     * the duplicated check.
     */
    private fun resolveDispatcherServlet(context: ConfigurableApplicationContext): DispatcherServlet {
        val servlets = context.getBeansOfType(DispatcherServlet::class.java)
        val sole = servlets.entries.singleOrNull()
            ?: throw IllegalStateException(
                "The bookmarks module context defines ${servlets.size} DispatcherServlet bean(s) " +
                    "(${servlets.keys.sorted().joinToString().ifEmpty { "none" }}); exactly one must be defined, " +
                    "or nothing can route an /api/bookmark request. This is a wiring fault in " +
                    "backend/bookmarks, not a request-time error."
            )
        if (sole.value.servletConfig == null) {
            throw IllegalStateException(
                "The bookmarks module's DispatcherServlet bean '${sole.key}' has no ServletConfig, so " +
                    "Servlet.init was never called on it. It would answer the first request with no handler " +
                    "mappings, no message converters and no exception resolvers. This is a wiring fault in " +
                    "backend/bookmarks, not a request-time error."
            )
        }
        return sole.value
    }

    /**
     * The servlet context the dispatcher was initialized against, taken from its own
     * `ServletConfig`.
     *
     * Read from the servlet rather than from the application context so that the request adapter is
     * built against exactly the context the handler was registered in -- the two are the same
     * object in a correctly started module, and taking the one the servlet itself reports is what
     * makes that a fact rather than an assumption. [resolveDispatcherServlet] has already rejected a
     * missing `ServletConfig` with a diagnostic, so the failure here is only reachable if a
     * configuration reported one without a context; it is still reported rather than allowed to
     * surface as a null-pointer exception on the first request.
     */
    private fun servletContextOf(dispatcherServlet: DispatcherServlet): ServletContext =
        dispatcherServlet.servletConfig?.servletContext
            ?: throw IllegalStateException(
                "The bookmarks module's DispatcherServlet reports no ServletContext, so no request adapter can " +
                    "be built for it. This is a wiring fault in backend/bookmarks, not a request-time error."
            )

    /**
     * This module's own class loader.
     *
     * This class is loaded *by* the child-first module loader -- the service loader that constructed
     * it was given that loader -- so its own loader *is* the module loader, with no lookup and no
     * reference to a host-adapter internal, which the seam forbids naming from here in any case.
     * Under a Gradle unit-test run the same expression yields the ordinary test loader, which is
     * the correct answer there for the same reason.
     *
     * Deliberately never the thread context class loader: a host request thread arrives carrying
     * the **parent** loader, so reading it here would build a context that cannot see its own
     * resources -- and would do it intermittently, depending on which thread called.
     *
     * The fallback covers only the specified case of a class defined by the bootstrap loader, for
     * which `getClassLoader()` returns `null`.
     */
    private fun moduleClassLoader(): ClassLoader =
        BookmarksModule::class.java.classLoader ?: ClassLoader.getSystemClassLoader()

    private companion object {

        /**
         * The mount point and discovery key, as a compile-time constant so the value discovery
         * compares against cannot be computed.
         */
        const val ROUTE_PREFIX: String = "/bookmark"

        /**
         * The published operation set, in the order the retained namespace declares its endpoints.
         *
         * A companion `val` so one immutable list is shared by every instance and is fully
         * constructed before any instance exists -- which is what makes [operations] readable on a
         * freshly constructed, uninitialized provider.
         */
        val OPERATIONS: List<String> = listOf(
            "GET /",
            "POST /{model}/{id}",
            "DELETE /{model}/{id}",
            "PUT /ordering",
        )

        /**
         * The module's logger.
         *
         * SLF4J only, and no logging backend anywhere in this module: `org.slf4j.**` delegates
         * parent-first, so these records reach the host's own logging provider and appear in its
         * output rather than in a second, private one.
         */
        val LOGGER: Logger = LoggerFactory.getLogger(BookmarksModule::class.java)
    }
}
