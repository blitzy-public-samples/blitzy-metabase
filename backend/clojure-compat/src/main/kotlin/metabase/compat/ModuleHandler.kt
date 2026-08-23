/*
 * metabase.compat.ModuleHandler
 *
 * The service-provider interface of the whole port: the contract a ported Kotlin module
 * implements, and the only thing the retained host knows about it.
 *
 * WHAT THIS FILE IS
 * -------------------------------------------------------------------------------------
 * Five members and no implementation. Everything the host asks of a ported module is stated
 * here -- where it mounts, which operations it serves, how it starts, how it answers one
 * request, and how it describes itself to the API documentation -- and nothing else about the
 * module is visible to the host at all. `RingEntryPoint` holds a reference of this type and
 * calls nothing but these five members. That is why compat never names a module type, and it
 * is what makes the scaffolding-reuse claim honest: a second ported module is one
 * `include(...)` line, one `modules.properties` line and one implementation of these five
 * members, with no edit here (AAP 0.4.5, 0.5.2, 0.9.1.3).
 *
 * TWO CONSTRAINTS THAT ARE CONTRACTUAL RATHER THAN STYLISTIC
 * -------------------------------------------------------------------------------------
 *   1. THE SIGNATURE BELOW IS FROZEN. This is the first of the EIGHT SPI types of
 *      `metabase.compat` -- ModuleHandler, HostServices, HostRequest, HostResponse,
 *      BoundaryFacade, TargetKind, AccessResult and ContentCheck (AAP 0.2.4, 0.4.5).
 *      `backend/build.gradle.kts` reads the constant pool of every class a ported module
 *      compiles and fails THAT module's build on any `metabase.compat` reference outside
 *      those eight names, and the ported module implements these five members by name. So a
 *      rename, a reorder, a retype or an ADDED member is not a local edit: it breaks a
 *      different module's build, and every future module inherits the addition. It also
 *      perturbs the content-derived publication version the root build computes by hashing
 *      this tree's sources -- a string written literally into `deps.edn` and re-checked in
 *      CI -- so even a cosmetic rewrite has a cost outside this directory (AAP 0.6.3).
 *   2. THIS FILE NAMES NO HOST-RUNTIME TYPE. Exactly five sources in this package may hold
 *      them -- ClojureRuntime, RingTypes, BoundaryFacadeImpl, RingEntryPoint and ScopeGuard
 *      (AAP 0.4.1) -- and this is not one of them. Hence zero imports: [HostServices],
 *      [HostRequest] and [HostResponse] are same-package, and `List` and `Map` are Kotlin's
 *      own. No Spring, servlet, persistence or JSON type appears either; none is on this
 *      module's compile classpath, so none could compile here even if it were wanted. The
 *      servlet adapters deliberately live in the ported module, both because the seam rule
 *      keeps servlet types out of compat and because the servlet API the module compiles
 *      against exists only inside its child loader (AAP 0.4.5).
 *
 * A lapse on the second point would be more damaging here than anywhere else in the package,
 * because this interface is loaded PARENT-FIRST and has to resolve to a single class on both
 * sides of the loader boundary -- see the interface documentation below.
 *
 * No user-specified rules were provided for this project -- `review_rules` reports exactly
 * that -- so no rule governs this file, and its absence is not licence to lower the bar. What
 * binds instead is the AAP: 0.9.2's verbatim Interop Boundary clause and its MUST-NOT on
 * breaking the public REST/OpenAPI contract for `/api/bookmark` (which [openApiSpec] is the
 * mechanism for honouring), 0.2.4's one-seam rule and its prohibitions on a host value
 * crossing the seam and on asynchronous dispatch, and the fidelity gates of 0.10 -- where
 * `RingEntryPointTest` asserts keyed discovery and per-operation scope rejection, and
 * `ModulePackagingTest` discovers a provider through this interface across two shaded jars
 * and asserts loader isolation.
 */

package metabase.compat

/**
 * A ported module, as the retained host sees it.
 *
 * One implementation per ported module, discovered at runtime and mounted behind the host's
 * existing route prefix, authentication wrapper and OAuth scope check. The host asks it five
 * questions and asks it nothing else.
 *
 * ## Direction of dependency
 *
 * One way, at compile time and at runtime: the ported module depends on `clojure-compat`, and
 * `clojure-compat` never names a type belonging to a ported module. The module implements
 * this interface, receives [HostServices] through [init], and answers with [HostResponse]
 * values; compat performs discovery, converts the host's own request representation into
 * [HostRequest], applies the scope guard and attaches the OpenAPI description. Nothing in
 * this package imports anything from a module, so adding a module cannot break compat, and
 * compat has no module-shaped hole to fill in (AAP 0.5.2).
 *
 * ## Discovery
 *
 * Implementations are found with the JDK's own service loader, over the module's own
 * classloader:
 *
 * ```
 * ServiceLoader.load(ModuleHandler::class.java, moduleLoader)
 *     .first { it.routePrefix == "/bookmark" }
 * ```
 *
 * Three obligations follow, and each of them is a silent failure when it is missed:
 *
 *  - **The module jar must carry a provider descriptor.** A resource at
 *    `META-INF/services/metabase.compat.ModuleHandler`, whose single line is the
 *    fully-qualified name of the implementing class. Without it the service loader finds
 *    nothing at all -- no error, an empty iterator -- and the mount fails with a message
 *    about a missing provider rather than about a missing file.
 *  - **The implementation needs a public no-argument constructor.** The service loader
 *    instantiates it reflectively, so constructor injection is not available at this one
 *    point; every dependency a module has arrives later, through [init].
 *  - **One child-first loader per artifact.** The loader passed above is built over exactly
 *    one shaded module jar, never over several: a shared loader would merge two modules'
 *    private framework graphs and let one module's library versions decide the other's
 *    behaviour. Selecting on [routePrefix] is what lets two modules coexist unambiguously
 *    (AAP 0.4.4, 0.9.1.3).
 *
 * ## This interface must resolve to ONE class
 *
 * `metabase.compat.**` is on the PARENT-FIRST half of the loader's delegation table
 * (AAP 0.4.4), and that placement is what makes service loading work at all. The classic
 * service-provider failure is the interface being loaded twice -- once by the host, once from
 * a copy inside the module jar -- after which the two are unrelated types that print with the
 * same name: `ServiceLoader.load` reports no provider, or a cast of the found provider throws
 * `ClassCastException` with a message that looks like a contradiction. So this interface, like
 * the rest of the eight, is resolved from the parent on both sides, and is deliberately NOT
 * shaded into a module jar -- which is why a ported module depends on `clojure-compat` at
 * compile time only. `ModuleClassLoaderTest` asserts the property directly: the name resolves
 * to the same `Class` object from the host loader and from the module loader.
 *
 * ## Lifecycle
 *
 * Instantiated once by the service loader, then [init] exactly once, then [handle] once per
 * request for the life of the process. [openApiSpec] is driven by documentation generation
 * rather than by traffic, so it may be asked at any point after discovery -- see its own
 * documentation for the consequence. There is deliberately no shutdown member: the module's
 * lifetime is the host process's lifetime, a sixth member would break the frozen signature,
 * and a disposal hook nothing calls is worse than none at all.
 *
 * ## Threading
 *
 * One instance serves every request, concurrently, on whichever host request threads arrive.
 * An implementation must therefore be thread-safe once [init] has returned: publish
 * everything it needs during [init] and treat it as read-only afterwards. It must NOT hand
 * request handling to a thread of its own -- [handle] states that prohibition and the reason
 * for it.
 *
 * @see HostServices for the two capabilities a module receives at [init].
 * @see HostRequest for the inbound half of the request contract, including relative paths.
 * @see HostResponse for the outbound half, including the no-entity `204` case.
 */
interface ModuleHandler {

    /**
     * Where this module mounts, and the key it is discovered by: `"/bookmark"` for this pilot.
     *
     * LEADING SLASH, NO TRAILING SLASH, EXACTLY ONE SEGMENT. The value must equal the key the
     * host's route map uses for the module -- `"/bookmark"` at
     * `src/metabase/api_routes/routes.clj:182` -- because the host dispatches on the first path
     * segment and `RingEntryPoint.ringHandler(prefix)` is given that same string. Discovery is
     * an equality test against this property, so `"bookmark"`, `"/bookmark/"` or
     * `"/api/bookmark"` all fail to match a correctly mounted module and produce a
     * "no provider" failure at mount time rather than anything that points at the typo.
     *
     * The value must be a constant: it is read during discovery, before [init], so it cannot
     * depend on configuration, on injected state, or on anything a served request establishes.
     *
     * ### The related convention worth knowing before it bites
     *
     * The `metabase/compat/modules.properties` resource -- the manifest that maps a module to
     * the Maven coordinate of its shaded jar -- keys the SAME module WITHOUT the leading
     * slash: `bookmark=metabase.backend:bookmarks:<version>`. A properties key cannot usefully
     * begin with the separator-looking character, so `ModuleClassLoader` strips the slash from
     * this value (its `moduleKey` helper) before looking the coordinate up. Both forms are
     * therefore correct in their own place, and a reader who assumes one form is used
     * throughout will write a manifest entry that is never found (AAP 0.6.3).
     *
     * Paths reaching [handle] are already relative to this prefix; see [HostRequest.pathInfo].
     */
    val routePrefix: String

    /**
     * Every operation this module serves, as `"<METHOD> <relative-path-pattern>"`.
     *
     * For this pilot the list is exactly the four endpoints of the retained API namespace --
     * `:get "/"`, `:post "/:model/:id"`, `:delete "/:model/:id"` and `:put "/ordering"` at
     * lines 37, 48, 64 and 80 of `src/metabase/bookmarks/api.clj`:
     *
     * ```
     * listOf("GET /", "POST /{model}/{id}", "DELETE /{model}/{id}", "PUT /ordering")
     * ```
     *
     * Format: an upper-case HTTP method, a single space, then a path pattern RELATIVE to
     * [routePrefix] and beginning with `/`, exactly as [HostRequest.pathInfo] will present it.
     * Variable segments are written as `{name}` placeholders. Matching is SEGMENT-WISE -- the
     * pattern and the request path are split on `/` and compared segment by segment, with a
     * placeholder matching any one non-empty segment -- and is deliberately not a regular
     * expression over the whole string, so a pattern cannot accidentally match across a
     * separator and a literal segment cannot accidentally be read as a character class.
     *
     * The list must be a constant, complete and non-empty. It is read before any request is
     * served, and an operation omitted from it is not merely undocumented: it silently loses
     * the scope check described below.
     *
     * ### Consumer 1 -- the scope guard, and why the granularity matters
     *
     * `defendpoint` does more than route. An endpoint that declares no `:scope` is wrapped
     * automatically with `ensure-scopes-checked` (`src/metabase/api/macros.clj:654,661`), whose
     * job is to stop a narrowly-scoped authorization token reaching an endpoint that never
     * declared which scope it needs. None of the four retained endpoints declares a `:scope`,
     * so all four carry that protection today, and the host's authentication wrapper does not
     * supply it. A raw handler mounted without it would LOSE a security control -- which
     * AAP 0.2.4 freezes along with the wire format -- so `ScopeGuard` re-applies it.
     *
     * It re-applies it PER MATCHED OPERATION, against this list, which is the detail that is
     * easy to get wrong. The retained middleware runs only after an operation has matched
     * ("Scope goes last", `src/metabase/api/macros.clj:669`), so today a scoped token asking
     * for an unknown path under the prefix -- or a known path with an unsupported method --
     * falls through to the router's own 404 or 405. A guard wrapped around the whole prefix
     * would answer 403 instead, changing observable behaviour for exactly the callers the
     * control exists to constrain. So: a request matching an entry here is scope-checked, and
     * anything unmatched is passed straight through to [handle] so the module answers as the
     * retained implementation does.
     *
     * ### Consumer 2 -- the OpenAPI description
     *
     * The operation set is what the documentation wrapper needs in order to describe the
     * module; [openApiSpec] must describe the same operations this list names, and the two
     * drifting apart is a documented contract that no longer matches the served one.
     */
    val operations: List<String>

    /**
     * Start the module. Called EXACTLY ONCE, before the first [handle], with the capabilities
     * the host is willing to give it.
     *
     * ### What the host guarantees
     *
     * **The thread context classloader is the module's own child-first loader** for the
     * duration of this call, and the previous loader is restored afterwards in a `finally`
     * (`ModuleClassLoader`'s `withContextClassLoader` helper). This matters because framework
     * resource loading and the Jakarta Validation provider lookup both consult the context
     * classloader rather than the classloader of the calling class, and the thread the host
     * calls on arrives carrying the PARENT loader -- so without the swap, a provider or a
     * property file that exists only inside the module jar would be invisible during
     * start-up (AAP 0.4.4). The same swap is performed around every [handle], for the same
     * reason and with the same restoration.
     *
     * **[host] is fully built and immediately usable.** Both of its members may be stored,
     * published as beans and used for the whole of the module's life without a null check on
     * the request path; see [HostServices] for the per-use contracts that come with them --
     * chiefly that both read state belonging to the CALLING thread and so must be used
     * synchronously, on the request thread.
     *
     * ### What the module must do
     *
     * **Initialize eagerly.** Build everything: the whole object graph, every route mapping,
     * the serializer, the validator, the database binding. Two things follow from doing it
     * here rather than lazily. The first request pays no start-up cost, so no caller sees a
     * latency spike that looks like a slow endpoint. And a broken configuration fails HERE,
     * at mount time, with a stack trace that names the bean -- rather than mid-request, as a
     * 500 on whichever endpoint happened to touch the broken part first.
     *
     * **Throw to signal a fatal configuration error.** An implementation that cannot start
     * must throw rather than return in a degraded state and answer requests wrongly. Any
     * exception propagates to the host, which surfaces it at mount time; there is no
     * half-initialized state for the host to nurse, because the host calls this exactly once
     * and does not retry.
     *
     * Calling this twice, or calling [handle] before it, is a host-side error rather than
     * something an implementation is asked to defend against -- though rejecting the second
     * call with a clear message is cheap and kinder than the alternative.
     *
     * @param host the facade and the application-database `DataSource`; see [HostServices].
     */
    fun init(host: HostServices)

    /**
     * Answer one request.
     *
     * The per-request entry point, and the whole of the module's participation in serving
     * traffic. Three contracts govern it, and none of them is optional.
     *
     * ### 1. The path is ALREADY RELATIVE to [routePrefix]
     *
     * The host's route map dispatches on the first path segment and rewrites the remainder
     * onto the request before calling the mounted handler
     * (`src/metabase/api/util/handlers.clj:18-25`), so what arrives in
     * [HostRequest.pathInfo] is `"/"`, `"/card/42"` or `"/ordering"` -- never
     * `"/api/bookmark/card/42"`. Handler mappings MUST be written against that relative form.
     * This is the expensive mistake because it fails quietly: nothing throws, no mapping
     * reports itself unused, and every endpoint simply stops matching and answers 404
     * (AAP 0.7.4).
     *
     * ### 2. SYNCHRONOUS DISPATCH ONLY
     *
     * This runs on the host's own request thread and must return on it. **No executor, no
     * asynchronous servlet, no future or promise, and no thread pool may sit between the
     * host's handler and the work this method performs** (AAP 0.2.4, 0.7.3).
     *
     * The reason belongs in the contract rather than in a design note, because handing the
     * work to another thread compiles cleanly, throws nothing, and answers WRONGLY. The
     * acting principal is not an argument: it lives in dynamic bindings that the host's
     * session middleware established for this request, on this thread, and the facade reads
     * them from there. Executing on the bound thread is the only arrangement in which the
     * facade and an equivalent native call see the same principal by construction. On a
     * pooled thread those bindings are absent, so the facade sees the unbound defaults and
     * answers as it would for an anonymous caller -- a permission decision taken against the
     * wrong principal, reported as a plausible 403 or, worse, as a success.
     *
     * That prohibition covers the request path only. Work with no bearing on the response --
     * a background refresh a module starts during [init], say -- is not affected, provided it
     * never touches the facade.
     *
     * ### 3. Return a response; do not throw for an ordinary outcome
     *
     * Every status the endpoint produces is a returned [HostResponse], including the failures:
     * the module maps its own 400, 403, 404 and 204 answers, with the bodies and headers the
     * frozen wire format requires (see [HostResponse] for the status inventory and for the
     * `null`-body obligation on a 204).
     *
     * An escaping exception IS handled -- `RingTypes` hands it to the host's Ring `raise`
     * function, so nothing is swallowed and no thread dies -- but that is the fallback, not
     * the design. An error that travels that route produces whatever the host's outermost
     * error handling makes of it, which is not the response body the differential parity
     * suite compares against. Map the outcome and return it.
     *
     * @param request the inbound request; single-use, and its body is readable once.
     * @return the response to send, never `null`.
     */
    fun handle(request: HostRequest): HostResponse

    /**
     * Describe this module's operations as an OpenAPI fragment.
     *
     * ### Why this member exists at all
     *
     * Not for convenience -- the host's documentation protocol makes it mandatory. The
     * protocol is extended to `Object` with a throw, "Handler does not implement OpenAPISpec:
     * did you forget to wrap it in handler-with-open-api-spec?"
     * (`src/metabase/api/open_api.clj:27-31`), and the root document generator walks EVERY
     * handler in the route map. A mounted handler with no specification therefore does not
     * merely omit its own paths from the document: it makes `GET /api/docs/openapi.json`
     * throw, and it breaks the blocking `generate-openapi` and `lint-openapi` build scripts
     * for the whole repository. `RingEntryPoint` wraps the mounted handler with the host's
     * `handler-with-open-api-spec` and answers the walk from this method (AAP 0.7.4).
     *
     * Because the wrapped document is the published contract, this is also the mechanism by
     * which the port keeps its promise not to break the public REST/OpenAPI contract for
     * `/api/bookmark` (AAP 0.9.2). What it must describe is the three paths and four
     * operations of the retained surface, with the four operation identifiers unchanged --
     * `get-api-bookmark`, `put-api-bookmark-ordering`, `post-api-bookmark-model-id` and
     * `delete-api-bookmark-model-id` -- and the same operation set [operations] names.
     *
     * ### [prefix] is FULLY CONCATENATED
     *
     * It is `"/api/bookmark"`, not `"/bookmark"`. The document generator descends the route
     * map accumulating prefixes and calls each handler's specification function with
     * `(str prefix next-prefix)` (`src/metabase/api/util/handlers.clj:27-38`, line 31), and
     * the outer prefix at the point the module is reached is `"/api"`
     * (`src/metabase/api/open_api.clj:332`). Path keys in the returned map must be built from
     * the value handed in rather than from a hard-coded string or from [routePrefix]: an
     * absolute path assembled from the wrong half documents endpoints at an address that does
     * not exist, and a document that lints cleanly while describing the wrong paths is a
     * worse outcome than one that fails.
     *
     * ### The returned value
     *
     * A plain, nested JVM structure -- maps keyed by `String`, lists, strings, numbers,
     * booleans and `null` -- and nothing framework-specific. `RingTypes` converts it into the
     * data structure the host's wrapper expects, and the conversion is position-aware: which
     * keys become keywords and which stay strings on the host's side is that converter's
     * concern and is documented there, so a module returns plain strings throughout and does
     * not attempt to encode the distinction itself. The value type is nullable because an
     * OpenAPI document legitimately carries JSON nulls, not as an invitation to omit
     * something.
     *
     * Answer from a static description. The specification must not depend on anything only a
     * served request could establish, must be free of side effects, and must be safe to call
     * repeatedly and concurrently: documentation generation is driven by tooling rather than
     * by traffic, so this can be asked at any point after discovery and possibly before any
     * request has been served.
     *
     * @param prefix the fully concatenated route prefix this module is mounted at, e.g.
     *   `"/api/bookmark"`.
     * @return the OpenAPI fragment for this module's operations, keyed as the document
     *   expects (`paths`, `components`, and so on).
     */
    fun openApiSpec(prefix: String): Map<String, Any?>
}
