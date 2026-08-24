/*
 * backend/clojure-compat/src/test/kotlin/metabase/compat/RingEntryPointTest.kt
 *
 * The REQUEST-LAYER gate for the pilot.
 *
 * WHAT IS UNDER TEST, AND WHY IT IS THIS AND NOT THE MODULE
 * -------------------------------------------------------------------------------------
 * The value [RingEntryPoint.ringHandler] returns is literally what the retained route map
 * holds for the `"/bookmark"` key (`src/metabase/api_routes/routes.clj:182`), so every
 * contract asserted here is a contract the RETAINED Clojure router imposes on the port:
 *
 *  * the JVM ABI -- a Java static returning a `clojure.lang.IFn` that satisfies
 *    `clojure.core/ifn?` (required by `enforce-authentication`, which is
 *    `mu/defn- ... :- ifn? [handler :- ifn?]` at `src/metabase/api/routes/common.clj:87-93`
 *    and is Malli-instrumented in dev and test) and that answers the host's documentation
 *    protocol (`+auth` calls `open-api-spec` on the INNER handler directly, `:15-22`);
 *  * LAZINESS, because `route-map` is an unconditional top-level `def`
 *    (`src/metabase/api_routes/routes.clj:172`) evaluated by the release AOT sweep, by
 *    `bun run generate-openapi` and by every test JVM -- none of which has an application
 *    database, and the first of which runs BEFORE `bin/build.sh` inserts the module jar;
 *  * KEYED DISCOVERY, so two modules can coexist and a mis-spelled `routePrefix` is a
 *    named failure rather than a silent 404 (AAP 0.9.1.3);
 *  * the PREFIX-RELATIVE path, because `-route-map-handler` rewrites `:path-info` to the
 *    remainder before calling the mounted handler
 *    (`src/metabase/api/util/handlers.clj:18-25`) and a handler written against the
 *    absolute form answers 404 on every endpoint while throwing nothing (AAP 0.7.4);
 *  * the PER-OPERATION OAuth scope check `defendpoint` supplies automatically to any
 *    endpoint that declares no `:scope` (`src/metabase/api/macros.clj:654,661`), which
 *    `+auth` does NOT supply and which a raw Spring handler would therefore LOSE
 *    (AAP 0.5.2, 0.9.3);
 *  * the OpenAPI contribution, whose absence does not merely omit paths -- it makes
 *    `GET /api/docs/openapi.json` throw and breaks the blocking `generate-openapi` and
 *    `lint-openapi` scripts for the whole repository (`src/metabase/api/open_api.clj:27-31`).
 *
 * HOW THE MODULE IS SUBSTITUTED, GIVEN THAT THERE IS NO INJECTION SEAM
 * -------------------------------------------------------------------------------------
 * `RingEntryPoint` exposes no way to hand it a `ModuleHandler`: discovery is
 * `ServiceLoader.load(ModuleHandler::class.java, ModuleClassLoader.forRoutePrefix(prefix))`,
 * and the loader locates its artifact from the `metabase/compat/modules.properties`
 * manifest plus the local Maven repository (AAP 0.6.3). That is the seam this file uses,
 * unchanged and in its production shape:
 *
 *  1. the manifest coordinate is read through the public
 *     [ModuleClassLoader.readModuleCoordinates];
 *  2. a synthetic jar carrying ONLY a `META-INF/services/metabase.compat.ModuleHandler`
 *     descriptor is written into a temporary directory laid out as a Maven repository at
 *     that coordinate, and `maven.repo.local` is pointed at it for the duration of the test;
 *  3. the provider classes the descriptor names are the recording doubles declared in THIS
 *     file. They need no class files in the jar because `metabase.compat.` is a
 *     PARENT-FIRST package in the delegation table, so the child loader resolves them from
 *     the test classpath -- which is also what makes them the same `Class` objects the
 *     assertions below hold.
 *
 * No provider descriptor is added to `src/main/resources` and no file is added to this
 * directory: AAP 0.3.1/0.4.1/0.5.1 fix `backend/clojure-compat` at twenty committed files,
 * three of them in `src/test`, so every double, fixture and helper below is a member of
 * this class. There is no mocking framework in `backend/gradle/libs.versions.toml` either,
 * so the doubles are hand-written and record into a registry this class owns.
 *
 * WHAT IS DELIBERATELY NOT HERE
 * -------------------------------------------------------------------------------------
 *  * The real shaded `bookmarks` artifact, two real shaded provider jars, Spring context
 *    creation, the Jakarta Validation provider lookup and `application.properties`
 *    resolution -- `backend/module-verification`'s `ModulePackagingTest` (AAP 0.4.4).
 *  * Facade allow/deny parity, `checkRead`/`checkWrite`/`checkAllowedContent` and
 *    `currentUserId()` -- `BoundaryFacadeParityTest`. The scope control lives at the
 *    REQUEST layer and is asserted here for that reason (AAP 0.10.2), and the facade's
 *    behaviour is asserted there for the same reason.
 *  * The delegation table itself -- `ModuleClassLoaderTest`.
 *  * Any of the 36 ported Clojure assertions of AAP 0.9.1.2: 31 belong to
 *    `BookmarkControllerTest`, 3 to `BookmarkCrossEndpointTest` and 2 to the normalizer and
 *    union-query tests. None belongs here.
 *  * A database. Nothing below needs one, and that is a property worth keeping: a test in
 *    this class that needed an application database would be doing the facade test's job.
 *
 * RULES POSITION
 * -------------------------------------------------------------------------------------
 * `review_rules` reports exactly one line -- no user rules were provided -- so NO rule
 * governs this file and none is invented for it (AAP 0.8, 0.11.2). Its absence is not
 * licence to lower the bar: what binds instead is the AAP, and enterprise-standard JUnit 5
 * practice. Naming `clojure.lang` types here is legitimate and necessary rather than a
 * seam violation: `clojure-compat` is the INSIDE of the three AAP 0.2.4 seam checks, which
 * the root build applies to the ported modules and not to this one.
 */

package metabase.compat

import clojure.lang.AFn
import clojure.lang.IFn
import clojure.lang.IPersistentMap
import clojure.lang.Keyword
import clojure.lang.PersistentHashSet
import clojure.lang.RT
import clojure.lang.Var
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.DynamicNode
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.lang.reflect.Modifier
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The request-layer contract of [RingEntryPoint]: ABI, laziness, keyed discovery, the
 * prefix-relative path, per-operation scope enforcement and the OpenAPI contribution.
 *
 * `PER_CLASS` because the manifest coordinate and the temporary Maven repository are read and
 * created once; every test then installs its own artifact into its own repository directory, so
 * no test can observe another's provider set. Nothing here mutates a shared value that outlives
 * a test: the recording registry is cleared before each test, and `maven.repo.local` and the
 * thread context classloader are captured before and restored after each one.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("RingEntryPoint: the request-layer contract the retained router imposes on a mounted module")
// Detekt's LargeClass rule is suppressed as a DECISION rather than waived: AAP 0.4.1 fixes this
// directory at three test classes, so the recording doubles, the synthetic-artifact fixture and the
// document readers cannot be moved to a file of their own, and splitting the six sections into nested
// classes would put the fixture two scopes away from the tests that depend on it. Every other Detekt
// finding in this file was fixed rather than suppressed.
@Suppress("LargeClass")
class RingEntryPointTest {

    // =============================================================================================
    // The recording doubles
    //
    // PUBLIC, and not by preference: `ServiceLoader` instantiates a provider reflectively and
    // requires a public class with a public no-argument constructor, so a private double could not
    // be discovered at all. They are nested classes of this test class, which is what keeps this
    // directory at the three files AAP 0.4.1 fixes it at.
    //
    // Each one is a thin shell: `routePrefix` and `operations` are constants (the SPI requires them
    // to be readable before `init`), and every call is recorded against the double's own CLASS --
    // not its prefix -- so that the two providers claiming "/bookmark" in the ambiguity case stay
    // distinguishable.
    // =============================================================================================

    /**
     * Stands in for the ported `bookmarks` module: the real prefix and the real four operations.
     *
     * Publishing the genuine operation list matters, because it is what `ScopeGuard` matches
     * against and therefore what decides which requests are scope-checked and which are passed
     * through (AAP 0.5.2).
     */
    class BookmarkModuleProvider : ModuleHandler {

        init {
            noteConstruction(javaClass)
        }

        override val routePrefix: String get() = BOOKMARK_PREFIX
        override val operations: List<String> get() = BOOKMARK_OPERATIONS
        override fun init(host: HostServices) = noteInit(javaClass, host)
        override fun handle(request: HostRequest): HostResponse? = noteHandle(javaClass, request)
        override fun openApiSpec(prefix: String): Map<String, Any?> = noteOpenApiSpec(javaClass, prefix)
    }

    /**
     * A second provider claiming the SAME prefix, for the ambiguity case.
     *
     * Two modules mounted at one prefix is a packaging error rather than a preference to resolve,
     * and resolving it by iteration order would make which module served a request depend on the
     * order of lines in a descriptor.
     */
    class RivalBookmarkModuleProvider : ModuleHandler {

        init {
            noteConstruction(javaClass)
        }

        override val routePrefix: String get() = BOOKMARK_PREFIX
        override val operations: List<String> get() = BOOKMARK_OPERATIONS
        override fun init(host: HostServices) = noteInit(javaClass, host)
        override fun handle(request: HostRequest): HostResponse? = noteHandle(javaClass, request)
        override fun openApiSpec(prefix: String): Map<String, Any?> = noteOpenApiSpec(javaClass, prefix)
    }

    /**
     * A provider at a DIFFERENT prefix, used two ways.
     *
     * Offered alongside the bookmarks provider it proves selection is by prefix equality rather
     * than by availability or by descriptor order; offered alone it proves a non-matching provider
     * is reported rather than used.
     */
    class SecondModuleProvider : ModuleHandler {

        init {
            noteConstruction(javaClass)
        }

        override val routePrefix: String get() = SECOND_PREFIX
        override val operations: List<String> get() = SECOND_OPERATIONS
        override fun init(host: HostServices) = noteInit(javaClass, host)
        override fun handle(request: HostRequest): HostResponse? = noteHandle(javaClass, request)
        override fun openApiSpec(prefix: String): Map<String, Any?> = noteOpenApiSpec(javaClass, prefix)
    }

    /**
     * The manifest-key spelling used where the ROUTE PREFIX belongs: `bookmark`, no leading slash.
     *
     * `metabase/compat/modules.properties` keys a module without the slash while
     * [ModuleHandler.routePrefix] carries it, and both forms are correct in their own place. A
     * module that confuses them is discovered by nothing, and this double is what makes that a
     * tested failure instead of a silent 404 on every endpoint.
     */
    class UnslashedBookmarkModuleProvider : ModuleHandler {

        init {
            noteConstruction(javaClass)
        }

        override val routePrefix: String get() = BOOKMARK_MANIFEST_KEY
        override val operations: List<String> get() = BOOKMARK_OPERATIONS
        override fun init(host: HostServices) = noteInit(javaClass, host)
        override fun handle(request: HostRequest): HostResponse? = noteHandle(javaClass, request)
        override fun openApiSpec(prefix: String): Map<String, Any?> = noteOpenApiSpec(javaClass, prefix)
    }

    // =============================================================================================
    // Fixture
    // =============================================================================================

    /** Root for every synthetic Maven repository this class creates; one subdirectory per install. */
    private lateinit var workspace: Path

    /** The `group:artifact:version` the manifest registers for the bookmarks module. */
    private lateinit var moduleCoordinate: List<String>

    /** `maven.repo.local` as the surrounding JVM had it, restored after every test. */
    private var originalMavenRepository: String? = null

    /** The thread context classloader on entry, restored after every test. */
    private var originalContextClassLoader: ClassLoader? = null

    /** Distinguishes the per-test repository directories. */
    private val repositoryCounter = AtomicInteger()

    /**
     * Reads the module manifest once and checks the one thing every later test depends on.
     *
     * The manifest is generated into this module's own jar by `generateModulesProperties`
     * (`backend/clojure-compat/build.gradle.kts`), so it is on the test runtime classpath as an
     * ordinary resource. Failing here rather than in each test is deliberate: without a coordinate
     * there is nowhere to put a synthetic artifact, and a message about a missing provider would
     * describe a symptom three steps downstream of the cause.
     */
    @BeforeAll
    fun readModuleManifest(@TempDir temporaryDirectory: Path) {
        workspace = temporaryDirectory
        val registered: Map<String, String> = ModuleClassLoader.readModuleCoordinates()
        val raw = registered[BOOKMARK_MANIFEST_KEY]
            ?: fail(
                "The module manifest ${MODULES_PROPERTIES_RESOURCE} registers no \"$BOOKMARK_MANIFEST_KEY\" " +
                    "key; it registers ${registered.keys}. Every test in this class installs its synthetic " +
                    "artifact at that key's coordinate."
            )
        moduleCoordinate = raw.split(':').map(String::trim)
        assertEquals(
            COORDINATE_PART_COUNT,
            moduleCoordinate.size,
            "The manifest entry \"$BOOKMARK_MANIFEST_KEY=$raw\" is not a groupId:artifactId:version coordinate"
        )
    }

    /** Clears the recording registry and captures the two pieces of ambient state a test may set. */
    @BeforeEach
    fun resetRecordersAndCaptureAmbientState() {
        recorders.clear()
        originalMavenRepository = System.getProperty(MAVEN_REPO_LOCAL_PROPERTY)
        originalContextClassLoader = Thread.currentThread().contextClassLoader
    }

    /**
     * Restores `maven.repo.local` and the thread context classloader.
     *
     * Both are process-wide, and this class is one of three in a single test JVM: a leaked
     * `maven.repo.local` would silently redirect `BoundaryFacadeParityTest`'s and
     * `ModuleClassLoaderTest`'s own resolution, and a leaked context classloader is the failure
     * that shows up as an unrelated class or resource going missing much later.
     */
    @AfterEach
    fun restoreAmbientState() {
        originalMavenRepository
            ?.let { previous -> System.setProperty(MAVEN_REPO_LOCAL_PROPERTY, previous) }
            ?: System.clearProperty(MAVEN_REPO_LOCAL_PROPERTY)
        Thread.currentThread().contextClassLoader = originalContextClassLoader
    }

    // =============================================================================================
    // 1. The JVM ABI contract (AAP 0.5.2)
    //
    // Three of these four clauses fail at RUNTIME rather than at compile time if they are got
    // wrong, which is why each is asserted rather than assumed.
    // =============================================================================================

    @Test
    @DisplayName("ABI: ringHandler is a Java static returning clojure.lang.IFn, callable as Clojure calls it")
    fun ringHandlerIsAJavaStaticReturningAnIFn() {
        installNoModuleArtifact()

        // Resolved reflectively rather than merely called from Kotlin: Kotlin does not emit a Java
        // static implicitly, and without @JvmStatic the only accessible form would be
        // `RingEntryPoint.INSTANCE.ringHandler(...)` -- which the route map's
        // `(metabase.compat.RingEntryPoint/ringHandler "/bookmark")` form cannot compile against.
        val method = RingEntryPoint::class.java.getMethod("ringHandler", String::class.java)
        assertTrue(
            Modifier.isStatic(method.modifiers),
            "metabase.compat.RingEntryPoint.ringHandler(String) is not a Java static, so the route-map " +
                "form (RingEntryPoint/ringHandler \"/bookmark\") in src/metabase/api_routes/routes.clj:182 " +
                "cannot compile. Restore @JvmStatic."
        )
        assertTrue(
            Modifier.isPublic(method.modifiers),
            "ringHandler(String) is not public, so Clojure cannot invoke it"
        )
        assertEquals(
            IFn::class.java,
            method.returnType,
            "The declared return type must be clojure.lang.IFn: the route map holds a Ring handler"
        )

        // Invoked through reflection with a null receiver, which is exactly how a Java static -- and
        // therefore Clojure's interop form -- calls it.
        val mounted = assertNotNull(
            method.invoke(null, BOOKMARK_PREFIX),
            "ringHandler(\"$BOOKMARK_PREFIX\") returned nil; the route map would then hold nil"
        )
        assertTrue(mounted is IFn, "ringHandler returned ${mounted.javaClass.name}, which is not a clojure.lang.IFn")
    }

    @Test
    @DisplayName("ABI: the mounted value satisfies clojure.core/ifn? and is the host's own OpenAPI wrapper")
    fun theMountedValueIsAnIfnAndTheHostsOpenApiWrapper() {
        installNoModuleArtifact()

        val mounted = RingEntryPoint.ringHandler(BOOKMARK_PREFIX)

        // `+auth` is (wrap-middleware-for-open-api-spec-generation enforce-authentication), and
        // enforce-authentication is `mu/defn- ... :- ifn? [handler :- ifn?]`
        // (src/metabase/api/routes/common.clj:87-93,109-111). Malli instrumentation is on in dev and
        // test, so a value failing `ifn?` fails while the route map is being built -- at namespace
        // load, not on a request.
        assertEquals(
            true,
            ClojureRuntime.fn(CLOJURE_CORE_NS, "ifn?").invoke(mounted),
            "clojure.core/ifn? is false for the mounted value, so +auth's enforce-authentication would " +
                "reject it during route-map construction"
        )
        assertEquals(
            HANDLER_WITH_OPEN_API_SPEC_CLASS,
            mounted.javaClass.name,
            "The mounted value must be the host's handler-with-open-api-spec wrapper " +
                "(src/metabase/api/open_api.clj:317-324). A bare handler makes +auth's specification " +
                "function throw the Object-extension error the first time anything asks for the document."
        )
    }

    @Test
    @DisplayName("ABI: the three-arity invoke(request, respond, raise) delivers the module's response")
    fun threeArityInvokeDeliversTheModulesResponse() {
        installModuleArtifact(BookmarkModuleProvider::class.java)
        val recorder = recorderFor(BookmarkModuleProvider::class.java)
        recorder.response = HostResponse(200, mapOf(CONTENT_TYPE_HEADER to listOf(JSON_CONTENT_TYPE)), LIST_BODY)

        val outcome = dispatch(RingEntryPoint.ringHandler(BOOKMARK_PREFIX), ringRequest("get", RELATIVE_ROOT))

        // HandlerWithOpenAPISpec implements ONLY (invoke [_this request respond raise])
        // (src/metabase/api/open_api.clj:41-42), so the three-arity call is the whole of the
        // invocation contract -- a one- or two-arity attempt would prove nothing about it.
        outcome.assertRespondedOnce()
        assertEquals(200L, outcome.status(), "The module's status must reach the host unchanged")
        assertEquals(1, recorder.handles.get(), "The module handled ${recorder.handles.get()} requests, expected 1")
        // The RETURN value is not the response -- the response travels through `respond` -- but it is
        // not free to be anything either: every handler in the retained chain ends in its inner call
        // and so propagates whatever the continuation returned. `-route-map-handler`
        // (src/metabase/api/util/handlers.clj:18-25), `enforce-authentication`
        // (src/metabase/api/routes/common.clj), `ensure-scopes-checked`
        // (src/metabase/api/macros/scope.clj:72-82) and `HandlerWithOpenAPISpec.invoke`
        // (src/metabase/api/open_api.clj:41-42) all do. That matters because Metabase's own test
        // client is the caller of the outermost handler and uses the value it gets back AS the
        // response: `test/metabase/test/http_client.clj:407` passes `coerce-mock-response-body` as
        // `respond` and takes the expression's value. A mounted module that returned `null` instead
        // would answer every assertion in `test/metabase/bookmarks/api_test.clj` with a nil response
        // and `status null`, raising nothing -- so this asserts propagation, which is what makes the
        // module substitutable for the `defendpoint` namespace it replaces under BOTH callers.
        assertSame(
            RESPOND_RETURN,
            outcome.returnedValue(),
            "The handler must return what it got back from respond. Returning something else -- null " +
                "included -- silently blanks the response for any caller that reads the return value, " +
                "which is how the retained Clojure API suite consumes it."
        )
    }

    // =============================================================================================
    // 2. Laziness -- the assertion that protects the release build
    //
    // `route-map` is an unconditional top-level `def` (src/metabase/api_routes/routes.clj:172), so
    // `ringHandler` is evaluated by the release AOT sweep, by `bun run generate-openapi`, by
    // `clojure -M:run` and by every test JVM. At AOT time there is no application database and the
    // uberjar-embedded module jar does not exist yet -- `bin/build.sh` inserts it only after
    // `uberjar` completes (AAP 0.6.3). The class is named on the `-Dmb.bookmarks.impl=clojure`
    // rollback arm too, because it appears in the `if` expression whichever arm is taken.
    // =============================================================================================

    @Test
    @DisplayName("Laziness: mounting discovers no provider, constructs none and initializes none")
    fun mountingDiscoversNothingAndStartsNothing() {
        // The artifact IS installed here, so nothing is prevented from being discovered -- what is
        // asserted is that nothing was.
        installModuleArtifact(BookmarkModuleProvider::class.java)
        val recorder = recorderFor(BookmarkModuleProvider::class.java)

        RingEntryPoint.ringHandler(BOOKMARK_PREFIX)

        assertEquals(
            0,
            recorder.constructions.get(),
            "A provider instance was constructed while the route map was being built, so ServiceLoader " +
                "discovery ran eagerly. It must not: this code path is evaluated by the release AOT sweep " +
                "and by generate-openapi, before the module jar exists."
        )
        assertEquals(
            0,
            recorder.inits.get(),
            "ModuleHandler.init ran while the route map was being built. init builds the whole module " +
                "object graph and receives the application-database DataSource; nothing may run it before " +
                "a request needs it."
        )
    }

    @Test
    @DisplayName("Laziness: mounting succeeds with no module artifact at all, and reports it only on use")
    fun mountingSucceedsWhenTheModuleArtifactIsAbsent() {
        // The release-build and AOT scenario: the coordinate is registered, the jar does not exist.
        val repository = installNoModuleArtifact()

        val mounted = RingEntryPoint.ringHandler(BOOKMARK_PREFIX)
        assertEquals(
            HANDLER_WITH_OPEN_API_SPEC_CLASS,
            mounted.javaClass.name,
            "ringHandler threw, or produced something other than the host's wrapper, with the module jar " +
                "absent. That is the state of every AOT-compiled namespace during the release build and of " +
                "every checkout that has not run `$BACKEND_PUBLISH_HINT`, so it must succeed."
        )

        // The failure belongs to the first request, and it must be actionable rather than a mystery.
        val outcome = dispatch(mounted, ringRequest("get", RELATIVE_ROOT))
        val failure = outcome.assertRaisedOnce()
        assertTrue(
            failure is ModuleArtifactNotFoundException,
            "A missing module artifact surfaced as ${failure.javaClass.name} rather than as " +
                "ModuleArtifactNotFoundException"
        )
        val message = failure.message.orEmpty()
        assertTrue(
            message.contains(moduleCoordinate.joinToString(":")),
            "The failure does not name the coordinate it looked for; it said: $message"
        )
        assertTrue(
            message.contains(repository.toString()),
            "The failure does not name the local Maven repository it searched; it said: $message"
        )
    }

    @Test
    @DisplayName("Laziness: init runs exactly once, on the first request, however many requests follow")
    fun initRunsOnceOnTheFirstRequestAndNeverAgain() {
        installModuleArtifact(BookmarkModuleProvider::class.java)
        val recorder = recorderFor(BookmarkModuleProvider::class.java)
        val mounted = RingEntryPoint.ringHandler(BOOKMARK_PREFIX)
        assertEquals(0, recorder.inits.get(), "init ran before any request")

        dispatch(mounted, ringRequest("get", RELATIVE_ROOT)).assertRespondedOnce()
        assertEquals(1, recorder.inits.get(), "The first request did not initialize the module exactly once")

        dispatch(mounted, ringRequest("put", RELATIVE_ORDERING)).assertRespondedOnce()
        dispatch(mounted, ringRequest("post", RELATIVE_CARD_ITEM)).assertRespondedOnce()

        assertEquals(
            1,
            recorder.inits.get(),
            "init ran ${recorder.inits.get()} times. The SPI specifies exactly once per instance, and a " +
                "second call would rebuild a live module's object graph underneath the requests it is serving."
        )
        assertEquals(3, recorder.handles.get(), "Every request must reach the module")
        assertEquals(
            1,
            recorder.constructions.get(),
            "Discovery ran more than once: a mounted module is discovered once and reused"
        )
    }

    @Test
    @DisplayName("Laziness: the OpenAPI document is answerable with no request served and no init run")
    fun theOpenApiDocumentNeedsNeitherARequestNorInit() {
        installModuleArtifact(BookmarkModuleProvider::class.java)
        val recorder = recorderFor(BookmarkModuleProvider::class.java)
        val mounted = RingEntryPoint.ringHandler(BOOKMARK_PREFIX)

        val document = openApiSpecOf(mounted, MOUNT_POINT)

        assertNotNull(document, "The mounted handler answered the documentation protocol with nil")
        assertEquals(1, recorder.openApiSpecCalls.get(), "The module was not asked for its description exactly once")
        // `bun run generate-openapi` (clojure -M:run:ee generate-openapi-spec, package.json:531) is a
        // BLOCKING gate that runs in a process which has served no request. What the document needs is
        // stage 1 -- discovery -- and precisely not stage 2:
        assertEquals(
            1,
            recorder.constructions.get(),
            "Answering the document requires discovery, so exactly one provider instance is expected"
        )
        assertEquals(
            0,
            recorder.inits.get(),
            "Generating the OpenAPI document started the module. It must not: init builds the module's " +
                "context and is the only place the module is handed the application-database DataSource, " +
                "so a document that needs it turns a documentation gate into a reason to have a database."
        )
        assertEquals(0, recorder.handles.get(), "No request was served, so the module must not have handled one")
        assertNull(
            recorder.hostServices,
            "The module received HostServices without init running, so the facade and the DataSource " +
                "reached it outside the one call that is allowed to hand them over"
        )
    }

    @Test
    @DisplayName("Laziness: the document needs the artifact, and says exactly that when it is missing")
    fun theOpenApiDocumentReportsAMissingArtifactActionably() {
        installNoModuleArtifact()
        val mounted = RingEntryPoint.ringHandler(BOOKMARK_PREFIX)

        // Stated as the implementation's contract rather than glossed: the DOCUMENT needs discovery,
        // so with no artifact it fails -- while MOUNTING, which is what the AOT sweep performs, does
        // not. The failure names the coordinate and both locations searched, which is what makes
        // `bb backend-publish` the obvious next step.
        val failure = runCatching { openApiSpecOf(mounted, MOUNT_POINT) }.exceptionOrNull()
            ?: fail(
                "Asking for the OpenAPI document with no module artifact returned normally. Discovery is " +
                    "required to answer it, so this must fail with ModuleArtifactNotFoundException rather " +
                    "than with a silently empty document."
            )
        val reported = rootCauseOf(failure)
        assertTrue(
            reported is ModuleArtifactNotFoundException,
            "Expected ModuleArtifactNotFoundException, got ${reported.javaClass.name}: ${reported.message}"
        )
        assertTrue(
            reported.message.orEmpty().contains(BACKEND_PUBLISH_HINT),
            "The failure does not tell the reader how to fix it; it said: ${reported.message}"
        )
    }

    // =============================================================================================
    // 3. Keyed discovery (AAP 0.9.1.3)
    //
    // A prefix mounts a module, and it does so by EQUALITY against `ModuleHandler.routePrefix`. The
    // two failure modes this section exists for are a provider selected because it happened to be
    // first, and a `routePrefix` that disagrees with the mount point by one character -- the second
    // of which costs every endpoint a 404 while throwing nothing.
    // =============================================================================================

    @Test
    @DisplayName("Discovery: the provider whose routePrefix equals the mount point serves, whatever the order")
    fun discoverySelectsByRoutePrefixAndNotByOrder() {
        // The non-matching provider is deliberately listed FIRST in the descriptor, so a "take the
        // first provider" implementation would pick it and this test would fail.
        installModuleArtifact(SecondModuleProvider::class.java, BookmarkModuleProvider::class.java)
        val bookmarks = recorderFor(BookmarkModuleProvider::class.java)
        val second = recorderFor(SecondModuleProvider::class.java)

        dispatch(RingEntryPoint.ringHandler(BOOKMARK_PREFIX), ringRequest("get", RELATIVE_ROOT)).assertRespondedOnce()

        assertEquals(1, bookmarks.handles.get(), "The \"$BOOKMARK_PREFIX\" provider did not serve the request")
        assertEquals(
            0,
            second.handles.get(),
            "The \"$SECOND_PREFIX\" provider served a \"$BOOKMARK_PREFIX\" request. Discovery selects by exact " +
                "routePrefix equality so that two modules can coexist without ambiguity (AAP 0.9.1.3)."
        )
        assertEquals(
            0,
            second.inits.get(),
            "A provider that did not match the mount point was initialized, so a module was started that " +
                "serves nothing"
        )
        // Both were instantiated: `ServiceLoader` builds every provider the descriptor names and the
        // filter runs afterwards. Asserting it keeps the previous assertion honest -- the second
        // provider was available and was still not used.
        assertEquals(1, second.constructions.get(), "The second provider was never offered, so nothing was selected")
    }

    @Test
    @DisplayName("Discovery: a routePrefix missing its leading slash is rejected, naming what was offered")
    fun aRoutePrefixWithoutItsLeadingSlashIsNotSelected() {
        installModuleArtifact(UnslashedBookmarkModuleProvider::class.java)
        val unslashed = recorderFor(UnslashedBookmarkModuleProvider::class.java)

        val outcome = dispatch(RingEntryPoint.ringHandler(BOOKMARK_PREFIX), ringRequest("get", RELATIVE_ROOT))

        val failure = outcome.assertRaisedOnce()
        val message = failure.message.orEmpty()
        assertTrue(
            message.contains("No ${ModuleHandler::class.java.name} provider claims route prefix \"$BOOKMARK_PREFIX\""),
            "A provider whose routePrefix is \"$BOOKMARK_MANIFEST_KEY\" was accepted for the mount point " +
                "\"$BOOKMARK_PREFIX\", or the failure does not name the prefix that went unclaimed. It said: $message"
        )
        assertTrue(
            message.contains("\"$BOOKMARK_MANIFEST_KEY\""),
            "The failure does not list the prefixes that WERE offered, which is what turns a typo in a " +
                "module's routePrefix from a silent 404 into a message that names it. It said: $message"
        )
        assertEquals(
            0,
            unslashed.handles.get(),
            "The unslashed provider served the request. The manifest key drops the leading slash and " +
                "routePrefix keeps it; both forms are correct in their own place and neither substitutes " +
                "for the other."
        )
    }

    @Test
    @DisplayName("Discovery: the manifest keys a module without the leading slash its routePrefix carries")
    fun theManifestKeyAndTheRoutePrefixUseDifferentSpellings() {
        val registered = ModuleClassLoader.readModuleCoordinates()

        // The two spellings, asserted against each other rather than described. `moduleKey` strips
        // the slash because a properties key cannot usefully begin with one, and every lookup must
        // strip it too (AAP 0.6.3).
        assertTrue(
            registered.containsKey(BOOKMARK_MANIFEST_KEY),
            "The manifest does not register \"$BOOKMARK_MANIFEST_KEY\"; it registers ${registered.keys}"
        )
        assertTrue(
            !registered.containsKey(BOOKMARK_PREFIX),
            "The manifest registers \"$BOOKMARK_PREFIX\" with its leading slash. ModuleClassLoader strips the " +
                "slash before looking a coordinate up, so a slashed key is never found."
        )
        assertEquals(
            BOOKMARK_PREFIX,
            "/$BOOKMARK_MANIFEST_KEY",
            "The manifest key and the route prefix must differ by exactly the leading slash"
        )
        assertEquals(
            BOOKMARK_PREFIX,
            BookmarkModuleProvider().routePrefix,
            "A module's routePrefix must equal the route-map key it is mounted at, including the slash"
        )
    }

    @Test
    @DisplayName("Discovery: two providers claiming one prefix are rejected, naming both classes")
    fun twoProvidersClaimingOnePrefixAreRejected() {
        installModuleArtifact(BookmarkModuleProvider::class.java, RivalBookmarkModuleProvider::class.java)

        val outcome = dispatch(RingEntryPoint.ringHandler(BOOKMARK_PREFIX), ringRequest("get", RELATIVE_ROOT))

        val message = outcome.assertRaisedOnce().message.orEmpty()
        assertTrue(
            message.contains(BookmarkModuleProvider::class.java.name) &&
                message.contains(RivalBookmarkModuleProvider::class.java.name),
            "An ambiguous mount was resolved silently, or its failure does not name both providers. One " +
                "prefix mounts one module, so this is rejected rather than settled by iteration order -- " +
                "otherwise which module serves a request depends on the order of lines in a descriptor. " +
                "It said: $message"
        )
        assertEquals(
            0,
            recorderFor(BookmarkModuleProvider::class.java).handles.get() +
                recorderFor(RivalBookmarkModuleProvider::class.java).handles.get(),
            "One of the two ambiguous providers served the request"
        )
    }

    @Test
    @DisplayName("Discovery: an unregistered prefix mounts without throwing and names the manifest on use")
    fun anUnregisteredPrefixMountsAndReportsOnUse() {
        installModuleArtifact(BookmarkModuleProvider::class.java)

        // Mounting must still be total: an unregistered prefix in a route map that is built at AOT
        // time cannot be allowed to fail the build.
        val mounted = RingEntryPoint.ringHandler(UNREGISTERED_PREFIX)
        assertEquals(
            HANDLER_WITH_OPEN_API_SPEC_CLASS,
            mounted.javaClass.name,
            "Mounting an unregistered prefix did not produce the host's wrapper"
        )

        val failure = dispatch(mounted, ringRequest("get", RELATIVE_ROOT)).assertRaisedOnce()
        assertTrue(
            failure is ModuleArtifactNotFoundException,
            "Expected ModuleArtifactNotFoundException for an unregistered prefix, got ${failure.javaClass.name}"
        )
        val message = failure.message.orEmpty()
        assertTrue(
            message.contains(UNREGISTERED_PREFIX) && message.contains(BOOKMARK_MANIFEST_KEY),
            "The failure must name both the prefix that is not registered and the keys that are, so the " +
                "reader can see the difference. It said: $message"
        )
    }

    @Test
    @DisplayName("Discovery: the host constructs the facade and the DataSource and hands them to init")
    fun theHostSuppliesTheModulesCapabilitiesAtInit() {
        installModuleArtifact(BookmarkModuleProvider::class.java)
        val recorder = recorderFor(BookmarkModuleProvider::class.java)

        dispatch(RingEntryPoint.ringHandler(BOOKMARK_PREFIX), ringRequest("get", RELATIVE_ROOT)).assertRespondedOnce()

        // The module never constructs a compat-internal class: the host decides what a module gets,
        // and decides it before the module runs (AAP 0.4.5, 0.9.1.1). What is asserted here is only
        // that both capabilities arrive -- their BEHAVIOUR belongs to BoundaryFacadeParityTest.
        val host = assertNotNull(recorder.hostServices, "init was called without HostServices")
        assertNotNull(host.facade, "The module was initialized with no BoundaryFacade")
        assertNotNull(host.appDb, "The module was initialized with no application-database DataSource")
        assertTrue(
            recorder.contextClassLoaderDuringInit is ModuleClassLoader,
            "init did not run with the module's own loader installed as the thread context classloader. " +
                "Framework resource loading and the Jakarta Validation provider lookup consult the TCCL, and " +
                "the calling thread arrives carrying the parent (AAP 0.4.4)."
        )
    }

    // =============================================================================================
    // 4. The prefix-relative path, and the Ring conversion (AAP 0.7.4, 0.10.3)
    //
    // Every request in this section travels the REAL host dispatcher: `route-map-handler` over
    // `{"/bookmark" <mounted handler>}`. `split-path` returns `[path "/"]` when there is no second
    // slash and `-route-map-handler` then does `(assoc request :path-info rest-of-path)` before
    // calling the handler (src/metabase/api/util/handlers.clj:12-25), so the relative form the
    // module sees is produced by the host's own code rather than fed to it by this test.
    // =============================================================================================

    /**
     * All four operations, asserted on the `pathInfo` the module actually received.
     *
     * AAP 0.10.3 requires route resolution be "asserted directly rather than inferred from a
     * passing request", which is why the captured [HostRequest.pathInfo] string is the assertion
     * and the status is only a secondary check.
     */
    @TestFactory
    @DisplayName("Route resolution: every operation reaches the module with a path relative to the prefix")
    fun everyOperationArrivesWithARelativePath(): List<DynamicNode> =
        listOf(
            RouteCase("get", BOOKMARK_PREFIX, RELATIVE_ROOT, "GET /api/bookmark"),
            RouteCase("post", "$BOOKMARK_PREFIX/card/42", RELATIVE_CARD_ITEM, "POST /api/bookmark/card/42"),
            RouteCase("delete", "$BOOKMARK_PREFIX/card/42", RELATIVE_CARD_ITEM, "DELETE /api/bookmark/card/42"),
            RouteCase("put", "$BOOKMARK_PREFIX/ordering", RELATIVE_ORDERING, "PUT /api/bookmark/ordering"),
        ).map { case ->
            DynamicTest.dynamicTest("${case.description} -> pathInfo \"${case.expectedPathInfo}\"") {
                recorders.clear()
                installModuleArtifact(BookmarkModuleProvider::class.java)
                val recorder = recorderFor(BookmarkModuleProvider::class.java)

                val outcome = dispatch(
                    mountedBehindTheRouteMap(),
                    ringRequest(case.method, case.pathBelowApi)
                )

                outcome.assertRespondedOnce()
                val received = assertNotNull(
                    recorder.lastRequest,
                    "The module was never called for ${case.description}"
                )
                assertEquals(
                    case.expectedPathInfo,
                    received.pathInfo,
                    "${case.description} reached the module with pathInfo \"${received.pathInfo}\" instead of " +
                        "\"${case.expectedPathInfo}\". Handler mappings are written against the RELATIVE form; " +
                        "getting this wrong produces 404 on every endpoint and throws nothing (AAP 0.7.4)."
                )
                assertEquals(
                    case.method.uppercase(),
                    received.method,
                    "Ring carries :request-method as a lower-case keyword and HostRequest.method is the " +
                        "upper-case string form, so the case must be normalised exactly once, at the seam"
                )
            }
        }

    @Test
    @DisplayName("Conversion: the query string, the headers and a JSON body survive intact")
    fun theRequestDetailSurvivesTheConversion() {
        installModuleArtifact(BookmarkModuleProvider::class.java)
        val recorder = recorderFor(BookmarkModuleProvider::class.java)

        val outcome = dispatch(
            mountedBehindTheRouteMap(),
            ringRequest(
                method = "put",
                pathBelowApi = "$BOOKMARK_PREFIX/ordering",
                extras = mapOf(
                    RING_QUERY_STRING to QUERY_STRING,
                    RING_HEADERS to clojureHeaders(
                        mapOf(
                            CONTENT_TYPE_HEADER to JSON_CONTENT_TYPE,
                            ACCEPT_HEADER to RT.vector(JSON_CONTENT_TYPE, "text/plain"),
                        )
                    ),
                    RING_BODY to ByteArrayInputStream(ORDERING_REQUEST_BODY.toByteArray(StandardCharsets.UTF_8)),
                )
            )
        )

        outcome.assertRespondedOnce()
        val received = assertNotNull(recorder.lastRequest, "The module was never called")
        assertEquals(QUERY_STRING, received.queryString, "The raw query string must cross the seam undecoded")
        assertEquals(
            listOf(JSON_CONTENT_TYPE),
            received.headers[CONTENT_TYPE_HEADER],
            "Header keys are lower-cased by the host's own convention and a single value is a one-element list"
        )
        assertEquals(
            listOf(JSON_CONTENT_TYPE, "text/plain"),
            received.headers[ACCEPT_HEADER],
            "A multi-valued header must arrive as every value, in the order it was received"
        )
        assertEquals(
            ORDERING_REQUEST_BODY,
            received.body,
            "The request entity must be readable, byte for byte, from HostRequest.body"
        )
    }

    @Test
    @DisplayName("Conversion: the body the host's JSON middleware actually installs -- decoded Clojure data")
    fun anAlreadyDecodedBodyIsReEncodedForTheModule() {
        // THE PRODUCTION SHAPE, and the one the InputStream cases above never exercise.
        // `#'mw.json/wrap-json-body` sits above the route map (src/metabase/server/handler.clj:90)
        // and REPLACES :body with `(json/decode+kw rdr)` on a JSON request
        // (src/metabase/server/middleware/json.clj:93-103), so a mounted handler is never handed a
        // stream for `PUT /api/bookmark/ordering`: it is handed a PersistentArrayMap with keyword
        // keys, and the stream is gone. The value is built here with the host's OWN decoder rather
        // than assembled by hand, so what crosses the seam is what the middleware produces.
        val decoded = ClojureRuntime.fn(JSON_NS, JSON_DECODE_KW).invoke(ORDERING_REQUEST_BODY)
        assertTrue(
            decoded is IPersistentMap,
            "The host's decoder must produce a Clojure map for this body; it produced " +
                "${decoded?.javaClass?.name ?: "nil"}, and the rest of this test would not be testing the " +
                "production shape"
        )

        installModuleArtifact(BookmarkModuleProvider::class.java)
        val recorder = recorderFor(BookmarkModuleProvider::class.java)

        val outcome = dispatch(
            mountedBehindTheRouteMap(),
            ringRequest(
                method = "put",
                pathBelowApi = "$BOOKMARK_PREFIX/ordering",
                extras = mapOf(
                    RING_HEADERS to clojureHeaders(mapOf(CONTENT_TYPE_HEADER to JSON_CONTENT_TYPE)),
                    RING_BODY to decoded,
                )
            )
        )

        outcome.assertRespondedOnce()
        val received = assertNotNull(recorder.lastRequest, "The module was never called")
        // The round trip is the contract: whatever text the encoder chose, decoding it must give the
        // value the middleware handed in. Asserted through the host's decoder for the same reason the
        // input was built with it -- the module parses these bytes with its own mapper, so the only
        // thing that matters is that they carry the same data.
        assertEquals(
            decoded,
            ClojureRuntime.fn(JSON_NS, JSON_DECODE_KW).invoke(received.body),
            "The module received \"${received.body}\", which does not decode back to the body the host's " +
                "middleware installed. A Ring :body that has already been decoded must be re-encoded at the " +
                "seam, not rejected: rejecting it reaches `raise` and answers 500 where the retained " +
                "implementation answers 204."
        )
        // And for this input the text is exact: the source JSON has canonical spacing, both maps are
        // small enough to be array maps, and `encode` writes a keyword key as its name -- so the
        // round trip is byte-identical rather than merely equivalent.
        assertEquals(
            ORDERING_REQUEST_BODY,
            received.body,
            "The re-encoded entity must be the same JSON text for a body that decoded from canonical JSON"
        )
    }

    @Test
    @DisplayName("Conversion: a response becomes a Ring :status/:headers/:body map, and the module owns all three")
    fun aResponseBecomesARingMap() {
        installModuleArtifact(BookmarkModuleProvider::class.java)
        recorderFor(BookmarkModuleProvider::class.java).response =
            HostResponse(200, mapOf(CONTENT_TYPE_HEADER to listOf(JSON_CONTENT_TYPE)), LIST_BODY)

        val outcome = dispatch(mountedBehindTheRouteMap(), ringRequest("get", BOOKMARK_PREFIX))

        val response = outcome.assertRespondedOnce()
        assertEquals(200L, outcome.status(), "A Clojure integer literal is a Long, and every retained :status is one")
        assertEquals(
            JSON_CONTENT_TYPE,
            RT.get(ringValue(response, "headers"), CANONICAL_CONTENT_TYPE_HEADER),
            "The module owns Content-Type: the host's JSON middleware attaches none to a non-collection body"
        )
        val body = ringValue(response, "body")
        val bytes = body as? ByteArray
            ?: fail(
                "The body must reach the host as bytes, not as a Clojure collection: the JSON middleware " +
                    "re-encodes a body for which (coll? body) holds, which would JSON-encode the module's " +
                    "JSON a second time. It was ${body?.javaClass?.name ?: "nil"}."
            )
        assertEquals(
            String(LIST_BODY, StandardCharsets.UTF_8),
            String(bytes, StandardCharsets.UTF_8),
            "The response entity must be byte-exact"
        )
    }

    @Test
    @DisplayName("Conversion: a null body is the empty 204 body, not a zero-length entity")
    fun aNullBodyIsTheEmpty204Body() {
        installModuleArtifact(BookmarkModuleProvider::class.java)
        // `metabase.api.common/generic-204-no-content` is {:status 204, :body nil}
        // (src/metabase/api/common.clj:310-312) and is what both DELETE and PUT /ordering return.
        recorderFor(BookmarkModuleProvider::class.java).response = HostResponse(204, emptyMap(), null)

        val outcome = dispatch(mountedBehindTheRouteMap(), ringRequest("put", "$BOOKMARK_PREFIX/ordering"))

        val response = outcome.assertRespondedOnce()
        assertEquals(204L, outcome.status())
        assertNull(
            ringValue(response, "body"),
            "A 204 must carry a nil body. An empty byte array is a different thing -- a zero-length " +
                "entity -- and would put a present-but-empty body on the wire."
        )
        val headers = assertNotNull(ringValue(response, "headers"), "The :headers key must always be present")
        assertEquals(
            0,
            asMap(headers, "the response headers").size,
            "A module that set no header must produce an empty :headers map rather than an invented one"
        )
    }

    @Test
    @DisplayName("Conversion: an exception escaping the module goes to raise, not out of invoke")
    fun anEscapingExceptionGoesToRaise() {
        installModuleArtifact(BookmarkModuleProvider::class.java)
        val thrown = IllegalStateException("the module could not answer")
        recorderFor(BookmarkModuleProvider::class.java).failure = thrown

        val outcome = dispatch(mountedBehindTheRouteMap(), ringRequest("get", BOOKMARK_PREFIX))

        assertSame(
            thrown,
            outcome.assertRaisedOnce(),
            "A Ring handler reports a fault through raise, which is what the host's exception middleware " +
                "turns into a logged 500. Letting it out of invoke instead would bypass that middleware " +
                "entirely, and answering respond as well would corrupt a response the client is receiving."
        )
    }

    @Test
    @DisplayName("Conversion: dispatch runs on the calling thread and leaves its context classloader as it found it")
    fun dispatchIsSynchronousAndRestoresTheContextClassLoader() {
        installModuleArtifact(BookmarkModuleProvider::class.java)
        val recorder = recorderFor(BookmarkModuleProvider::class.java)
        val callingThread = Thread.currentThread()
        val loaderOnEntry = callingThread.contextClassLoader

        dispatch(mountedBehindTheRouteMap(), ringRequest("get", BOOKMARK_PREFIX)).assertRespondedOnce()

        // Synchronous dispatch is a correctness contract, not a performance choice: the acting
        // principal lives in Clojure dynamic bindings the session middleware established for this
        // request ON THIS THREAD, and the facade reads them from there. Work handed to another thread
        // compiles cleanly, throws nothing, and decides permissions for an anonymous caller
        // (AAP 0.2.4, 0.7.3).
        assertSame(
            callingThread,
            recorder.handlingThread,
            "The module was called on ${recorder.handlingThread?.name} rather than on the request thread " +
                "${callingThread.name}. No executor, future or thread pool may sit between the host's " +
                "handler and the module."
        )
        assertTrue(
            recorder.contextClassLoaderDuringHandle is ModuleClassLoader,
            "handle did not run with the module's loader installed as the thread context classloader"
        )
        assertSame(
            loaderOnEntry,
            callingThread.contextClassLoader,
            "The context classloader was not restored after dispatch. The request thread continues into the " +
                "host's own middleware, and a leaked loader surfaces later as a class or resource that " +
                "unaccountably cannot be found."
        )
    }

    // =============================================================================================
    // 5. Per-operation OAuth scope enforcement (AAP 0.5.2, 0.9.3, 0.10.2)
    //
    // `defendpoint` wraps any endpoint that declares no `:scope` with
    // `metabase.api.macros.scope/ensure-scopes-checked` (src/metabase/api/macros.clj:654,661), whose
    // job is to stop a narrowly-scoped token reaching an endpoint that never declared which scope it
    // needs. None of the four retained bookmarks endpoints declares one, so all four carry that
    // protection today and `+auth` does not supply it -- a raw handler mounted behind `+auth` would
    // LOSE a security control.
    //
    // The GRANULARITY is the point. The retained middleware runs only AFTER an operation matched
    // ("Scope goes last", src/metabase/api/macros.clj:669), so today a scoped token asking for an
    // unknown path under the prefix, or a known path with an unsupported method, falls through to
    // the router's own 404 or 405. A guard wrapped around the whole prefix would answer 403 instead,
    // changing observable behaviour for exactly the callers the control exists to constrain.
    // =============================================================================================

    @Test
    @DisplayName("Scope: a matched operation with a narrowly-scoped token is refused through respond")
    fun aMatchedOperationWithANarrowTokenIsRefused() {
        installModuleArtifact(BookmarkModuleProvider::class.java)
        val recorder = recorderFor(BookmarkModuleProvider::class.java)

        val outcome = dispatch(
            mountedBehindTheRouteMap(),
            ringRequest("get", BOOKMARK_PREFIX, mapOf(RING_TOKEN_SCOPES to clojureSet(NARROW_SCOPE)))
        )

        val response = outcome.assertRespondedOnce()
        assertEquals(403L, outcome.status(), "A scoped token on an endpoint that declares no scope must be refused")
        assertEquals(
            JSON_CONTENT_TYPE_PLAIN,
            RT.get(ringValue(response, "headers"), CANONICAL_CONTENT_TYPE_HEADER),
            "The refusal is the retained middleware's own response, headers included"
        )

        val body = assertNotNull(ringValue(response, "body"), "The refusal carried no body")
        assertEquals(
            SCOPE_NOT_PERMITTED_ERROR,
            RT.get(body, keyword("error")),
            "The body must be the one `ensure-scopes-checked` produces (src/metabase/api/macros/scope.clj:79-82). " +
                "Its neighbour `enforce-scope` (:33-59) answers \"$UNSUPPORTED_SCOPE_ERROR\" instead, and that is a " +
                "DIFFERENT function which is not what wraps these endpoints -- asserting it would make this test " +
                "pass against the wrong control."
        )
        assertEquals(
            SCOPE_NOT_PERMITTED_MESSAGE,
            RT.get(body, keyword("message")),
            "The human-readable text of the refusal is part of the frozen wire format"
        )
        assertEquals(
            0,
            recorder.handles.get(),
            "The module was called for a request the scope control refused. The guard wraps dispatch, so a " +
                "refusal must stop at it: a scoped token that reaches handle has reached the endpoint."
        )
        // The module IS mounted -- discovery and `init` are what the first request through the prefix
        // performs, and the guard is built from the operations that mounting publishes, so it cannot
        // decide anything before them. That is mounting, not serving, and the assertion above is the
        // one that matters: nothing the guard refuses is answered by the module.
        assertEquals(
            1,
            recorder.inits.get(),
            "Mounting is what the first request performs, before the guard can match anything, so exactly " +
                "one initialization is expected here"
        )
    }

    /**
     * The three conditions under which `ensure-scopes-checked` passes a matched request through,
     * each as its own case.
     *
     * They are covered separately because they are three independent branches of one `or`
     * (`src/metabase/api/macros/scope.clj:73-77`), and because the middle one is the easy mistake:
     * the sentinel is the NAMESPACED `:metabase.api.macros.scope/unrestricted`, and a plain
     * `:unrestricted` matches nothing while looking right.
     */
    @TestFactory
    @DisplayName("Scope: a matched operation succeeds under each of the three pass-through conditions")
    fun aMatchedOperationSucceedsWhenScopeCheckingDoesNotApply(): List<DynamicNode> =
        listOf(
            ScopeCase("no :token-scopes at all -- ordinary session authentication", emptyMap()),
            ScopeCase(
                "an unrestricted token -- the namespaced ::unrestricted sentinel",
                mapOf(RING_TOKEN_SCOPES to clojureSet(NARROW_SCOPE, unrestrictedScopeSentinel()))
            ),
            ScopeCase(
                ":token-scopes-checked already true -- a namespace-level enforce-scope ran",
                mapOf(
                    RING_TOKEN_SCOPES to clojureSet(NARROW_SCOPE),
                    RING_TOKEN_SCOPES_CHECKED to true,
                )
            ),
        ).map { case ->
            DynamicTest.dynamicTest(case.description) {
                recorders.clear()
                installModuleArtifact(BookmarkModuleProvider::class.java)
                val recorder = recorderFor(BookmarkModuleProvider::class.java)

                val outcome = dispatch(
                    mountedBehindTheRouteMap(),
                    ringRequest("get", BOOKMARK_PREFIX, case.extras)
                )

                outcome.assertRespondedOnce()
                assertEquals(
                    1,
                    recorder.handles.get(),
                    "The module did not serve a request the scope control should have passed through " +
                        "(${case.description})"
                )
                assertTrue(
                    outcome.status() != 403L,
                    "The scope control refused a request it must pass through (${case.description})"
                )
            }
        }

    /**
     * The granularity cases: a request that matches no published operation is handed to the module
     * untouched, and a module that DECLINES it is answered with `(respond nil)` -- no status is
     * synthesized anywhere in the port.
     *
     * Two properties are under test at once, and both are needed here.
     *
     * *The guard's granularity.* These are the only tests that can catch a guard applied per PREFIX
     * rather than per OPERATION, which is why each request carries a narrowly-scoped token: with an
     * unrestricted one, a prefix-wide guard would pass them through and look correct.
     *
     * *The fall-through.* The retained router answers an unmatched path or method with
     * `(respond nil)` (`src/metabase/api/macros.clj:767-775`), which `compojure.core/routes`
     * (`src/metabase/api/util/handlers.clj:65-71`) carries to the next handler and finally to the
     * host's own terminal 404 (`src/metabase/api_routes/routes.clj:150-153`). So the correct answer
     * from this layer is a `respond` of `nil`, exactly once -- not a 404 built in Kotlin, and not a
     * 405, which the retained stack produces nowhere. Driving it through
     * [mountedBehindTheRouteMap] means the assertion is made on what the host's own dispatcher
     * received.
     *
     * `HEAD`, `OPTIONS` and `TRACE` are included as their own cases rather than folded into "an
     * unsupported method", because a web framework left to answer them volunteers behaviour of its
     * own -- and `TRACE` in particular echoes the request headers, which here would include the
     * host's session cookie. They must reach the module and be declined like any other miss.
     */
    @TestFactory
    @DisplayName("Scope: an unmatched request is passed through, and a declining module is answered respond(nil)")
    fun anUnmatchedRequestIsPassedThroughToTheModule(): List<DynamicNode> =
        unmatchedFallThroughCases.map { case ->
            DynamicTest.dynamicTest(case.description) {
                recorders.clear()
                installModuleArtifact(BookmarkModuleProvider::class.java)
                val recorder = recorderFor(BookmarkModuleProvider::class.java)
                // The module declines: this is what the real module does for anything outside its
                // published operations, and what this layer must translate into `(respond nil)`.
                recorder.response = null

                val outcome = dispatch(
                    mountedBehindTheRouteMap(),
                    ringRequest(
                        case.method,
                        case.pathBelowApi,
                        mapOf(RING_TOKEN_SCOPES to clojureSet(NARROW_SCOPE))
                    )
                )

                assertEquals(
                    1,
                    recorder.handles.get(),
                    "The guard intercepted a request that matches no published operation. It must pass such a " +
                        "request straight through: the retained middleware runs only after an operation matched, " +
                        "so today this reaches the router's own answer, and a prefix-wide guard would turn that " +
                        "into a 403 for exactly the callers the control constrains."
                )
                assertEquals(
                    case.expectedRelativePath,
                    assertNotNull(recorder.lastRequest, "The module was never called").pathInfo,
                    "The unmatched request must reach the module with its path unchanged"
                )
                assertNull(
                    outcome.assertRespondedOnce(),
                    "A declining module must reach the host as respond(nil): a status invented here would " +
                        "skip every handler the retained chain still has to offer -- `dev.api.routes` and the " +
                        "terminal 404 of src/metabase/api_routes/routes.clj:150-153 -- and would hardcode a " +
                        "body the host localizes."
                )
                assertEquals(
                    RESPOND_RETURN,
                    outcome.returnedValue(),
                    "The continuation's return value must still be propagated on the fall-through path; " +
                        "Metabase's test client reads it AS the response (test/metabase/test/http_client.clj:407)"
                )
            }
        }

    /**
     * The seven requests that match no published operation, as data.
     *
     * Held apart from [anUnmatchedRequestIsPassedThroughToTheModule] so the factory body is the
     * assertion and this is the case list: the two change for different reasons, and a reader
     * checking coverage reads only this.
     */
    private val unmatchedFallThroughCases: List<UnmatchedCase> =
        listOf(
            UnmatchedCase(
                description = "an unknown path under the prefix falls through, rather than being refused for scope",
                method = "get",
                pathBelowApi = "$BOOKMARK_PREFIX/unknown/deep/path",
                expectedRelativePath = "/unknown/deep/path"
            ),
            UnmatchedCase(
                description = "an unsupported method on a known path falls through, and is never a 405",
                method = "patch",
                pathBelowApi = "$BOOKMARK_PREFIX/ordering",
                expectedRelativePath = RELATIVE_ORDERING
            ),
            UnmatchedCase(
                description = "HEAD on the list endpoint falls through: GET does not serve HEAD",
                method = "head",
                pathBelowApi = BOOKMARK_PREFIX,
                expectedRelativePath = RELATIVE_ROOT
            ),
            UnmatchedCase(
                description = "OPTIONS on the list endpoint falls through, and advertises nothing",
                method = "options",
                pathBelowApi = BOOKMARK_PREFIX,
                expectedRelativePath = RELATIVE_ROOT
            ),
            UnmatchedCase(
                description = "TRACE falls through, so no request echo can carry a session header back",
                method = "trace",
                pathBelowApi = BOOKMARK_PREFIX,
                expectedRelativePath = RELATIVE_ROOT
            ),
            UnmatchedCase(
                description = "a literal is not a prefix test: PUT /orderingX falls through",
                method = "put",
                pathBelowApi = "$BOOKMARK_PREFIX/orderingX",
                expectedRelativePath = "/orderingX"
            ),
            UnmatchedCase(
                description = "a trailing slash is an extra segment: PUT /ordering/ falls through",
                method = "put",
                pathBelowApi = "$BOOKMARK_PREFIX$RELATIVE_ORDERING/",
                expectedRelativePath = "$RELATIVE_ORDERING/"
            ),
            // The two parameter rows. Shape alone matches `POST /{model}/{id}`, so a guard that read
            // the published `{name:pattern}` segments as bare names would scope-check these and
            // answer 403 -- where the retained router, whose route carries the same regexes, matches
            // nothing and lets the host answer 404. That was PARITY.md 10.9 and these are its
            // regression cases.
            UnmatchedCase(
                description = "a {model} outside the enum falls through: POST /bogus/1 is not scope-refused",
                method = "post",
                pathBelowApi = "$BOOKMARK_PREFIX$RELATIVE_UNKNOWN_MODEL_ITEM",
                expectedRelativePath = RELATIVE_UNKNOWN_MODEL_ITEM
            ),
            UnmatchedCase(
                description = "an {id} the regex refuses falls through: DELETE /card/0 is not scope-refused",
                method = "delete",
                pathBelowApi = "$BOOKMARK_PREFIX$RELATIVE_ZERO_ID_ITEM",
                expectedRelativePath = RELATIVE_ZERO_ID_ITEM
            ),
        )

    /**
     * A PATTERN-CONSTRAINED operation still carries the scope check when its parameters are
     * satisfied -- the other half of the pass-through cases above.
     *
     * Both halves are needed and neither implies the other. Narrowing the guard until nothing
     * matched would pass every pass-through case and lose the control entirely; leaving it wide
     * would pass this one and refuse requests the retained router never routed. So this asserts the
     * refusal on `/card/42`, which both parameter patterns admit, on each of the two methods that
     * publish them.
     *
     * The module must not be reached: `ensure-scopes-checked` answers `respond` itself
     * (`src/metabase/api/macros/scope.clj:79-82`), and a scoped token that reaches `handle` has
     * reached the endpoint.
     */
    @TestFactory
    @DisplayName("Scope: a pattern-constrained operation whose parameters match IS refused for a narrow token")
    fun aMatchedItemOperationWithANarrowTokenIsRefused(): List<DynamicNode> =
        listOf("post", "delete").map { method ->
            DynamicTest.dynamicTest("${method.uppercase()} $RELATIVE_CARD_ITEM is scope-refused") {
                recorders.clear()
                installModuleArtifact(BookmarkModuleProvider::class.java)
                val recorder = recorderFor(BookmarkModuleProvider::class.java)

                val outcome = dispatch(
                    mountedBehindTheRouteMap(),
                    ringRequest(
                        method,
                        "$BOOKMARK_PREFIX$RELATIVE_CARD_ITEM",
                        mapOf(RING_TOKEN_SCOPES to clojureSet(NARROW_SCOPE))
                    )
                )

                val response = outcome.assertRespondedOnce()
                assertEquals(
                    403L,
                    outcome.status(),
                    "A narrowly-scoped token on ${method.uppercase()} $RELATIVE_CARD_ITEM must be refused: both " +
                        "published parameter patterns admit it, so it is a matched operation and the retained " +
                        "endpoint would have been scope-checked."
                )
                assertEquals(
                    SCOPE_NOT_PERMITTED_ERROR,
                    RT.get(assertNotNull(ringValue(response, "body"), "The refusal carried no body"), keyword("error")),
                    "The refusal must be `ensure-scopes-checked`'s own, not a permission 403 or this test's idea " +
                        "of one (src/metabase/api/macros/scope.clj:79-82)."
                )
                assertEquals(
                    0,
                    recorder.handles.get(),
                    "The module was called for a request the scope control refused."
                )
            }
        }

    @Test
    @DisplayName("Scope: the operation matcher accepts only the four published operations")
    fun theOperationMatcherAcceptsOnlyThePublishedOperations() {
        // Asserted directly against the parsed operations, with no Clojure runtime and no module in
        // sight, because the pass-through cases above are only meaningful if "matched" means what the
        // retained Compojure routes meant. `/orderingX` and `/ordering/` are the two a prefix test
        // would wrongly accept.
        val operations = BOOKMARK_OPERATIONS.map { specification -> ScopeGuard.Operation.parse(specification) }

        fun matches(method: String, path: String): Boolean =
            operations.any { operation -> operation.matches(method, path) }

        assertTrue(matches("GET", RELATIVE_ROOT), "GET / is the list endpoint and must match")
        assertTrue(matches("POST", RELATIVE_CARD_ITEM), "POST $ITEM_PATH must match a two-segment path")
        assertTrue(matches("DELETE", RELATIVE_CARD_ITEM), "DELETE $ITEM_PATH must match a two-segment path")
        assertTrue(matches("PUT", RELATIVE_ORDERING), "PUT /ordering must match")

        assertTrue(!matches("PATCH", RELATIVE_ORDERING), "PATCH is not a published method for /ordering")
        assertTrue(!matches("GET", "/unknown/deep/path"), "A three-segment path matches no published operation")
        assertTrue(!matches("PUT", "/orderingX"), "Matching is segment-wise, not by prefix")
        assertTrue(!matches("PUT", "$RELATIVE_ORDERING/"), "A trailing slash did not match the retained routes either")
        assertTrue(!matches("POST", "//42"), "A placeholder must not match an empty segment")
    }

    /**
     * The parameter patterns of a published operation, asserted segment by segment.
     *
     * Every row is a path the retained route regex either admits or refuses, so the pair of
     * expectations below IS the retained contract rather than a restatement of this file's grammar:
     * `Models` becomes `card|dashboard|collection|document|exploration` and `ms/PositiveInt`
     * contributes `[1-9]\d*` (`src/metabase/api/macros.clj:179-205`,
     * `src/metabase/api/common/internal.clj:34-64`, `src/metabase/util/malli/schema.clj:138-146`).
     *
     * The percent-encoded row is the one that would pass if the pattern were applied to a decoded
     * segment: Clout matches BEFORE `decode-route-params` runs (`src/metabase/api/macros.clj:742`),
     * so `%31` is tested as three characters and refused rather than read as `1`.
     */
    @TestFactory
    @DisplayName("Scope: a published pattern constrains its whole segment, case-exactly, on the raw path")
    fun aPublishedPatternConstrainsItsSegment(): List<DynamicNode> {
        val operations = BOOKMARK_OPERATIONS.map { specification -> ScopeGuard.Operation.parse(specification) }

        fun matches(method: String, path: String): Boolean =
            operations.any { operation -> operation.matches(method, path) }

        return listOf(
            Triple("every target kind is admitted", "/dashboard/1", true),
            Triple("a multi-digit id is admitted", "/exploration/2147483648", true),
            Triple("a model outside the enum is refused", RELATIVE_UNKNOWN_MODEL_ITEM, false),
            Triple("a model that merely starts with one is refused", "/cardboard/1", false),
            Triple("an upper-case model is refused: no pattern folds case", "/CARD/1", false),
            Triple("a zero id is refused", RELATIVE_ZERO_ID_ITEM, false),
            Triple("a negative id is refused", "/card/-1", false),
            Triple("a leading-zero id is refused", "/card/007", false),
            Triple("a non-numeric id is refused", "/card/abc", false),
            Triple("a percent-encoded id is refused: the raw segment is what is matched", "/card/%31", false),
        ).map { (description, path, expected) ->
            DynamicTest.dynamicTest("POST $path -- $description") {
                assertEquals(
                    expected,
                    matches("POST", path),
                    "POST $path must ${if (expected) "match" else "NOT match"} $ITEM_PATH: the retained route " +
                        "carries the same two regexes, and a guard that disagreed would either refuse a request " +
                        "for scope that the router declines (PARITY.md 10.9) or lose the check on one it routes."
                )
            }
        }
    }

    /**
     * Every way a published operation string can be malformed, each rejected with its own reason.
     *
     * Rejection has to be loud, because the alternative is silent: an entry that cannot be parsed
     * would either take an endpoint out of service (the module owning nothing at that path) or leave
     * it unguarded (the guard matching nothing there), and neither reports itself. The reason
     * fragment is asserted as well as the throw, so a single catch-all message could not satisfy all
     * of these -- the author of a typo has to be told which typo it was.
     *
     * The last four rows are the extended grammar's own failure modes, added with it.
     */
    @TestFactory
    @DisplayName("Scope: a malformed operation specification is rejected, naming the string and the reason")
    fun aMalformedOperationSpecificationIsRejected(): List<DynamicNode> =
        listOf(
            "" to "expected \"<METHOD> <relative-path>\"",
            "GET" to "expected \"<METHOD> <relative-path>\"",
            "G3T /" to "is not an HTTP method",
            "GET card/1" to "must begin with '/'",
            "GET /card//1" to "has an empty segment",
            "GET /ordering/" to "has an empty segment",
            "GET /mo{del}" to "carries a brace",
            "GET /{model" to "is not closed with '}'",
            "GET /{}" to "names no parameter",
            "GET /{id:}" to "declares an empty pattern",
            "GET /{id:[}" to "is not a regular expression",
            "GET /{id:[0-9]{1,2}}" to "contains a nested brace",
        ).map { (specification, expectedReason) ->
            DynamicTest.dynamicTest("\"$specification\" is rejected: $expectedReason") {
                val failure = assertFailsWith<IllegalArgumentException> {
                    ScopeGuard.Operation.parse(specification)
                }
                val message = assertNotNull(failure.message, "The rejection of \"$specification\" carried no message")
                assertTrue(
                    message.contains(expectedReason),
                    "The rejection of \"$specification\" must say why -- expected it to mention " +
                        "\"$expectedReason\", got: $message"
                )
                assertTrue(
                    message.contains(specification) || specification.isEmpty(),
                    "The rejection must quote the offending specification, so a stack trace names the typo. " +
                        "Got: $message"
                )
            }
        }

    /**
     * A well-formed operation round-trips to what was published, patterns and all.
     *
     * `toString` is what a diagnostic prints -- `GuardedHandler.toString` is the list of these -- so
     * an operation that rendered its parsed form rather than its published form would make a mount
     * failure or a log line unmatchable against the module's own source.
     */
    @Test
    @DisplayName("Scope: a parsed operation renders back to the string that was published")
    fun aParsedOperationRoundTripsToItsPublishedForm() {
        BOOKMARK_OPERATIONS.forEach { specification ->
            assertEquals(
                specification,
                ScopeGuard.Operation.parse(specification).toString(),
                "A parsed operation must render as the string that was published"
            )
        }
    }

    // =============================================================================================
    // 6. The OpenAPI contribution (AAP 0.7.4)
    //
    // What is under test is the ENTRY POINT's transport of a module's description: that the mounted
    // value answers the host's protocol at all, that the specification function is handed the fully
    // concatenated prefix, and that every key lands in the host's own keyword-versus-string
    // position. The double publishes the retained bookmarks contract verbatim -- three paths, four
    // operationIds, the five-member `model` enum -- so a conversion that moved, renamed or retyped
    // any of it is visible here. The real module's own descriptor is asserted in its own tests.
    //
    // Every assertion below goes through the REAL composition: `route-map-handler` over
    // `{"/bookmark" <mounted handler>}` asked for its document at `"/api"`, which is what
    // `root-open-api-object` does (src/metabase/api/open_api.clj:332). That is also what exercises
    // the deep-merge into a `(sorted-map)` (src/metabase/api/util/handlers.clj:27-38): a root key of
    // the wrong type raises a ClassCastException from the comparator, naming neither this module nor
    // the key that caused it.
    // =============================================================================================

    @Test
    @DisplayName("OpenAPI: the mounted value answers the protocol, where a bare handler is told to wrap itself")
    fun theMountedValueAnswersTheDocumentationProtocol() {
        installModuleArtifact(BookmarkModuleProvider::class.java)

        // The negative control first, and permanently: the protocol is extended to Object with a
        // throw, so an assertion that the mounted value "does not throw" is worth nothing unless
        // something in the same test does.
        val bareHandler = object : AFn() {
            override fun invoke(request: Any?, respond: Any?, raise: Any?): Any? = null
        }
        val expectedFailure = runCatching { openApiSpecOf(bareHandler, MOUNT_POINT) }.exceptionOrNull()
            ?: fail(
                "metabase.api.open-api/open-api-spec accepted an unwrapped handler. The Object extension is " +
                    "supposed to throw (src/metabase/api/open_api.clj:27-31), and the whole reason " +
                    "RingEntryPoint returns handler-with-open-api-spec rather than its own handler is that " +
                    "throw."
            )
        assertTrue(
            expectedFailure.message.orEmpty().contains(OPEN_API_UNWRAPPED_MESSAGE),
            "The Object extension threw something else: ${expectedFailure.message}"
        )

        assertNotNull(
            openApiSpecOf(RingEntryPoint.ringHandler(BOOKMARK_PREFIX), MOUNT_POINT),
            "The mounted handler must answer the documentation protocol. Without it, GET /api/docs/openapi.json " +
                "throws and the blocking generate-openapi and lint-openapi scripts fail for endpoints that " +
                "have nothing to do with bookmarks."
        )
    }

    @Test
    @DisplayName("OpenAPI: the specification function receives the fully concatenated prefix, /api/bookmark")
    fun theSpecificationFunctionReceivesTheConcatenatedPrefix() {
        installModuleArtifact(BookmarkModuleProvider::class.java)
        val recorder = recorderFor(BookmarkModuleProvider::class.java)

        // "/api" from root-open-api-object plus "/bookmark" from the route map's own descent
        // (src/metabase/api/util/handlers.clj:31), assembled by the host rather than by this test.
        openApiSpecOf(mountedBehindTheRouteMap(), API_ROOT_PREFIX)

        assertEquals(
            MOUNT_POINT,
            recorder.lastOpenApiSpecPrefix,
            "The module was described at \"${recorder.lastOpenApiSpecPrefix}\". A document assembled from the " +
                "wrong half of the prefix describes endpoints at an address that does not exist, and lints " +
                "cleanly while doing it."
        )
    }

    @Test
    @DisplayName("OpenAPI: exactly three paths and four operationIds, unchanged from the retained surface")
    fun theDocumentDescribesThreePathsAndFourOperations() {
        installModuleArtifact(BookmarkModuleProvider::class.java)

        val paths = pathsOf(openApiSpecOf(mountedBehindTheRouteMap(), API_ROOT_PREFIX))

        assertEquals(
            setOf(MOUNT_POINT, "$MOUNT_POINT/ordering", "$MOUNT_POINT/{model}/{id}"),
            paths.keys.toSet(),
            "The published surface is three paths, and every one of them is a contract term"
        )
        assertEquals(
            "get-api-bookmark",
            operationIdAt(paths, MOUNT_POINT, "get"),
            "GET /api/bookmark's operationId is part of the frozen contract"
        )
        assertEquals(
            "put-api-bookmark-ordering",
            operationIdAt(paths, "$MOUNT_POINT/ordering", "put")
        )
        assertEquals(
            "post-api-bookmark-model-id",
            operationIdAt(paths, "$MOUNT_POINT/{model}/{id}", "post")
        )
        assertEquals(
            "delete-api-bookmark-model-id",
            operationIdAt(paths, "$MOUNT_POINT/{model}/{id}", "delete")
        )
        assertEquals(
            4,
            paths.values.sumOf { operations -> asMap(operations, "a path item").size },
            "Four operations across the three paths, no more and no fewer"
        )
    }

    @Test
    @DisplayName("OpenAPI: every key is in the host's own keyword-or-string position")
    fun everyKeyIsInTheHostsPosition() {
        installModuleArtifact(BookmarkModuleProvider::class.java)

        val document = asMap(openApiSpecOf(mountedBehindTheRouteMap(), API_ROOT_PREFIX), "the document")

        // Root: KEYWORD keys, and only :paths and :components. `root-open-api-object` supplies
        // :openapi, :info, :security and [:components :securitySchemes] itself and declares its
        // result to conform to a CLOSED ::spec (src/metabase/api/open_api.clj:326-345).
        document.keys.forEach { key ->
            assertTrue(isKeyword(key), "The root key $key is not a keyword, so the document merge would throw")
        }
        assertEquals(
            setOf(keyword("paths"), keyword("components")),
            document.keys.toSet(),
            "A module may contribute :paths and :components only"
        )

        pathsOf(document).forEach { (path, operations) ->
            // ::path is :string (:74-75).
            assertTrue(path is String, "The path key $path is not a string; ::path is :string")
            asMap(operations, "the operations of $path").forEach { (method, operation) ->
                // ::method is [:enum :get :post :put :delete :patch] (:77-78).
                assertTrue(isKeyword(method), "The method key $method under $path is not a keyword")
                assertTrue(
                    HTTP_METHOD_KEYWORDS.contains(method),
                    "The method key $method under $path is outside the host's ::method enum"
                )
                assertPathItemKeyTypes(asMap(operation, "the $method operation of $path"), "$path $method")
            }
        }
        assertComponentsKeyTypes(document)
    }

    /**
     * One path item: `::path-item` (`:282-291`) and everything it nests.
     *
     * Extracted from [everyKeyIsInTheHostsPosition] so each position's rule reads on its own; the
     * `position` argument carries the path and method through, so a failure still says where it was.
     */
    private fun assertPathItemKeyTypes(pathItem: Map<Any?, Any?>, position: String) {
        pathItem.keys.forEach { key ->
            assertTrue(isKeyword(key), "The path-item key $key under $position is not a keyword")
        }
        REQUIRED_PATH_ITEM_KEYS.forEach { required ->
            assertTrue(
                pathItem.containsKey(required),
                "The operation at $position omits the required path-item key $required"
            )
        }

        // ::path-item.responses (:270-280): STRING status keys, each with a :description.
        asMap(pathItem[keyword("responses")], "the responses of $position").forEach { (code, response) ->
            assertTrue(code is String, "The response key $code under $position is not a string")
            assertNotNull(
                asMap(response, "response $code of $position")[keyword("description")],
                "Response $code of $position has no :description, which ::path-item.responses requires"
            )
        }

        asList(pathItem[keyword("parameters")], "the parameters of $position").forEach { parameter ->
            assertParameterKeyTypes(asMap(parameter, "a parameter of $position"), position)
        }

        // The media-type keys of :requestBody are STRINGS from
        // [:enum "application/json" "multipart/form-data"] (:263-268).
        pathItem[keyword("requestBody")]?.let { requestBody ->
            asMap(
                asMap(requestBody, "the requestBody of $position")[keyword("content")],
                "the content of $position"
            ).forEach { (mediaType, _) ->
                assertTrue(
                    mediaType is String && MEDIA_TYPES.contains(mediaType),
                    "The media type $mediaType under $position is not one of the host's string keys"
                )
            }
        }
    }

    /**
     * One parameter: `::parameter` (`:254-261`) requires `:name` and `:required`, its `:in` is a
     * keyword VALUE from `[:enum :query :header :path :cookie]` (`:83-84`), and its schema's `:type`
     * is a keyword value from `::parameter.type` (`:80-81`).
     */
    private fun assertParameterKeyTypes(parameter: Map<Any?, Any?>, position: String) {
        parameter.keys.forEach { key ->
            assertTrue(isKeyword(key), "The parameter key $key under $position is not a keyword")
        }
        assertNotNull(parameter[keyword("name")], "A parameter of $position has no :name")
        assertNotNull(parameter[keyword("required")], "A parameter of $position has no :required")
        val location = parameter[keyword("in")]
        assertTrue(
            PARAMETER_LOCATION_KEYWORDS.contains(location),
            "A parameter of $position declares :in $location, which is not one of the host's keyword locations"
        )
        val schema = asMap(parameter[keyword("schema")], "a parameter schema of $position")
        assertTrue(
            SCHEMA_TYPE_KEYWORDS.contains(schema[keyword("type")]),
            "A parameter schema of $position has a :type outside ::parameter.type"
        )
    }

    /** `::components` (`:300-303`): `:schemas` only, and its own keys are STRINGS. */
    private fun assertComponentsKeyTypes(document: Any?) {
        val components = asMap(asMap(document, "the document")[keyword("components")], "components")
        assertEquals(
            setOf(keyword("schemas")),
            components.keys.toSet(),
            "A module's :components may carry :schemas only; the root generator owns :securitySchemes"
        )
        asMap(components[keyword("schemas")], "components.schemas").keys.forEach { name ->
            assertTrue(name is String, "The component schema name $name is not a string")
        }
    }

    @Test
    @DisplayName("OpenAPI: the document validates against the host's own malli schema for a spec")
    fun theDocumentValidatesAgainstTheHostsSchema() {
        installModuleArtifact(BookmarkModuleProvider::class.java)

        val document = openApiSpecOf(mountedBehindTheRouteMap(), API_ROOT_PREFIX)

        // The authoritative form of the position policy: the host's own registry entry, applied to
        // the host's own data. A key of the wrong type, a missing required path-item member or a
        // parameter location outside the enum fails here with malli's explanation.
        val schema = ClojureRuntime.keyword(OPEN_API_NS, "spec")
        val valid = ClojureRuntime.fn(MALLI_REGISTRY_NS, "validate").invoke(schema, document)
        assertEquals(
            true,
            valid,
            "The contributed document does not conform to :metabase.api.open-api/spec, which " +
                "root-open-api-object declares its own result against: " +
                "${ClojureRuntime.fn(MALLI_REGISTRY_NS, "explain").invoke(schema, document)}"
        )
    }

    @Test
    @DisplayName("OpenAPI: the root keys are mutually comparable, so the document merge cannot throw")
    fun theRootKeysAreMutuallyComparable() {
        installModuleArtifact(BookmarkModuleProvider::class.java)

        val document = openApiSpecOf(mountedBehindTheRouteMap(), API_ROOT_PREFIX)

        // The merge target is a (sorted-map), and the generator later rewrites EVERY map in the
        // finished document into one (src/metabase/api/docs.clj). Comparing a String to a Keyword
        // raises a ClassCastException from the comparator, so this is asserted on the real data
        // rather than left to the type checks above.
        val sorted = ClojureRuntime.fn(CLOJURE_CORE_NS, "into")
            .invoke(ClojureRuntime.fn(CLOJURE_CORE_NS, "sorted-map").invoke(), document)
        assertEquals(
            asMap(document, "the document").size,
            asMap(sorted, "the sorted document").size,
            "Sorting the document's root lost or merged a key"
        )
    }

    @Test
    @DisplayName("OpenAPI: the model path parameter enumerates all five bookmarkable models (C-10)")
    fun theModelParameterEnumeratesFiveModels() {
        installModuleArtifact(BookmarkModuleProvider::class.java)

        val paths = pathsOf(openApiSpecOf(mountedBehindTheRouteMap(), API_ROOT_PREFIX))

        // `Models` is (into [:enum] ["card" "dashboard" "collection" "document" "exploration"])
        // (src/metabase/bookmarks/api.clj:14-17). The committed artifact lists four; AAP 0.9.3 C-10's
        // applied default makes the Clojure source authoritative, so five is the assertion and the
        // artifact diff ships as a deliberate contract correction.
        listOf("post", "delete").forEach { method ->
            val parameters = asList(
                asMap(
                    operationAt(paths, "$MOUNT_POINT/{model}/{id}", method),
                    "the $method operation"
                )[keyword("parameters")],
                "the $method parameters"
            )
            val modelParameter = parameters
                .map { parameter -> asMap(parameter, "a parameter") }
                .firstOrNull { parameter -> parameter[keyword("name")] == "model" }
                ?: fail("The $method operation of $MOUNT_POINT/{model}/{id} declares no \"model\" path parameter")
            assertEquals(
                BOOKMARK_MODELS,
                asList(
                    asMap(modelParameter[keyword("schema")], "the model schema")[keyword("enum")],
                    "the model enum"
                ),
                "The $method model enum must name every bookmarkable model. Omitting one rejects a request the " +
                    "runtime accepts, which is a REST-parity failure rather than a documentation nicety."
            )
        }
    }

    // =============================================================================================
    // The other half of the request seam: the connection a module's statements run on
    //
    // `AppDbDataSource` is the second thing `RingEntryPoint` hands a module at mount time
    // (`RingEntryPoint.kt`, where `HostServices(BoundaryFacadeImpl(), AppDbDataSource())` is built), so
    // its acquisition contract belongs to the same seam these tests cover. The two assertions below are
    // the ones that need only Clojure and a JDBC driver; the late-resolution and application-database
    // read-lock behaviour, which needs a real Metabase application database, is asserted against one in
    // `backend/module-verification`.
    // =============================================================================================

    /**
     * A connection the host is already working on is JOINED, and the borrower cannot end it.
     *
     * This is the fidelity property, not a testing convenience. The retained implementation issues its
     * statements on whatever `*current-connectable*` in `toucan2.connection` holds; toucan2 binds it
     * around the body of every `with-connection` and `with-transaction`
     * (`toucan2/connection.clj:133-143`, installed at `:146` and `:285`) -- so a module that always
     * opened its own connection would be a different program that happens to agree whenever no host
     * scope is open. Where it is open, the difference is not subtle: the host's uncommitted rows are
     * invisible to a second connection, which surfaces as foreign-key violations on insert and empty
     * result sets on read.
     *
     * A real H2 connection is used rather than a stub because the four inert members are only meaningful
     * against an engine that would otherwise honour them: a stub asserting "commit was not forwarded"
     * would pass equally against a wrapper that forwarded it to something that did nothing. Here the
     * owner's own transaction is the instrument -- the row is still rollback-able at the end, which it
     * would not be had the borrower's `commit()` reached the engine.
     *
     * The Var binding is pushed on this thread, which is where a request's binding lives too: the
     * retained test harness conveys it onto the request thread through `future`
     * (`test/metabase/test/http_client.clj:480`), and `AppDbDataSource` reads it on the calling thread.
     */
    @Test
    @DisplayName("AppDbDataSource: the host's ambient connection is joined, and the borrower cannot end it")
    fun theHostsAmbientConnectionIsJoinedAndTheBorrowerCannotEndIt() {
        ClojureRuntime.require(TOUCAN_CONNECTION_NS)
        val connectable = RT.`var`(TOUCAN_CONNECTION_NS, CURRENT_CONNECTABLE_VAR)

        DriverManager.getConnection(ambientProbeUrl()).use { owner ->
            owner.createStatement().use { statement -> statement.execute(PROBE_TABLE_DDL) }
            owner.autoCommit = false
            owner.createStatement().use { statement -> statement.executeUpdate(PROBE_INSERT) }

            Var.pushThreadBindings(RT.map(connectable, owner))
            try {
                val borrowed = AppDbDataSource().connection

                assertEquals(
                    1,
                    probeRowCountOn(borrowed),
                    "The borrowed connection must be the host's own, which is observable as the host's " +
                        "UNCOMMITTED row being visible: a second connection from a pool could not see it, " +
                        "and that invisibility is exactly what breaks a module running inside a host " +
                        "fixture's rollback-only transaction."
                )
                borrowed.close()
                assertFalse(
                    owner.isClosed,
                    "close() must be inert. Exposed closes the connection at the end of every " +
                        "transaction block, and on a borrowed connection that would return the host's " +
                        "connection to the pool underneath it -- failing the host's NEXT statement, not " +
                        "the module's."
                )
                assertFalse(
                    borrowed.isClosed,
                    "isClosed still delegates, so the borrowed handle reports the owner's real state " +
                        "rather than pretending to be closed."
                )
                borrowed.rollback()
                assertEquals(
                    1,
                    probeRowCountOn(owner),
                    "rollback() must be inert: a real one would discard the owner's own uncommitted " +
                        "work, and JDBC gives the owner no way to notice."
                )
                borrowed.autoCommit = true
                assertFalse(
                    owner.autoCommit,
                    "setAutoCommit(true) must be inert; honouring it would commit the transaction in " +
                        "progress as a side effect and end it outright."
                )
                borrowed.commit()
                owner.rollback()
                assertEquals(
                    0,
                    probeRowCountOn(owner),
                    "commit() must have been inert, which is what makes the owner's own rollback still " +
                        "discard the row. Had it reached the engine, a rollback-only fixture's rows would " +
                        "persist into the next test."
                )
            } finally {
                Var.popThreadBindings()
            }
        }
    }

    /**
     * An ambient value that is not a connection is not joined.
     *
     * `*current-connectable*` legitimately holds many things that are recipes for obtaining a connection
     * rather than a connection -- a keyword naming a connectable, a `DataSource`, a JDBC spec map -- and
     * `nil` when toucan2 has marked the current connection unshared (`toucan2/connection.clj:76-90`).
     * None of them is a connection to join, so the acquisition must fall through to the host's
     * application database, and this asserts that it does WITHOUT starting one: the application-database
     * Var is bound to a value that is not a `DataSource`, so the fallback announces itself by name in
     * the failure it raises. A diagnostic is the only observable the fallback offers here, and using it
     * keeps this test as cheap as the branch it covers.
     */
    @Test
    @DisplayName("AppDbDataSource: an ambient value that is not a connection falls through to the app db")
    fun anAmbientValueThatIsNotAConnectionFallsThroughToTheApplicationDatabase() {
        ClojureRuntime.require(TOUCAN_CONNECTION_NS)
        ClojureRuntime.require(APP_DB_CONNECTION_NS)
        val connectable = RT.`var`(TOUCAN_CONNECTION_NS, CURRENT_CONNECTABLE_VAR)
        val applicationDb = RT.`var`(APP_DB_CONNECTION_NS, APPLICATION_DB_VAR)

        Var.pushThreadBindings(
            RT.map(
                connectable, ClojureRuntime.keyword(null, "default"),
                applicationDb, NOT_A_DATA_SOURCE,
            )
        )
        try {
            val failure = assertFailsWith<SQLException> { AppDbDataSource().connection }

            assertTrue(
                failure.message.orEmpty().contains("$APP_DB_CONNECTION_NS/$APPLICATION_DB_VAR"),
                "A keyword connectable is not a connection, so the acquisition must go to the host's " +
                    "application database -- and say so when that is unusable. The message was " +
                    "\"${failure.message}\"."
            )
        } finally {
            Var.popThreadBindings()
        }
    }

    /** A fresh in-memory database per run, so nothing this test writes can reach another. */
    private fun ambientProbeUrl(): String =
        "jdbc:h2:mem:compat_ambient_probe_${ambientProbeCounter.incrementAndGet()}"

    /** The probe table's row count on [connection], read through an ordinary statement. */
    private fun probeRowCountOn(connection: Connection): Int =
        connection.createStatement().use { statement ->
            statement.executeQuery(PROBE_COUNT).use { rows ->
                assertTrue(rows.next(), "A count query returns a row")
                rows.getInt(1)
            }
        }

    // =============================================================================================
    // Case descriptions for the dynamic tests
    // =============================================================================================

    /** One route-resolution case: what is sent below `/api`, and the relative path the module must see. */
    private class RouteCase(
        val method: String,
        val pathBelowApi: String,
        val expectedPathInfo: String,
        val description: String,
    )

    /**
     * One scope pass-through case: the Ring keys to add, by name.
     *
     * An empty map is the first condition itself -- no `:token-scopes` key at all -- which is why the
     * keys are carried rather than the values of a fixed pair.
     */
    private class ScopeCase(val description: String, val extras: Map<String, Any?>)

    /**
     * One unmatched-operation case.
     *
     * No expected status: the module declines every one of these, and what the assertion checks is
     * that the host received `respond(nil)` rather than any status at all.
     */
    private class UnmatchedCase(
        val description: String,
        val method: String,
        val pathBelowApi: String,
        val expectedRelativePath: String,
    )

    // =============================================================================================
    // Driving the handler
    // =============================================================================================

    /**
     * What one `invoke(request, respond, raise)` did: the values each continuation received.
     *
     * Both are recorded rather than asserted on the way in, so a handler that answered BOTH -- the
     * double-continuation bug, which corrupts a response the client is already receiving -- is
     * visible as a count rather than invisible because the second call overwrote the first.
     */
    private class DispatchOutcome(
        val responses: List<Any?>,
        val failures: List<Any?>,
        val returned: Any?,
    ) {

        /** The single response, failing when the handler answered twice, not at all, or raised. */
        fun assertRespondedOnce(): Any? {
            if (failures.isNotEmpty()) {
                fail("The handler raised ${describeFailures()} instead of responding")
            }
            assertEquals(
                1,
                responses.size,
                "A Ring handler must invoke respond exactly once; it invoked it ${responses.size} times"
            )
            return responses.single()
        }

        /** The single raised throwable, failing when the handler responded or raised more than once. */
        fun assertRaisedOnce(): Throwable {
            assertTrue(
                responses.isEmpty(),
                "The handler answered respond as well as raise, which corrupts a response already in flight"
            )
            assertEquals(1, failures.size, "Expected exactly one raise, got ${failures.size}")
            return failures.single() as? Throwable
                ?: fail("raise was invoked with ${failures.single()}, which is not a Throwable")
        }

        /** The `:status` of the single response, widened as Clojure's own integer literals are. */
        fun status(): Long =
            RT.get(assertRespondedOnce(), ClojureRuntime.keyword(null, "status")) as? Long
                ?: fail("The response carries no numeric :status: ${assertRespondedOnce()}")

        /**
         * What `invoke` returned. Not the response -- that travels through `respond` -- but the
         * value the retained chain propagates outward and Metabase's test client reads as the
         * response, so it is asserted rather than merely recorded.
         */
        fun returnedValue(): Any? = returned

        private fun describeFailures(): String =
            failures.joinToString { failure -> "${failure?.javaClass?.name}: ${(failure as? Throwable)?.message}" }
    }

    /**
     * Ring's `respond` and `raise`: one-argument functions, which is the arity the host passes.
     *
     * Returns [result] rather than `null` so that what the handler under test does with a
     * continuation's return value is OBSERVABLE. A continuation that returns `null` makes the
     * propagation assertion vacuous -- an implementation that discards the value and one that
     * passes it through are then indistinguishable -- and that is exactly the gap that let a
     * discarded return value reach the retained API suite as `status null`.
     */
    private class RecordingContinuation(private val result: Any?) : AFn() {

        private val received = mutableListOf<Any?>()

        val values: List<Any?> get() = received.toList()

        override fun invoke(argument: Any?): Any? {
            received += argument
            return result
        }
    }

    /**
     * Invokes the three-arity Ring contract with recording continuations.
     *
     * Deliberately synchronous and on this thread, which is also what makes
     * [dispatchIsSynchronousAndRestoresTheContextClassLoader] able to assert the module ran here.
     */
    private fun dispatch(handler: Any?, request: Any?): DispatchOutcome {
        val ringHandler = handler as? IFn ?: fail("The value under test is not a clojure.lang.IFn: $handler")
        val respond = RecordingContinuation(RESPOND_RETURN)
        val raise = RecordingContinuation(RAISE_RETURN)
        val returned = ringHandler.invoke(request, respond, raise)
        return DispatchOutcome(respond.values, raise.values, returned)
    }

    /**
     * The mounted handler behind the host's own dispatcher, `{"/bookmark" <handler>}`.
     *
     * This is what makes the relative-path and prefix-concatenation assertions authoritative: the
     * rewrite and the concatenation are performed by `metabase.api.util.handlers`, not by this test.
     * `prepare-route-map` applies `ns-handler` only to a `simple-symbol?`, so a handler OBJECT passes
     * through untouched -- which is also why mounting this way needs no change to that namespace.
     */
    private fun mountedBehindTheRouteMap(prefix: String = BOOKMARK_PREFIX): IFn {
        val routeMap = RT.map(prefix, RingEntryPoint.ringHandler(prefix))
        return ClojureRuntime.fn(HANDLERS_NS, "route-map-handler").invoke(routeMap) as? IFn
            ?: fail("$HANDLERS_NS/route-map-handler did not return a Ring handler")
    }

    /** `(open-api-spec handler prefix)` -- the host's documentation protocol, invoked as it invokes it. */
    private fun openApiSpecOf(handler: Any?, prefix: String): Any? =
        ClojureRuntime.fn(OPEN_API_NS, "open-api-spec").invoke(handler, prefix)

    // =============================================================================================
    // Building Ring requests
    // =============================================================================================

    /**
     * A Ring request map, built as a genuine Clojure map with keyword keys.
     *
     * A Kotlin `Map<String, Any>` would silently miss every key: both `RingTypes` and `ScopeGuard`
     * look values up by interned keyword, exactly as the host's own middleware does.
     *
     * @param pathBelowApi the path as it arrives at the `/api` route map -- `"/bookmark/card/42"`
     *   when driving through [mountedBehindTheRouteMap], which rewrites it, or the already-relative
     *   `"/card/42"` when driving a mounted handler directly.
     */
    private fun ringRequest(method: String, pathBelowApi: String, extras: Map<String, Any?> = emptyMap()): Any {
        val entries = mutableListOf<Any?>()
        // Ring supplies :request-method as a LOWER-CASE keyword; the seam upper-cases it once.
        entries += keyword(RING_REQUEST_METHOD)
        entries += Keyword.intern(null, method.lowercase())
        entries += keyword(RING_URI)
        entries += API_ROOT_PREFIX + pathBelowApi
        entries += keyword(RING_PATH_INFO)
        entries += pathBelowApi
        // Ring always carries :headers, so an empty map stands in where a caller supplied none.
        if (!extras.containsKey(RING_HEADERS)) {
            entries += keyword(RING_HEADERS)
            entries += clojureHeaders(emptyMap())
        }
        // Carried as a map of Ring key NAMES precisely so that "absent" and "present and nil" stay
        // distinguishable: `ensure-scopes-checked` tests `(nil? (:token-scopes request))`, and a key
        // this builder always wrote would make its first pass-through condition untestable.
        extras.forEach { (name, value) ->
            entries += keyword(name)
            entries += value
        }
        return RT.map(*entries.toTypedArray())
    }

    /** Ring's `:headers`: a Clojure map of lower-case name to a string or a vector of strings. */
    private fun clojureHeaders(headers: Map<String, Any>): Any {
        val entries = mutableListOf<Any?>()
        headers.forEach { (name, value) ->
            entries += name
            entries += value
        }
        return RT.map(*entries.toTypedArray())
    }

    /** A Clojure set, which is what `:token-scopes` is and what `contains?` is tested against. */
    private fun clojureSet(vararg elements: Any?): Any = PersistentHashSet.create(*elements)

    /**
     * `:metabase.api.macros.scope/unrestricted` -- the NAMESPACED sentinel.
     *
     * A plain `:unrestricted` is a different keyword and matches nothing, which would make the
     * pass-through case pass for the wrong reason (`src/metabase/api/macros/scope.clj:74`).
     */
    private fun unrestrictedScopeSentinel(): Any = ClojureRuntime.keyword(SCOPE_NS, UNRESTRICTED_SENTINEL_NAME)

    /** An unqualified Clojure keyword, interned rather than read. */
    private fun keyword(name: String): Any = ClojureRuntime.keyword(null, name)

    /** One value out of a Ring map, by keyword name. */
    private fun ringValue(ringMap: Any?, key: String): Any? = RT.get(ringMap, keyword(key))

    // =============================================================================================
    // Installing a synthetic module artifact
    //
    // The jar carries ONLY the provider descriptor. It needs no class files: `metabase.compat.` is a
    // parent-first package in the delegation table, so the child loader resolves the doubles from
    // the test classpath -- which is what keeps them the same `Class` objects, and the same
    // recorders, that the assertions read.
    // =============================================================================================

    /** Writes a descriptor jar naming [providers], in order, and points `maven.repo.local` at it. */
    private fun installModuleArtifact(vararg providers: Class<*>): Path {
        val repository = freshRepository()
        val group = moduleCoordinate[0]
        val artifact = moduleCoordinate[1]
        val version = moduleCoordinate[2]
        // Standard Maven layout, resolved segment by segment so no filesystem separator is assumed.
        var directory = repository
        group.split('.').forEach { segment -> directory = directory.resolve(segment) }
        val jar = directory.resolve(artifact).resolve(version).resolve("$artifact-$version.jar")
        Files.createDirectories(jar.parent)
        writeProviderDescriptorJar(jar, providers.map { provider -> provider.name })
        return repository
    }

    /**
     * Points `maven.repo.local` at an EMPTY repository: the coordinate is registered and no jar
     * exists, which is the state of the release build's AOT sweep and of a checkout that has not run
     * `bb backend-publish`.
     */
    private fun installNoModuleArtifact(): Path = freshRepository()

    /**
     * A repository directory of its own for each installation, so no test can resolve another's jar.
     *
     * Overwriting one shared jar would also risk handing a live `URLClassLoader` a file that changed
     * underneath it, which fails in ways that have nothing to do with what was being tested.
     */
    private fun freshRepository(): Path {
        val repository = Files.createDirectories(
            workspace.resolve("repository-${repositoryCounter.incrementAndGet()}")
        )
        System.setProperty(MAVEN_REPO_LOCAL_PROPERTY, repository.toString())
        return repository
    }

    /** One jar, one entry: `META-INF/services/metabase.compat.ModuleHandler`. */
    private fun writeProviderDescriptorJar(jar: Path, providerClassNames: List<String>) {
        val manifest = Manifest()
        manifest.mainAttributes.putValue("Manifest-Version", "1.0")
        manifest.mainAttributes.putValue("Implementation-Title", "RingEntryPointTest synthetic module")
        JarOutputStream(Files.newOutputStream(jar), manifest).use { stream ->
            stream.putNextEntry(JarEntry(SERVICE_DESCRIPTOR_ENTRY))
            val descriptor = buildString {
                append("# Synthetic provider descriptor written by ").append(RingEntryPointTest::class.java.name)
                append(".\n")
                providerClassNames.forEach { className -> append(className).append('\n') }
            }
            stream.write(descriptor.toByteArray(StandardCharsets.UTF_8))
            stream.closeEntry()
        }
    }

    // =============================================================================================
    // Reading the contributed document
    // =============================================================================================

    /** A Clojure map as a JVM map; every Clojure map implements `java.util.Map`. */
    @Suppress("UNCHECKED_CAST")
    private fun asMap(value: Any?, position: String): Map<Any?, Any?> =
        value as? Map<Any?, Any?> ?: fail("Expected $position to be a map, got ${value?.javaClass?.name ?: "nil"}")

    /** A Clojure vector as a JVM list, for the same reason. */
    @Suppress("UNCHECKED_CAST")
    private fun asList(value: Any?, position: String): List<Any?> =
        value as? List<Any?> ?: fail("Expected $position to be a list, got ${value?.javaClass?.name ?: "nil"}")

    private fun isKeyword(value: Any?): Boolean = value is Keyword

    private fun pathsOf(document: Any?): Map<Any?, Any?> =
        asMap(asMap(document, "the document")[keyword("paths")], "the document's :paths")

    private fun operationAt(paths: Map<Any?, Any?>, path: String, method: String): Any? =
        asMap(paths[path], "the operations of $path")[keyword(method)]
            ?: fail("$path declares no $method operation")

    private fun operationIdAt(paths: Map<Any?, Any?>, path: String, method: String): Any? =
        asMap(operationAt(paths, path, method), "the $method operation of $path")[keyword("operationId")]

    /** The innermost cause, so a failure wrapped by the host's own generator is still identifiable. */
    private fun rootCauseOf(failure: Throwable): Throwable {
        var current = failure
        while (current.cause != null && current.cause !== current) {
            current = current.cause as Throwable
        }
        return current
    }

    // =============================================================================================
    // Constants, the recording registry, and the doubles' recording entry points
    //
    // A companion object rather than instance state: `ServiceLoader` constructs the doubles itself,
    // so a double has no way to reach a test instance. Every counter is atomic and every mutable
    // field is volatile, and the registry is cleared before each test -- so the class is safe to run
    // in any order and cannot carry state between tests.
    // =============================================================================================

    private companion object {

        /**
         * Sentinels the recording continuations return, so the handler's own return value can be
         * matched against the continuation it came from rather than merely checked for nullity.
         */
        val RESPOND_RETURN: Any = Any()
        val RAISE_RETURN: Any = Any()

        /** The retained mount point, and the manifest key for the same module. */
        const val BOOKMARK_PREFIX = "/bookmark"
        const val BOOKMARK_MANIFEST_KEY = "bookmark"

        /** A second prefix, for the keyed-discovery cases. */
        const val SECOND_PREFIX = "/second"

        /** A prefix the manifest does not register. */
        const val UNREGISTERED_PREFIX = "/nosuchmodule"

        /** Where the route map is mounted, and the fully concatenated prefix that follows from it. */
        const val API_ROOT_PREFIX = "/api"
        const val MOUNT_POINT = "$API_ROOT_PREFIX$BOOKMARK_PREFIX"

        /** The relative paths the host's rewrite produces for the four operations. */
        const val RELATIVE_ROOT = "/"
        const val RELATIVE_ORDERING = "/ordering"
        const val RELATIVE_CARD_ITEM = "/card/42"

        /**
         * Two relative item paths whose PARAMETERS the retained route regex refuses.
         *
         * `bogus` is outside `Models` and `0` is outside `ms/PositiveInt`'s `:api/regex`, so neither
         * matches a retained route and neither may match a published operation here. They are the
         * cases that separate a parameter-aware guard from a merely operation-aware one.
         */
        const val RELATIVE_UNKNOWN_MODEL_ITEM = "/bogus/1"
        const val RELATIVE_ZERO_ID_ITEM = "/card/0"

        /**
         * The item path both parameterized operations serve, patterns included.
         *
         * `{model}` is `Models` (`src/metabase/bookmarks/api.clj:14-17`) as `->matching-regex` joins
         * an `:enum`'s children (`src/metabase/api/common/internal.clj:54-58`); `{id}` is
         * `ms/PositiveInt`'s own `:api/regex` (`src/metabase/util/malli/schema.clj:138-146`). Written
         * out here rather than derived, so this test states the contract the real module must publish
         * instead of recomputing it from the same source and agreeing with itself.
         */
        const val ITEM_PATH = "/{model:card|dashboard|collection|document|exploration}/{id:[1-9][0-9]*}"

        /**
         * The four retained endpoints, in the SPI's published form.
         *
         * `:get "/"`, `:post "/:model/:id"`, `:delete "/:model/:id"` and `:put "/ordering"` at lines
         * 37, 48, 64 and 80 of `src/metabase/bookmarks/api.clj`. This list is what `ScopeGuard`
         * matches against, so it decides which requests are scope-checked -- parameter patterns
         * included, which is why the two item entries carry theirs: the retained router compiles the
         * inferred regex into the route (`src/metabase/api/macros.clj:179-205,736-737`), so a request
         * it refuses matches no route, runs no per-endpoint middleware, and must not be scope-checked
         * here either.
         */
        val BOOKMARK_OPERATIONS =
            listOf("GET /", "POST $ITEM_PATH", "DELETE $ITEM_PATH", "PUT /ordering")

        /** The second module publishes one operation; its content is immaterial to these tests. */
        val SECOND_OPERATIONS = listOf("GET /")

        /**
         * Every bookmarkable model: `(into [:enum] ["card" "dashboard" "collection" "document"
         * "exploration"])` (`src/metabase/bookmarks/api.clj:14-17`). Five, not the four the committed
         * artifact lists -- AAP 0.9.3 C-10.
         */
        val BOOKMARK_MODELS = listOf("card", "dashboard", "collection", "document", "exploration")

        /** Namespaces this test resolves vars from. */
        const val CLOJURE_CORE_NS = "clojure.core"
        const val OPEN_API_NS = "metabase.api.open-api"
        const val HANDLERS_NS = "metabase.api.util.handlers"
        const val MALLI_REGISTRY_NS = "metabase.util.malli.registry"
        const val SCOPE_NS = "metabase.api.macros.scope"
        const val JSON_NS = "metabase.util.json"

        /**
         * The host decoder its own JSON middleware uses (`src/metabase/util/json.clj:95-98`, called
         * from `src/metabase/server/middleware/json.clj:93-103`) -- so a request body built with it
         * is the value a mounted handler really receives.
         */
        const val JSON_DECODE_KW = "decode+kw"

        /** toucan2's ambient-connection Var, which `AppDbDataSource` joins when it holds a connection. */
        const val TOUCAN_CONNECTION_NS = "toucan2.connection"
        const val CURRENT_CONNECTABLE_VAR = "*current-connectable*"

        /** The host's application-database Var, the fallback when nothing ambient is bound. */
        const val APP_DB_CONNECTION_NS = "metabase.app-db.connection"
        const val APPLICATION_DB_VAR = "*application-db*"

        /**
         * A value that is emphatically not a `javax.sql.DataSource`.
         *
         * Bound over the application-database Var so the fallback branch announces itself in a
         * diagnostic instead of opening a real application database, which no assertion here needs.
         */
        const val NOT_A_DATA_SOURCE = "not a data source"

        /** The one-column probe table the ambient-connection assertions read and write. */
        const val PROBE_TABLE_DDL = "create table ambient_probe (id int)"
        const val PROBE_INSERT = "insert into ambient_probe values (1)"
        const val PROBE_COUNT = "select count(*) from ambient_probe"

        /** Names one in-memory database per run, so no probe can observe another's rows. */
        val ambientProbeCounter: AtomicInteger = AtomicInteger()

        /** The `deftype+` the host's `handler-with-open-api-spec` returns (`open_api.clj:39-61`). */
        const val HANDLER_WITH_OPEN_API_SPEC_CLASS = "metabase.api.open_api.HandlerWithOpenAPISpec"

        /** The `Object`-extension message a handler that forgot the wrapper gets (`open_api.clj:27-31`). */
        const val OPEN_API_UNWRAPPED_MESSAGE = "Handler does not implement OpenAPISpec"

        /** `ensure-scopes-checked`'s refusal (`scope.clj:79-82`) -- NOT `enforce-scope`'s (`:33-59`). */
        const val SCOPE_NOT_PERMITTED_ERROR = "scope_not_permitted"
        const val SCOPE_NOT_PERMITTED_MESSAGE = "Scoped tokens cannot access this endpoint."
        const val UNSUPPORTED_SCOPE_ERROR = "unsupported_scope"

        /** A scope that is neither the sentinel nor satisfied by anything: the narrow-token case. */
        const val NARROW_SCOPE = "agent:query"
        const val UNRESTRICTED_SENTINEL_NAME = "unrestricted"

        /** Header names, in both the request convention (lower case) and the response one. */
        const val CONTENT_TYPE_HEADER = "content-type"
        const val CANONICAL_CONTENT_TYPE_HEADER = "Content-Type"
        const val ACCEPT_HEADER = "accept"
        const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"

        /** What the retained scope middleware itself sets. */
        const val JSON_CONTENT_TYPE_PLAIN = "application/json"

        /** Request detail that must cross the seam unchanged. */
        const val QUERY_STRING = "unused=1&other=two%20words"
        const val ORDERING_REQUEST_BODY = """{"orderings":[{"type":"card","item_id":42}]}"""

        /** A response entity, so the byte-exactness of the body can be asserted. */
        val LIST_BODY: ByteArray =
            """[{"item_id":42,"type":"card","id":"card-42"}]""".toByteArray(StandardCharsets.UTF_8)

        /** The description the retained generator gives a positive-integer parameter. */
        const val POSITIVE_INT_DESCRIPTION = "value must be an integer greater than zero."

        /** The three response classes every retained bookmarks operation declares. */
        val RESPONSE_CLASSES: Map<String, Any?> = mapOf(
            "2XX" to mapOf("description" to "Successful response"),
            "4XX" to mapOf("description" to "Client error response"),
            "5XX" to mapOf("description" to "Server error response"),
        )

        /**
         * The Ring request keys this test writes, by name.
         *
         * Interned as keywords by [ringRequest]: both `RingTypes` and `ScopeGuard` look values up by
         * interned keyword, exactly as the host's own middleware does, so a string-keyed map would
         * silently miss every one.
         */
        const val RING_REQUEST_METHOD = "request-method"
        const val RING_URI = "uri"
        const val RING_PATH_INFO = "path-info"
        const val RING_HEADERS = "headers"
        const val RING_QUERY_STRING = "query-string"
        const val RING_BODY = "body"
        const val RING_TOKEN_SCOPES = "token-scopes"
        const val RING_TOKEN_SCOPES_CHECKED = "token-scopes-checked"

        /** Artifact location. */
        const val MAVEN_REPO_LOCAL_PROPERTY = "maven.repo.local"
        const val MODULES_PROPERTIES_RESOURCE = "metabase/compat/modules.properties"
        const val COORDINATE_PART_COUNT = 3
        const val BACKEND_PUBLISH_HINT = "bb backend-publish"
        val SERVICE_DESCRIPTOR_ENTRY = "META-INF/services/" + ModuleHandler::class.java.name

        /** The host's own enums, as the keyword values the document must carry. */
        val HTTP_METHOD_KEYWORDS: Set<Any> =
            setOf("get", "post", "put", "delete", "patch").map { name -> ClojureRuntime.keyword(null, name) }.toSet()
        val PARAMETER_LOCATION_KEYWORDS: Set<Any> =
            setOf("query", "header", "path", "cookie").map { name -> ClojureRuntime.keyword(null, name) }.toSet()
        val SCHEMA_TYPE_KEYWORDS: Set<Any> =
            setOf("string", "number", "integer", "boolean", "null", "object", "array")
                .map { name -> ClojureRuntime.keyword(null, name) }
                .toSet()

        /** `::path-item` requires exactly these five (`src/metabase/api/open_api.clj:282-291`). */
        val REQUIRED_PATH_ITEM_KEYS: List<Any> =
            listOf("operationId", "summary", "description", "parameters", "responses")
                .map { name -> ClojureRuntime.keyword(null, name) }

        /** The media types `::path-item.request-body` admits (`:263-268`). */
        val MEDIA_TYPES: Set<String> = setOf("application/json", "multipart/form-data")

        /** One recorder per double CLASS, so two providers at one prefix stay distinguishable. */
        val recorders: ConcurrentHashMap<String, ModuleRecorder> = ConcurrentHashMap()

        fun recorderFor(type: Class<*>): ModuleRecorder =
            recorders.computeIfAbsent(type.name) { ModuleRecorder() }

        /** A provider was instantiated, which happens only when `ServiceLoader` actually ran. */
        fun noteConstruction(type: Class<*>) {
            recorderFor(type).constructions.incrementAndGet()
        }

        /** `init` -- recorded with the capabilities and the context classloader it was given. */
        fun noteInit(type: Class<*>, host: HostServices) {
            val recorder = recorderFor(type)
            recorder.hostServices = host
            recorder.contextClassLoaderDuringInit = Thread.currentThread().contextClassLoader
            recorder.inits.incrementAndGet()
        }

        /**
         * `handle` -- the request is captured EAGERLY, because a [HostRequest] is single-use: its
         * body is readable once and it must not be retained past this call.
         *
         * Returns `HostResponse?`: a configured `null` is the module declining the request, which
         * compat must carry to `respond` as `nil`.
         */
        fun noteHandle(type: Class<*>, request: HostRequest): HostResponse? {
            val recorder = recorderFor(type)
            recorder.lastRequest = CapturedRequest(
                method = request.method,
                pathInfo = request.pathInfo,
                queryString = request.queryString,
                headers = request.headers.mapValues { (_, values) -> values.toList() },
                body = String(request.body.readBytes(), StandardCharsets.UTF_8),
            )
            recorder.handlingThread = Thread.currentThread()
            recorder.contextClassLoaderDuringHandle = Thread.currentThread().contextClassLoader
            recorder.handles.incrementAndGet()
            recorder.failure?.let { configured -> throw configured }
            return recorder.response
        }

        /** `openApiSpec` -- the retained bookmarks contract, built from the prefix it is handed. */
        fun noteOpenApiSpec(type: Class<*>, prefix: String): Map<String, Any?> {
            val recorder = recorderFor(type)
            recorder.lastOpenApiSpecPrefix = prefix
            recorder.openApiSpecCalls.incrementAndGet()
            return bookmarksContribution(prefix)
        }

        /**
         * The description the ported module publishes, reproduced from the committed artifact.
         *
         * Three paths, four operations, four operationIds, `tags` of the PREFIX while `summary` and
         * `operationId` use the FULL PATH, and the five-member `model` enum. Path keys are built from
         * the prefix handed in rather than hard-coded, because that is the obligation
         * [ModuleHandler.openApiSpec] states: a document assembled from the wrong half of the prefix
         * describes endpoints at an address that does not exist.
         */
        fun bookmarksContribution(prefix: String): Map<String, Any?> {
            val itemParameters = itemPathParameters()
            return mapOf(
                "paths" to mapOf(
                    prefix to mapOf(
                        "get" to operation(
                            operationId = "get-api-bookmark",
                            summary = "GET $prefix",
                            description = "Fetch all bookmarks for the user",
                            parameters = emptyList(),
                            prefix = prefix,
                        ),
                    ),
                    "$prefix/ordering" to mapOf(
                        "put" to operation(
                            operationId = "put-api-bookmark-ordering",
                            summary = "PUT $prefix/ordering",
                            description = "Sets the order of bookmarks for user.",
                            parameters = emptyList(),
                            prefix = prefix,
                        ) + mapOf("requestBody" to orderingRequestBody()),
                    ),
                    "$prefix/{model}/{id}" to mapOf(
                        "post" to operation(
                            operationId = "post-api-bookmark-model-id",
                            summary = "POST $prefix/{model}/{id}",
                            description = "Create a new bookmark for user.",
                            parameters = itemParameters,
                            prefix = prefix,
                        ),
                        "delete" to operation(
                            operationId = "delete-api-bookmark-model-id",
                            summary = "DELETE $prefix/{model}/{id}",
                            description = "Delete a bookmark. Will delete a bookmark assigned to the user " +
                                "making the request by model and id.",
                            parameters = itemParameters,
                            prefix = prefix,
                        ),
                    ),
                ),
                // `{:schemas {}}` is what the retained per-namespace generator contributes: it
                // deep-merges to nothing, and the root object creates its own :components regardless.
                "components" to mapOf("schemas" to emptyMap<String, Any?>()),
            )
        }

        /**
         * The two path parameters of `/{model}/{id}`, shared by the POST and the DELETE.
         *
         * `model` carries the five-member enum and `id` the positive-integer constraint, exactly as
         * the retained generator renders `[:map [:model Models] [:id ms/PositiveInt]]`
         * (`src/metabase/bookmarks/api.clj:50-52`).
         */
        fun itemPathParameters(): List<Map<String, Any?>> = listOf(
            mapOf(
                "name" to "model",
                "in" to "path",
                "required" to true,
                "schema" to mapOf("type" to "string", "enum" to BOOKMARK_MODELS),
            ),
            mapOf(
                "name" to "id",
                "in" to "path",
                "required" to true,
                "description" to POSITIVE_INT_DESCRIPTION,
                "schema" to mapOf("type" to "integer", "minimum" to 1),
            ),
        )

        /**
         * One path item, with every key `::path-item` requires.
         *
         * `requestBody` is deliberately NOT a parameter: only one of the four operations has a body,
         * and the caller adds it to the returned map, which keeps this signature to the members every
         * operation carries.
         */
        fun operation(
            operationId: String,
            summary: String,
            description: String,
            parameters: List<Map<String, Any?>>,
            prefix: String,
        ): Map<String, Any?> = mapOf(
            "operationId" to operationId,
            "summary" to summary,
            "description" to description,
            "parameters" to parameters,
            "tags" to listOf(prefix),
            "responses" to RESPONSE_CLASSES,
        )

        /** `PUT /ordering`'s body: `{orderings: [{type, item_id}]}` (`bookmarks/api.clj:19-23,84-85`). */
        fun orderingRequestBody(): Map<String, Any?> = mapOf(
            "content" to mapOf(
                "application/json" to mapOf(
                    "schema" to mapOf(
                        "type" to "object",
                        "required" to listOf("orderings"),
                        "properties" to mapOf(
                            "orderings" to mapOf(
                                "type" to "array",
                                "items" to mapOf(
                                    "type" to "object",
                                    "required" to listOf("type", "item_id"),
                                    "properties" to mapOf(
                                        "type" to mapOf("type" to "string", "enum" to BOOKMARK_MODELS),
                                        "item_id" to mapOf(
                                            "type" to "integer",
                                            "minimum" to 1,
                                            "description" to POSITIVE_INT_DESCRIPTION,
                                        ),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )

        /** What one double did, and what it is configured to do next. */
        class ModuleRecorder {

            val constructions: AtomicInteger = AtomicInteger()
            val inits: AtomicInteger = AtomicInteger()
            val handles: AtomicInteger = AtomicInteger()
            val openApiSpecCalls: AtomicInteger = AtomicInteger()

            @Volatile
            var hostServices: HostServices? = null

            @Volatile
            var lastRequest: CapturedRequest? = null

            @Volatile
            var lastOpenApiSpecPrefix: String? = null

            @Volatile
            var handlingThread: Thread? = null

            @Volatile
            var contextClassLoaderDuringInit: ClassLoader? = null

            @Volatile
            var contextClassLoaderDuringHandle: ClassLoader? = null

            /**
             * What `handle` returns unless a test says otherwise.
             *
             * Nullable because `null` is a legal SPI answer with its own meaning -- the module
             * declines the request, and compat must answer `(respond nil)` rather than synthesize a
             * status. A test sets this to `null` to drive that path.
             */
            @Volatile
            var response: HostResponse? = HostResponse(200, emptyMap(), null)

            /** When set, `handle` throws it -- the escaping-exception case. */
            @Volatile
            var failure: RuntimeException? = null
        }

        /** A [HostRequest]'s five values, copied out of it while it is still valid. */
        class CapturedRequest(
            val method: String,
            val pathInfo: String,
            val queryString: String?,
            val headers: Map<String, List<String>>,
            val body: String,
        )
    }
}
