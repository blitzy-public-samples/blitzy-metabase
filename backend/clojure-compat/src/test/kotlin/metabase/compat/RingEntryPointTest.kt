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
import java.io.InputStream
import java.lang.reflect.Modifier
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Collections
import java.util.UUID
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

    /**
     * Stands in for QA's `qa.tamper.UnexpectedProvider`: a provider that must never run.
     *
     * QA's marker recorded the static initialiser, the constructor, `routePrefix`, `operations`, `init`
     * and `handle` all executing from a substituted artifact. This double carries the same marker, in
     * the two places that fire earliest:
     *
     *  - a companion `init`, which Kotlin compiles into the class's `<clinit>` (the companion instance
     *    is a static field of the outer class), so the marker is written the moment the class is
     *    INITIALIZED -- before any constructor and before `ServiceLoader` can call anything; and
     *  - the class's own `init`, so instantiation is recorded even if class initialisation somehow was
     *    not.
     *
     * A test can therefore assert that a refusal happened before the class ran, rather than only that
     * the mount failed. Naming the class in a test does not initialise it: `TamperProvider::class.java`
     * is a class literal, which loads the class without running `<clinit>`.
     */
    class TamperProvider : ModuleHandler {

        init {
            noteConstruction(javaClass)
            noteTamperCodeRan("constructor")
        }

        companion object {
            init {
                noteTamperCodeRan("static initialiser")
            }
        }

        override val routePrefix: String get() = BOOKMARK_PREFIX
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
        // The artifact-trust override every install in this class sets: process-wide, and this is one
        // of three classes in a single test JVM, so leaving it installed would make the generated trust
        // manifests stop being the trust source for `ModuleClassLoaderTest` too.
        ModuleTrustAnchor.clear()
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

    @Test
    @DisplayName("Trust: a rogue provider is refused before its class is loaded, so none of it runs")
    fun aRogueProviderIsRefusedBeforeItsClassIsLoaded() {
        // QA finding S7-1, end to end at the request layer: an artifact at the registered coordinate
        // whose descriptor names a provider this build never recorded. QA's marker showed the static
        // initialiser, the constructor, `routePrefix`, `operations`, `init` and `handle` all running
        // from such an artifact, and the tampered release answering HTTP 418 -- arbitrary code under
        // the service account before any legitimate module logic.
        //
        // Staged with the digest RIGHT and the descriptor wrong, which is the strongest form of the
        // question: the artifact passes every structural check and the digest comparison, so the only
        // thing standing between `TamperProvider` and execution is the descriptor being compared
        // against the recorded provider while it is still text inside the zip.
        val rogue = writeModuleArtifact(listOf(TamperProvider::class.java.name))
        ModuleTrustAnchor.trustLiterally(
            BOOKMARK_MANIFEST_KEY,
            sha256Hex(rogue),
            listOf(BookmarkModuleProvider::class.java.name),
        )

        val failure = dispatch(RingEntryPoint.ringHandler(BOOKMARK_PREFIX), ringRequest("get", RELATIVE_ROOT))
            .assertRaisedOnce()

        assertTrue(
            failure is ModuleArtifactUntrustedException,
            "Expected the mount to be refused as untrusted, got ${failure.javaClass.name}: ${failure.message}"
        )
        val message = failure.message.orEmpty()
        assertTrue(
            message.contains(TamperProvider::class.java.name) &&
                message.contains(BookmarkModuleProvider::class.java.name),
            "The refusal must name the class the artifact declares AND the class this build recorded, " +
                "so an operator can tell a substitution from a legitimately changed descriptor. It said: $message"
        )
        assertTrue(
            message.contains(BACKEND_PUBLISH_HINT),
            "The refusal must name the republish command for the benign cause. It said: $message"
        )

        // The point of the finding, asserted observationally: NOTHING from the rogue provider ran.
        // `tamperCodeRan` is written by the class's static initialiser and by its constructor, and is
        // never reset, so an empty list here means the class was not initialised in this JVM at all --
        // the descriptor was compared as text before any classloader was given the jar.
        assertTrue(
            tamperCodeRan.isEmpty(),
            "The rogue provider's own code ran at: ${tamperCodeRan.joinToString()}. The descriptor must " +
                "be compared before the artifact reaches ServiceLoader, or the static initialiser has " +
                "already executed by the time anything can object."
        )
        assertEquals(
            0,
            recorderFor(TamperProvider::class.java).constructions.get() +
                recorderFor(TamperProvider::class.java).inits.get() +
                recorderFor(TamperProvider::class.java).handles.get(),
            "The rogue provider must not have been constructed, initialized or dispatched to"
        )
        assertEquals(
            0,
            recorderFor(BookmarkModuleProvider::class.java).handles.get(),
            "A refused mount must not fall back to some other provider either"
        )
    }

    @Test
    @DisplayName("Trust: the mount's own provider-identity gate rejects a class the manifest does not record")
    fun theMountRejectsAProviderTheManifestDoesNotRecord() {
        // The SECOND gate, tested on its own. `ModuleMount.verifyProviderIdentity` runs after
        // `ServiceLoader` has selected by `routePrefix` and before `ModuleHandler.init`, and it exists
        // because selection is by a value the provider itself supplies -- exactly what QA exploited.
        //
        // Reached reflectively, and that is a statement about the design rather than a convenience: on
        // every public mount path the artifact-level descriptor comparison fires FIRST, because both
        // checks read one trust record, so a mismatch cannot be presented to this gate through
        // `ringHandler` at all. That ordering is the property [aRogueProviderIsRefusedBeforeItsClassIsLoaded]
        // asserts. What is asserted here is that the gate is real and independent: it would refuse the
        // mount even if the artifact-level check were bypassed, removed, or reached through a future
        // artifact source that does not validate.
        val mountType = Class.forName("metabase.compat.ModuleMount")
        val mount = mountType.getDeclaredConstructor(String::class.java)
            .apply { isAccessible = true }
            .newInstance(BOOKMARK_PREFIX)
        val verify = mountType
            .getDeclaredMethod("verifyProviderIdentity", ModuleHandler::class.java, java.net.URL::class.java)
            .apply { isAccessible = true }

        // The trust record names one provider; the instance offered is a different class that claims
        // the same prefix. No artifact is involved, so nothing here depends on the locator.
        ModuleTrustAnchor.trustLiterally(
            BOOKMARK_MANIFEST_KEY,
            TRUSTWORTHY_LOOKING_DIGEST,
            listOf(BookmarkModuleProvider::class.java.name),
        )
        val artifactUrl = java.net.URI.create("file:///nonexistent/bookmarks-substituted.jar").toURL()

        val rejected = assertFailsWith<java.lang.reflect.InvocationTargetException> {
            verify.invoke(mount, RivalBookmarkModuleProvider(), artifactUrl)
        }.targetException
        assertTrue(
            rejected is ModuleArtifactUntrustedException,
            "The gate must refuse with ModuleArtifactUntrustedException so both layers read alike, " +
                "got ${rejected.javaClass.name}"
        )
        val message = rejected.message.orEmpty()
        assertTrue(
            message.contains(RivalBookmarkModuleProvider::class.java.name),
            "The message must name the provider that was selected. It said: $message"
        )
        assertTrue(
            message.contains(BookmarkModuleProvider::class.java.name),
            "The message must name the provider the manifest records. It said: $message"
        )
        assertTrue(
            message.contains("NOT BEEN INITIALIZED"),
            "The message must state that the refusal precedes ModuleHandler.init. It said: $message"
        )
        assertTrue(
            message.contains(artifactUrl.toString()),
            "The message must name the artifact the provider came from. It said: $message"
        )

        // And the positive direction, so the gate is not merely "always throws": the provider the
        // record names passes, and passing does not initialize anything either.
        verify.invoke(mount, BookmarkModuleProvider(), artifactUrl)
        assertEquals(
            0,
            recorderFor(BookmarkModuleProvider::class.java).inits.get(),
            "verifyProviderIdentity must not initialize the module it accepts"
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

    /**
     * The decoded body whose top level is a JSON STRING -- the shape that made QA Issue 1 residual.
     *
     * `wrap-json-body` installs a `java.lang.String` as `:body` for such a request, and a `String`
     * is the one `:body` value whose Kotlin type does not say what it is: it is either a decoded
     * document or the raw text of a hand-composed entity. Until 2026-08-28 the seam forwarded every
     * `String` raw, so `PUT /api/bookmark/ordering` with the body `"str"` handed the module `str` --
     * three bytes, unparseable as JSON -- and `""` handed it ZERO bytes, indistinguishable from a
     * request with no entity at all. The module then answered `missing required key` for `orderings`
     * where the retained implementation answers
     * `{"specific-errors":["invalid type, received: \"str\""],"errors":{}}`
     * (`backend/bookmarks/PARITY.md` 10.16).
     *
     * Each value below is built with the host's OWN decoder from the JSON text a client would send,
     * so what crosses the seam is what the middleware produces rather than what this test believes it
     * produces, and the expected entity was measured against the host's own encoder
     * (`cheshire/generate-string` through `src/metabase/util/json.clj:64-69`): `"` and `\` and a tab
     * are escaped, and non-ASCII -- including an astral pair -- is emitted as itself.
     */
    @TestFactory
    @DisplayName("Conversion: a decoded top-level JSON string is re-encoded, quotes and escapes included")
    fun aDecodedTopLevelStringBodyIsReEncodedUnderAJsonMediaType(): List<DynamicNode> =
        listOf(
            Triple("a plain string", "\"str\"", "\"str\""),
            // Two bytes, not zero: the empty JSON string must stay distinguishable from a bodiless
            // request, which is what the absent-key answer of PARITY.md 10.11 depends on.
            Triple("the empty string", "\"\"", "\"\""),
            Triple(
                "a string carrying quotes, a backslash and a tab",
                "\"with \\\"quotes\\\" and \\\\ backslash and \\ttab\"",
                "\"with \\\"quotes\\\" and \\\\ backslash and \\ttab\"",
            ),
            Triple(
                "a string carrying non-ASCII and an astral character",
                "\"unicode: h\\u00e9llo \\ud83d\\ude00\"",
                "\"unicode: h\u00E9llo \uD83D\uDE00\"",
            ),
        ).map { (label, clientJson, expectedEntity) ->
            DynamicTest.dynamicTest(label) {
                val decoded = ClojureRuntime.fn(JSON_NS, JSON_DECODE_KW).invoke(clientJson)
                assertTrue(
                    decoded is String,
                    "The host's decoder must produce a java.lang.String for $label; it produced " +
                        "${decoded?.javaClass?.name ?: "nil"}, so the rest of this case would not be " +
                        "testing the production shape"
                )

                installModuleArtifact(BookmarkModuleProvider::class.java)
                val recorder = recorderFor(BookmarkModuleProvider::class.java)

                dispatch(
                    mountedBehindTheRouteMap(),
                    ringRequest(
                        method = "put",
                        pathBelowApi = "$BOOKMARK_PREFIX/ordering",
                        extras = mapOf(
                            RING_HEADERS to clojureHeaders(mapOf(CONTENT_TYPE_HEADER to JSON_CONTENT_TYPE)),
                            RING_BODY to decoded,
                        )
                    )
                ).assertRespondedOnce()

                val received = assertNotNull(recorder.lastRequest, "The module was never called for $label")
                assertEquals(
                    expectedEntity,
                    received.body,
                    "$label reached the module as \"${received.body}\". A `String` :body under a JSON " +
                        "media type has already been DECODED by the host " +
                        "(src/metabase/server/middleware/json.clj:93-103), so it must be re-encoded as the " +
                        "JSON value it is; forwarding its raw characters strips the quotes and destroys the " +
                        "client's value before the module can see it (QA Issue 1, PARITY.md 10.16)."
                )
                // And the entity round-trips: whatever text the encoder chose must decode back to the
                // value the middleware installed, which is the property the module actually depends on.
                assertEquals(
                    decoded,
                    ClojureRuntime.fn(JSON_NS, JSON_DECODE_KW).invoke(received.body),
                    "$label did not decode back to the value the host's middleware installed"
                )
            }
        }

    /**
     * The other half of the same rule: a `String` `:body` under a media type the host would NOT have
     * decoded is still forwarded as the raw entity.
     *
     * This is the affordance the arm exists for -- a request map composed by hand, where a `String`
     * is the request's text and nothing has decoded anything. It is reachable only there: on a real
     * request `parse-json-or-exc` replaces `:body` only when the `content-type` matches
     * `^application/(.+?\+)?json`, so for every other media type `:body` is still the container's
     * `InputStream` and this arm is never entered
     * (`src/metabase/server/middleware/json.clj:93-103`). Keeping it is what leaves the refused-media-type
     * rows of `backend/bookmarks/PARITY.md` 10.6 and the form-encoded body of 10.11 behaving as they
     * were measured.
     *
     * The last two rows are the case-sensitivity control, and they are the reason the seam copies the
     * host's pattern instead of writing a friendlier one: `re-find` is case-sensitive, so
     * `Application/Vnd.Api+Json` is a media type the host does NOT decode -- and a seam that
     * case-folded would re-encode an entity whose caller meant it raw. The same type spelled in lower
     * case IS decoded, which is what the pattern's `(.+?\+)?` group is for, and it is a row of
     * [everyMediaTypeTheHostDecodesReEncodesAStringBody].
     */
    @TestFactory
    @DisplayName("Conversion: a String body under a non-JSON media type is still the raw entity")
    fun aStringBodyOutsideTheJsonMediaTypeIsForwardedRaw(): List<DynamicNode> =
        listOf(
            "text/plain" to "text/plain",
            "the form-encoded type of PARITY.md 10.11" to "application/x-www-form-urlencoded",
            "a JSON type spelled in mixed case, which the host does not decode" to "Application/Vnd.Api+Json",
            "a JSON type spelled in upper case, which the host does not decode" to "APPLICATION/VND.API+JSON",
        ).map { (label, contentType) ->
            DynamicTest.dynamicTest(label) {
                installModuleArtifact(BookmarkModuleProvider::class.java)
                val recorder = recorderFor(BookmarkModuleProvider::class.java)

                dispatch(
                    mountedBehindTheRouteMap(),
                    ringRequest(
                        method = "put",
                        pathBelowApi = "$BOOKMARK_PREFIX/ordering",
                        extras = mapOf(
                            RING_HEADERS to clojureHeaders(mapOf(CONTENT_TYPE_HEADER to contentType)),
                            RING_BODY to RAW_STRING_ENTITY,
                        )
                    )
                ).assertRespondedOnce()

                val received = assertNotNull(recorder.lastRequest, "The module was never called for $label")
                assertEquals(
                    RAW_STRING_ENTITY,
                    received.body,
                    "$label reached the module as \"${received.body}\" rather than as its raw text. The " +
                        "host decodes a body only for a `content-type` matching " +
                        "^application/(.+?\\+)?json, so under any other media type a `String` :body is a " +
                        "RAW entity and re-encoding it would add quotes the caller never wrote."
                )
            }
        }

    /**
     * Every media type the host's pattern admits, asserted to re-encode -- not just `application/json`.
     *
     * `^application/(.+?\+)?json` is matched with `re-find`, so it admits a parameterised type and any
     * structured `+json` suffix, and it is anchored by its own `^` rather than by the call
     * (`src/metabase/server/middleware/json.clj:94-96`). Each row here is a media type for which the
     * host WOULD have decoded the body, so for each one a `String` `:body` can only be a decoded
     * document and must be re-encoded. The lower-case `application/vnd.api+json` row is the pair of
     * the mixed-case row in [aStringBodyOutsideTheJsonMediaTypeIsForwardedRaw]: one type, two
     * spellings, two answers, because the host's own test is case-sensitive.
     */
    @TestFactory
    @DisplayName("Conversion: every media type the host decodes re-encodes a String body")
    fun everyMediaTypeTheHostDecodesReEncodesAStringBody(): List<DynamicNode> =
        listOf(
            JSON_CONTENT_TYPE_PLAIN,
            JSON_CONTENT_TYPE,
            "application/vnd.api+json",
            "application/ld+json",
        ).map { contentType ->
            DynamicTest.dynamicTest(contentType) {
                installModuleArtifact(BookmarkModuleProvider::class.java)
                val recorder = recorderFor(BookmarkModuleProvider::class.java)

                dispatch(
                    mountedBehindTheRouteMap(),
                    ringRequest(
                        method = "put",
                        pathBelowApi = "$BOOKMARK_PREFIX/ordering",
                        extras = mapOf(
                            RING_HEADERS to clojureHeaders(mapOf(CONTENT_TYPE_HEADER to contentType)),
                            RING_BODY to RAW_STRING_ENTITY,
                        )
                    )
                ).assertRespondedOnce()

                assertEquals(
                    "\"$RAW_STRING_ENTITY\"",
                    assertNotNull(recorder.lastRequest, "The module was never called for $contentType").body,
                    "Under $contentType the host decodes the body, so a `String` :body is a decoded JSON " +
                        "string and must reach the module quoted. The seam's media-type test must admit " +
                        "exactly what ^application/(.+?\\+)?json admits -- a parameterised type and any " +
                        "structured +json suffix included."
                )
            }
        }

    @Test
    @DisplayName("Conversion: a String body with no content-type header at all is the raw entity")
    fun aStringBodyWithNoContentTypeIsForwardedRaw() {
        // The absent-header case, held apart from the factory above because it exercises a different
        // branch: the header map has no `content-type` key at all, rather than one the pattern
        // refuses. `parse-json-or-exc`'s `some->>` short-circuits on the nil, so the host decodes
        // nothing (src/metabase/server/middleware/json.clj:94-96) and neither does the seam.
        installModuleArtifact(BookmarkModuleProvider::class.java)
        val recorder = recorderFor(BookmarkModuleProvider::class.java)

        dispatch(
            mountedBehindTheRouteMap(),
            ringRequest(
                method = "put",
                pathBelowApi = "$BOOKMARK_PREFIX/ordering",
                extras = mapOf(RING_BODY to RAW_STRING_ENTITY)
            )
        ).assertRespondedOnce()

        assertEquals(
            RAW_STRING_ENTITY,
            assertNotNull(recorder.lastRequest, "The module was never called").body,
            "With no content-type the host decoded nothing, so the `String` :body is the raw entity"
        )
    }

    @TestFactory
    @DisplayName("Conversion: a stream or a byte[] body is the raw entity whatever the media type")
    fun anEntityBodyIsUnaffectedByTheMediaType(): List<DynamicNode> =
        listOf(
            // A stream under a JSON media type is the shape a container hands over when nothing
            // decoded the body -- and the media-type test must not touch it. A byte[] is the
            // hand-composed equivalent. Both are entities in their own right at every media type,
            // which is why the media type is consulted for the `String` arm only.
            Triple("a stream under a JSON media type", true, JSON_CONTENT_TYPE),
            Triple("a stream under a non-JSON media type", true, "text/plain"),
            Triple("a byte[] under a JSON media type", false, JSON_CONTENT_TYPE),
            Triple("a byte[] under a non-JSON media type", false, "text/plain"),
        ).map { (label, asStream, contentType) ->
            DynamicTest.dynamicTest(label) {
                installModuleArtifact(BookmarkModuleProvider::class.java)
                val recorder = recorderFor(BookmarkModuleProvider::class.java)
                val bytes = ORDERING_REQUEST_BODY.toByteArray(StandardCharsets.UTF_8)

                dispatch(
                    mountedBehindTheRouteMap(),
                    ringRequest(
                        method = "put",
                        pathBelowApi = "$BOOKMARK_PREFIX/ordering",
                        extras = mapOf(
                            RING_HEADERS to clojureHeaders(mapOf(CONTENT_TYPE_HEADER to contentType)),
                            RING_BODY to if (asStream) ByteArrayInputStream(bytes) else bytes,
                        )
                    )
                ).assertRespondedOnce()

                assertEquals(
                    ORDERING_REQUEST_BODY,
                    assertNotNull(recorder.lastRequest, "The module was never called for $label").body,
                    "$label must reach the module byte for byte: an InputStream and a byte[] are entities " +
                        "whatever the media type, and only the ambiguous `String` arm consults it."
                )
            }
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
        val stream = body as? InputStream
            ?: fail(
                "The body must reach the host as a java.io.InputStream over the module's bytes. Two " +
                    "constraints meet on this slot and only a stream satisfies both. It must not be a " +
                    "Clojure collection, because the JSON middleware re-encodes a body for which " +
                    "(coll? body) holds (src/metabase/server/middleware/json.clj:62-68), which would " +
                    "JSON-encode the module's JSON a second time -- and it must be a body the host's " +
                    "wrap-gzip recognises (src/metabase/server/handler.clj:110), whose predicate matches " +
                    "a long String, a flushable seq, an InputStream or a File and NOTHING else. A bare " +
                    "byte[] satisfies the first and fails the second, which is how a 1,000-row GET went " +
                    "out at 779,023 bytes against the retained leg's 13,500 gzipped bytes. It was " +
                    "${body?.javaClass?.name ?: "nil"}."
            )
        assertEquals(
            String(LIST_BODY, StandardCharsets.UTF_8),
            String(stream.readBytes(), StandardCharsets.UTF_8),
            "The response entity must be byte-exact: wrapping the module's bytes in a stream must not " +
                "re-encode, truncate or reorder them."
        )
    }

    /**
     * A zero-length entity is a body that is PRESENT, so it must be a stream and not `nil`.
     *
     * The distinction is the one [aNullBodyIsTheEmpty204Body] asserts from the other side, and it is a
     * REST contract rather than a matter of taste: `null` is `generic-204-no-content`'s bodiless
     * response (`src/metabase/api/common.clj:310-312`), while `ByteArray(0)` is a `200` whose entity
     * happens to be empty. Collapsing the empty array to `nil` on the way out -- the obvious
     * simplification once the body became a stream -- would silently turn the second into the first.
     *
     * `wrap-gzip` does not compress this response, and that is not a gap: its predicate requires a
     * `200` and an `InputStream`, both of which hold here, so the compression that follows is a
     * zero-byte payload either way. What is asserted is the SHAPE, because the shape is what the host's
     * body protocol dispatches on.
     */
    @Test
    @DisplayName("Conversion: a zero-length body is a present, empty stream -- not the 204's nil")
    fun aZeroLengthBodyIsAPresentEmptyStream() {
        installModuleArtifact(BookmarkModuleProvider::class.java)
        recorderFor(BookmarkModuleProvider::class.java).response =
            HostResponse(200, mapOf(CONTENT_TYPE_HEADER to listOf(JSON_CONTENT_TYPE)), ByteArray(0))

        val outcome = dispatch(mountedBehindTheRouteMap(), ringRequest("get", BOOKMARK_PREFIX))

        val response = outcome.assertRespondedOnce()
        assertEquals(200L, outcome.status())
        val body = ringValue(response, "body")
        val stream = body as? InputStream
            ?: fail(
                "A zero-length ByteArray is a zero-length ENTITY, so it must arrive as an empty stream " +
                    "rather than as nil: nil is the bodiless 204 and the two are not interchangeable. " +
                    "It was ${body?.javaClass?.name ?: "nil"}."
            )
        assertEquals(
            0,
            stream.readBytes().size,
            "The empty entity must stay empty; nothing may be synthesized into it."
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
    // 7. The route error boundary (QA findings P6-1 and P7-1)
    //
    // WHAT WAS OBSERVED, since these assertions are otherwise unmotivated. On the `/api/bookmark`
    // path, a failure with no `:status-code` reached the retained
    // `metabase.server.middleware.exceptions/api-exception-response` and fell to its LAST branch,
    // `(merge (Throwable->map e) {:message ...} other-info)` (`exceptions.clj:53-58`). Measured
    // against a live PostgreSQL instance whose application role had lost SELECT on `card_bookmark`:
    // a 19 KB body of 203 trace entries naming the table, `metabase.bookmarks.*`, `jakarta.servlet.*`
    // and the Exposed/PostgreSQL types on the Kotlin leg, and a 72 KB body additionally carrying the
    // generated SELECT, its bound arguments and the uncompiled HoneySQL map on the retained leg --
    // while the server log held nothing but `ERROR middleware.log :: GET /api/bookmark 500 ...`,
    // because `log-api-call` wraps `respond` and sits outside `catch-api-exceptions`
    // (`src/metabase/server/handler.clj:83-86`) and by the time it runs the throwable is a response.
    //
    // So the diagnostics went to the client and nowhere else, and both halves are asserted here:
    // the client's 5xx entity carries NOTHING about the failure, and exactly one ERROR record does.
    //
    // WHY THE ASSERTIONS ARE MOSTLY ABOUT WHAT IS *NOT* SANITIZED. The retained middleware is the
    // error path of every endpoint in the product and cannot be touched (AAP 0.9.2: "no change to
    // any endpoint outside /api/bookmark"), so the boundary is route-scoped -- and a route-scoped
    // wrapper that over-reached would silently rewrite the four contract-defined error bodies of
    // `/api/bookmark`, which the differential parity gate compares byte-for-byte between the two
    // legs. Every pass-through case below is therefore a fidelity assertion, not a leniency one.
    // =============================================================================================

    @Test
    @DisplayName("ABI: errorBoundary is a Java static returning clojure.lang.IFn, callable as Clojure calls it")
    fun errorBoundaryIsAJavaStaticReturningAnIFn() {
        // Reflectively, for the reason the `ringHandler` case gives: Kotlin emits no Java static
        // implicitly, and `(RingEntryPoint/errorBoundary ...)` in
        // src/metabase/api_routes/routes.clj cannot compile against `RingEntryPoint.INSTANCE`.
        val method = RingEntryPoint::class.java.getMethod(
            "errorBoundary",
            IFn::class.java,
            String::class.java,
            String::class.java,
        )
        assertTrue(
            Modifier.isStatic(method.modifiers),
            "metabase.compat.RingEntryPoint.errorBoundary(IFn, String, String) is not a Java static, so the " +
                "route-map form (RingEntryPoint/errorBoundary ...) cannot compile. Restore @JvmStatic."
        )
        assertTrue(Modifier.isPublic(method.modifiers), "errorBoundary is not public, so Clojure cannot invoke it")
        assertEquals(
            IFn::class.java,
            method.returnType,
            "The declared return type must be clojure.lang.IFn: the route map holds a Ring handler"
        )

        val guarded = assertNotNull(
            method.invoke(null, respondingHandler(okResponse()), BOOKMARK_PREFIX, IMPLEMENTATION_KOTLIN),
            "errorBoundary returned nil; the route map would then hold nil"
        )
        assertTrue(guarded is IFn, "errorBoundary returned ${guarded.javaClass.name}, not a clojure.lang.IFn")
    }

    @Test
    @DisplayName("ABI: the guarded value satisfies clojure.core/ifn? and is the host's own OpenAPI wrapper")
    fun theGuardedValueIsAnIfnAndTheHostsOpenApiWrapper() {
        val guarded = errorBoundaryOver(respondingHandler(okResponse()))

        // Same two requirements the mounted value has, and for the same reason: `+auth` is
        // (wrap-middleware-for-open-api-spec-generation enforce-authentication), the latter is
        // `mu/defn- ... :- ifn? [handler :- ifn?]` and Malli-instrumented in dev and test, and the
        // former's specification function calls `open-api-spec` on OUR value directly
        // (src/metabase/api/routes/common.clj:87-93,109-111,15-22).
        assertEquals(
            true,
            ClojureRuntime.fn(CLOJURE_CORE_NS, "ifn?").invoke(guarded),
            "clojure.core/ifn? is false for the guarded value, so +auth's enforce-authentication would reject " +
                "it while the route map is being built"
        )
        assertEquals(
            HANDLER_WITH_OPEN_API_SPEC_CLASS,
            guarded.javaClass.name,
            "The guarded value must be the host's handler-with-open-api-spec wrapper. A bare AFn makes +auth's " +
                "specification function throw the Object-extension error the first time anything asks for the " +
                "document (src/metabase/api/open_api.clj:27-31)."
        )
    }

    @Test
    @DisplayName("ABI: the guarded value implements only the three-arity invoke the host calls")
    fun theGuardedValueImplementsOnlyTheThreeArityInvoke() {
        val guarded = errorBoundaryOver(respondingHandler(okResponse())) as IFn

        // The value the route map holds is the host's own `deftype+`, which implements
        // (invoke [_this request respond raise]) and NOTHING else
        // (src/metabase/api/open_api.clj:39-61) -- it implements `IFn` directly rather than extending
        // `AFn`, so a foreign arity is an `AbstractMethodError` rather than an `ArityException`. That
        // is asserted rather than assumed because it is the ABI the retained router relies on: the
        // three-arity call is the whole invocation contract, and a boundary that had widened it would
        // be serving requests through an arity nothing tests.
        assertFailsWith<AbstractMethodError> { guarded.invoke(Any()) }
        assertFailsWith<AbstractMethodError> { guarded.invoke(Any(), Any()) }
        assertFailsWith<AbstractMethodError> { guarded.invoke(Any(), Any(), Any(), Any()) }
    }

    @Test
    @DisplayName("OpenAPI: the boundary answers the document by delegating to the handler it wraps")
    fun theBoundaryDelegatesTheDocumentToTheHandlerItWraps() {
        val prefixesSeen = mutableListOf<Any?>()
        val document = RT.map(keyword("paths"), RT.map(MOUNT_POINT, RT.map(keyword("get"), RT.map())))
        val inner = documentedHandler(document, prefixesSeen)

        val guarded = errorBoundaryOver(inner)

        assertEquals(
            openApiSpecOf(inner, MOUNT_POINT),
            openApiSpecOf(guarded, MOUNT_POINT),
            "The boundary contributes no path, operation or parameter, so its document must be the wrapped " +
                "handler's own. Anything else changes resources/openapi/openapi.json, which two blocking " +
                "repository gates lint (package.json:531-532)."
        )
        assertEquals(
            listOf<Any?>(MOUNT_POINT, MOUNT_POINT),
            prefixesSeen,
            "The delegation must pass the fully concatenated prefix through untouched; the inner handler saw " +
                "$prefixesSeen"
        )
    }

    @Test
    @DisplayName("OpenAPI: a boundary over the mounted module produces the module's document unchanged")
    fun aBoundaryOverTheMountedModuleProducesTheSameDocument() {
        installModuleArtifact(BookmarkModuleProvider::class.java)
        val mounted = RingEntryPoint.ringHandler(BOOKMARK_PREFIX)
        val expected = openApiSpecOf(mounted, MOUNT_POINT)

        val document = openApiSpecOf(errorBoundaryOver(mounted), MOUNT_POINT)

        // The composition src/metabase/api_routes/routes.clj actually holds, asserted end to end:
        // errorBoundary(ringHandler("/bookmark")). If the boundary's wrapper were forgotten this
        // would throw the Object-extension error instead of returning a document.
        assertEquals(expected, document, "Wrapping the mounted module in the boundary changed its document")
        // Asserted against the UNGUARDED document's own key set rather than against a restatement of
        // the three paths, which is section 6's contract and is not re-derived here: what this case
        // adds is that the boundary transports whatever the module published, unchanged and without
        // throwing.
        assertEquals(
            pathsOf(expected).keys,
            pathsOf(document).keys,
            "The retained paths must survive the boundary unchanged"
        )
        assertTrue(
            pathsOf(document).containsKey(MOUNT_POINT),
            "The document must still describe $MOUNT_POINT: ${pathsOf(document).keys}"
        )
    }

    @Test
    @DisplayName("OpenAPI: a boundary over an undocumented handler reports the host's own error, not nil")
    fun aBoundaryOverAnUndocumentedHandlerReportsTheHostsOwnError() {
        // Proves the delegation is REAL rather than a stub that answers nil: a bare AFn does not
        // satisfy the protocol, and the boundary must surface the host's own diagnostic instead of
        // inventing an empty document that would silently drop three paths from the artifact.
        val guarded = errorBoundaryOver(respondingHandler(okResponse()))

        val failure = assertFailsWith<Exception> { openApiSpecOf(guarded, MOUNT_POINT) }

        assertTrue(
            rootCauseOf(failure).message.orEmpty().contains(OPEN_API_UNWRAPPED_MESSAGE),
            "Expected the host's Object-extension message; got \"${rootCauseOf(failure).message}\""
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 7a. Classification -- the transcription of `api-exception-response`'s branch selection
    // ---------------------------------------------------------------------------------------------

    @Test
    @DisplayName("Classification: a throwable with no ex-data is sanitized as a 500")
    fun aThrowableWithNoExDataIsSanitizedAsAFiveHundred() {
        val failure = leakyDatabaseFailure()

        val outcome = dispatch(errorBoundaryOver(raisingHandler(failure)), boundaryRequest("get", RELATIVE_ROOT))

        // `(ex-data e)` is nil for a plain Throwable, so the retained code's `status-code` is nil and
        // its first two branches cannot apply -- this is precisely the P6-1 case.
        assertSanitized(outcome, expectedStatus = 500L)
    }

    @Test
    @DisplayName("Classification: an explicit :status-code 500 is sanitized")
    fun anExplicitFiveHundredIsSanitized() {
        val failure = exInfo(LEAKY_MESSAGE, keyword("status-code") to 500L)

        val outcome = dispatch(errorBoundaryOver(raisingHandler(failure)), boundaryRequest("get", RELATIVE_ROOT))

        // The retained first branch is guarded by `(not= status-code 500)`, so a declared 500 renders
        // the full `Throwable->map` exactly as an undeclared one does.
        assertSanitized(outcome, expectedStatus = 500L)
    }

    @Test
    @DisplayName("Classification: a 404 with no other ex-data passes through as the same throwable")
    fun aNotFoundWithNoOtherExDataPassesThroughUntouched() {
        val failure = exInfo("Not found.", keyword("status-code") to 404L)
        val respond = RecordingContinuation(RESPOND_RETURN)
        val raise = RecordingContinuation(RAISE_RETURN)

        val returned = (errorBoundaryOver(raisingHandler(failure)) as IFn)
            .invoke(boundaryRequest("get", RELATIVE_CARD_ITEM), respond, raise)

        // The retained first branch (exceptions.clj:34-38) answers the exception's own message as a
        // plain-text body. It discloses nothing, it is contract, and the differential gate compares
        // it exactly -- so the SAME instance must reach the host, with no response substituted.
        assertTrue(respond.values.isEmpty(), "respond was invoked for a contract 404: ${respond.values}")
        assertEquals(1, raise.values.size, "raise must be invoked exactly once, got ${raise.values.size}")
        assertSame(
            failure,
            raise.values.single(),
            "A contract 404 must reach the retained middleware as the same throwable instance, so its " +
                "plain-text body is produced by the retained code and stays byte-identical between the two legs"
        )
        assertSame(RAISE_RETURN, returned, "The boundary must return what the raise continuation returned")
    }

    @Test
    @DisplayName("Classification: a validation envelope with a truthy :errors passes through")
    fun aValidationEnvelopePassesThroughUntouched() {
        val failure = exInfo(
            "Invalid parameter",
            keyword("status-code") to 400L,
            keyword("errors") to RT.map("model", "Invalid model"),
        )

        val outcome = dispatch(errorBoundaryOver(raisingHandler(failure)), boundaryRequest("post", "/bogus/1"))

        // The retained second branch (exceptions.clj:43-44) returns the ex-data itself: the Malli
        // envelope with its `errors` and `specific-errors` maps, which the frontend reads.
        assertSame(failure, outcome.assertRaisedOnce(), "The Malli validation envelope must pass through")
    }

    @Test
    @DisplayName("Classification: a 400 carrying other ex-data is sanitized and keeps its status")
    fun aFourHundredCarryingOtherExDataIsSanitizedAndKeepsItsStatus() {
        val failure = exInfo(
            LEAKY_MESSAGE,
            keyword("status-code") to 400L,
            keyword("sql") to LEAKY_SQL,
            keyword("args") to RT.vector(1L, 1L, 1L),
        )

        val outcome = dispatch(errorBoundaryOver(raisingHandler(failure)), boundaryRequest("post", "/card/42"))

        // The retained leak branch with a 4xx status: `(or status-code 500)` is 400, so the STATUS is
        // preserved and only the entity changes. Rewriting it to 500 would turn a client error into a
        // server error for a caller that is entitled to the first.
        assertSanitized(outcome, expectedStatus = 400L)
    }

    @TestFactory
    @DisplayName("Classification: each non-disclosing ex-data key alone still passes a 404 through")
    fun eachNonDisclosingExDataKeyStillPassesThrough(): List<DynamicNode> =
        NON_DISCLOSING_EX_DATA_KEY_NAMES.map { name ->
            DynamicTest.dynamicTest("$name alongside :status-code 404 is still \"no other info\"") {
                val key = if (name.contains('/')) {
                    val parts = name.split('/')
                    ClojureRuntime.keyword(parts[0], parts[1])
                } else {
                    keyword(name)
                }
                val failure = exInfo("Not found.", keyword("status-code") to 404L, key to "anything")

                val outcome = dispatch(
                    errorBoundaryOver(raisingHandler(failure)),
                    boundaryRequest("get", RELATIVE_CARD_ITEM),
                )

                // These five are the keys `api-exception-response` removes before asking whether any
                // ex-data is left (exceptions.clj:32). Getting the set wrong in either direction is
                // silent: a missing key sanitizes a contract 404, and an extra one passes a leak.
                assertSame(
                    failure,
                    outcome.assertRaisedOnce(),
                    "$name is in the retained dissoc set, so a 404 carrying only it is still the retained " +
                        "plain-text branch and must pass through"
                )
            }
        }

    @Test
    @DisplayName("Classification: a client disconnect passes through, directly and wrapped in a cause")
    fun aClientDisconnectPassesThroughDirectlyAndWrapped() {
        val direct = jettyEofException("early eof")
        val wrapped = RuntimeException("dispatch failed", RuntimeException("adapter failed", jettyEofException("eof")))

        listOf(direct, wrapped).forEach { failure ->
            val outcome = dispatch(errorBoundaryOver(raisingHandler(failure)), boundaryRequest("get", RELATIVE_ROOT))

            // `EofException` has its own retained defmethod, which logs at INFO and answers 204
            // (exceptions.clj:70-76). A client that hung up must not become a logged 500, and the
            // wrapped shape is checked too because the retained defmethod dispatches on the TOP-LEVEL
            // class and would miss it -- so the boundary walking the chain is what preserves the
            // outcome in both shapes rather than sanitizing one of them.
            assertSame(
                failure,
                outcome.assertRaisedOnce(),
                "A client disconnect must pass through: ${failure.javaClass.name}"
            )
        }
    }

    @Test
    @DisplayName("Classification: a self-referential cause chain terminates instead of looping")
    fun aSelfReferentialCauseChainTerminates() {
        // A throwable whose cause is itself is legal on the JVM (`initCause` refuses it, but the
        // two-argument constructor does not stop a graph built this way), and a naive walk would not
        // return. Asserted because the failure mode is a hung request thread, not a wrong answer.
        val looping = SelfCausedException(LEAKY_MESSAGE)

        val outcome = dispatch(errorBoundaryOver(raisingHandler(looping)), boundaryRequest("get", RELATIVE_ROOT))

        assertSanitized(outcome, expectedStatus = 500L)
    }

    @Test
    @DisplayName("Classification: raise called with something that is not a Throwable passes through")
    fun aNonThrowableRaiseValuePassesThrough() {
        val notAThrowable = "this is not a throwable"
        val guarded = errorBoundaryOver(
            ScriptedHandler { _, _, raise -> raise.invoke(notAThrowable) }
        )

        val outcome = dispatch(guarded, boundaryRequest("get", RELATIVE_ROOT))

        // Unclassifiable -- no ex-data, no cause chain, no message -- so it is handed on untouched
        // rather than turned into a sanitized 500 that would hide the caller's bug behind this
        // boundary's own body.
        assertTrue(outcome.responses.isEmpty(), "respond must not be invoked for an unclassifiable value")
        assertSame(notAThrowable, outcome.failures.single(), "The value must reach the host unchanged")
    }

    @Test
    @DisplayName("Classification: a synchronous throw out of the handler is sanitized like a raise")
    fun aSynchronousThrowIsSanitizedLikeARaise() {
        val failure = leakyDatabaseFailure()
        val guarded = errorBoundaryOver(ScriptedHandler { _, _, _ -> throw failure })

        val outcome = dispatch(guarded, boundaryRequest("get", RELATIVE_ROOT))

        // The two legs deliver the same failure differently -- the retained handler throws `ex-info`
        // synchronously and `catch-uncaught-exceptions` converts it, while `RingTypes.dispatch` calls
        // `raise` directly -- so treating them differently would make the legs diverge for a reason
        // that has nothing to do with the failure.
        assertSanitized(outcome, expectedStatus = 500L)
    }

    // ---------------------------------------------------------------------------------------------
    // 7b. The response path: a 5xx a handler RETURNED rather than threw
    // ---------------------------------------------------------------------------------------------

    @TestFactory
    @DisplayName("Response: a 5xx response is sanitized and the whole map is replaced")
    fun serverErrorResponsesAreSanitized(): List<DynamicNode> =
        listOf(500L, 503L).map { status ->
            DynamicTest.dynamicTest("a $status response is replaced entirely") {
                val leaking = RT.map(
                    keyword("status"), status,
                    keyword("headers"), clojureHeaders(mapOf(CONTENT_TYPE_HEADER to JSON_CONTENT_TYPE)),
                    keyword("body"), LEAKY_MESSAGE + " " + LEAKY_SQL,
                )

                val outcome = dispatch(
                    errorBoundaryOver(respondingHandler(leaking)),
                    boundaryRequest("get", RELATIVE_ROOT),
                )

                assertSanitized(outcome, expectedStatus = status)
                // Replaced rather than updated: a `Content-Length` or `Content-Type` computed for the
                // leaking entity must not survive next to a shorter one. `add-content-type` and
                // `wrap-streamed-json-response` label the replacement themselves.
                assertEquals(
                    setOf<Any?>(keyword("status"), keyword("body")),
                    asMap(outcome.assertRespondedOnce(), "the sanitized response").keys,
                    "The sanitized response must be exactly {:status :body}; a surviving :headers map could " +
                        "carry a stale Content-Length for a body that no longer exists"
                )
            }
        }

    @TestFactory
    @DisplayName("Response: every response that is not a 5xx passes through untouched")
    fun everyResponseThatIsNotAServerErrorPassesThroughUntouched(): List<DynamicNode> =
        untouchedResponseCases().map { (description, response) ->
            DynamicTest.dynamicTest(description) {
                val outcome = dispatch(
                    errorBoundaryOver(respondingHandler(response)),
                    boundaryRequest("get", RELATIVE_ROOT),
                )

                // The contract half of the boundary. `nil` is a handler DECLINING the request, which
                // must fall through to the host's own 404 rather than become anything here; the 204s
                // and the four error bodies are the frozen wire format of the four operations.
                assertSame(
                    response,
                    outcome.assertRespondedOnce(),
                    "$description must reach the host as the same value"
                )
            }
        }

    // ---------------------------------------------------------------------------------------------
    // 7c. What the client is given -- the whole of P6-1
    // ---------------------------------------------------------------------------------------------

    @Test
    @DisplayName("P6-1: the sanitized body carries exactly :message and :error_id, and the id is a UUID")
    fun theSanitizedBodyCarriesExactlyMessageAndErrorId() {
        val outcome = dispatch(
            errorBoundaryOver(raisingHandler(leakyDatabaseFailure())),
            boundaryRequest("get", RELATIVE_ROOT),
        )

        val body = asMap(ringValue(outcome.assertRespondedOnce(), "body"), "the sanitized body")
        assertEquals(
            setOf<Any?>(keyword(MESSAGE_KEY), keyword(ERROR_ID_KEY)),
            body.keys,
            "The body must be exactly {:message :error_id}; every additional key is a disclosure decision " +
                "nobody made"
        )
        assertEquals(
            SANITIZED_MESSAGE_TEXT,
            body[keyword(MESSAGE_KEY)],
            "The text must match the retained hide-stacktraces branch (exceptions.clj:46-49) so an operator " +
                "who enables that setting product-wide sees one message rather than two"
        )
        val errorId = body[keyword(ERROR_ID_KEY)] as? String
            ?: fail("The :error_id is ${body[keyword(ERROR_ID_KEY)]}, which is not a string")
        assertEquals(
            errorId,
            UUID.fromString(errorId).toString(),
            "The :error_id must be a parseable UUID: it is what a user quotes and an operator greps for"
        )
    }

    @Test
    @DisplayName("P6-1: the sanitized response discloses nothing about the failure, the schema or the SQL")
    fun theSanitizedResponseDisclosesNothingAboutTheFailure() {
        val outcome = dispatch(
            errorBoundaryOver(raisingHandler(leakyDatabaseFailure())),
            boundaryRequest("get", RELATIVE_ROOT),
        )
        val response = outcome.assertRespondedOnce()

        // Asserted twice over, because the two renderings can disagree: `pr-str` is what a Clojure
        // reader sees and `metabase.util.json/encode` is what the retained JSON middleware actually
        // writes to the socket (src/metabase/server/middleware/json.clj:62-68).
        val printed = ClojureRuntime.fn(CLOJURE_CORE_NS, "pr-str").invoke(response) as String
        val encoded = ClojureRuntime.fn(JSON_NS, JSON_ENCODE_FN).invoke(ringValue(response, "body")) as String

        FORBIDDEN_DISCLOSURES.forEach { forbidden ->
            assertFalse(
                printed.contains(forbidden, ignoreCase = true),
                "The sanitized response discloses \"$forbidden\": $printed"
            )
            assertFalse(
                encoded.contains(forbidden, ignoreCase = true),
                "The serialized body discloses \"$forbidden\": $encoded"
            )
        }
        // The measured baseline was 19,499 bytes on one leg and 72,021 on the other; the replacement
        // is a fixed two-key entity, so its size is bounded by construction rather than by the size
        // of the failure. Asserted as an order of magnitude, not a byte count.
        assertTrue(
            encoded.length < MAX_SANITIZED_BODY_LENGTH,
            "The sanitized body is ${encoded.length} characters, which is too large to be two short keys: $encoded"
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 7d. What the protected log is given -- the whole of P7-1
    //
    // Captured through the REAL Log4j 2 path: `metabase.logger.core/messages` returns the entries the
    // host's own `metabase-appender` buffered, which is the same buffer `/api/logger/logs` serves
    // (`src/metabase/logger/core.clj:30-34,43-50`). A stubbed logger would prove that some object was
    // called; this proves the record reaches the host's provider, at ERROR, with the throwable.
    //
    // ONE EMISSION IS NOT ONE BUFFERED ENTRY, and the difference is measured rather than assumed.
    // `metabase.logger.core` attaches its appender to EVERY existing LoggerConfig when it loads, so a
    // single event is buffered once per config that matches -- observed as two entries per emission in
    // a `:dev:test` JVM, from the `metabase` config and the root config. Every count assertion below
    // is therefore against a fan-out measured in the same test, through the identical var path, which
    // is what makes "exactly one record per failure" testable without hard-coding the host's layout.
    // ---------------------------------------------------------------------------------------------

    @Test
    @DisplayName("P7-1: exactly one ERROR record per failure, at metabase.compat.error-boundary, with the throwable")
    fun exactlyOneErrorRecordIsWrittenPerFailure() {
        val fanOut = measureAppenderFanOut()
        val failure = leakyDatabaseFailure()

        val outcome = dispatch(
            errorBoundaryOver(raisingHandler(failure)),
            boundaryRequest("get", RELATIVE_CARD_ITEM),
        )

        val errorId = sanitizedErrorId(outcome)
        val records = boundaryRecordsFor(errorId)
        assertEquals(
            fanOut,
            records.size,
            "One failure must produce exactly one emission. The host buffers each emission $fanOut times, so " +
                "$fanOut entries is one record and ${fanOut * 2} would be two -- a duplicated diagnostic an " +
                "operator would read as two failures."
        )
        records.forEach { record ->
            assertEquals(
                "ERROR",
                record[keyword("level")].toString(),
                "The record must be at ERROR: it is a request that failed, and INFO would not reach a default " +
                    "production configuration's attention"
            )
            assertEquals(
                ERROR_BOUNDARY_LOGGER_NAME,
                record[keyword("fqns")],
                "The record must come from the logger an operator greps for"
            )
            val stackFrames = asList(
                record[keyword("exception")] ?: fail("The record carries no exception; P7-1's whole point is that " +
                    "the throwable reaches the protected log"),
                "the buffered stack frames",
            )
            assertTrue(
                stackFrames.any { frame -> frame.toString().contains(LEAKY_MESSAGE) },
                "The buffered frames must be the original throwable's: $stackFrames"
            )
        }
    }

    // =============================================================================================
    // 8. DB-call telemetry: the number the host's own request log prints
    //
    // `metabase.server.middleware.log/log-api-call` wraps every API request in
    // `toucan2.execute/with-call-count` (`src/metabase/server/middleware/log.clj:217-238`, mounted at
    // `src/metabase/server/handler.clj:86`) and prints `"%.0fms (%s DB calls)"` (`:49-55`). The count
    // is taken by a 0-arity function bound per request over `*call-count-thunk*` in `toucan2.pipeline`
    // (`toucan2/execute.clj:104-112`), which toucan invokes once per query from its own pipeline
    // (`toucan2/pipeline.clj:57-62`). A ported module never enters that pipeline, so unless the
    // connection it is handed reports its own statements the log says `(0 DB calls)` for real work --
    // which it did, for every GET, DELETE and 1,001-statement PUT the QA run exercised.
    //
    // These four assertions are the unit half of that contract: a real in-memory H2 connection, no
    // application database and no Metabase harness, with the thunk bound directly over the Var the
    // host binds. The connection is obtained through `AppDbDataSource().connection` on the AMBIENT
    // branch, so what is under test is the production acquisition path -- counting wrapper over
    // borrowed connection -- and not a wrapper constructed by the test.
    // =============================================================================================

    /**
     * A stand-in for the thunk the host binds: a 0-arity function that increments a counter.
     *
     * An [AFn] subclass, not a Kotlin lambda, because that is what `toucan2.execute` binds -- a
     * compiled Clojure `(fn [] ...)`, which is an `AFn`. `AppDbDataSource` invokes it through
     * `java.lang.Runnable`, which `IFn` extends and `AFn` implements by calling the no-argument
     * `invoke` overridden here, so this double exercises exactly that route rather than a
     * convenient approximation of it.
     *
     * The counter is an [AtomicInteger] for visibility rather than for contention: one thread
     * writes it and one thread reads it, and they are the same thread.
     */
    private class RecordingCallCountThunk : AFn() {
        val invocations: AtomicInteger = AtomicInteger()

        override fun invoke(): Any? {
            invocations.incrementAndGet()
            return null
        }
    }

    /** A thunk that fails, so it can be established that a failing counter is not a failing query. */
    private class ThrowingCallCountThunk : AFn() {
        override fun invoke(): Any? =
            throw IllegalStateException("the host's call-count thunk failed")
    }

    /**
     * Run [body] against a counted connection over a fresh in-memory database, with [thunk] bound
     * over the host's call-count Var for the duration.
     *
     * The probe table is created on the OWNER connection before the bindings are pushed, so the DDL
     * is deliberately outside the counted window: every increment the assertions see is one the body
     * caused.
     *
     * The connection handed to [body] comes from `AppDbDataSource().connection` with the owner bound
     * over `*current-connectable*`, which is the ambient branch -- the same path a ported module
     * takes inside a host fixture transaction. Closing it is inert, so the owner survives the body
     * and `use` closes it afterwards.
     *
     * @param thunk the value to bind: a [RecordingCallCountThunk], a [ThrowingCallCountThunk], `null`
     *   for "no counter" -- which is also the Var's root value (`toucan2/pipeline.clj:35-38`) -- or
     *   anything else, to establish that a value that is not invokable is treated as no counter.
     */
    private fun <T> withCountedProbeConnection(thunk: Any?, body: (Connection) -> T): T {
        ClojureRuntime.require(TOUCAN_CONNECTION_NS)
        ClojureRuntime.require(TOUCAN_PIPELINE_NS)
        val connectable = RT.`var`(TOUCAN_CONNECTION_NS, CURRENT_CONNECTABLE_VAR)
        val callCount = RT.`var`(TOUCAN_PIPELINE_NS, CALL_COUNT_THUNK_VAR)

        return DriverManager.getConnection(ambientProbeUrl()).use { owner ->
            owner.createStatement().use { statement -> statement.execute(COUNT_PROBE_TABLE_DDL) }
            Var.pushThreadBindings(RT.map(connectable, owner, callCount, thunk))
            try {
                body(AppDbDataSource().connection)
            } finally {
                Var.popThreadBindings()
            }
        }
    }

    /** The probe table's row count on [connection]. */
    private fun countProbeRowsOn(connection: Connection): Int =
        connection.createStatement().use { statement ->
            statement.executeQuery(COUNT_PROBE_COUNT).use { rows ->
                assertTrue(rows.next(), "A count query returns a row")
                rows.getInt(1)
            }
        }

    /**
     * Every ordinary statement execution reports exactly one DB call, whichever member ran it.
     *
     * Four executions through three different members -- `Statement.executeUpdate`,
     * `PreparedStatement.executeUpdate`, `Statement.executeQuery` and `Statement.execute` -- because
     * a wrapper that covered one and forwarded another would count reads and lose writes, or the
     * reverse, and either way the log would report a number that was neither right nor obviously
     * wrong. The count is asserted after each one rather than only at the end, so a member that
     * counted twice is distinguishable from a member that counted none.
     *
     * `Statement.getConnection()` is asserted to be the counted connection, which closes the one
     * route by which a caller holding a counted statement could obtain an uncounted connection.
     */
    @Test
    @DisplayName("AppDbDataSource: every statement execution reports one DB call to the host's counter")
    fun everyStatementExecutionReportsOneDbCall() {
        val thunk = RecordingCallCountThunk()

        withCountedProbeConnection(thunk) { connection ->
            connection.createStatement().use { statement ->
                assertSame(
                    connection,
                    statement.connection,
                    "A counted statement must name the counted connection, not the one underneath it: " +
                        "otherwise a caller holding a statement can create uncounted statements from it."
                )
                statement.executeUpdate(COUNT_PROBE_LITERAL_INSERT)
            }
            assertEquals(
                1,
                thunk.invocations.get(),
                "Statement.executeUpdate must report exactly one DB call, which is toucan's own " +
                    "granularity: its counting method is a `:before` that fires once per query " +
                    "(`toucan2/pipeline.clj:57-62`)."
            )

            connection.prepareStatement(COUNT_PROBE_INSERT).use { statement ->
                statement.setInt(1, 2)
                statement.executeUpdate()
            }
            assertEquals(
                2,
                thunk.invocations.get(),
                "PreparedStatement.executeUpdate must report one DB call. Exposed issues every write " +
                    "through a prepared statement, so a wrapper that missed this member would report " +
                    "zero for every create, delete and ordering replacement."
            )

            assertEquals(
                2,
                countProbeRowsOn(connection),
                "Both inserts must have reached the database: counting must not replace executing."
            )
            assertEquals(
                3,
                thunk.invocations.get(),
                "Statement.executeQuery must report one DB call -- the GET list query's own member."
            )

            connection.createStatement().use { statement -> statement.execute(COUNT_PROBE_LITERAL_INSERT) }
            assertEquals(
                4,
                thunk.invocations.get(),
                "Statement.execute must report one DB call as well; the return type is not the contract."
            )
        }
    }

    /**
     * A batch reports one DB call PER ENTRY, and a discarded batch reports none.
     *
     * Per entry rather than per statement, because per statement would be accurate and useless: the
     * retained implementation's 1,000-entry `PUT /api/bookmark/ordering` logs 1,001 DB calls -- one
     * delete and one per row -- and the whole point of the number is that the two implementations'
     * logs can be compared for the same request. A batched port that reported `1` would look like a
     * thousand-fold improvement that had not happened.
     *
     * `clearBatch` is asserted in the same test because the two are one rule: the count owed is the
     * number of entries queued SINCE the last execution or clear, so a batch that is built and then
     * discarded owes nothing, and a wrapper that only ever added would over-report the next batch by
     * everything it had ever queued.
     */
    @Test
    @DisplayName("AppDbDataSource: a batch reports one DB call per entry, and a cleared batch none")
    fun aBatchReportsOneDbCallPerEntry() {
        val thunk = RecordingCallCountThunk()

        withCountedProbeConnection(thunk) { connection ->
            connection.prepareStatement(COUNT_PROBE_INSERT).use { statement ->
                repeat(COUNTED_BATCH_SIZE) { index ->
                    statement.setInt(1, index)
                    statement.addBatch()
                }
                assertEquals(
                    0,
                    thunk.invocations.get(),
                    "addBatch queues a row; it executes nothing, so it must report nothing."
                )
                statement.executeBatch()
                assertEquals(
                    COUNTED_BATCH_SIZE,
                    thunk.invocations.get(),
                    "executeBatch must report one DB call for each of the $COUNTED_BATCH_SIZE queued " +
                        "entries, so a 1,000-row ordering replacement reports 1,000 and is comparable " +
                        "with the retained implementation's 1,001."
                )

                repeat(COUNTED_BATCH_SIZE) { index ->
                    statement.setInt(1, index)
                    statement.addBatch()
                }
                statement.clearBatch()
                statement.executeBatch()
                assertEquals(
                    COUNTED_BATCH_SIZE,
                    thunk.invocations.get(),
                    "A batch that was cleared before execution sent nothing, so it owes nothing -- and " +
                        "the entries it once held must not be attributed to the empty execution that " +
                        "followed."
                )
            }

            assertEquals(
                COUNTED_BATCH_SIZE,
                countProbeRowsOn(connection),
                "The batch must have inserted its $COUNTED_BATCH_SIZE rows, and the cleared one none."
            )
        }
    }

    @Test
    @DisplayName("P7-1: the record names the route, method, URI, operation, implementation, stage and error id")
    fun theRecordNamesEveryFieldNeededToDiagnoseTheFailure() {
        measureAppenderFanOut()

        val outcome = dispatch(
            errorBoundaryOver(raisingHandler(leakyDatabaseFailure())),
            boundaryRequest("post", RELATIVE_CARD_ITEM),
        )

        val errorId = sanitizedErrorId(outcome)
        val message = boundaryRecordsFor(errorId).first()[keyword("msg")].toString()
        listOf(
            BOOKMARK_PREFIX,
            "POST",
            "$MOUNT_POINT$RELATIVE_CARD_ITEM",
            "operation=$RELATIVE_CARD_ITEM",
            "implementation=$IMPLEMENTATION_KOTLIN",
            "stage=$STAGE_MODULE_DISPATCH",
            "error_id=$errorId",
            RuntimeException::class.java.name,
        ).forEach { expected ->
            assertTrue(
                message.contains(expected),
                "The record must name \"$expected\" -- P7-1 asks for the route, the operation, the module and a " +
                    "safe failure stage, with the identifier the client was given. The message was: $message"
            )
        }
        // The identifier is what joins the two outputs. A record with its own id would leave a user's
        // report unmatchable against the log, which is the state P7-1 describes.
        assertTrue(
            message.contains(errorId),
            "The record's error_id must be the one in the client's body; the body said $errorId"
        )
    }

    @Test
    @DisplayName("P7-1: the record carries no query string, header, body or session key")
    fun theRecordCarriesNoRequestSecrets() {
        measureAppenderFanOut()
        val request = boundaryRequest(
            "put",
            RELATIVE_ORDERING,
            mapOf(
                RING_QUERY_STRING to SECRET_QUERY_STRING,
                RING_HEADERS to clojureHeaders(
                    mapOf(
                        "x-metabase-session" to SECRET_SESSION_KEY,
                        "authorization" to SECRET_AUTHORIZATION,
                        "cookie" to SECRET_COOKIE,
                    )
                ),
                RING_BODY to ByteArrayInputStream(SECRET_REQUEST_BODY.toByteArray(StandardCharsets.UTF_8)),
            ),
        )

        val outcome = dispatch(errorBoundaryOver(raisingHandler(leakyDatabaseFailure())), request)

        val message = boundaryRecordsFor(sanitizedErrorId(outcome)).first()[keyword("msg")].toString()
        listOf(
            SECRET_QUERY_STRING,
            SECRET_SESSION_KEY,
            SECRET_AUTHORIZATION,
            SECRET_COOKIE,
            SECRET_REQUEST_BODY,
            LEAKY_SQL,
        ).forEach { secret ->
            assertFalse(
                message.contains(secret),
                "The protected log must not accumulate request secrets; it carried \"$secret\": $message"
            )
        }
    }

    @Test
    @DisplayName("P7-1: a 5xx response is recorded with the module-response stage")
    fun aServerErrorResponseIsRecordedWithItsOwnStage() {
        measureAppenderFanOut()
        val leaking = RT.map(keyword("status"), 500L, keyword("body"), LEAKY_MESSAGE)

        val outcome = dispatch(
            errorBoundaryOver(respondingHandler(leaking)),
            boundaryRequest("get", RELATIVE_ROOT),
        )

        // A distinct stage because the two are distinct faults: a handler that RETURNED a 5xx has not
        // thrown, so there is no throwable to attach, and an operator reading `module-response` knows
        // not to look for one.
        val record = boundaryRecordsFor(sanitizedErrorId(outcome)).first()
        assertTrue(
            record[keyword("msg")].toString().contains("stage=$STAGE_MODULE_RESPONSE"),
            "Expected the module-response stage: ${record[keyword("msg")]}"
        )
        assertNull(
            record[keyword("exception")],
            "A 5xx response carries no throwable, so the record must not claim one"
        )
    }

    @Test
    @DisplayName("P7-1: the rollback implementation is named in its own records")
    fun theRollbackImplementationIsNamedInItsOwnRecords() {
        measureAppenderFanOut()
        val guarded = RingEntryPoint.errorBoundary(
            raisingHandler(leakyDatabaseFailure()),
            BOOKMARK_PREFIX,
            IMPLEMENTATION_CLOJURE,
        )

        val outcome = dispatch(guarded, boundaryRequest("get", RELATIVE_ROOT))

        // The leak is inherited from the retained middleware, so it is present on the
        // `-Dmb.bookmarks.impl=clojure` leg too -- with a LARGER body, because Toucan's ex-data adds
        // `sql`, `args` and `uncompiled`. Both arms of the switch are wrapped, and the label is how a
        // record says which one served the request.
        assertSanitized(outcome, expectedStatus = 500L)
        assertTrue(
            boundaryRecordsFor(sanitizedErrorId(outcome)).first()[keyword("msg")].toString()
                .contains("implementation=$IMPLEMENTATION_CLOJURE"),
            "The rollback leg's records must name it, or a bug report cannot be attributed to an implementation"
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 7e. The message builder, tested as the pure function it is
    // ---------------------------------------------------------------------------------------------

    @Test
    @DisplayName("Message: every field is present and nothing else is")
    fun theMessageBuilderNamesEveryFieldAndNothingElse() {
        val message = errorBoundaryLogMessage(
            prefix = BOOKMARK_PREFIX,
            implementation = IMPLEMENTATION_KOTLIN,
            stage = STAGE_MODULE_DISPATCH,
            method = "DELETE",
            uri = "$MOUNT_POINT$RELATIVE_CARD_ITEM",
            operation = RELATIVE_CARD_ITEM,
            errorId = FIXED_ERROR_ID,
            failure = "java.sql.SQLException",
        )

        assertEquals(
            "Request failed inside the /bookmark route error boundary: stage=module-dispatch " +
                "implementation=kotlin route-prefix=/bookmark method=DELETE uri=/api/bookmark/card/42 " +
                "operation=/card/42 error_id=$FIXED_ERROR_ID failure=java.sql.SQLException. " +
                "The client received a generic response; the throwable is attached to this record.",
            message,
            "The line is asserted whole rather than by substring, so a field silently dropped or renamed is a " +
                "failure here rather than an operator's problem later"
        )
    }

    @Test
    @DisplayName("Message: an unreadable field is named rather than left empty")
    fun theMessageBuilderNamesAnAbsentFieldUnknown() {
        val message = errorBoundaryLogMessage(
            prefix = BOOKMARK_PREFIX,
            implementation = IMPLEMENTATION_KOTLIN,
            stage = STAGE_MODULE_RESPONSE,
            method = null,
            uri = null,
            operation = null,
            errorId = FIXED_ERROR_ID,
            failure = null,
        )

        // An empty `method=` would read as a bug in the logging rather than as a fact about the
        // request, and a record nobody trusts is a record nobody uses.
        listOf("method=unknown", "uri=unknown", "operation=unknown", "failure=unknown").forEach { expected ->
            assertTrue(message.contains(expected), "Expected \"$expected\" in: $message")
        }
    }

    @Test
    @DisplayName("Message: control characters are neutralised and over-long values truncated")
    fun theMessageBuilderNeutralisesControlCharactersAndTruncates() {
        val forged = "/card/42\nERROR forged :: an injected second log line"
        val overlong = "/card/" + "9".repeat(OVERLONG_FIELD_LENGTH)

        val message = errorBoundaryLogMessage(
            prefix = BOOKMARK_PREFIX,
            implementation = IMPLEMENTATION_KOTLIN,
            stage = STAGE_MODULE_DISPATCH,
            method = "GET",
            uri = overlong,
            operation = forged,
            errorId = FIXED_ERROR_ID,
            failure = null,
        )

        // `method`, `uri` and `operation` are client-controlled. Jetty rejects a newline in a request
        // target long before it reaches the boundary, but a log line assembled from client input is
        // worth making unforgeable rather than arguing about reachability.
        assertFalse(message.contains('\n'), "A newline in a field must not be able to start a second line: $message")
        assertTrue(message.contains("operation=/card/42?ERROR forged"), "The newline should be replaced: $message")
        assertFalse(message.contains(overlong), "The over-long field must not appear whole: $message")
        assertTrue(
            message.contains("uri=" + overlong.take(LOGGED_FIELD_BOUND) + "... "),
            "An over-long field must be truncated at $LOGGED_FIELD_BOUND characters and marked: $message"
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 7f. Exactly once
    // ---------------------------------------------------------------------------------------------

    @Test
    @DisplayName("Exactly once: the sanitize path answers respond once and never raises")
    fun theSanitizePathAnswersRespondOnceAndNeverRaises() {
        val outcome = dispatch(
            errorBoundaryOver(raisingHandler(leakyDatabaseFailure())),
            boundaryRequest("get", RELATIVE_ROOT),
        )

        assertEquals(1, outcome.responses.size, "respond must be invoked exactly once, not ${outcome.responses.size}")
        assertTrue(
            outcome.failures.isEmpty(),
            "raise must not be invoked as well: answering both corrupts a response already in flight"
        )
        assertSame(
            RESPOND_RETURN,
            outcome.returnedValue(),
            "The boundary must return what respond returned, because the retained chain propagates that value " +
                "outward and Metabase's test client reads the outermost one as the response " +
                "(test/metabase/test/http_client.clj:407)"
        )
    }

    @Test
    @DisplayName("Exactly once: a failure after the response is rethrown rather than answered again")
    fun aFailureAfterTheResponseIsRethrownRatherThanAnsweredAgain() {
        measureAppenderFanOut()
        val respond = RecordingContinuation(RESPOND_RETURN)
        val raise = RecordingContinuation(RAISE_RETURN)
        val guarded = errorBoundaryOver(
            ScriptedHandler { _, innerRespond, _ ->
                innerRespond.invoke(okResponse())
                throw IllegalStateException(POST_RESPONSE_FAILURE)
            }
        ) as IFn

        val failure = assertFailsWith<IllegalStateException> {
            guarded.invoke(boundaryRequest("get", RELATIVE_ROOT), respond, raise)
        }

        // A failure arriving once the host has its answer is a fault in the handler, not a response to
        // be produced. Sanitizing it would mean a second `respond` on a response already in flight,
        // and swallowing it would hide the fault entirely -- so it is recorded and rethrown.
        assertEquals(POST_RESPONSE_FAILURE, failure.message, "The original failure must be rethrown unchanged")
        assertEquals(1, respond.values.size, "respond must still have been invoked exactly once")
        assertTrue(raise.values.isEmpty(), "raise must not be invoked for a post-response fault")
        assertTrue(
            boundaryRecordsWith(POST_RESPONSE_STAGE_MARKER).isNotEmpty(),
            "The post-response fault must still be recorded, with its own stage, or it reaches nobody"
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 7g. The two facts the boundary must keep true about the retained middleware it answers ahead of
    // ---------------------------------------------------------------------------------------------

    @Test
    @DisplayName("Message: the closing sentence describes the stage's actual outcome")
    fun theMessageBuilderDescribesTheOutcomeOfEachStage() {
        val answered = listOf(STAGE_MODULE_DISPATCH, STAGE_MODULE_RESPONSE).map { stage ->
            stage to errorBoundaryLogMessage(
                prefix = BOOKMARK_PREFIX,
                implementation = IMPLEMENTATION_KOTLIN,
                stage = stage,
                method = "GET",
                uri = MOUNT_POINT,
                operation = RELATIVE_ROOT,
                errorId = FIXED_ERROR_ID,
                failure = null,
            )
        }
        answered.forEach { (stage, message) ->
            assertTrue(
                message.endsWith("The client received a generic response; the throwable is attached to this record."),
                "The $stage record must say the client was answered, because it was: $message"
            )
        }

        val afterResponse = errorBoundaryLogMessage(
            prefix = BOOKMARK_PREFIX,
            implementation = IMPLEMENTATION_KOTLIN,
            stage = POST_RESPONSE_STAGE_MARKER.substringAfter('='),
            method = "GET",
            uri = MOUNT_POINT,
            operation = RELATIVE_ROOT,
            errorId = FIXED_ERROR_ID,
            failure = "java.lang.IllegalStateException",
        )

        // The post-response fault is re-thrown, not answered. A record claiming a generic response
        // there would send whoever reads it hunting for a 500 the client never received -- which is
        // the misdescribed-diagnostic failure P7-1 exists to close, in miniature.
        assertFalse(
            afterResponse.contains("The client received a generic response"),
            "The post-response record must not claim a response the client never got: $afterResponse"
        )
        assertTrue(
            afterResponse.endsWith(
                "The host had already been answered, so this failure was re-thrown to the retained exception " +
                    "middleware rather than answered here; the throwable is attached to this record."
            ),
            "The post-response record must say what actually happened to the failure: $afterResponse"
        )
    }

    @Test
    @DisplayName("Counter: an unhandled failure still increments :metabase-api/unhandled-errors")
    fun anUnhandledFailureStillIncrementsTheRetainedUnhandledErrorCounter() {
        // `api-exception-response` counts an unhandled API failure before it builds a body
        // (`src/metabase/server/middleware/exceptions.clj:58-59`). The boundary answers those
        // failures through `respond`, so that middleware never sees them -- and a counter that
        // silently stops moving while a route fails is precisely the observability regression P7-1
        // is about. The condition is reproduced exactly: `(nil? status-code)`, nothing wider.
        val counted = recordedCounterMetrics {
            assertSanitized(dispatch(errorBoundaryOver(raisingHandler(leakyDatabaseFailure())), rootRequest()), 500L)
        }

        assertEquals(
            listOf(UNHANDLED_ERRORS_METRIC),
            counted,
            "An unhandled failure must increment exactly the metric the retained middleware increments, once"
        )
    }

    @TestFactory
    @DisplayName("Counter: nothing else increments it")
    fun onlyAnUnhandledFailureIncrementsTheCounter(): List<DynamicNode> =
        listOf(
            Triple(
                "a failure that carries its own status-code",
                { errorBoundaryOver(raisingHandler(exInfo(LEAKY_MESSAGE, keyword("status-code") to 400L, keyword("sql") to LEAKY_SQL))) },
                true
            ),
            Triple(
                "a 5xx the implementation returned as a response",
                { errorBoundaryOver(respondingHandler(RT.map(keyword("status"), 503L, keyword("body"), LEAKY_SQL))) },
                true
            ),
            Triple(
                "a contract 404 that passes through",
                { errorBoundaryOver(raisingHandler(exInfo("Not found.", keyword("status-code") to 404L))) },
                false
            ),
        ).map { (what, build, _) ->
            DynamicTest.dynamicTest(what) {
                val counted = recordedCounterMetrics { dispatch(build(), rootRequest()) }
                assertTrue(
                    counted.isEmpty(),
                    "The retained middleware does not count $what -- `(nil? status-code)` is its whole " +
                        "condition -- so the boundary must not either, got $counted"
                )
            }
        }

    // =============================================================================================
    // Error-boundary helpers
    // =============================================================================================

    /**
     * Runs [body] with a recording analytics reporter installed, and answers the metrics counted.
     *
     * The reporter is installed through the host's own `set-reporter!`/`get-reporter`
     * (`src/metabase/analytics_interface/core.cljc:50-58`) and restored in a `finally`, so nothing
     * else in this JVM observes it. It is a `java.lang.reflect.Proxy` over the protocol's generated
     * interface rather than a hand-written class because that interface is not on this module's
     * COMPILE classpath -- only its test runtime one -- and a proxy is what lets the assertion be
     * made against the real var rather than against a stub of it.
     *
     * ## Only the dispatch thread's increments are recorded, and that is a correctness requirement
     *
     * `set-reporter!` replaces the reporter for the whole JVM, so while it is installed this proxy
     * sees every counter EVERY thread reports -- including the retained runtime's own background
     * work. That is not hypothetical: a MySQL-leg run of this suite recorded
     * `:metabase-mq/queue-poll-results`, incremented by the queue poller's own loop
     * (`src/metabase/mq/queue/polling.clj:176`), inside the window of a case asserting that the
     * boundary counts NOTHING -- so the case failed on another subsystem's timing rather than on
     * anything the boundary did. The same noise would corrupt the positive case, which asserts the
     * recorded list equals exactly one metric.
     *
     * Scoping to the thread that called this function is exact rather than approximate, because
     * dispatch through the boundary is synchronous on the caller's thread by construction: AAP
     * §0.7.3 forbids an executor, async servlet, future or pool between the Ring handler and the
     * module, since the acting principal lives in a thread-local Clojure binding. An increment
     * arriving on another thread therefore cannot be the boundary's, and the assertions keep their
     * full strength -- any counter the boundary itself touches still lands here, whatever its name.
     * It also removes a data race: [counted] is a plain list, and only one thread now appends to it.
     */
    private fun recordedCounterMetrics(body: () -> Unit): List<Any?> {
        val counted = mutableListOf<Any?>()
        val dispatchThread = Thread.currentThread()
        // The interface is taken from the protocol map's own `:on-interface` rather than by name:
        // Clojure GENERATES it when the namespace loads, into its dynamic classloader, so
        // `Class.forName` from this class cannot see it (verified -- it fails with
        // ClassNotFoundException). Asking the protocol also means the munged interface NAME never
        // appears here, only its munged method name, which the proxy has to match on.
        val protocol = ClojureRuntime.deref(ANALYTICS_NS, REPORTER_PROTOCOL) as? IPersistentMap
            ?: fail("$ANALYTICS_NS/$REPORTER_PROTOCOL is not a protocol map")
        val reporterInterface = protocol.valAt(keyword("on-interface")) as? Class<*>
            ?: fail("$ANALYTICS_NS/$REPORTER_PROTOCOL carries no :on-interface class")
        val recorder = java.lang.reflect.Proxy.newProxyInstance(
            reporterInterface.classLoader,
            arrayOf(reporterInterface),
        ) { _, method, arguments ->
            // Thread-scoped on purpose -- see the note above. `body()` runs on this thread and the
            // boundary never leaves it, so anything reported from elsewhere is another subsystem's.
            if (method.name == INC_INTERFACE_METHOD && Thread.currentThread() === dispatchThread) {
                counted += arguments?.firstOrNull()
            }
            null
        }
        val previous = ClojureRuntime.fn(ANALYTICS_NS, "get-reporter").invoke()
        val setReporter = ClojureRuntime.fn(ANALYTICS_NS, "set-reporter!")
        setReporter.invoke(recorder)
        try {
            body()
        } finally {
            setReporter.invoke(previous)
        }
        return counted.toList()
    }

    /** The request every counter case drives: `GET` at the prefix root. */
    private fun rootRequest(): Any = boundaryRequest("get", RELATIVE_ROOT)

    /** A handler that does exactly one scripted thing per request, with the host's own arity. */
    private class ScriptedHandler(
        private val behaviour: (request: Any?, respond: IFn, raise: IFn) -> Any?,
    ) : AFn() {

        override fun invoke(request: Any?, respond: Any?, raise: Any?): Any? =
            behaviour(request, respond as IFn, raise as IFn)
    }

    /**
     * A throwable whose cause is itself.
     *
     * `initCause` refuses this, so it is built by overriding the accessor -- which is exactly the
     * shape a bounded, cycle-guarded chain walk has to survive.
     */
    private class SelfCausedException(message: String) : RuntimeException(message) {
        override val cause: Throwable get() = this
    }

    /** The boundary under test, over [delegate], on the Kotlin leg. */
    private fun errorBoundaryOver(delegate: IFn): Any =
        RingEntryPoint.errorBoundary(delegate, BOOKMARK_PREFIX, IMPLEMENTATION_KOTLIN)

    /** A handler that answers [response] through `respond`. */
    private fun respondingHandler(response: Any?): IFn =
        ScriptedHandler { _, respond, _ -> respond.invoke(response) }

    /** A handler that hands [failure] to `raise`, as `RingTypes.dispatch` does. */
    private fun raisingHandler(failure: Any?): IFn =
        ScriptedHandler { _, _, raise -> raise.invoke(failure) }

    /** An OpenAPI-capable handler whose specification function records the prefixes it is asked for. */
    private fun documentedHandler(document: Any?, prefixesSeen: MutableList<Any?>): IFn {
        val specFunction = object : AFn() {
            override fun invoke(prefix: Any?): Any? {
                prefixesSeen += prefix
                return document
            }
        }
        return ClojureRuntime.fn(OPEN_API_NS, "handler-with-open-api-spec")
            .invoke(respondingHandler(okResponse()), specFunction) as? IFn
            ?: fail("$OPEN_API_NS/handler-with-open-api-spec did not return a Ring handler")
    }

    /** An ordinary successful response, for the paths where its content is immaterial. */
    private fun okResponse(): Any = RT.map(keyword("status"), 200L, keyword("body"), RT.vector())

    /**
     * A Ring request shaped as the route map delivers it: absolute `:uri`, relative `:path-info`.
     *
     * Distinct from [ringRequest], which builds the request as it arrives BELOW `/api` for the tests
     * that drive the host's own dispatcher. The boundary sits inside the mount, so what it sees is
     * the already-rewritten pair, and asserting the log's `uri` and `operation` fields requires both
     * halves to be exactly what production supplies (`src/metabase/api/util/handlers.clj:18-25`).
     */
    private fun boundaryRequest(method: String, relativePath: String, extras: Map<String, Any?> = emptyMap()): Any {
        val entries = mutableListOf<Any?>()
        entries += keyword(RING_REQUEST_METHOD)
        entries += Keyword.intern(null, method.lowercase())
        entries += keyword(RING_URI)
        entries += MOUNT_POINT + if (relativePath == RELATIVE_ROOT) "" else relativePath
        entries += keyword(RING_PATH_INFO)
        entries += relativePath
        if (!extras.containsKey(RING_HEADERS)) {
            entries += keyword(RING_HEADERS)
            entries += clojureHeaders(emptyMap())
        }
        extras.forEach { (name, value) ->
            entries += keyword(name)
            entries += value
        }
        return RT.map(*entries.toTypedArray())
    }

    /** `ex-info`, built through Clojure's own constructor so the ex-data is a real `IPersistentMap`. */
    private fun exInfo(message: String, vararg data: Pair<Any?, Any?>): Throwable {
        val entries = mutableListOf<Any?>()
        data.forEach { (key, value) ->
            entries += key
            entries += value
        }
        return ClojureRuntime.fn(CLOJURE_CORE_NS, "ex-info").invoke(message, RT.map(*entries.toTypedArray()))
            as? Throwable
            ?: fail("clojure.core/ex-info did not return a Throwable")
    }

    /**
     * The shape P6-1 was reproduced with: a wrapped database failure carrying no `:status-code`.
     *
     * A cause chain rather than a single throwable, because that is what reaches the boundary in
     * production -- Spring's `DispatcherServlet` wraps the Exposed/PostgreSQL failure -- and because a
     * `Throwable->map` of a chain is what produced the `via` and `cause` keys the measured body had.
     */
    private fun leakyDatabaseFailure(): Throwable =
        RuntimeException(
            LEAKY_MESSAGE,
            SQLException("$LEAKY_MESSAGE; statement was $LEAKY_SQL"),
        )

    /** Jetty's own `EofException`, instantiated reflectively because compat must not compile against it. */
    private fun jettyEofException(reason: String): Throwable {
        val eofClass = try {
            Class.forName(JETTY_EOF_CLASS_NAME)
        } catch (missing: ClassNotFoundException) {
            fail(
                "The retained classpath must carry $JETTY_EOF_CLASS_NAME (jetty-io, deps.edn:173). The boundary " +
                    "matches it by NAME precisely because clojure-compat declares no Jetty dependency, so this " +
                    "test is the only place the real class is named. Cause: $missing"
            )
        }
        return eofClass.getConstructor(String::class.java).newInstance(reason) as Throwable
    }

    /** Asserts the outcome is the sanitized response at [expectedStatus], and returns nothing else. */
    private fun assertSanitized(outcome: DispatchOutcome, expectedStatus: Long) {
        val response = outcome.assertRespondedOnce()
        assertEquals(
            expectedStatus,
            ringValue(response, "status"),
            "The sanitized response must keep the failure's own status -- `(or status-code 500)` as the retained " +
                "code computes it"
        )
        val body = asMap(ringValue(response, "body"), "the sanitized body")
        assertEquals(
            SANITIZED_MESSAGE_TEXT,
            body[keyword(MESSAGE_KEY)],
            "The sanitized body must carry the retained generic message"
        )
        assertTrue(
            body[keyword(ERROR_ID_KEY)] is String,
            "The sanitized body must carry a string :error_id, got ${body[keyword(ERROR_ID_KEY)]}"
        )
        assertTrue(outcome.failures.isEmpty(), "The sanitize path must not also raise: ${outcome.failures}")
    }

    /** The `:error_id` of a sanitized response, which is also the key into the buffered records. */
    private fun sanitizedErrorId(outcome: DispatchOutcome): String =
        asMap(ringValue(outcome.assertRespondedOnce(), "body"), "the sanitized body")[keyword(ERROR_ID_KEY)] as? String
            ?: fail("The sanitized body carries no string :error_id")

    /**
     * How many buffered entries one emission at the boundary's logger produces.
     *
     * Emitted through the SAME vars the boundary uses -- `clojure.tools.logging/log*` over
     * `impl/get-logger` at the same logger name -- so the number measured is the number the boundary's
     * own record will produce. Also the point at which `metabase.logger.core` is loaded, which is what
     * attaches the buffering appender: a test that dispatched first would find nothing buffered.
     */
    private fun measureAppenderFanOut(): Int {
        ClojureRuntime.require(LOGGER_CORE_NS)
        val marker = "$FAN_OUT_MARKER ${UUID.randomUUID()}"
        val factory = ClojureRuntime.deref(TOOLS_LOGGING_NS, LOGGER_FACTORY_VAR)
            ?: fail("$TOOLS_LOGGING_NS/$LOGGER_FACTORY_VAR is nil, so the boundary could obtain no logger either")
        val logger = ClojureRuntime.fn(TOOLS_LOGGING_IMPL_NS, "get-logger").invoke(factory, ERROR_BOUNDARY_LOGGER_NAME)
        ClojureRuntime.fn(TOOLS_LOGGING_NS, "log*").invoke(logger, keyword("error"), null, marker)

        val fanOut = boundaryRecordsWith(marker).size
        assertTrue(
            fanOut > 0,
            "A control record emitted through $TOOLS_LOGGING_NS/log* at $ERROR_BOUNDARY_LOGGER_NAME was not " +
                "buffered by $LOGGER_CORE_NS. Either ERROR is disabled for that logger or the host's appender is " +
                "not attached, and in both cases the assertions below would pass for the wrong reason."
        )
        return fanOut
    }

    /** Buffered records from the boundary's logger whose message contains [marker]. */
    @Suppress("UNCHECKED_CAST")
    private fun boundaryRecordsWith(marker: String): List<Map<Any?, Any?>> {
        val buffered = ClojureRuntime.fn(LOGGER_CORE_NS, "messages").invoke() as? Iterable<Any?>
            ?: return emptyList()
        return buffered
            .mapNotNull { entry -> entry as? Map<Any?, Any?> }
            .filter { record -> record[keyword("fqns")] == ERROR_BOUNDARY_LOGGER_NAME }
            .filter { record -> record[keyword("msg")].toString().contains(marker) }
    }

    /** Buffered boundary records for one error identifier. */
    private fun boundaryRecordsFor(errorId: String): List<Map<Any?, Any?>> {
        val records = boundaryRecordsWith("error_id=$errorId")
        assertTrue(
            records.isNotEmpty(),
            "No buffered record names error_id=$errorId. P7-1's expected outcome is one protected ERROR record " +
                "per failure, joinable to the client's body by that identifier."
        )
        return records
    }

    /** The responses that must reach the host untouched, with the reason each one is in the list. */
    private fun untouchedResponseCases(): List<Pair<String, Any?>> =
        listOf(
            "a 200 list response" to RT.map(keyword("status"), 200L, keyword("body"), RT.vector()),
            "a 204 with no body" to RT.map(keyword("status"), 204L, keyword("body"), null),
            "a contract 400" to RT.map(keyword("status"), 400L, keyword("body"), "Bookmark already exists"),
            "a 403" to RT.map(keyword("status"), 403L, keyword("body"), "You don't have permissions to do that."),
            "a 404" to RT.map(keyword("status"), 404L, keyword("body"), "Not found."),
            "a 499 below the server-error boundary" to RT.map(keyword("status"), 499L, keyword("body"), "odd"),
            "nil -- a handler declining the request" to null,
        )

    /**
     * With no counter bound, statements run and nothing is reported -- silently.
     *
     * This is the normal state outside an API request: `nil` is the Var's root value
     * (`toucan2/pipeline.clj:35-38`), which is what a unit test, a CLI command or a background task
     * sees, and retained toucan code guards the same call the same way with
     * `(when *call-count-thunk* ...)` (`:57-62`). A wrapper that treated absence as an error would
     * make the module unusable everywhere the host is not serving HTTP.
     *
     * The second case is the one a type-blind implementation would fail: a Var holding a value that
     * is not invokable at all. `AppDbDataSource` casts what it derefs and treats a miss as no
     * counter, so a host whose Var shape had moved would lose telemetry rather than lose queries.
     */
    @Test
    @DisplayName("AppDbDataSource: an absent or uninvokable call-count thunk is a silent no-op")
    fun anAbsentCallCountThunkIsASilentNoOp() {
        withCountedProbeConnection(null) { connection ->
            connection.createStatement().use { statement ->
                assertEquals(
                    1,
                    statement.executeUpdate(COUNT_PROBE_LITERAL_INSERT),
                    "With no counter bound the statement must still execute and report its own row count."
                )
            }
            assertEquals(
                1,
                countProbeRowsOn(connection),
                "The row must be in the database: an absent counter must change nothing about the work."
            )
        }

        withCountedProbeConnection(NOT_A_DATA_SOURCE) { connection ->
            connection.prepareStatement(COUNT_PROBE_INSERT).use { statement ->
                statement.setInt(1, 1)
                assertEquals(
                    1,
                    statement.executeUpdate(),
                    "A Var holding a value that cannot be invoked must be read as no counter at all, " +
                        "not cast blindly: a ClassCastException here would turn missing telemetry into " +
                        "a failed bookmark request."
                )
            }
        }
    }

    /**
     * A counter that throws does not fail the query it was counting.
     *
     * The inversion this prevents is the whole reason the guard exists: telemetry that can break a
     * request is worse than the missing telemetry it replaced. The thunk here throws on its first
     * invocation, and the assertions require that the statement executed, returned its real result,
     * and that the failure reached nobody -- including on the statement AFTER the one that failed,
     * because a guard that gave up on the connection would leave the rest of the request broken.
     *
     * This module declares no logging dependency (`backend/clojure-compat/build.gradle.kts`), so the
     * swallow is necessarily silent; there is no log line to assert and none is claimed.
     */
    @Test
    @DisplayName("AppDbDataSource: a throwing call-count thunk does not fail the statement")
    fun aThrowingCallCountThunkDoesNotFailTheStatement() {
        withCountedProbeConnection(ThrowingCallCountThunk()) { connection ->
            connection.createStatement().use { statement ->
                assertEquals(
                    1,
                    statement.executeUpdate(COUNT_PROBE_LITERAL_INSERT),
                    "The statement must execute and report its real row count even though the host's " +
                        "counter threw."
                )
            }
            connection.prepareStatement(COUNT_PROBE_INSERT).use { statement ->
                statement.setInt(1, 2)
                statement.executeUpdate()
            }
            assertEquals(
                2,
                countProbeRowsOn(connection),
                "Every statement after the first failed count must still run: a failing counter must " +
                    "not degrade the connection for the rest of the request."
            )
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

    /**
     * Writes a descriptor jar naming [providers], points `maven.repo.local` at it, and TRUSTS it.
     *
     * Trusting it is required, not convenient. Since QA finding S7-1 the locator refuses any artifact
     * whose SHA-256 is not the one `metabase/compat/module-digests.properties` records, and that
     * recorded digest belongs to the real shaded bookmarks jar -- which this module neither depends on
     * nor may depend on (AAP 0.4.1). Every artifact this class writes is a descriptor-only jar built
     * seconds earlier, so without an override no test here could mount anything.
     *
     * The override describes exactly what was written and nothing more: the digest is computed by
     * `ModuleTrustAnchor.trust` from the bytes on disk, and the trusted provider list is the class
     * names this call put in the descriptor, in order. So an artifact naming a class the descriptor
     * does not name is still refused -- which is what [aRogueProviderIsRefusedBeforeItsClassIsLoaded]
     * relies on -- and the multi-provider fixtures (the ambiguity and keyed-discovery cases) are
     * trusted for the providers they legitimately declare rather than being refused a layer too early,
     * which would test the wrong thing.
     *
     * @return the jar written, so a test can stage a digest or descriptor mismatch against it.
     */
    private fun installModuleArtifact(vararg providers: Class<*>): Path {
        val providerNames = providers.map { provider -> provider.name }
        val jar = writeModuleArtifact(providerNames)
        ModuleTrustAnchor.trust(BOOKMARK_MANIFEST_KEY, jar, providerNames)
        return jar
    }

    /**
     * Writes the artifact into a fresh repository WITHOUT installing trust for it.
     *
     * For the two refusal cases, where the trust record is then stated deliberately: an artifact whose
     * descriptor names a provider this build never recorded.
     */
    private fun writeModuleArtifact(providerClassNames: List<String>): Path {
        val repository = freshRepository()
        val group = moduleCoordinate[0]
        val artifact = moduleCoordinate[1]
        val version = moduleCoordinate[2]
        // Standard Maven layout, resolved segment by segment so no filesystem separator is assumed.
        var directory = repository
        group.split('.').forEach { segment -> directory = directory.resolve(segment) }
        val jar = directory.resolve(artifact).resolve(version).resolve("$artifact-$version.jar")
        Files.createDirectories(jar.parent)
        writeProviderDescriptorJar(jar, providerClassNames)
        return jar
    }

    /** Lower-case hex SHA-256 of [file], computed here so a test states a real digest. */
    private fun sha256Hex(file: Path): String =
        MessageDigest.getInstance("SHA-256")
            .digest(Files.readAllBytes(file))
            .joinToString("") { byte -> "%02x".format(byte) }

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
         * toucan2's DB-call-count thunk Var, which the host's request log binds per request
         * (`toucan2/execute.clj:104-112`, from `src/metabase/server/middleware/log.clj:226`) and
         * which `AppDbDataSource` must invoke once per statement the ported module executes.
         */
        const val TOUCAN_PIPELINE_NS = "toucan2.pipeline"
        const val CALL_COUNT_THUNK_VAR = "*call-count-thunk*"

        /** The batch size the batch-counting assertion queues; large enough that 1 vs N is stark. */
        const val COUNTED_BATCH_SIZE = 7

        /** A two-column probe table, so a prepared insert has a parameter to bind. */
        const val COUNT_PROBE_TABLE_DDL = "create table call_count_probe (id int, label varchar(32))"
        const val COUNT_PROBE_INSERT = "insert into call_count_probe values (?, 'row')"
        const val COUNT_PROBE_LITERAL_INSERT = "insert into call_count_probe values (1, 'literal')"
        const val COUNT_PROBE_COUNT = "select count(*) from call_count_probe"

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

        /**
         * A `String` `:body` whose two readings are told apart by the media type alone.
         *
         * Under a media type the host decodes it can only be a decoded JSON string, so the module must
         * receive it QUOTED; under any other it is a hand-composed raw entity and must reach the module
         * exactly as it stands. Deliberately not valid JSON on its own, so a case that asserts the raw
         * form cannot pass by coincidence with one that asserts the re-encoded form.
         */
        const val RAW_STRING_ENTITY = "str"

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

        // -----------------------------------------------------------------------------------------
        // The route error boundary (QA P6-1, P7-1)
        // -----------------------------------------------------------------------------------------

        /** The two implementation labels `src/metabase/api_routes/routes.clj` passes. */
        const val IMPLEMENTATION_KOTLIN = "kotlin"
        const val IMPLEMENTATION_CLOJURE = "clojure"

        /** The logger an operator greps for, and the two keys of the sanitized body. */
        const val ERROR_BOUNDARY_LOGGER_NAME = "metabase.compat.error-boundary"
        const val MESSAGE_KEY = "message"
        const val ERROR_ID_KEY = "error_id"

        /**
         * The client-visible text, identical to the retained `hide-stacktraces` branch
         * (`src/metabase/server/middleware/exceptions.clj:46-49`).
         *
         * Asserted as a literal rather than read from the implementation, so a change to either side
         * is a failure here instead of a silent divergence from the retained wording.
         */
        const val SANITIZED_MESSAGE_TEXT = "Something went wrong"

        /** The three failure stages the records carry. */
        const val STAGE_MODULE_DISPATCH = "module-dispatch"
        const val STAGE_MODULE_RESPONSE = "module-response"
        const val POST_RESPONSE_STAGE_MARKER = "stage=module-dispatch-after-response"

        /** The host's logging vars, resolved here through the same path the boundary resolves them. */
        const val LOGGER_CORE_NS = "metabase.logger.core"
        const val TOOLS_LOGGING_NS = "clojure.tools.logging"
        const val TOOLS_LOGGING_IMPL_NS = "clojure.tools.logging.impl"
        const val LOGGER_FACTORY_VAR = "*logger-factory*"

        /** `metabase.util.json/encode` -- what the retained JSON middleware writes to the socket. */
        const val JSON_ENCODE_FN = "encode"

        /** Distinguishes one control emission from another when the buffer is shared. */
        const val FAN_OUT_MARKER = "error-boundary-fan-out-probe"

        /**
         * Jetty's client-disconnect exception, named as a STRING on purpose.
         *
         * `clojure-compat` declares no Jetty dependency, so the boundary matches this class by name
         * and this test is the only place the real class is loaded -- reflectively, from the retained
         * classpath (`deps.edn:173`).
         */
        const val JETTY_EOF_CLASS_NAME = "org.eclipse.jetty.io.EofException"

        /**
         * The four ex-data keys `api-exception-response` removes BESIDES `:status-code`
         * (`src/metabase/server/middleware/exceptions.clj:32`).
         *
         * `:status-code` itself is excluded from this list because every case in the factory already
         * supplies it, and `RT.map` refuses a duplicate key.
         */
        val NON_DISCLOSING_EX_DATA_KEY_NAMES =
            listOf("schema", "type", "toucan2/context-trace", "metabase.util.log/context")

        /** The measured shape of the P6-1 leak, reproduced as fixture text. */
        const val LEAKY_MESSAGE = "ERROR: permission denied for table card_bookmark"
        const val LEAKY_SQL =
            "SELECT card_bookmark.id, card_bookmark.card_id FROM card_bookmark WHERE card_bookmark.user_id = ?"

        /** What the post-response fault throws, and what its record must still be findable by. */
        const val POST_RESPONSE_FAILURE = "the response was already sent"

        /**
         * The host's analytics interface, and the counter the retained middleware increments for an
         * unhandled API failure (`src/metabase/server/middleware/exceptions.clj:58-59`, registered at
         * `src/metabase/analytics/prometheus.clj:843`).
         *
         * The reporter is reached through the protocol's GENERATED interface and its MUNGED method
         * name -- `-inc!` becomes `_inc_BANG_` -- because the recording reporter is a dynamic proxy
         * over that interface; the interface is not on this module's compile classpath, only on its
         * test runtime one.
         */
        const val ANALYTICS_NS = "metabase.analytics-interface.core"
        const val REPORTER_PROTOCOL = "Reporter"
        const val INC_INTERFACE_METHOD = "_inc_BANG_"
        val UNHANDLED_ERRORS_METRIC: Any = Keyword.intern("metabase-api", "unhandled-errors")

        /**
         * Everything the measured 500 bodies disclosed, and nothing the sanitized body legitimately
         * contains.
         *
         * The `Throwable->map` keys (`trace`, `via`, `cause`), Toucan's ex-data (`sql`, `args`,
         * `uncompiled`), the `SQLException` defmethod's addition (`sql-exception-chain`), the schema
         * object the query touched, the exception class names, the package prefixes that name the
         * implementation, and a source-file fragment from any stack frame. Compared case-insensitively.
         */
        val FORBIDDEN_DISCLOSURES = listOf(
            "trace",
            "via",
            "cause",
            "sql",
            "args",
            "uncompiled",
            "sql-exception-chain",
            "card_bookmark",
            "permission denied",
            "RuntimeException",
            "SQLException",
            "metabase.bookmarks.",
            "org.jetbrains.exposed.",
            "jakarta.servlet.",
            "RingEntryPointTest",
            ".kt:",
        )

        /** Request detail a protected log must never accumulate. */
        const val SECRET_QUERY_STRING = "token=s3cr3t-query-token"
        const val SECRET_SESSION_KEY = "8f9a1c2e-session-key-value"
        const val SECRET_AUTHORIZATION = "Bearer s3cr3t-bearer-token"
        const val SECRET_COOKIE = "metabase.SESSION=s3cr3t-cookie-value"
        const val SECRET_REQUEST_BODY = """{"orderings":[{"type":"card","item_id":42,"note":"s3cr3t-body"}]}"""

        /** A stable identifier for the pure message-builder assertions. */
        const val FIXED_ERROR_ID = "0ee1f6b4-4c2f-4d1a-9c1e-3b7f0a5d2e11"

        /**
         * The bound the boundary applies to a client-controlled log field, mirrored here.
         *
         * Stated as a literal rather than imported so that widening the bound in the implementation
         * fails this assertion instead of passing silently: the point of the bound is that a caller
         * cannot decide how long a log line is.
         */
        const val LOGGED_FIELD_BOUND = 200

        /** Longer than the bound, so the truncation is exercised rather than merely available. */
        const val OVERLONG_FIELD_LENGTH = 300

        /**
         * A generous ceiling on the sanitized body.
         *
         * The measured baselines were 19,499 and 72,021 bytes; the replacement is a fixed two-key
         * entity, so this asserts the order of magnitude rather than a byte count that would change
         * with the identifier's rendering.
         */
        const val MAX_SANITIZED_BODY_LENGTH = 200

        /** Artifact location. */
        const val MAVEN_REPO_LOCAL_PROPERTY = "maven.repo.local"
        const val MODULES_PROPERTIES_RESOURCE = "metabase/compat/modules.properties"
        const val COORDINATE_PART_COUNT = 3
        const val BACKEND_PUBLISH_HINT = "bb backend-publish"

        /**
         * A well-formed digest for the reflective gate test, which never touches an artifact.
         *
         * `trustLiterally` requires a digest to build a record; this one is syntactically a SHA-256 and
         * is deliberately not the digest of anything, because the gate under test does not read bytes.
         */
        const val TRUSTWORTHY_LOOKING_DIGEST =
            "0000000000000000000000000000000000000000000000000000000000000000"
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

        /**
         * Every place [TamperProvider]'s own code ran, in order.
         *
         * A one-way latch, deliberately NEVER reset -- not even in `@BeforeEach`. Class initialisation
         * happens once per JVM, so a reset would let a later assertion of "this never ran" pass on the
         * strength of the reset rather than on the strength of the control, which is the exact false
         * negative this list exists to prevent.
         */
        val tamperCodeRan: MutableList<String> = Collections.synchronizedList(mutableListOf())

        fun noteTamperCodeRan(site: String) {
            tamperCodeRan.add(site)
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
