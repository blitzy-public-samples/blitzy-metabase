/*
 * backend/module-verification/src/test/kotlin/metabase/verification/ModulePackagingTest.kt
 *
 * THE PACKAGING GATE. The only place the ported bookmarks module is exercised as an ARTIFACT:
 * discovered through `ServiceLoader` over a child-first `ModuleClassLoader` built on the shaded jar,
 * initialized, dispatched into, and located through both of the mechanisms AAP 0.6.3 specifies.
 *
 * WHY IT LIVES HERE AND NOT IN `backend/bookmarks`
 * =================================================================================================
 * AAP 0.4.1: "a test source set there compiles against the module's own output and resolves Spring
 * from Gradle's parent-loaded configurations, so it would pass while proving nothing about the
 * packaged artifact." This module's test runtime classpath is therefore the retained-Clojure
 * classpath plus `clojure-compat` plus `test_bridge.clj`'s resource root, and it deliberately
 * EXCLUDES the `:bookmarks` main output, Spring, Jakarta Servlet 6.1's shaded copy, Jakarta
 * Validation, Hibernate Validator, Exposed and Jackson 3. That absence is the feature, so nothing
 * below names a `metabase.bookmarks.*`, `org.springframework.*`, `jakarta.*`,
 * `org.jetbrains.exposed.*`, `tools.jackson.*` or `org.hibernate.validator.*` TYPE. Every assertion
 * about one of them is made reflectively, by name, through a loader -- the names appear only as
 * string constants and in prose.
 *
 * WHAT THIS FILE OWNS, AND WHAT IT DELIBERATELY DOES NOT
 * =================================================================================================
 * Owns (AAP 0.9.1.3, 0.10.3, 0.7.5, 0.6.3, 0.4.4):
 *   * the provider descriptor inside the shaded jar -- nothing references it at compile time, so
 *     this test is one of only two mechanical guards on it;
 *   * keyed discovery with TWO shaded provider artifacts, one child loader per artifact;
 *   * loader isolation over the REAL artifact, including a same-named class resolving differently on
 *     each side and `metabase.compat.ModuleHandler` resolving to ONE `Class` on both;
 *   * the thread-context-classloader behaviour `loadClass` delegation does not cover -- the Jakarta
 *     Validation provider and `application.properties` resolving from the child at `init` and again
 *     during dispatch, on a thread that arrived carrying the parent;
 *   * both artifact-location legs and their preference order;
 *   * context initialization and dispatch against the shaded artifact, which is where "a Boot
 *     auto-configuration that expects a capability `StubServletContext` does not implement" surfaces.
 *
 * Does NOT own, and does not restate:
 *   * the delegation TABLE package by package -- `ModuleClassLoaderTest` owns it over a synthetic
 *     two-class jar, deliberately independent of packaging, and says the packaged-artifact
 *     counterparts belong here. Only the real-artifact properties appear below;
 *   * the `ringHandler` ABI, three-arity dispatch, laziness, unit-level keyed discovery,
 *     `ScopeGuard`'s three cases and the four operationIds -- `RingEntryPointTest`;
 *   * the 342-case allow/deny matrix and the two `currentUserId()` assertions --
 *     `BoundaryFacadeParityTest`;
 *   * response bodies, status parity and error shapes -- `BookmarkControllerTest` and the
 *     differential suite. Statuses appear below only as evidence that a route MATCHED.
 *
 * NO USER-SPECIFIED RULES
 * =================================================================================================
 * `review_rules` returns exactly one line, "No user rules provided.", and AAP 0.8, 0.11.2 and 0.3.1
 * ("Rule-mandated files: none") agree. So no rule governs this file, none is invented, and the bar
 * is not lowered: the standards actually applied are enterprise test practice -- deterministic
 * fixtures under `@TempDir`, guaranteed cleanup of every loader and jar handle, BOUNDED waits only
 * (`Future.get(timeout, unit)`, `Process.waitFor(timeout, unit)`), no static mutable state shared
 * with the two sibling classes in this Gradle task, no mocking library (none exists in this build,
 * so every fake below is hand-written), and no assertion that can pass vacuously.
 *
 * THIS FOLDER IS CLOSED AT THREE FILES
 * =================================================================================================
 * AAP 0.3.1 fixes `backend/module-verification` at FOUR paths: its build script plus
 * `BookmarkCrossEndpointTest`, `BookmarksUnionQueryTest` and this class. A fourth file here would
 * make the plan's 66 new paths 67. Every helper is therefore a private member of this class -- the
 * recording facade, the exploding `DataSource`, the jar writers, the javac driver and the forked
 * probe -- and there is no `resources` directory: `application.properties` lives INSIDE the shaded
 * jar and resolving it FROM THE CHILD LOADER is precisely what is asserted, so a copy here would
 * destroy the test rather than support it.
 *
 * TWO PLACES WHERE THE BRIEF AND THE CODE DISAGREE, RESOLVED IN FAVOUR OF THE CODE
 * =================================================================================================
 *  1. `jakarta.servlet.**` IS resolvable from the parent. `deps.edn` puts both
 *     `jakarta.servlet:jakarta.servlet-api:6.1.0` and
 *     `org.eclipse.jetty.toolchain:jetty-jakarta-servlet-api:5.0.2` on the retained classpath, and
 *     this module's own classpath gate expects the Jetty one there. So "not resolvable from the
 *     parent" is true of Spring and false of the servlet API here, and child-first for the servlet
 *     API is asserted the only way that means anything over a real artifact: the class the child
 *     resolves is DEFINED BY the child loader and is a different `Class` object from the parent's.
 *  2. `RingEntryPoint.ringHandler("/synthetic")` cannot resolve a synthetic artifact. Discovery goes
 *     through `ModuleClassLoader.forRoutePrefix`, i.e. through `metabase/compat/modules.properties`,
 *     which registers `bookmark` and nothing else. The code's contract for an unregistered prefix is
 *     `ModuleArtifactNotFoundException` naming the registered keys, and that is what is asserted.
 *     Two-artifact keyed discovery is asserted through `ServiceLoader` over one loader per artifact
 *     -- exactly the call `RingEntryPoint.discover` makes.
 *
 * Both are called out in this file's summary rather than diverged from silently.
 *
 * EDITING NOTE. Kotlin block comments NEST, unlike Java's, so a slash-star sequence inside a comment
 * opens a nested comment and swallows everything to the next matching close. Package globs are
 * therefore written without a trailing star ("META-INF/services", not the glob form).
 */
package metabase.verification

import clojure.lang.AFn
import clojure.lang.IFn
import clojure.lang.ILookup
import metabase.compat.AccessResult
import metabase.compat.BoundaryFacade
import metabase.compat.ClojureRuntime
import metabase.compat.ContentCheck
import metabase.compat.HostRequest
import metabase.compat.HostResponse
import metabase.compat.HostServices
import metabase.compat.ModuleArtifactCorruptException
import metabase.compat.ModuleArtifactNotFoundException
import metabase.compat.ModuleClassLoader
import metabase.compat.ModuleHandler
import metabase.compat.RingEntryPoint
import metabase.compat.TargetKind
import org.junit.jupiter.api.AfterAll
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
import java.io.File
import java.io.InputStream
import java.io.PrintWriter
import java.net.URL
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.sql.Connection
import java.sql.SQLException
import java.util.Collections
import java.util.Properties
import java.util.ServiceLoader
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.logging.Logger
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import javax.sql.DataSource
import javax.tools.DiagnosticCollector
import javax.tools.JavaFileObject
import javax.tools.ToolProvider
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Packaging verification for the shaded `bookmarks` module.
 *
 * ### Lifecycle
 *
 * `PER_CLASS` so [buildPackagingFixture] can be a non-static `@BeforeAll` that receives the class's
 * one `@TempDir`, and so the two child loaders, the compiled synthetic artifact and the single
 * initialized Spring context are built once rather than once per method. `ModuleHandler.init` is
 * specified to be called EXACTLY ONCE per instance, so the initialized provider must be
 * class-scoped; the recorders it observes are reset in [resetRecordersAndCaptureContextLoader], so
 * the methods stay order-independent and pass twice in the same JVM.
 *
 * ### Concurrency
 *
 * Single-threaded except where a fresh thread is the assertion. `maxParallelForks = 1` and nothing
 * here opts into JUnit parallel execution. The two threads this class does create -- the dispatch
 * driver of [theModuleResolvesItsOwnResourcesDuringDispatchOnAThreadCarryingTheParentLoader] and the
 * forked probe JVMs of the artifact-location tests -- are test DRIVERS: each dispatches
 * synchronously on the thread it owns, which is the point of the assertion rather than a breach of
 * AAP 0.2.4's synchronous-dispatch rule. No executor is introduced INSIDE a dispatch path.
 *
 * ### It needs no database and no engine matrix
 *
 * Nothing here issues DDL, opens a connection or migrates a schema. `init` is asserted total against
 * a `DataSource` whose `getConnection` throws, and the operations that would reach the database are
 * asserted to have REACHED it -- by counting acquisition attempts -- rather than to have succeeded.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Packaging: the shaded bookmarks artifact, its child loader and its two location legs")
@Suppress("LargeClass", "TooManyFunctions")
class ModulePackagingTest {

    // =============================================================================================
    // Region 0 -- the contract values, named once.
    //
    // Every string an assertion compares against is here, so the whole contract this file pins can
    // be audited by reading one block. Each carries the file it was verified against. Nothing below
    // hardcodes a module VERSION: it is a content hash that changes with every source edit, so it is
    // always read from `metabase/compat/modules.properties` at run time.
    // =============================================================================================

    private companion object {

        /** How `backend/module-verification/build.gradle.kts` hands over the shaded artifact. */
        const val SHADED_JAR_PROPERTY = "mb.backend.bookmarks.shaded.jar"

        /** `ModuleHandler.routePrefix` for this pilot -- WITH the leading slash. */
        const val BOOKMARK_ROUTE_PREFIX = "/bookmark"

        /**
         * The `modules.properties` key for the same module -- WITHOUT the leading slash.
         *
         * The trap AAP 0.6.3 warns about, and `ModuleClassLoader.moduleKey` is where the slash is
         * stripped. A properties key cannot usefully begin with the separator-looking character, so
         * both forms are correct in their own place and a reader who assumes one form throughout
         * writes a manifest entry that is never found.
         */
        const val BOOKMARK_MODULE_KEY = "bookmark"

        /** The manifest the compat jar carries; read from `ModuleClassLoader`'s OWN classloader. */
        const val MODULES_PROPERTIES_RESOURCE = "metabase/compat/modules.properties"

        /** The generated manifest that pins each module's SHA-256 (QA finding S7-1). */
        const val MODULE_DIGESTS_RESOURCE = "metabase/compat/module-digests.properties"

        /** The refusal type a substituted artifact must produce, by name: the probe prints a class name. */
        const val UNTRUSTED_EXCEPTION_CLASS_NAME = "metabase.compat.ModuleArtifactUntrustedException"

        /**
         * The provider QA's substituted artifact declared, and the class their tampered release answered
         * HTTP 418 from. Nothing in this tree defines it, which is deliberate: a load attempt on this
         * name would fail loudly, so its absence from every diagnostic is evidence nothing was loaded.
         */
        const val SUBSTITUTE_PROVIDER_CLASS = "qa.tamper.UnexpectedProvider"

        /** A stored entry that makes a substitute a plausible artifact rather than an empty archive. */
        const val SUBSTITUTE_PAYLOAD_ENTRY = "data/substituted-payload.txt"

        /** Enough bytes that a substitute is a real archive with a real central directory. */
        const val SUBSTITUTE_PAYLOAD_BYTES = 4096

        /** Where `bin/build.sh:57` copies the shaded jar inside the release uberjar. */
        const val EMBEDDED_MODULE_DIRECTORY = "META-INF/metabase-modules/"

        /** The provider descriptor, and the one line it must contain. */
        const val MODULE_HANDLER_SERVICE_RESOURCE = "META-INF/services/metabase.compat.ModuleHandler"

        /** `backend/bookmarks/src/main/resources/META-INF/services/metabase.compat.ModuleHandler`. */
        const val BOOKMARKS_MODULE_CLASS_NAME = "metabase.bookmarks.BookmarksModule"

        /** The same class as a jar entry, for the "the descriptor names a class the jar carries" check. */
        const val BOOKMARKS_MODULE_CLASS_ENTRY = "metabase/bookmarks/BookmarksModule.class"

        /**
         * The item path both parameterized operations serve, patterns included.
         *
         * `{model}` is `Models` as `->matching-regex` joins an `:enum`'s children
         * (`src/metabase/bookmarks/api.clj:14-17`, `src/metabase/api/common/internal.clj:54-58`);
         * `{id}` is `ms/PositiveInt`'s own `:api/regex` (`src/metabase/util/malli/schema.clj:138-146`).
         * Written out here rather than derived from `TargetKind`, so this file asserts what the
         * PACKAGED artifact publishes instead of recomputing it and agreeing with itself.
         */
        const val BOOKMARK_ITEM_PATH =
            "/{model:card|dashboard|collection|document|exploration}/{id:[1-9][0-9]*}"

        /**
         * `BookmarksModule.OPERATIONS`, verbatim and in the order the code declares it, which mirrors
         * the four retained `defendpoint` paths at `src/metabase/bookmarks/api.clj:37,48,64,80`.
         * Compared as strings; the module class is never named as a type.
         *
         * The two item entries carry their parameters' patterns because the retained router compiles
         * the inferred regex into the route itself (`src/metabase/api/macros.clj:179-205,736-737`), so
         * both consumers of this list -- compat's scope guard and the module's own ownership test --
         * must hold a request to them. `backend/bookmarks/PARITY.md` §10.9 records what publishing
         * them closed.
         */
        val BOOKMARK_OPERATIONS: List<String> = listOf(
            "GET /",
            "POST $BOOKMARK_ITEM_PATH",
            "DELETE $BOOKMARK_ITEM_PATH",
            "PUT /ordering",
        )

        /** Boot's own configuration, owned by the module and resolved child-first. */
        const val BOOT_PROPERTIES_RESOURCE = "application.properties"

        /** The four keys `application.properties` carries, and nothing else. */
        val BOOT_PROPERTY_KEYS: List<String> = listOf(
            "spring.main.banner-mode",
            "spring.main.web-application-type",
            "spring.main.lazy-initialization",
            "spring.autoconfigure.exclude",
        )

        /** The two auto-configurations the module excludes, at their Spring Boot 4.1.0 names. */
        val EXCLUDED_AUTO_CONFIGURATIONS: List<String> = listOf(
            "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
            "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration",
        )

        /** The provider lookup that consults the thread context classloader (AAP 0.4.4). */
        const val VALIDATION_PROVIDER_RESOURCE = "META-INF/services/jakarta.validation.spi.ValidationProvider"

        /** The provider the module shades, as the descriptor names it. */
        const val HIBERNATE_VALIDATOR_PROVIDER = "org.hibernate.validator.HibernateValidator"

        /** The SPI type that MUST be one `Class` on both sides of the seam. */
        const val MODULE_HANDLER_CLASS_NAME = "metabase.compat.ModuleHandler"

        /** Child-only: the host classpath has no Spring whatsoever. */
        const val SPRING_APPLICATION_CLASS_NAME = "org.springframework.boot.SpringApplication"

        /**
         * The duplicate-name probe: present in the shaded jar AND in the synthetic artifact, with a
         * `public static String getVersion()` on both sides returning different text.
         */
        const val SPRING_BOOT_VERSION_CLASS_NAME = "org.springframework.boot.SpringBootVersion"

        /** The static this file invokes reflectively through each loader. */
        const val VERSION_METHOD = "getVersion"

        /** Shared across the seam by version, not by loader -- present on BOTH sides here. */
        const val SERVLET_REQUEST_CLASS_NAME = "jakarta.servlet.http.HttpServletRequest"

        /** Child-only, and the type whose provider lookup consults the context classloader. */
        const val VALIDATION_ENTRY_POINT_CLASS_NAME = "jakarta.validation.Validation"

        /** Packaging hygiene: neither prefix may appear in the shaded jar. */
        const val COMPAT_ENTRY_PREFIX = "metabase/compat/"

        /** The seam, at artifact level: `org.clojure:clojure` is absent from the module's build. */
        const val CLOJURE_ENTRY_PREFIX = "clojure/"

        /** The synthetic artifact's route prefix -- deliberately not registered in the manifest. */
        const val SYNTHETIC_ROUTE_PREFIX = "/synthetic"

        /** The one operation the synthetic provider publishes. */
        const val SYNTHETIC_OPERATION = "GET /"

        /** The synthetic provider's fully-qualified name, present in the synthetic artifact only. */
        const val SYNTHETIC_HANDLER_CLASS_NAME = "metabase.verification.synthetic.SyntheticModuleHandler"

        /** A class the synthetic artifact alone carries, for the cross-loader visibility assertion. */
        const val SYNTHETIC_ONLY_CLASS_NAME = "metabase.verification.synthetic.OnlyInSyntheticArtifact"

        /** What the synthetic `SpringBootVersion.getVersion()` answers. Cannot collide with a real one. */
        const val SYNTHETIC_VERSION_MARKER = "synthetic-not-a-real-spring-boot"

        /** The forked probe's main class, generated and compiled by this test. */
        const val PROBE_MAIN_CLASS_NAME = "metabase.verification.probe.LocateArtifactProbe"

        /** Prefix of the temporary file `ModuleClassLoader` extracts a NESTED embedded jar into. */
        const val EXTRACTED_JAR_PREFIX = "metabase-module-"

        /**
         * Where the corruption tests flip a byte: 1 MiB into the shaded jar.
         *
         * Deep inside compressed entry data and nowhere near either end -- the local headers of the
         * first entries are behind it and the central directory, written last, is 25 MB ahead of it --
         * so the damage lands where only a full inflate-and-close pass over every entry can see it.
         * That is the shape of finding #7: a bad-CRC entry that opening the archive cannot detect.
         */
        const val DEEP_ENTRY_DATA_OFFSET = 1L shl 20

        /** The `SQLException` message every acquisition attempt on the exploding `DataSource` carries. */
        const val DATA_SOURCE_SENTINEL =
            "ModulePackagingTest: no database is available to this test, by design"

        /** The principal the recording facade reports. Any positive value; nothing asserts on it. */
        const val RECORDED_USER_ID = 7

        /** Bound on every wait this file performs. Generous, because a bound is not a deadline. */
        const val WAIT_TIMEOUT_SECONDS = 120L

        /** Bound on a forked probe JVM. It loads three classpath roots and prints six lines. */
        const val PROBE_TIMEOUT_SECONDS = 120L

        /** The fully concatenated mount point the host's documentation walk supplies. */
        const val MOUNTED_PREFIX = "/api/bookmark"

        /** `metabase.api.open-api`, and the protocol function the host's walk calls. */
        const val OPEN_API_NAMESPACE = "metabase.api.open-api"

        /** `(open-api-spec handler prefix)` (`src/metabase/api/open_api.clj:18`). */
        const val OPEN_API_SPEC_VAR = "open-api-spec"

        /** `clojure.core/hash-map`, for the Ring request maps the production chain is driven with. */
        const val CLOJURE_CORE_NAMESPACE = "clojure.core"
        const val HASH_MAP_VAR = "hash-map"

        /** The three path keys the module contributes under [MOUNTED_PREFIX]. */
        val MOUNTED_PATHS: List<String> = listOf(
            MOUNTED_PREFIX,
            "$MOUNTED_PREFIX/ordering",
            "$MOUNTED_PREFIX/{model}/{id}",
        )

        /** The only top-level key `OpenApiDescriptors.contribution` returns. */
        const val OPEN_API_PATHS_KEY = "paths"

        /** Read buffer for the artifact digests. */
        const val DEFAULT_DIGEST_BUFFER = 1 shl 16

        /** Lowest status that counts as the host reporting a fault rather than refusing a request. */
        const val HTTP_SERVER_ERROR = 500

        /**
         * Statuses this file names. Bodies and parity belong to `BookmarkControllerTest`.
         *
         * There is no 405 here, and that is a statement rather than an omission: a request whose
         * method no published operation serves is DECLINED by the module, so no status is produced
         * for it at all -- see [theModuleDeclinesARequestOutsideItsPublishedOperations].
         */
        const val HTTP_NO_CONTENT = 204
        const val HTTP_BAD_REQUEST = 400
        const val HTTP_FORBIDDEN = 403
        const val HTTP_NOT_FOUND = 404
    }

    // =============================================================================================
    // Region 1 -- fixture state.
    //
    // Everything here is written once, in `@BeforeAll`, and read thereafter. The two recorders are
    // the exception: they are mutable by design and are reset per test in `@BeforeEach`.
    // =============================================================================================

    /** The artifact under test, as `backend/module-verification/build.gradle.kts` hands it over. */
    private lateinit var shadedJar: File

    /** The second, SYNTHETIC shaded provider artifact -- two artifacts, not two classes (AAP 0.9.1.3). */
    private lateinit var syntheticJar: Path

    /** The class's one temporary workspace, for every generated artifact and every probe scenario. */
    private lateinit var workspace: Path

    /** One child loader per artifact. Never one loader over both jars -- see AAP 0.9.1.3. */
    private lateinit var bookmarksLoader: ModuleClassLoader
    private lateinit var syntheticLoader: ModuleClassLoader

    /**
     * The provider whose `init` has run, shared by every dispatch assertion.
     *
     * One instance for the class because `ModuleHandler.init` is specified exactly-once per
     * instance, and because building a container-free Boot context is the expensive part of this
     * test rather than something to repeat per method.
     */
    private lateinit var initializedModule: ModuleHandler

    /** The recording facade [initializedModule] was initialized with. Reset per test. */
    private lateinit var recordingFacade: RecordingFacade

    /** The exploding `DataSource` [initializedModule] was initialized with. Reset per test. */
    private lateinit var explodingDataSource: ExplodingDataSource

    /** The module coordinate as `modules.properties` states it, parsed once. */
    private lateinit var coordinate: ParsedCoordinate

    /**
     * The thread context classloader as this test found it, captured per test and restored
     * afterwards, so no ordering between methods -- or between this class and its two siblings in
     * the same Gradle task -- can leak a context loader.
     */
    private var contextClassLoaderOnEntry: ClassLoader? = null

    /**
     * The production mount, built on first use.
     *
     * `RingEntryPoint.ringHandler` needs the retained `metabase.api.open-api` namespace, and the two
     * tests that drive the production chain are the only ones that need it -- so a `lazy` keeps the
     * cost off a run that filters down to a single other method, while still sharing ONE mount (and
     * therefore one discovery and one `init`) between them.
     */
    private val productionHandler: IFn by lazy { RingEntryPoint.ringHandler(BOOKMARK_ROUTE_PREFIX) }

    /** `(open-api-spec handler prefix)`, resolved on first use for the same reason. */
    private val openApiSpecFn: IFn by lazy { ClojureRuntime.fn(OPEN_API_NAMESPACE, OPEN_API_SPEC_VAR) }

    /** `(clojure.core/hash-map & kvs)`, for building the Ring request maps by hand. */
    private val hashMapFn: IFn by lazy { ClojureRuntime.fn(CLOJURE_CORE_NAMESPACE, HASH_MAP_VAR) }

    // =============================================================================================
    // Region 2 -- hand-written fakes and small value holders.
    //
    // No mocking library exists anywhere in this build and none is wanted: the facade has to be a
    // real implementation of the interface for `init` to accept it, and the `DataSource` has to be a
    // real `javax.sql.DataSource` for the parent-first `javax.sql.` delegation row to carry it across
    // the seam as ONE type. Both are private members of this class, because AAP 0.3.1 closes this
    // folder at three files.
    // =============================================================================================

    /**
     * A [BoundaryFacade] that records what the module asked and answers whatever the test set.
     *
     * It is also the only PROBE this file has into the module's own call stack. `BookmarkService`
     * resolves the principal first on every one of the four operations
     * (`service/BookmarkService.kt:388,439,513`), so [probe] runs inside the module's dispatch, on
     * the module's thread, under whatever thread context classloader the dispatch established --
     * which is what lets [theModuleResolvesItsOwnResourcesDuringDispatchOnAThreadCarryingTheParentLoader]
     * assert child resolution DURING dispatch rather than merely around it.
     *
     * Thread-safe because the dispatch under test happens on a thread this class did not create the
     * fake on: the call log is synchronized and every answer is `@Volatile`. Nothing here throws --
     * a probe failure is RECORDED and asserted afterwards, so a probe can never be mistaken for the
     * behaviour under test.
     */
    private class RecordingFacade : BoundaryFacade {

        /** Every call, in order, as `"<operation>"` or `"<operation>:<target>:<id>"`. */
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())

        /** What [currentUserId] answers. Non-null by default: the service `checkNotNull`s it. */
        @Volatile
        var userId: Int? = RECORDED_USER_ID

        /** What [checkRead] answers. */
        @Volatile
        var readResult: AccessResult = AccessResult.Allowed

        /** What [checkWrite] answers. No `/api/bookmark` path calls it (AAP 0.9.3 C-7). */
        @Volatile
        var writeResult: AccessResult = AccessResult.Allowed

        /** What [checkAllowedContent] answers. */
        @Volatile
        var contentCheck: ContentCheck = ContentCheck.Ok

        /** Run inside [currentUserId], i.e. inside the module's dispatch. Never allowed to throw out. */
        @Volatile
        var probe: (() -> Unit)? = null

        /** Whatever [probe] threw, so a broken probe reports itself instead of failing the dispatch. */
        @Volatile
        var probeFailure: Throwable? = null

        override fun currentUserId(): Int? {
            calls += "currentUserId"
            val toRun = probe
            if (toRun != null) {
                // Deliberately broad and deliberately not rethrown: this runs inside the module's
                // call stack, and a probe that threw would surface as a module failure and be
                // indistinguishable from the behaviour under test.
                @Suppress("TooGenericExceptionCaught")
                try {
                    toRun()
                } catch (failure: Throwable) {
                    probeFailure = failure
                }
            }
            return userId
        }

        override fun checkRead(target: TargetKind, id: Long): AccessResult {
            calls += "checkRead:$target:$id"
            return readResult
        }

        override fun checkWrite(target: TargetKind, id: Long): AccessResult {
            calls += "checkWrite:$target:$id"
            return writeResult
        }

        override fun checkAllowedContent(collectionId: Long): ContentCheck {
            calls += "checkAllowedContent:$collectionId"
            return contentCheck
        }

        /** Back to the defaults, so every test starts from the same state whatever ran before it. */
        fun reset() {
            calls.clear()
            userId = RECORDED_USER_ID
            readResult = AccessResult.Allowed
            writeResult = AccessResult.Allowed
            contentCheck = ContentCheck.Ok
            probe = null
            probeFailure = null
        }
    }

    /**
     * A `javax.sql.DataSource` that counts acquisition attempts and refuses every one of them.
     *
     * Two jobs, and both are assertions rather than conveniences:
     *
     *  * **It proves `init` is TOTAL.** AAP 0.6.3 requires `RingEntryPoint` to be reachable from an
     *    unconditional top-level `def` in `src/metabase/api_routes/routes.clj` that the release AOT
     *    sweep evaluates, so `init` must not open a connection, run a `transaction { }` or probe a
     *    schema. `config/ExposedConfig.kt:149` states the same requirement from the other side, in
     *    those words. Starting the whole Boot context over a `DataSource` that cannot produce a
     *    connection is a stronger check of that than any absence of a call could be.
     *  * **It is the only positive evidence that a database-touching route MATCHED.** A request outside
     *    the published operations is declined before the dispatcher and produces no status at all; a
     *    matched one reaches the repository and asks for a connection. Counting the attempt is
     *    unambiguous where a status code alone would not be -- and it is what makes the converse
     *    assertion possible too, since a declined `HEAD /` that Spring had mapped onto the list
     *    handler would show up here as an attempt.
     *
     * Every other member of the interface answers minimally and truthfully; none is a stub with a
     * placeholder body, because a `DataSource` Spring or Exposed calls into must behave.
     */
    private class ExplodingDataSource : DataSource {

        /** How many times a connection was asked for. Read from the test thread; written by dispatch. */
        @Volatile
        var acquisitionAttempts: Int = 0

        private var loginTimeoutSeconds: Int = 0
        private var writer: PrintWriter? = null

        override fun getConnection(): Connection = refuse()

        override fun getConnection(username: String?, password: String?): Connection = refuse()

        override fun getLogWriter(): PrintWriter? = writer

        override fun setLogWriter(out: PrintWriter?) {
            writer = out
        }

        override fun setLoginTimeout(seconds: Int) {
            loginTimeoutSeconds = seconds
        }

        override fun getLoginTimeout(): Int = loginTimeoutSeconds

        override fun getParentLogger(): Logger = Logger.getLogger(javaClass.name)

        @Suppress("UNCHECKED_CAST")
        override fun <T : Any?> unwrap(iface: Class<T>?): T =
            if (iface != null && iface.isInstance(this)) {
                this as T
            } else {
                throw SQLException("${javaClass.name} does not wrap ${iface?.name}")
            }

        override fun isWrapperFor(iface: Class<*>?): Boolean = iface != null && iface.isInstance(this)

        fun reset() {
            acquisitionAttempts = 0
        }

        private fun refuse(): Nothing {
            acquisitionAttempts += 1
            throw SQLException(DATA_SOURCE_SENTINEL)
        }
    }

    /**
     * What a dispatch produced. THREE outcomes, and they are not variations of each other.
     *
     *  - **Answered** -- a [HostResponse]. The module served the request.
     *  - **Failed** -- a throwable escaped. Legitimate for a database-touching operation, and which
     *    of the two appears is the module's choice rather than this test's:
     *    `web/BookmarkExceptionHandler.kt:95-99` records that there is deliberately NO catch-all
     *    handler, because an unexpected failure must escape `DispatcherServlet.service` so compat can
     *    hand it to Ring's `raise` and the retained `catch-api-exceptions` produces the identical 500.
     *    So for those the outcome type is not asserted; what is asserted is that the route was reached.
     *  - **Declined** -- `handle` returned `null` and nothing was thrown. The module is saying it does
     *    not serve this request, so the host's own routing continues past it: compat answers
     *    `(respond nil)` and synthesizes nothing, and the client's answer comes from the host's
     *    terminal 404 (`src/metabase/api_routes/routes.clj:150-153`). This is a normal, expected
     *    result for a request outside the four published operations, and it is modelled explicitly
     *    rather than as "no response" because conflating it with a failure would let a module that
     *    declines EVERYTHING look like a module whose dispatcher merely threw.
     */
    private class DispatchOutcome(val response: HostResponse?, val failure: Throwable?) {

        /** True when the module answered rather than declining or failing. */
        val answered: Boolean get() = response != null

        /** True when the module declined the request: no response, and nothing thrown. */
        val declined: Boolean get() = response == null && failure == null

        /** The status, or `null` when the dispatch was declined or threw. */
        val status: Int? get() = response?.status

        override fun toString(): String = when {
            response != null -> "response(status=${response.status}, bodyBytes=${response.body?.size ?: "null"})"
            failure != null -> "failure(${failure.javaClass.name}: ${failure.message})"
            else -> "declined(handle returned null, so the host's routing continues)"
        }
    }

    /** A `groupId:artifactId:version` coordinate, as `modules.properties` states it. */
    private class ParsedCoordinate(val group: String, val artifact: String, val version: String) {

        val gav: String get() = "$group:$artifact:$version"

        /** The Shadow plugin publishes with no classifier, so this is the shaded jar's file name. */
        val jarFileName: String get() = "$artifact-$version.jar"

        /** Standard Maven layout, resolved segment by segment rather than by separator substitution. */
        fun resolveIn(repositoryRoot: Path): Path {
            var directory = repositoryRoot
            group.split('.').forEach { segment -> directory = directory.resolve(segment) }
            return directory.resolve(artifact).resolve(version).resolve(jarFileName)
        }
    }

    /** What a forked probe JVM reported, parsed from its `key=value` output. */
    private class ProbeResult(val exitCode: Int, val output: String) {

        private val fields: Map<String, String> = output.lineSequence()
            .mapNotNull { line ->
                val separator = line.indexOf('=')
                if (separator > 0) line.substring(0, separator) to line.substring(separator + 1) else null
            }
            .toMap()

        val succeeded: Boolean get() = output.lineSequence().any { it.trim() == "OK" }

        fun field(name: String): String =
            fields[name] ?: fail("The probe reported no \"$name\". Its whole output was:\n$output")

        override fun toString(): String = "exit=$exitCode\n$output"
    }

    /** Adapts a zero-argument Kotlin body to the one-argument `IFn` a Ring continuation must be. */
    private class RingContinuation(private val body: (Any?) -> Unit) : AFn() {
        override fun invoke(value: Any?): Any? {
            body(value)
            return value
        }
    }

    // =============================================================================================
    // Region 3 -- fixture lifecycle.
    // =============================================================================================

    /**
     * Locates the shaded artifact, builds the synthetic one beside it, opens one child loader per
     * artifact and starts the module's Boot context once.
     *
     * `@TempDir` on a lifecycle-method parameter under `Lifecycle.PER_CLASS` yields ONE directory for
     * the whole class, removed after `@AfterAll` has closed the loaders and released the jar handles.
     */
    @BeforeAll
    fun buildPackagingFixture(@TempDir classWorkspace: Path) {
        workspace = classWorkspace
        shadedJar = locateShadedArtifact()
        coordinate = parseCoordinate(registeredCoordinate())
        syntheticJar = buildSyntheticProviderArtifact()

        // One loader per artifact -- never one loader over both jars. AAP 0.9.1.3: a shared loader
        // "would merge two modules' private Spring graphs and let one module's Jackson or Exposed
        // version decide the other's behaviour". Both take the default parent, which is the loader
        // that loaded `clojure-compat`: the retained Metabase classpath in production, this Gradle
        // test runtime here.
        bookmarksLoader = ModuleClassLoader(shadedJar.toURI().toURL())
        syntheticLoader = ModuleClassLoader(syntheticJar.toUri().toURL())

        recordingFacade = RecordingFacade()
        explodingDataSource = ExplodingDataSource()
        initializedModule = discoverBookmarksProvider()
        // The one `init` this class performs, under the loader the host installs around it.
        bookmarksLoader.withContextClassLoader {
            initializedModule.init(HostServices(recordingFacade, explodingDataSource))
        }
    }

    /**
     * Closes both loaders so the jar handles are released before the temporary directory is removed,
     * and so nothing leaks into the two sibling test classes sharing this Gradle task.
     *
     * `close()` on a live loader is a test-only operation, which is exactly what this is: the module
     * these loaders served is not mounted in any route map, and no later test uses either of them.
     */
    @AfterAll
    fun closeLoaders() {
        bookmarksLoader.close()
        syntheticLoader.close()
    }

    @BeforeEach
    fun resetRecordersAndCaptureContextLoader() {
        recordingFacade.reset()
        explodingDataSource.reset()
        contextClassLoaderOnEntry = Thread.currentThread().contextClassLoader
    }

    @AfterEach
    fun restoreContextClassLoader() {
        Thread.currentThread().contextClassLoader = contextClassLoaderOnEntry
    }

    // =============================================================================================
    // Region 4 -- locating the artifact under test, and reading the manifest.
    // =============================================================================================

    /**
     * The shaded jar, from the system property the build sets, with a diagnostic on every way it can
     * be missing.
     *
     * Deliberately NOT a skip. AAP 0.10.3 warns against "a gate nobody has seen fail"; a packaging
     * test that quietly passes because it could not find the thing it exists to check is worse than
     * one that fails, because it reports success. So each failure names the property, what was found
     * and the command that fixes it.
     */
    private fun locateShadedArtifact(): File {
        val configured = System.getProperty(SHADED_JAR_PROPERTY)?.trim()
        if (configured.isNullOrEmpty()) {
            fail(
                "System property -D$SHADED_JAR_PROPERTY is not set, so the shaded bookmarks artifact " +
                    "cannot be found and NOTHING in this class would be verifying packaging. " +
                    "`backend/module-verification/build.gradle.kts` sets it from the `:bookmarks:shadowJar` " +
                    "archive; run the tests through Gradle (./gradlew :module-verification:test), not " +
                    "from an IDE run configuration that omits it."
            )
        }
        val artifact = File(configured)
        if (!artifact.isFile) {
            fail(
                "-D$SHADED_JAR_PROPERTY points at \"$configured\", which is not a file. The shaded " +
                    "artifact of AAP 0.4.4 is produced by `./gradlew :bookmarks:shadowJar` and published " +
                    "by `bb backend-publish` (./gradlew publishToMavenLocal)."
            )
        }
        if (!artifact.canRead() || artifact.length() == 0L) {
            fail(
                "The shaded artifact at \"$configured\" is not readable or is empty (${artifact.length()} " +
                    "bytes). A jar being written by a concurrent publish is better reported than handed " +
                    "to a classloader half-formed."
            )
        }
        return artifact
    }

    /**
     * The coordinate `metabase/compat/modules.properties` registers for [BOOKMARK_MODULE_KEY].
     *
     * Read through [ModuleClassLoader.readModuleCoordinates], which reads the resource from ITS OWN
     * classloader -- the compat jar that carries it. AAP 0.6.3 rejects the two alternatives and
     * neither appears anywhere in this file: inspecting a protection domain, which "would only ever
     * identify the compat jar", and parsing the JVM's class-path property.
     */
    private fun registeredCoordinate(): String {
        val registered = ModuleClassLoader.readModuleCoordinates()
        return registered[BOOKMARK_MODULE_KEY] ?: fail(
            "$MODULES_PROPERTIES_RESOURCE registers no module under the key \"$BOOKMARK_MODULE_KEY\". " +
                "Registered keys: ${registered.keys.joinToString().ifEmpty { "(none)" }}. Keys are route " +
                "prefixes with the leading '/' STRIPPED, which is the one-character difference AAP 0.6.3 " +
                "warns about."
        )
    }

    /** Splits `groupId:artifactId:version`, failing with the raw text when it is not one. */
    private fun parseCoordinate(raw: String): ParsedCoordinate {
        val parts = raw.split(':').map(String::trim)
        if (parts.size != 3 || parts.any(String::isEmpty)) {
            fail(
                "$MODULES_PROPERTIES_RESOURCE registers \"$BOOKMARK_MODULE_KEY\" as \"$raw\", which is " +
                    "not a groupId:artifactId:version coordinate."
            )
        }
        return ParsedCoordinate(parts[0], parts[1], parts[2])
    }

    /** The provider the shaded artifact declares, freshly instantiated and NOT initialized. */
    private fun discoverBookmarksProvider(): ModuleHandler {
        val providers = providersIn(bookmarksLoader)
        assertEquals(
            1,
            providers.size,
            "Exactly one ${ModuleHandler::class.java.name} provider must be reachable through the " +
                "shaded artifact's loader, but ${providers.size} were: " +
                providers.joinToString { "${it.javaClass.name} at \"${it.routePrefix}\"" } +
                ". `ModuleClassLoader.getResources` is child-first in ORDER but never child-only, so a " +
                "second provider means one is being contributed by the PARENT classpath -- which would " +
                "make every discovery assertion below ambiguous."
        )
        val provider = providers.single()
        assertEquals(
            BOOKMARK_ROUTE_PREFIX,
            provider.routePrefix,
            "The shaded artifact's provider must claim the route-map key it is mounted at, exactly and " +
                "including the leading slash."
        )
        return provider
    }

    /**
     * Every [ModuleHandler] reachable through [loader], instantiated with the loader installed as the
     * thread context classloader.
     *
     * The same call `RingEntryPoint.discover` makes (`RingEntryPoint.kt:486`), and the context-loader
     * bracket is not decoration: `ServiceLoader` reads `META-INF/services` and INSTANTIATES the
     * provider, and the calling thread arrives carrying the parent (AAP 0.4.4).
     */
    private fun providersIn(loader: ModuleClassLoader): List<ModuleHandler> =
        loader.withContextClassLoader { ServiceLoader.load(ModuleHandler::class.java, loader).toList() }

    // =============================================================================================
    // Region 5 -- the synthetic second artifact: generate, compile in-process, package.
    //
    // AAP 0.9.1.3: "Registering two providers on one test classpath would prove nothing about
    // packaging, so ModulePackagingTest ... builds a second, synthetic shaded provider jar in its
    // fixture." The technique is the one `ModuleClassLoaderTest` already establishes -- javax.tools
    // plus JarOutputStream, in process -- rather than a second invention.
    // =============================================================================================

    /**
     * Compiles and packages the synthetic provider artifact, returning the jar's path.
     *
     * It carries four things, each for one assertion:
     *   1. a [ModuleHandler] implementation claiming [SYNTHETIC_ROUTE_PREFIX], so keyed discovery has
     *      two artifacts to choose between;
     *   2. its own provider descriptor, so `ServiceLoader` finds it at all;
     *   3. a class only IT carries, for the cross-loader visibility assertion;
     *   4. a same-named copy of [SPRING_BOOT_VERSION_CLASS_NAME] whose `getVersion()` answers
     *      differently, which is what makes "resolves differently on each side" an assertion about
     *      resolution rather than about absence.
     *
     * It also carries an `application.properties`, so the module-owned resource row is exercised over
     * TWO artifacts rather than one.
     */
    private fun buildSyntheticProviderArtifact(): Path {
        val sourceRoot = Files.createDirectories(workspace.resolve("synthetic").resolve("src"))
        val classRoot = Files.createDirectories(workspace.resolve("synthetic").resolve("classes"))
        val sources = listOf(
            writeSource(sourceRoot, SYNTHETIC_HANDLER_CLASS_NAME, syntheticHandlerSource()),
            writeSource(sourceRoot, SYNTHETIC_ONLY_CLASS_NAME, syntheticOnlyClassSource()),
            writeSource(sourceRoot, SPRING_BOOT_VERSION_CLASS_NAME, syntheticSpringBootVersionSource()),
        )
        compileJava(sources, classRoot, compatCompileClasspath(), "synthetic-module")
        val jar = workspace.resolve("synthetic-module.jar")
        packageJar(
            classRoot = classRoot,
            resources = mapOf(
                MODULE_HANDLER_SERVICE_RESOURCE to "$SYNTHETIC_HANDLER_CLASS_NAME\n",
                BOOT_PROPERTIES_RESOURCE to "spring.main.banner-mode=off\n",
            ),
            jar = jar,
            title = "synthetic-module",
        )
        return jar
    }

    /**
     * The synthetic provider, in Java.
     *
     * Written in Java rather than Kotlin because there is no Kotlin compiler available in-process,
     * and RAW return types are used for the two generic members on purpose: Kotlin's
     * `List<String>` and `Map<String, Any?>` carry declaration-site variance, and a raw override
     * erases to the same signature without any risk of a generic-signature mismatch that would fail
     * the in-process compile for a reason that has nothing to do with packaging. `-nowarn` suppresses
     * the unchecked-conversion note that comes with it.
     */
    private fun syntheticHandlerSource(): String =
        """
        package metabase.verification.synthetic;

        import java.util.Arrays;
        import java.util.Collections;

        /** A second ModuleHandler provider, in a second artifact, generated by ModulePackagingTest. */
        public final class SyntheticModuleHandler implements metabase.compat.ModuleHandler {

            private volatile boolean started = false;

            public SyntheticModuleHandler() {
            }

            @Override
            public String getRoutePrefix() {
                return "$SYNTHETIC_ROUTE_PREFIX";
            }

            @Override
            public java.util.List getOperations() {
                return Arrays.asList("$SYNTHETIC_OPERATION");
            }

            @Override
            public void init(metabase.compat.HostServices host) {
                if (host == null) {
                    throw new IllegalArgumentException("HostServices must not be null");
                }
                this.started = true;
            }

            @Override
            public metabase.compat.HostResponse handle(metabase.compat.HostRequest request) {
                if (!this.started) {
                    throw new IllegalStateException("init was not called before handle");
                }
                return new metabase.compat.HostResponse(
                    200,
                    Collections.<String, java.util.List<String>>emptyMap(),
                    null);
            }

            @Override
            public java.util.Map openApiSpec(String prefix) {
                return Collections.singletonMap("$OPEN_API_PATHS_KEY", Collections.emptyMap());
            }

            public boolean isStarted() {
                return this.started;
            }
        }
        """.trimIndent() + "\n"

    /** A class the synthetic artifact alone carries. */
    private fun syntheticOnlyClassSource(): String =
        """
        package metabase.verification.synthetic;

        /** Present in the synthetic artifact and nowhere else. */
        public final class OnlyInSyntheticArtifact {

            private OnlyInSyntheticArtifact() {
            }

            public static String origin() {
                return "synthetic";
            }
        }
        """.trimIndent() + "\n"

    /**
     * A same-named shadow of Spring Boot's own version class.
     *
     * `javac` cannot see the real one -- the compile classpath below is `clojure-compat` and
     * `kotlin-stdlib`, and neither carries Spring -- so this compiles cleanly and then competes with
     * the real class at RUN time, through two different loaders, which is the assertion.
     */
    private fun syntheticSpringBootVersionSource(): String =
        """
        package org.springframework.boot;

        /** A deliberate same-name, different-version shadow generated by ModulePackagingTest. */
        public final class SpringBootVersion {

            private SpringBootVersion() {
            }

            public static String getVersion() {
                return "$SYNTHETIC_VERSION_MARKER";
            }
        }
        """.trimIndent() + "\n"

    /** Writes one generated source file, creating its package directories. */
    private fun writeSource(sourceRoot: Path, className: String, body: String): File {
        val packageName = className.substringBeforeLast('.')
        val simpleName = className.substringAfterLast('.')
        val directory = Files.createDirectories(sourceRoot.resolve(packageName.replace('.', '/')))
        val file = directory.resolve("$simpleName.java")
        Files.writeString(file, body, StandardCharsets.UTF_8)
        return file.toFile()
    }

    /**
     * The compile classpath for the generated sources: `clojure-compat`'s classes and its resources,
     * plus the Kotlin standard library.
     *
     * Located from the classes themselves rather than from the JVM's class-path property, because in
     * a Gradle test worker that property does not carry the test classpath at all -- and because AAP
     * 0.6.3 rules the property out as a location mechanism, so this file does not read it for any
     * purpose.
     */
    private fun compatCompileClasspath(): List<String> = compatAndKotlinClasspathRoots()

    /**
     * The three classpath roots a JVM needs in order to run `ModuleClassLoader`: compat's compiled
     * classes, compat's resources (a SEPARATE directory under Gradle, and the one that carries
     * `metabase/compat/modules.properties`), and the Kotlin standard library.
     *
     * Shared by the in-process compile above and by the forked probes of Region 10, so the two can
     * never drift apart.
     */
    private fun compatAndKotlinClasspathRoots(): List<String> {
        val roots = LinkedHashSet<String>()
        codeSourceOf(ModuleClassLoader::class.java)?.let { roots += it }
        codeSourceOf(ModuleHandler::class.java)?.let { roots += it }
        codeSourceOf(Unit::class.java)?.let { roots += it }
        classpathRootHolding(MODULES_PROPERTIES_RESOURCE)?.let { roots += it }
        assertTrue(
            roots.isNotEmpty(),
            "Neither metabase.compat's code source nor $MODULES_PROPERTIES_RESOURCE could be located, " +
                "so no classpath can be composed for the generated sources or the forked probes."
        )
        return roots.toList()
    }

    /** The filesystem path a class was loaded from, or `null` when the JVM does not report one. */
    private fun codeSourceOf(type: Class<*>): String? =
        type.protectionDomain?.codeSource?.location?.let { location ->
            runCatching { File(location.toURI()).absolutePath }.getOrNull()
        }

    /**
     * The classpath ROOT that carries [resourceName], derived from the resource's own URL.
     *
     * A `file:` URL is the exploded case, so the root is the URL's path with the resource path
     * removed; a `jar:` URL is the packaged case, so the root is the jar itself. Anything else is
     * reported as unavailable rather than guessed at.
     */
    private fun classpathRootHolding(resourceName: String): String? {
        val resource = ModuleClassLoader.hostClassLoader().getResource(resourceName)
        return when {
            resource == null -> null
            resource.protocol.equals("jar", ignoreCase = true) -> enclosingJarOf(resource)
            resource.protocol.equals("file", ignoreCase = true) -> enclosingDirectoryOf(resource, resourceName)
            else -> null
        }
    }

    /** The jar a `jar:file:...!/entry` URL names, as a filesystem path. */
    private fun enclosingJarOf(resource: URL): String? {
        val form = resource.toExternalForm()
        val separator = form.indexOf("!/")
        // `URI` rather than the deprecated `URL(String)` constructor; the substring is the inner
        // `file:` form a `jar:` URL carries before its `!/` separator.
        return if (separator < 0) {
            null
        } else {
            runCatching { File(java.net.URI(form.substring("jar:".length, separator))).absolutePath }.getOrNull()
        }
    }

    /** The classpath root of an exploded `file:` resource: its own path, less the resource path. */
    private fun enclosingDirectoryOf(resource: URL, resourceName: String): String? {
        val path = runCatching { File(resource.toURI()).absolutePath }.getOrNull()
        val suffix = File.separatorChar + resourceName.replace('/', File.separatorChar)
        return if (path != null && path.endsWith(suffix)) path.dropLast(suffix.length) else null
    }

    /** Compiles [sources] into [classRoot], failing with every diagnostic on any error. */
    private fun compileJava(
        sources: List<File>,
        classRoot: Path,
        classpath: List<String>,
        artifactName: String,
    ) {
        // Asserted rather than dereferenced: a JRE-only image has no compiler and the resulting NPE
        // would say nothing about why. The build's `jvmToolchain(25)` provisions a full JDK, so this
        // is a guard rather than an expected path.
        val compiler = ToolProvider.getSystemJavaCompiler()
            ?: fail(
                "javax.tools.ToolProvider.getSystemJavaCompiler() returned null, so the synthetic " +
                    "artifact \"$artifactName\" cannot be built. This test requires a JDK (the Gradle " +
                    "toolchain pins JDK 25), not a JRE."
            )
        val diagnostics = DiagnosticCollector<JavaFileObject>()
        compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8).use { fileManager ->
            val options = listOf(
                "-d", classRoot.toString(),
                "-classpath", (classpath + classRoot.toString()).joinToString(File.pathSeparator),
                "-proc:none",
                "-nowarn",
            )
            val units = fileManager.getJavaFileObjectsFromFiles(sources)
            val succeeded = compiler.getTask(null, fileManager, diagnostics, options, null, units).call()
            if (succeeded != true) {
                fail(
                    "javac failed while building \"$artifactName\":\n" +
                        diagnostics.diagnostics.joinToString(separator = "\n") { it.toString() }
                )
            }
        }
    }

    /** Packages compiled classes and text resources into a jar with a minimal manifest. */
    private fun packageJar(
        classRoot: Path,
        resources: Map<String, String>,
        jar: Path,
        title: String,
    ) {
        val manifest = Manifest()
        manifest.mainAttributes.putValue("Manifest-Version", "1.0")
        manifest.mainAttributes.putValue("Implementation-Title", title)
        JarOutputStream(Files.newOutputStream(jar), manifest).use { stream ->
            Files.walk(classRoot).use { tree ->
                tree.filter { candidate -> Files.isRegularFile(candidate) }.sorted().forEach { classFile ->
                    stream.putNextEntry(JarEntry(classRoot.relativize(classFile).joinToString("/")))
                    Files.copy(classFile, stream)
                    stream.closeEntry()
                }
            }
            resources.toSortedMap().forEach { (name, content) ->
                stream.putNextEntry(JarEntry(name))
                stream.write(content.toByteArray(StandardCharsets.UTF_8))
                stream.closeEntry()
            }
        }
    }

    // =============================================================================================
    // Region 6 -- shared assertion helpers.
    // =============================================================================================

    /** Reads one entry of the shaded jar as UTF-8 text, failing when the entry is absent. */
    private fun shadedJarEntryText(entryName: String): String =
        JarFile(shadedJar).use { jar ->
            val entry = jar.getJarEntry(entryName)
                ?: fail("The shaded artifact ${shadedJar.name} carries no entry \"$entryName\".")
            jar.getInputStream(entry).use { stream -> String(stream.readBytes(), StandardCharsets.UTF_8) }
        }

    /** Every entry name in the shaded jar. */
    private fun shadedJarEntryNames(): List<String> =
        JarFile(shadedJar).use { jar -> jar.entries().asSequence().map { it.name }.toList() }

    /**
     * A service descriptor's provider names, per the `ServiceLoader` file format: comments after `#`
     * are dropped and blank lines are ignored.
     *
     * Written tolerantly on purpose. The descriptor in the built artifact carries NO trailing newline
     * (verified: the entry is exactly the 34 bytes of the class name), while the committed source
     * file ends with one, so a comparison that assumed either would be wrong on the other.
     */
    private fun serviceProviderNames(descriptor: String): List<String> =
        descriptor.lineSequence()
            .map { line -> line.substringBefore('#').trim() }
            .filter { line -> line.isNotEmpty() }
            .toList()

    /** Loads a class by NAME through [loader], failing with the loader's identity when it cannot. */
    private fun loadThrough(loader: ClassLoader, className: String): Class<*> =
        try {
            loader.loadClass(className)
        } catch (absent: ClassNotFoundException) {
            fail("$loader cannot load \"$className\": ${absent.message}")
        }

    /** Invokes a no-argument public static returning a `String`, reflectively. */
    private fun invokeStaticString(type: Class<*>, methodName: String): String =
        assertNotNull(
            type.getMethod(methodName).invoke(null) as String?,
            "${type.name} loaded by ${type.classLoader} returned null from $methodName()"
        )

    /** The bytes of a resource, or `null` when the loader cannot see it. */
    private fun resourceBytes(loader: ClassLoader, name: String): ByteArray? =
        loader.getResource(name)?.openStream()?.use(InputStream::readBytes)

    /** The SHA-256 of a file, lower-case hex. Used to prove two copies of the artifact are one. */
    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream ->
            val buffer = ByteArray(DEFAULT_DIGEST_BUFFER)
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) {
                    break
                }
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { byte -> "%02x".format(byte) }
    }

    /**
     * One inbound request, with the PREFIX-RELATIVE path the host's route map hands a mounted handler.
     *
     * `-route-map-handler` dispatches on the first path segment and rewrites the remainder onto the
     * request before calling the handler (`src/metabase/api/util/handlers.clj:12-25`), so the values
     * that reach a module are `"/"`, `"/card/42"` and `"/ordering"` -- never
     * `"/api/bookmark/card/42"`. Getting it wrong produces a 404 on every endpoint while throwing
     * nothing (AAP 0.7.4), which is why every dispatch below is written against the relative form.
     */
    private fun hostRequest(method: String, pathInfo: String, body: String? = null): HostRequest {
        val headers = if (body == null) {
            emptyMap()
        } else {
            // Lower-case keys: the host's own convention, carried through the seam unchanged
            // (`HostRequest.headers`), so the module's converters find the content type.
            mapOf("content-type" to listOf("application/json; charset=utf-8"))
        }
        return HostRequest(
            method = method,
            pathInfo = pathInfo,
            queryString = null,
            headers = headers,
            body = ByteArrayInputStream(body?.toByteArray(StandardCharsets.UTF_8) ?: ByteArray(0)),
        )
    }

    /**
     * Dispatches one request into the initialized module and reports what came back.
     *
     * The context-loader bracket is `ModuleClassLoader.withContextClassLoader` -- the very helper
     * `RingEntryPoint`'s dispatch handler uses (`RingEntryPoint.kt:781`), at the same call-site shape
     * -- so this drives the module exactly as production does, minus the Ring conversion that
     * `RingTypes` owns and `BookmarkCrossEndpointTest` exercises end to end.
     *
     * `handle` returns `HostResponse?`, so a `null` return is carried through as a DECLINED outcome
     * rather than flattened into the failure case; see [DispatchOutcome].
     */
    private fun dispatch(method: String, pathInfo: String, body: String? = null): DispatchOutcome =
        try {
            DispatchOutcome(
                bookmarksLoader.withContextClassLoader {
                    initializedModule.handle(hostRequest(method, pathInfo, body))
                },
                null,
            )
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            // Deliberately broad. `web/BookmarkExceptionHandler.kt:95-99` records that there is NO
            // catch-all handler by design, so an unexpected failure -- here, the refused connection
            // -- must escape `DispatcherServlet.service`. Catching it is how this test observes the
            // route was reached rather than how it hides a problem: the throwable is asserted on.
            DispatchOutcome(null, failure)
        }

    /** True when [throwable] or any of its causes carries the exploding `DataSource`'s sentinel. */
    private fun carriesDataSourceSentinel(throwable: Throwable): Boolean {
        var current: Throwable? = throwable
        val seen = mutableSetOf<Throwable>()
        while (current != null && seen.add(current)) {
            if (current.message?.contains(DATA_SOURCE_SENTINEL) == true) {
                return true
            }
            current = current.cause
        }
        return false
    }

    /**
     * Asserts that a request reached the repository: the connection was asked for at least once, and
     * the outcome is not a client-level refusal that would mean the route never matched.
     *
     * "At least once" rather than exactly once because Exposed retries a failed transaction three
     * times by default (`config/ExposedConfig.kt:52`), and the retry count is not this file's
     * contract to pin.
     */
    private fun assertReachedTheDatabase(outcome: DispatchOutcome, description: String) {
        assertTrue(
            explodingDataSource.acquisitionAttempts >= 1,
            "$description must reach the repository and ask the host DataSource for a connection, but " +
                "it made ${explodingDataSource.acquisitionAttempts} attempts. Zero attempts means the " +
                "route did not match -- the prefix-relative path form of AAP 0.7.4 is the usual cause. " +
                "Outcome was $outcome."
        )
        if (outcome.answered) {
            assertTrue(
                outcome.status!! >= HTTP_SERVER_ERROR,
                "$description asked for a connection and was refused, so the module must either let the " +
                    "failure escape -- which is what `web/BookmarkExceptionHandler` deliberately allows " +
                    "-- or answer a server error. It answered ${outcome.status}. Outcome was $outcome."
            )
        } else {
            val failure = outcome.failure
                ?: fail(
                    "$description was DECLINED -- `handle` returned null -- so it never reached the " +
                        "dispatcher at all. A published operation must never be declined: the ownership " +
                        "check in `BookmarksModule.handle` and the `operations` list it derives from have " +
                        "diverged from the controller's mappings."
                )
            assertTrue(
                carriesDataSourceSentinel(failure),
                "$description failed with something other than the refused connection, so the failure " +
                    "does not establish that the repository was reached. Expected the sentinel " +
                    "\"$DATA_SOURCE_SENTINEL\" somewhere in the cause chain of $failure."
            )
        }
    }

    /** Asserts the module answered [expectedStatus] without consulting the facade or the database. */
    private fun assertAnsweredWithoutSideEffects(
        outcome: DispatchOutcome,
        expectedStatus: Int,
        description: String,
    ) {
        assertEquals(
            expectedStatus,
            outcome.status,
            "$description must be answered by the module itself. Outcome was $outcome."
        )
        assertEquals(
            emptyList(),
            recordingFacade.calls.toList(),
            "$description must not reach the boundary facade."
        )
        assertEquals(
            0,
            explodingDataSource.acquisitionAttempts,
            "$description must not ask the host DataSource for a connection."
        )
    }

    /**
     * Asserts the module DECLINED [outcome] and that nothing downstream of the ownership check ran.
     *
     * The two side-effect assertions are what make "the dispatcher never saw it" observable rather
     * than merely stated. The `DataSource` one is the load-bearing half: Spring WebMVC maps `HEAD`
     * onto a `GET` handler by default, so a dispatched `HEAD /` would run the list controller and its
     * union query, and this exploding `DataSource` would count the attempt. Zero attempts is therefore
     * proof the request stopped before the `DispatcherServlet`, not just that it produced no response.
     */
    private fun assertDeclinedWithoutSideEffects(outcome: DispatchOutcome, description: String) {
        assertTrue(
            outcome.declined,
            "$description must be DECLINED -- `handle` must return null so compat answers `(respond " +
                "nil)` and the host's routing continues to its own terminal 404 " +
                "(`src/metabase/api_routes/routes.clj:150-153`). Any response here, and any escaping " +
                "failure, is an answer the retained stack does not produce for this request. Outcome " +
                "was $outcome."
        )
        assertEquals(
            emptyList(),
            recordingFacade.calls.toList(),
            "$description was declined, so it must not have reached the boundary facade."
        )
        assertEquals(
            0,
            explodingDataSource.acquisitionAttempts,
            "$description was declined, so no connection may have been requested. A non-zero count " +
                "means the request reached a controller before being turned away."
        )
    }

    /**
     * Runs [body] on a NEW thread whose context classloader is the parent, and waits for it with a
     * bound.
     *
     * The thread is the assertion, not an implementation detail: AAP 0.4.4 requires that the child's
     * resources resolve "during dispatch, on a thread that arrived carrying the parent loader",
     * because that is "the failure that otherwise appears only under load, on a thread nobody
     * tested". `Future.get(timeout, unit)` is bounded deliberately -- an unbounded wait would turn a
     * deadlock into a hung build with no diagnostic, which the repository's own
     * `test/metabase/test/http_client.clj:480` demonstrates the cost of.
     *
     * This is a test DRIVER. The work runs synchronously on the thread it owns, so no executor is
     * introduced between a Ring handler and a controller (AAP 0.2.4).
     */
    private fun <T> onFreshThreadCarryingTheParentLoader(name: String, body: () -> T): T {
        val parent = ModuleClassLoader.hostClassLoader()
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, name).apply {
                isDaemon = true
                contextClassLoader = parent
            }
        }
        return try {
            executor.submit(Callable { body() }).get(WAIT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
    }

    // =============================================================================================
    // Region 7 -- the provider descriptor and keyed discovery (brief 4.6 and 4.2).
    //
    // Nothing references `META-INF/services/metabase.compat.ModuleHandler` at compile time, so this
    // region plus an archive listing are its only mechanical guards.
    // =============================================================================================

    @Test
    @DisplayName("4.6 The shaded artifact declares exactly one provider, and it is the class the jar carries")
    fun theProviderDescriptorNamesTheModuleClassAndTheJarCarriesIt() {
        val descriptor = shadedJarEntryText(MODULE_HANDLER_SERVICE_RESOURCE)
        val providerNames = serviceProviderNames(descriptor)

        assertEquals(
            listOf(BOOKMARKS_MODULE_CLASS_NAME),
            providerNames,
            "$MODULE_HANDLER_SERVICE_RESOURCE inside ${shadedJar.name} must name exactly one provider. " +
                "Nothing references this file at compile time, so a typo here is invisible until run " +
                "time -- when it surfaces as a discovery failure reporting that the descriptor \"named no " +
                "class this loader could instantiate\", or, if the entry is missing altogether, as the " +
                "locator's packaging-fault diagnosis. Raw descriptor was: " +
                "${descriptor.trim().ifEmpty { "(empty)" }}"
        )
        assertTrue(
            shadedJarEntryNames().contains(BOOKMARKS_MODULE_CLASS_ENTRY),
            "The descriptor names $BOOKMARKS_MODULE_CLASS_NAME, so the same artifact must carry " +
                "$BOOKMARKS_MODULE_CLASS_ENTRY -- a provider named in one jar and defined in another is " +
                "the ServiceConfigurationError `RingEntryPoint.providersIn` re-reports."
        )
    }

    @Test
    @DisplayName("4.6 ServiceLoader over the child loader yields one provider, at /bookmark, with the four operations")
    fun theChildLoaderYieldsExactlyOneProviderWithTheFourPublishedOperations() {
        val providers = providersIn(bookmarksLoader)

        assertEquals(
            1,
            providers.size,
            "Exactly one provider must come from the shaded artifact. Found: " +
                providers.joinToString { "${it.javaClass.name} at \"${it.routePrefix}\"" }
        )
        val provider = providers.single()
        assertEquals(
            BOOKMARKS_MODULE_CLASS_NAME,
            provider.javaClass.name,
            "The instantiated provider must be the class the descriptor names."
        )
        assertSame(
            bookmarksLoader,
            provider.javaClass.classLoader,
            "The provider must be defined BY the module's own child loader. Any other loader means the " +
                "module's classes are parent-visible, which AAP 0.4.1 states would make every packaging " +
                "assertion here vacuous."
        )
        assertEquals(
            BOOKMARK_ROUTE_PREFIX,
            provider.routePrefix,
            "routePrefix must equal the route-map key at src/metabase/api_routes/routes.clj:182, exactly " +
                "and including the leading slash: \"bookmark\", \"/bookmark/\" and \"/api/bookmark\" all " +
                "fail to match."
        )
        assertEquals(
            BOOKMARK_OPERATIONS,
            provider.operations,
            "The published operations are what ScopeGuard matches against per request, so an omission " +
                "does not merely leave an endpoint undocumented -- it silently drops the OAuth scope " +
                "check `defendpoint` applies today (src/metabase/api/macros.clj:654,661). The parameter " +
                "patterns are part of that: dropping one widens the guard past the retained route, " +
                "which is the divergence backend/bookmarks/PARITY.md §10.9 records as closed by " +
                "publishing them."
        )
        assertEquals(
            4,
            provider.operations.size,
            "Four operations across three paths, and no more: the retained namespace declares exactly " +
                "four `defendpoint` bodies (src/metabase/bookmarks/api.clj:37,48,64,80)."
        )
    }

    @Test
    @DisplayName("4.2 Two artifacts, two loaders: each prefix resolves to its own provider")
    fun keyedDiscoveryPicksTheRightProviderWithTwoArtifactsPresent() {
        val fromBookmarks = providersIn(bookmarksLoader)
        val fromSynthetic = providersIn(syntheticLoader)

        assertEquals(
            listOf(BOOKMARK_ROUTE_PREFIX),
            fromBookmarks.map { it.routePrefix },
            "The bookmarks loader must offer only the bookmarks provider."
        )
        assertEquals(
            listOf(SYNTHETIC_ROUTE_PREFIX),
            fromSynthetic.map { it.routePrefix },
            "The synthetic loader must offer only the synthetic provider. Two artifacts registered on ONE " +
                "classpath would prove nothing about packaging (AAP 0.9.1.3), which is why there are two " +
                "loaders here and not two entries in one descriptor."
        )

        // Selection by exact routePrefix equality, in both directions -- the filter
        // `RingEntryPoint.discover` applies (`RingEntryPoint.kt:466`).
        val everyProvider = fromBookmarks + fromSynthetic
        assertEquals(
            BOOKMARKS_MODULE_CLASS_NAME,
            everyProvider.single { it.routePrefix == BOOKMARK_ROUTE_PREFIX }.javaClass.name,
            "Selecting \"$BOOKMARK_ROUTE_PREFIX\" out of both artifacts' providers must yield the " +
                "bookmarks module."
        )
        assertEquals(
            SYNTHETIC_HANDLER_CLASS_NAME,
            everyProvider.single { it.routePrefix == SYNTHETIC_ROUTE_PREFIX }.javaClass.name,
            "Selecting \"$SYNTHETIC_ROUTE_PREFIX\" out of both artifacts' providers must yield the " +
                "synthetic module."
        )
        assertNotSame(
            fromBookmarks.single().javaClass.classLoader,
            fromSynthetic.single().javaClass.classLoader,
            "One child loader per artifact: the two providers must not share a defining loader."
        )
        assertEquals(
            listOf(SYNTHETIC_OPERATION),
            fromSynthetic.single().operations,
            "The synthetic provider must publish its own operation list, so a mixed-up provider would " +
                "show up as the wrong operations rather than as a passing test."
        )
    }

    @Test
    @DisplayName("4.2 The manifest key has no leading slash, and is read from the compat jar's own loader")
    fun theModuleManifestIsKeyedWithoutALeadingSlashAndReadFromItsOwnClassloader() {
        val registered = ModuleClassLoader.readModuleCoordinates()

        assertTrue(
            registered.containsKey(BOOKMARK_MODULE_KEY),
            "$MODULES_PROPERTIES_RESOURCE must key the module as \"$BOOKMARK_MODULE_KEY\". Registered " +
                "keys: ${registered.keys.joinToString().ifEmpty { "(none)" }}"
        )
        assertFalse(
            registered.containsKey(BOOKMARK_ROUTE_PREFIX),
            "The manifest key must NOT carry the leading slash that ModuleHandler.routePrefix does. Both " +
                "forms are correct in their own place and `ModuleClassLoader.moduleKey` is where the " +
                "slash is stripped; a manifest written with the slash is simply never found (AAP 0.6.3)."
        )
        assertEquals(
            "${coordinate.group}:${coordinate.artifact}:${coordinate.version}",
            registered.getValue(BOOKMARK_MODULE_KEY),
            "The registered value must be a groupId:artifactId:version coordinate."
        )

        // Read from the loader that loaded `clojure-compat`, which is where the generator puts it --
        // not from a protection domain and not from the JVM's class-path property, both of which AAP
        // 0.6.3 rules out and neither of which this file uses for any purpose.
        assertNotNull(
            ModuleClassLoader.hostClassLoader().getResource(MODULES_PROPERTIES_RESOURCE),
            "$MODULES_PROPERTIES_RESOURCE must be resolvable from ModuleClassLoader.hostClassLoader(); " +
                "it is generated into the clojure-compat jar by its generateModulesProperties task."
        )
    }

    @Test
    @DisplayName("4.2 locateModuleArtifact strips the leading slash, and refuses a prefix that names no segment")
    fun theArtifactLocatorTreatsTheSlashedAndUnslashedPrefixAsOneKey() {
        val withSlash = ModuleClassLoader.locateModuleArtifact(BOOKMARK_ROUTE_PREFIX)
        val withoutSlash = ModuleClassLoader.locateModuleArtifact(BOOKMARK_MODULE_KEY)

        assertEquals(
            withSlash.toExternalForm(),
            withoutSlash.toExternalForm(),
            "\"$BOOKMARK_ROUTE_PREFIX\" and \"$BOOKMARK_MODULE_KEY\" must name the same artifact: the " +
                "locator strips the leading slash to obtain the manifest key."
        )
        assertEquals(
            sha256(shadedJar),
            sha256(File(withSlash.toURI())),
            "The artifact the locator resolves must be byte-identical to the one " +
                "-D$SHADED_JAR_PROPERTY names, otherwise the jar under test and the jar production " +
                "would load are two different things."
        )

        val emptyKey = assertFailsWith<ModuleArtifactNotFoundException> {
            ModuleClassLoader.locateModuleArtifact("/")
        }
        assertTrue(
            emptyKey.message?.contains(MODULES_PROPERTIES_RESOURCE) == true,
            "A prefix that yields an empty manifest key must be refused with a message naming the " +
                "manifest, but the message was: ${emptyKey.message}"
        )
    }

    @Test
    @DisplayName("4.2 An unregistered prefix fails at FIRST USE, naming the registered keys")
    fun anUnregisteredPrefixFailsAtFirstUseRatherThanAtConstruction() {
        // Construction must be total: `RingEntryPoint.ringHandler` is evaluated while the route map is
        // built -- including at AOT-compile time, before `bin/build.sh` has embedded anything -- and
        // the rollback arm names the class without ever calling it (AAP 0.6.3).
        val loader = ModuleClassLoader.forRoutePrefix(SYNTHETIC_ROUTE_PREFIX)
        loader.use {
            val failure = assertFailsWith<ModuleArtifactNotFoundException> { it.resolveArtifactUrl() }
            val message = assertNotNull(failure.message, "The failure must carry a diagnostic message.")
            assertTrue(
                message.contains(SYNTHETIC_ROUTE_PREFIX) && message.contains(BOOKMARK_MODULE_KEY),
                "The message must name the prefix that was asked for AND the keys that ARE registered, " +
                    "so a typo in a routePrefix is legible without a debugger. It was: $message"
            )
        }
    }

    // =============================================================================================
    // Region 8 -- loader isolation over the REAL artifact (brief 4.3).
    //
    // `ModuleClassLoaderTest` owns the delegation table row by row, over a synthetic two-class jar,
    // so it stays independent of packaging. What is asserted here is only what is a property OF THE
    // PACKAGED ARTIFACT and could not be seen there.
    // =============================================================================================

    @Test
    @DisplayName("4.3 Neither loader can see the other artifact's classes")
    fun neitherLoaderSeesTheOtherArtifactsClasses() {
        val syntheticSeenFromBookmarks = assertFailsWith<ClassNotFoundException> {
            bookmarksLoader.loadClass(SYNTHETIC_ONLY_CLASS_NAME)
        }
        assertTrue(
            syntheticSeenFromBookmarks.message?.contains(SYNTHETIC_ONLY_CLASS_NAME) == true,
            "The bookmarks loader must not resolve a class only the synthetic artifact carries."
        )

        assertFailsWith<ClassNotFoundException>(
            "The synthetic loader must not resolve the bookmarks module class. If it can, the module's " +
                "own output has reached the PARENT classpath, which AAP 0.4.1 states makes every " +
                "packaging assertion in this file vacuous."
        ) {
            syntheticLoader.loadClass(BOOKMARKS_MODULE_CLASS_NAME)
        }

        // And the same class is invisible from the parent, which is what makes the two assertions
        // above about ISOLATION rather than about the parent happening to lack it.
        assertFailsWith<ClassNotFoundException> {
            ModuleClassLoader.hostClassLoader().loadClass(BOOKMARKS_MODULE_CLASS_NAME)
        }
    }

    @Test
    @DisplayName("4.3 A same-named class in both artifacts resolves differently on each side")
    fun aSameNamedClassInBothArtifactsResolvesDifferentlyOnEachSide() {
        val fromShadedArtifact = loadThrough(bookmarksLoader, SPRING_BOOT_VERSION_CLASS_NAME)
        val fromSyntheticArtifact = loadThrough(syntheticLoader, SPRING_BOOT_VERSION_CLASS_NAME)

        assertNotSame(
            fromShadedArtifact,
            fromSyntheticArtifact,
            "$SPRING_BOOT_VERSION_CLASS_NAME exists in both artifacts, so each loader must resolve its " +
                "OWN copy. One shared Class object would mean whichever loader ran first decided the " +
                "other module's behaviour -- the failure AAP 0.9.1.3 rules out by giving each artifact " +
                "its own loader."
        )
        assertSame(bookmarksLoader, fromShadedArtifact.classLoader, "The real copy must come from the child.")
        assertSame(
            syntheticLoader,
            fromSyntheticArtifact.classLoader,
            "The synthetic copy must come from its own child."
        )

        val realVersion = invokeStaticString(fromShadedArtifact, VERSION_METHOD)
        val syntheticVersion = invokeStaticString(fromSyntheticArtifact, VERSION_METHOD)

        assertNotEquals(
            realVersion,
            syntheticVersion,
            "Invoking $VERSION_METHOD() through each loader must give DIFFERENT answers. This is the " +
                "assertion that proves isolation rather than merely asserting absence: it fails if the " +
                "two loaders ever collapse onto one copy."
        )
        assertEquals(
            SYNTHETIC_VERSION_MARKER,
            syntheticVersion,
            "The synthetic side must answer its own marker."
        )
        assertNotEquals(
            SYNTHETIC_VERSION_MARKER,
            realVersion,
            "The shaded side must answer the real Spring Boot version, not the synthetic marker."
        )
        assertTrue(
            realVersion.isNotBlank(),
            "The real $SPRING_BOOT_VERSION_CLASS_NAME must report a version; a blank answer means the " +
                "class resolved but its own metadata did not travel into the shaded jar."
        )
    }

    @Test
    @DisplayName("4.3 metabase.compat.ModuleHandler is ONE Class on both sides of the seam")
    fun theServiceProviderInterfaceIsLoadedExactlyOnce() {
        val fromBookmarks = loadThrough(bookmarksLoader, MODULE_HANDLER_CLASS_NAME)
        val fromSynthetic = loadThrough(syntheticLoader, MODULE_HANDLER_CLASS_NAME)

        assertSame(
            ModuleHandler::class.java,
            fromBookmarks,
            "The SPI must be the parent's one type. `ServiceLoader.load(ModuleHandler::class.java, " +
                "moduleLoader)` only works when it is, which is why `metabase.compat.` delegates " +
                "parent-first and the shaded jar excludes the package."
        )
        assertSame(ModuleHandler::class.java, fromSynthetic, "The same must hold for the second artifact.")
        assertSame(
            fromBookmarks,
            fromSynthetic,
            "Both loaders must agree. The interface loaded twice is the classic SPI failure: discovery " +
                "silently finds no provider, because the provider implements a DIFFERENT ModuleHandler."
        )
    }

    @TestFactory
    @DisplayName("4.3 Child-first over the real artifact: Spring is child-only, the servlet API is child-defined")
    fun childFirstPackagesResolveFromTheShadedArtifact(): List<DynamicNode> = listOf(
        DynamicTest.dynamicTest("$SPRING_APPLICATION_CLASS_NAME loads from the child and not the parent") {
            val fromChild = loadThrough(bookmarksLoader, SPRING_APPLICATION_CLASS_NAME)
            assertSame(
                bookmarksLoader,
                fromChild.classLoader,
                "The host classpath has no Spring at all, so the module's Boot 4.1.0 graph must be the " +
                    "only one and must be defined by the child."
            )
            assertFailsWith<ClassNotFoundException>(
                "Spring must NOT be resolvable from the parent. A parent-visible copy would put Spring " +
                    "beside Jetty on the tools.deps classpath, which is the collision the child-first " +
                    "loader exists to avoid (AAP 0.4.4, conflict C-11)."
            ) {
                ModuleClassLoader.hostClassLoader().loadClass(SPRING_APPLICATION_CLASS_NAME)
            }
        },
        DynamicTest.dynamicTest("$SERVLET_REQUEST_CLASS_NAME resolves to the child's copy, not the host's") {
            // The one place this file departs from its brief, and it departs towards the repository:
            // `deps.edn` puts BOTH jakarta.servlet:jakarta.servlet-api:6.1.0 and Jetty's
            // org.eclipse.jetty.toolchain:jetty-jakarta-servlet-api:5.0.2 on the retained classpath --
            // this module's own classpath gate expects the Jetty one there -- so "not resolvable from
            // the parent" is false for the servlet API. Child-first therefore has to be asserted as
            // PRECEDENCE, which is what the delegation table actually promises.
            val fromChild = loadThrough(bookmarksLoader, SERVLET_REQUEST_CLASS_NAME)
            val fromParent = loadThrough(ModuleClassLoader.hostClassLoader(), SERVLET_REQUEST_CLASS_NAME)
            assertSame(
                bookmarksLoader,
                fromChild.classLoader,
                "The child must DEFINE the servlet API it was compiled against; inheriting the host's " +
                    "would give Spring Framework 7.0.8 the Servlet 5.0 API it cannot run on."
            )
            assertNotSame(
                fromChild,
                fromParent,
                "The two servlet APIs must coexist as two types in two loaders. Collapsing them onto one " +
                    "is exactly the C-11 collision, and it would be reported as a NoSuchMethodError deep " +
                    "inside Spring rather than as anything about classpaths."
            )
        },
        DynamicTest.dynamicTest("$VALIDATION_ENTRY_POINT_CLASS_NAME is child-only") {
            val fromChild = loadThrough(bookmarksLoader, VALIDATION_ENTRY_POINT_CLASS_NAME)
            assertSame(bookmarksLoader, fromChild.classLoader, "Jakarta Validation lives only in the jar.")
            assertFailsWith<ClassNotFoundException>(
                "Jakarta Validation must not exist on the parent: the module shades it and its provider " +
                    "lookup consults the thread context classloader, which is what makes the context " +
                    "loader install of AAP 0.4.4 load-bearing rather than decorative."
            ) {
                ModuleClassLoader.hostClassLoader().loadClass(VALIDATION_ENTRY_POINT_CLASS_NAME)
            }
        },
    )

    @TestFactory
    @DisplayName("Packaging hygiene: the shaded jar carries neither compat nor Clojure")
    fun theShadedArtifactCarriesNeitherCompatNorClojure(): List<DynamicNode> {
        val entries = shadedJarEntryNames()
        return listOf(
            DynamicTest.dynamicTest("no $COMPAT_ENTRY_PREFIX entry") {
                assertEquals(
                    emptyList(),
                    entries.filter { it.startsWith(COMPAT_ENTRY_PREFIX) },
                    "`backend/bookmarks` depends on compat with `compileOnly` precisely so the SPI is not " +
                        "shaded in: a second copy inside the jar is the interface-loaded-twice failure " +
                        "waiting for someone to change one delegation row."
                )
            },
            DynamicTest.dynamicTest("no $CLOJURE_ENTRY_PREFIX entry") {
                assertEquals(
                    emptyList(),
                    entries.filter { it.startsWith(CLOJURE_ENTRY_PREFIX) },
                    "AAP 0.2.4's first control is that `org.clojure:clojure` is absent from the module's " +
                        "compile and runtime configurations, so a Clojure type cannot be compiled there at " +
                        "all. This asserts the same fact about the ARTIFACT, which is the form a reviewer " +
                        "can check with an archive listing."
                )
            },
        )
    }

    // =============================================================================================
    // Region 9 -- the module's own resources, and the one thing `loadClass` delegation cannot cover
    // (brief 4.4, first half).
    //
    // AAP 0.4.4: "Spring's resource loading and the Jakarta Validation provider lookup both consult
    // the thread context classloader, and the request thread arrives carrying the PARENT -- so a
    // child-only Hibernate Validator or a child-only application.properties would be invisible."
    // This region establishes the two resources exist on the child and NOT on the parent, which is
    // what makes the dispatch-window assertion of Region 12 mean something.
    // =============================================================================================

    @TestFactory
    @DisplayName("4.4 The module's configuration and its validation provider resolve from the child only")
    fun theModuleOwnedResourcesResolveFromTheChildAndNotFromTheParent(): List<DynamicNode> =
        listOf(BOOT_PROPERTIES_RESOURCE, VALIDATION_PROVIDER_RESOURCE).map { resource ->
            DynamicTest.dynamicTest("$resource: child yes, parent no") {
                val fromChild = assertNotNull(
                    bookmarksLoader.getResource(resource),
                    "\"$resource\" must resolve from the module's child loader. It lives inside the " +
                        "shaded jar, and `ModuleClassLoader` claims it child-first for exactly this " +
                        "reason."
                )
                assertTrue(
                    fromChild.toExternalForm().contains(shadedJar.name),
                    "\"$resource\" must come from ${shadedJar.name}, not from somewhere else that happens " +
                        "to carry the same name. It resolved to $fromChild."
                )
                assertNull(
                    ModuleClassLoader.hostClassLoader().getResource(resource),
                    "\"$resource\" must NOT be resolvable from the parent. If it is, this test's whole " +
                        "premise is gone: the child resolution it asserts would be satisfied by the " +
                        "parent's copy and the assertion could not fail."
                )
            }
        }

    @Test
    @DisplayName("4.4 The validation provider descriptor names the shaded Hibernate Validator")
    fun theValidationProviderDescriptorNamesTheShadedProvider() {
        val descriptor = shadedJarEntryText(VALIDATION_PROVIDER_RESOURCE)

        assertEquals(
            listOf(HIBERNATE_VALIDATOR_PROVIDER),
            serviceProviderNames(descriptor),
            "The provider descriptor Boot's ValidationAutoConfiguration resolves through the thread " +
                "context classloader must name the provider the module shades."
        )
        assertNull(
            ModuleClassLoader.hostClassLoader().getResource(VALIDATION_PROVIDER_RESOURCE),
            "The host must offer no validation provider of its own, so the child's is the only one."
        )
    }

    @Test
    @DisplayName("4.4 application.properties carries exactly four keys and no credential of any kind")
    fun theModuleConfigurationCarriesExactlyTheFourKeysAndNoCredential() {
        val bytes = assertNotNull(
            resourceBytes(bookmarksLoader, BOOT_PROPERTIES_RESOURCE),
            "$BOOT_PROPERTIES_RESOURCE must be readable from the child loader."
        )
        val properties = java.util.Properties()
        ByteArrayInputStream(bytes).use { stream -> properties.load(stream) }

        assertEquals(
            BOOT_PROPERTY_KEYS.sorted(),
            properties.stringPropertyNames().sorted(),
            "The module's Boot configuration is exactly four keys. A fifth is not a style question: " +
                "`spring.autoconfigure.exclude` is what stops DataSourceAutoConfiguration building a " +
                "second pool from properties it does not have, and anything added here changes what the " +
                "container-free bootstrap of AAP 0.4.4 auto-configures."
        )
        assertEquals(
            EXCLUDED_AUTO_CONFIGURATIONS,
            properties.getProperty("spring.autoconfigure.exclude")
                .split(',')
                .map(String::trim)
                .filter(String::isNotEmpty),
            "Both exclusions must be present, at their Spring Boot 4.1.0 names. Persistence is wired by " +
                "hand -- `Database.connect` over the host DataSource and Exposed's own transaction " +
                "blocks -- so Boot must not be able to build a DataSource or a JPA context of its own."
        )

        // No secret or credential is needed to build or run anything in this folder, so none may be
        // present. Asserted rather than assumed, because a configuration file is exactly where one
        // would arrive unnoticed (AAP 0.1.1: "No secrets or credentials to build or run locally").
        properties.stringPropertyNames().forEach { key ->
            assertFalse(
                key.startsWith("spring.datasource"),
                "$BOOT_PROPERTIES_RESOURCE must carry no spring.datasource.* key: the module borrows the " +
                    "host's application-database connection and never reads connection settings itself. " +
                    "Found \"$key\"."
            )
        }
        val text = String(bytes, StandardCharsets.UTF_8)
        listOf("jdbc:", "password", "secret", "api_key", "api-key", "token").forEach { marker ->
            assertFalse(
                text.contains(marker, ignoreCase = true),
                "$BOOT_PROPERTIES_RESOURCE must contain no \"$marker\": no credential, JDBC URL or secret " +
                    "is needed to build or run this module, so none may be shipped inside its jar."
            )
        }
    }

    // =============================================================================================
    // Region 10 -- initialization and description (brief 4.7 and 4.8).
    // =============================================================================================

    @Test
    @DisplayName("4.8 init is TOTAL: the context starts over a DataSource that refuses every connection")
    fun initStartsTheContextWithoutTouchingTheDatabase() {
        // `initializedModule` was started in `@BeforeAll` with `explodingDataSource`, so reaching this
        // assertion at all is the evidence: the whole Boot context -- handler mappings, converters,
        // validator, exception resolvers, `Database.connect` -- came up over a DataSource whose every
        // `getConnection` throws. AAP 0.6.3 requires that totality, because `RingEntryPoint` is reached
        // from an unconditional top-level `def` the release AOT sweep evaluates, and
        // `config/ExposedConfig.kt:149` states the same requirement from the module's side.
        assertEquals(
            0,
            explodingDataSource.acquisitionAttempts,
            "init must not open a connection, run a transaction or probe a schema. It asked for " +
                "${explodingDataSource.acquisitionAttempts} connection(s)."
        )
        assertEquals(
            emptyList(),
            recordingFacade.calls.toList(),
            "init must not consult the boundary facade either: the acting principal is per-request " +
                "thread-local state, and a start-up call would read the unbound defaults."
        )
        assertEquals(
            BOOKMARK_ROUTE_PREFIX,
            initializedModule.routePrefix,
            "The started module must still be the one that claimed the prefix."
        )
    }

    @Test
    @DisplayName("4.7 A second init is refused rather than starting a second context")
    fun aSecondInitIsANoOp() {
        // The module's own contract (`BookmarksModule.init`): a repeat call is "a no-op that logs at
        // warning level rather than a second context", because two Boot contexts over one child loader
        // would both stay alive with only one serving traffic. Asserted here because this is the only
        // place a REAL second call can be made -- against a started module, over the shaded artifact.
        bookmarksLoader.withContextClassLoader {
            initializedModule.init(HostServices(recordingFacade, explodingDataSource))
        }

        assertEquals(
            0,
            explodingDataSource.acquisitionAttempts,
            "A refused second init must do no work at all."
        )
        // A request the module OWNS, so this exercises the Spring context rather than the ownership
        // check that precedes it: `POST /card/99999999999999999999` resolves the create mapping --
        // `[1-9]\d*` admits the segment, only `Long` does not -- and is rejected at validation, which
        // needs the handler mapping, the converters and the exception resolvers all still live. A
        // declined request would prove nothing here, since declining happens before the dispatcher and
        // would look identical over a context the second init had broken. `/card/abc` would now be
        // exactly that declined request (`backend/bookmarks/PARITY.md` §10.8), which is why the id is
        // the one shape the route admits and the handler still refuses.
        val outcome = dispatch("POST", "/card/99999999999999999999")
        assertEquals(
            HTTP_BAD_REQUEST,
            outcome.status,
            "The module must still serve after a refused second init, which is what distinguishes 'the " +
                "call was ignored' from 'the call left the module broken'. Outcome was $outcome."
        )
    }

    @Test
    @DisplayName("4.8 openApiSpec is total and answerable BEFORE init, with paths as its only key")
    fun theDescriptionIsAnswerableOnAnUninitializedProvider() {
        // A FRESH provider instance, deliberately never initialized: `ModuleHandler.openApiSpec` is
        // specified answerable "at any point after discovery and possibly before any request has been
        // served", and that is what keeps `bun run generate-openapi` -- a blocking gate for the whole
        // repository, run in a process that has served no request -- free of a Spring context and an
        // application database.
        val uninitialized = providersIn(bookmarksLoader).single()
        val contribution = bookmarksLoader.withContextClassLoader { uninitialized.openApiSpec(MOUNTED_PREFIX) }

        assertEquals(
            setOf(OPEN_API_PATHS_KEY),
            contribution.keys,
            "The contribution must carry \"$OPEN_API_PATHS_KEY\" and nothing else: the root document " +
                "generator supplies openapi, info, security and components.securitySchemes itself and " +
                "validates the result against a CLOSED schema, so an extra key fails the whole document " +
                "rather than this module's part of it."
        )
        val paths = assertNotNull(
            contribution[OPEN_API_PATHS_KEY] as? Map<*, *>,
            "\"$OPEN_API_PATHS_KEY\" must be a map; it was ${contribution[OPEN_API_PATHS_KEY]}"
        )
        assertEquals(
            MOUNTED_PATHS.sorted(),
            paths.keys.map(Any?::toString).sorted(),
            "The three path keys must be built from the prefix that was HANDED IN, not from routePrefix " +
                "and not from a hard-coded string. A document assembled from the wrong half lints " +
                "cleanly while describing endpoints at an address that does not exist (AAP 0.7.4). The " +
                "four operationIds are RingEntryPointTest's assertion, not this file's."
        )
        assertEquals(
            0,
            explodingDataSource.acquisitionAttempts,
            "Describing the module must not need a database."
        )
    }

    @Test
    @DisplayName("4.8 handle before init is refused, and the context loader is restored when it throws")
    fun handleBeforeInitIsRefusedAndRestoresTheContextLoader() {
        val uninitialized = providersIn(bookmarksLoader).single()
        val thread = Thread.currentThread()
        val original = thread.contextClassLoader
        // The expected loader is SET here rather than merely read, and that is the difference between
        // an assertion and a tautology. Reading whatever the thread happens to carry compares a value
        // against itself once anything has already leaked -- including the fixture's own `init`, which
        // runs before any `@BeforeEach` has captured anything. Established by breaking the restore on
        // purpose and watching this test pass anyway, which is exactly the gate-nobody-has-seen-fail
        // of AAP 0.10.3.
        val expected: ClassLoader = ModuleClassLoader.hostClassLoader()
        thread.contextClassLoader = expected
        try {
            val failure = assertFailsWith<IllegalStateException> {
                bookmarksLoader.withContextClassLoader {
                    uninitialized.handle(hostRequest("GET", "/"))
                }
            }

            assertTrue(
                failure.message?.contains("init") == true,
                "The module must refuse to initialize itself on a request thread and say so: building " +
                    "the context there would start it at an unpredictable moment, under whichever " +
                    "bindings that request happened to carry. Message was: ${failure.message}"
            )
            assertSame(
                expected,
                thread.contextClassLoader,
                "The context classloader must be restored even when the block throws -- the `finally` in " +
                    "`ModuleClassLoader.withContextClassLoader`. A leaked child loader on a host request " +
                    "thread is the failure that shows up much later, somewhere else entirely."
            )
        } finally {
            thread.contextClassLoader = original
        }
    }

    // =============================================================================================
    // Region 11 -- dispatch, one request per published operation (brief 4.7).
    //
    // AAP 0.7.5 names the servlet adapters, `StubServletContext` and `NoOpWebServerFactory` as the
    // highest-risk new code, and says the failure to watch for is "a Boot auto-configuration that
    // expects a capability StubServletContext does not implement": "ModulePackagingTest initializes
    // the context and dispatches through it against the shaded artifact, which is where that
    // surfaces."
    //
    // Every path below is PREFIX-RELATIVE. Statuses are asserted only as evidence that a route
    // matched and which layer answered; bodies, error shapes and parity belong to
    // `BookmarkControllerTest` and to the differential suite.
    // =============================================================================================

    @Test
    @DisplayName("4.7 GET / resolves, resolves the principal, and reaches the repository")
    fun theListOperationResolvesAndReachesTheRepository() {
        val outcome = dispatch("GET", "/")

        assertTrue(
            recordingFacade.calls.contains("currentUserId"),
            "GET / must resolve the caller through the facade before it queries. Calls were " +
                "${recordingFacade.calls.toList()}; an empty list means the route never matched."
        )
        assertReachedTheDatabase(outcome, "GET /")
    }

    @Test
    @DisplayName("4.7 POST /{model}/{id} resolves and asks the facade for read access")
    fun theCreateOperationResolvesAndConsultsTheFacade() {
        recordingFacade.readResult = AccessResult.NotFound
        val notFound = dispatch("POST", "/card/42")

        assertEquals(
            listOf("currentUserId", "checkRead:${TargetKind.CARD}:42"),
            recordingFacade.calls.toList(),
            "The create path must resolve the principal and then read-check the ITEM model resolved from " +
                "the path -- `(api/read-check item-model id)` at src/metabase/bookmarks/api.clj:54 -- so " +
                "the target and the id must arrive as CARD and 42."
        )
        assertEquals(
            HTTP_NOT_FOUND,
            notFound.status,
            "A NotFound from the facade must become a 404, which is the 404-before-403 split " +
                "`api/read-check` produces by running check-404 first. Outcome was $notFound."
        )
        assertEquals(
            0,
            explodingDataSource.acquisitionAttempts,
            "A 404 must be decided before any statement is issued."
        )

        recordingFacade.reset()
        recordingFacade.readResult = AccessResult.Denied
        val denied = dispatch("POST", "/card/42")
        assertEquals(
            HTTP_FORBIDDEN,
            denied.status,
            "A Denied from the facade must become a 403. A Boolean facade could not express the " +
                "difference from the 404 above, which is why AccessResult is three-valued. Outcome was " +
                "$denied."
        )
        assertEquals(0, explodingDataSource.acquisitionAttempts, "A 403 must issue no statement either.")

        recordingFacade.reset()
        val allowed = dispatch("POST", "/collection/9")
        assertTrue(
            recordingFacade.calls.contains("checkRead:${TargetKind.COLLECTION}:9"),
            "A collection create must read-check the COLLECTION target. Calls were " +
                "${recordingFacade.calls.toList()}"
        )
        assertReachedTheDatabase(allowed, "POST /collection/9 with access allowed")
    }

    @Test
    @DisplayName("4.7 DELETE /{model}/{id} resolves and reaches the repository")
    fun theDeleteOperationResolvesAndReachesTheRepository() {
        val outcome = dispatch("DELETE", "/card/42")

        assertTrue(
            recordingFacade.calls.contains("currentUserId"),
            "The delete is scoped by user_id, so it must resolve the principal. Calls were " +
                "${recordingFacade.calls.toList()}"
        )
        assertFalse(
            recordingFacade.calls.any { it.startsWith("checkRead") || it.startsWith("checkWrite") },
            "The retained delete performs NO permission check at all (src/metabase/bookmarks/api.clj:64-74, " +
                "AAP 0.9.3 C-7), so the ported one must not either. Calls were " +
                "${recordingFacade.calls.toList()}"
        )
        assertReachedTheDatabase(outcome, "DELETE /card/42")
    }

    @Test
    @DisplayName("4.7 DELETE answers 204 with a NULL body, not an empty one")
    fun theDeleteOperationAnswersTwoOhFourWithNoBodyAtAll() {
        // An id beyond the 32-bit item-id column cannot match a row, so `BookmarkService` short-circuits
        // without issuing the statement (`service/BookmarkService.kt:440-443`) and the endpoint answers
        // 204 exactly as the baseline does. That is the one 204 reachable without a database, and it is
        // what makes the null-body contract assertable here.
        val outcome = dispatch("DELETE", "/card/${Int.MAX_VALUE.toLong() + 1}")

        assertEquals(
            HTTP_NO_CONTENT,
            outcome.status,
            "An id too large for the column deletes nothing and still answers 204, as the retained " +
                "endpoint does. Outcome was $outcome."
        )
        assertNull(
            outcome.response?.body,
            "`HostResponse.body == null` IS the 204 contract and is distinct from an empty ByteArray: " +
                "`api/generic-204-no-content` is {:status 204, :body nil} (src/metabase/api/common.clj:310-312), " +
                "and the frontend client treats a returned entity as a bookmark and would build a cache " +
                "tag from it."
        )
        assertEquals(
            0,
            explodingDataSource.acquisitionAttempts,
            "The short-circuit must not issue a statement -- silently narrowing the value to 32 bits " +
                "would wrap and could delete a different, valid bookmark belonging to the caller."
        )
    }

    @Test
    @DisplayName("4.7 PUT /ordering resolves, deserializes its body and reaches the repository")
    fun theReorderOperationResolvesAndReachesTheRepository() {
        val outcome = dispatch("PUT", "/ordering", """{"orderings":[{"type":"card","item_id":1}]}""")

        assertTrue(
            recordingFacade.calls.contains("currentUserId"),
            "The ordering replacement is scoped by user_id, so it must resolve the principal. Calls were " +
                "${recordingFacade.calls.toList()}"
        )
        assertReachedTheDatabase(outcome, "PUT /ordering")
    }

    /**
     * A route parameter the retained route regex refuses is DECLINED by the shaded module, before the
     * facade and before any statement.
     *
     * These three paths used to be asserted here as 400s, which was the shaded artifact's real
     * behaviour and a REST parity break: `defendpoint` compiles the `{model}` enum and
     * `ms/PositiveInt`'s `:api/regex` INTO the route (`src/metabase/api/macros.clj:179-205` and
     * `:736-737`, via `src/metabase/api/common/internal.clj:34-64`), so the retained namespace
     * handler matches nothing, answers `(respond nil)` (`src/metabase/api/macros.clj:773-775`) and the
     * host's own 404 follows. `backend/bookmarks/PARITY.md` §10.8 carries the measurement of both
     * legs; `BookmarkDifferentialResponseTest` carries the cross-leg assertion.
     *
     * What that test cannot show, and this one can, is that the decision is taken by the PACKAGED
     * module -- in its own child loader, over its own shaded Spring, Jackson and Servlet versions --
     * and that it is taken before anything downstream runs. The two side-effect assertions inside
     * [assertDeclinedWithoutSideEffects] are the valuable half of the case this replaces and are kept
     * verbatim: no facade call, and no connection asked of the exploding `DataSource`.
     *
     * The last row is the one that still reaches the controller's validation, so the pair is not
     * "everything is declined now": `[1-9]\d*` constrains the shape of `{id}` and not its magnitude,
     * so an id wider than `Long` matches the route on both legs and both refuse it in the handler
     * layer with the same 400 envelope. It is asserted here because it is the only request that
     * exercises the shaded artifact's binding, validation and exception-resolver chain without a
     * database -- and because a fix that had over-narrowed the pattern would turn it into a decline.
     */
    @TestFactory
    @DisplayName("4.7 A refused route parameter is declined by the module, before the facade or a statement")
    fun refusedRouteParametersAreDeclinedBeforeAnythingElse(): List<DynamicNode> = listOf(
        RouteParameterCase("an unknown model", "/bogus/1", declined = true),
        RouteParameterCase("a non-positive id", "/card/0", declined = true),
        RouteParameterCase("a non-numeric id", "/card/abc", declined = true),
        RouteParameterCase(
            "an id wider than Long, which the route ADMITS",
            "/card/99999999999999999999",
            declined = false,
        ),
    ).map { case ->
        val outcomeDescription = if (case.declined) "is declined" else "is a 400"
        DynamicTest.dynamicTest("POST ${case.path} $outcomeDescription, with no facade call and no statement") {
            recordingFacade.reset()
            explodingDataSource.reset()
            val outcome = dispatch("POST", case.path)
            val description = "POST ${case.path} (${case.description})"
            if (case.declined) {
                assertDeclinedWithoutSideEffects(outcome, description)
            } else {
                assertAnsweredWithoutSideEffects(outcome, HTTP_BAD_REQUEST, description)
            }
        }
    }

    /** One row of [refusedRouteParametersAreDeclinedBeforeAnythingElse]. */
    private class RouteParameterCase(
        val description: String,
        val path: String,
        /** True when the module must decline the request rather than answer it. */
        val declined: Boolean,
    )

    /**
     * A request outside the four published operations is DECLINED by the shaded module.
     *
     * `ScopeGuard` passes anything matching no published operation straight through to `handle`
     * (`ModuleHandler.operations`), so what happens next is the MODULE'S decision -- and the faithful
     * decision is to decline. `handle` returns `null`, compat answers `(respond nil)`, and the host's
     * routing continues to whatever it has mounted after the route map, ending at its own
     * `{:status 404, :body (deferred-tru "API endpoint does not exist.")}`
     * (`src/metabase/api_routes/routes.clj:150-153`). That is exactly what the retained namespace does
     * for the same request: `build-ns-handler` calls `(respond nil)` when clout matches nothing
     * (`src/metabase/api/macros.clj:767-775`) and `compojure.core/routes`
     * (`src/metabase/api/util/handlers.clj:65-71`) carries the nil onward.
     *
     * Asserted HERE, against the shaded artifact in its child loader, because this is the only place
     * the decision is taken by the packaged module with its own Spring, Jackson and Servlet versions
     * loaded. A module compiled against the parent's classpath could decline correctly while the
     * shaded one did not -- for instance if a shaded auto-configuration registered a handler mapping
     * the unshaded build does not have.
     *
     * `HEAD`, `OPTIONS` and `TRACE` are in the list for reasons stronger than parity. Spring maps
     * `HEAD` onto a `GET` handler, so a dispatched `HEAD /` would run the list controller; `OPTIONS`
     * would advertise the methods a path serves; and `TRACE` is answered with a `message/http` echo of
     * the request, headers included -- which for the host's session cookie and API-key header is a
     * disclosure the retained stack has no equivalent of. Declining before the dispatcher closes all
     * three at once rather than one method at a time.
     *
     * The control at the end is not decoration: a matcher that declined EVERYTHING would satisfy every
     * assertion above, so one request the module does own is issued to the same instance and must be
     * answered.
     */
    @Test
    @DisplayName("4.7 A request outside the four operations is declined, and the dispatcher never sees it")
    fun theModuleDeclinesARequestOutsideItsPublishedOperations() {
        listOf(
            "an unknown path under the prefix" to Pair("GET", "/nope"),
            "PATCH, which no operation publishes" to Pair("PATCH", "/"),
            "an unsupported method on the item path" to Pair("GET", "/card/42"),
            "an unsupported method on the ordering path" to Pair("POST", "/ordering"),
            "HEAD on the list endpoint, which Spring would serve from the GET handler" to Pair("HEAD", "/"),
            "OPTIONS on the list endpoint" to Pair("OPTIONS", "/"),
            "TRACE, whose echo would carry the session header back" to Pair("TRACE", "/"),
            "a literal segment is not a prefix test" to Pair("PUT", "/orderingX"),
            "a trailing slash is an extra segment" to Pair("PUT", "/ordering/"),
            "an extra segment below the item path" to Pair("POST", "/card/42/extra"),
        ).forEach { (description, request) ->
            val (method, pathInfo) = request
            recordingFacade.reset()
            explodingDataSource.reset()

            assertDeclinedWithoutSideEffects(dispatch(method, pathInfo), "$method $pathInfo ($description)")
        }

        recordingFacade.reset()
        explodingDataSource.reset()
        assertAnsweredWithoutSideEffects(
            dispatch("POST", "/card/99999999999999999999"),
            HTTP_BAD_REQUEST,
            "POST /card/99999999999999999999, a published operation the same instance must still ANSWER,"
        )
    }

    // =============================================================================================
    // Region 12 -- the context classloader DURING dispatch (brief 4.4, second half).
    //
    // AAP 0.4.4, in its own words: "This is the failure that otherwise appears only under load, on a
    // thread nobody tested."
    // =============================================================================================

    // One rule suppressed, by name and for one reason: this method is over Detekt's 60-line threshold
    // because the probe, the thread that carries the parent loader into the dispatch, the restoration
    // check and the five resolution assertions are ONE observation. Splitting them would need the
    // captured state shared through fields, which is how a test in this position stops being able to
    // fail -- see the vacuity note on `handleBeforeInitIsRefusedAndRestoresTheContextLoader`.
    @Suppress("LongMethod")
    @Test
    @DisplayName("4.4 The child's resources resolve during dispatch, on a thread that arrived with the parent")
    fun theModuleResolvesItsOwnResourcesDuringDispatchOnAThreadCarryingTheParentLoader() {
        val parent = ModuleClassLoader.hostClassLoader()
        var loaderInsideDispatch: ClassLoader? = null
        var bootPropertiesInsideDispatch: URL? = null
        var validationProviderInsideDispatch: URL? = null
        var probeRan = false

        // The probe runs inside `BookmarkService.requireCurrentUserId`, i.e. inside the module's own
        // call stack, so what it reads is what the module's framework code would read at that instant.
        recordingFacade.probe = {
            probeRan = true
            val active = Thread.currentThread().contextClassLoader
            loaderInsideDispatch = active
            bootPropertiesInsideDispatch = active?.getResource(BOOT_PROPERTIES_RESOURCE)
            validationProviderInsideDispatch = active?.getResource(VALIDATION_PROVIDER_RESOURCE)
        }

        val outcome = onFreshThreadCarryingTheParentLoader("packaging-dispatch") {
            val onEntry = Thread.currentThread().contextClassLoader
            assertSame(
                parent,
                onEntry,
                "The driving thread must ARRIVE carrying the parent loader; otherwise this test is not " +
                    "reproducing the production condition, where the host's request thread does."
            )
            val result = dispatch("GET", "/")
            assertSame(
                onEntry,
                Thread.currentThread().contextClassLoader,
                "The context classloader must be back to the parent once the dispatch returns. A leaked " +
                    "child loader on a pooled host thread makes the NEXT request on it resolve host " +
                    "resources through the module."
            )
            result
        }

        assertTrue(
            probeRan,
            "The probe never ran, so nothing about the dispatch window was observed and this test would " +
                "have passed vacuously. Outcome was $outcome."
        )
        assertNull(
            recordingFacade.probeFailure,
            "The probe itself failed: ${recordingFacade.probeFailure}"
        )
        assertSame(
            bookmarksLoader,
            loaderInsideDispatch,
            "Inside the module's call stack the thread context classloader must be the module's own " +
                "child loader. Without it a child-only Hibernate Validator or a child-only " +
                "application.properties is invisible, and the framework fails in ways it reports " +
                "obscurely."
        )
        assertNotNull(
            bootPropertiesInsideDispatch,
            "$BOOT_PROPERTIES_RESOURCE must resolve through the context classloader DURING dispatch, not " +
                "only during init. Spring's resource loading consults it per lookup."
        )
        assertNotNull(
            validationProviderInsideDispatch,
            "$VALIDATION_PROVIDER_RESOURCE must resolve through the context classloader DURING dispatch: " +
                "the Jakarta Validation provider lookup is a context-classloader lookup, and the request " +
                "thread arrived carrying the parent, which has none."
        )
        assertNull(
            parent.getResource(BOOT_PROPERTIES_RESOURCE),
            "The parent must still answer null for the same resource, which is what makes the two " +
                "assertions above about the CHILD rather than about the resource existing anywhere."
        )
        assertReachedTheDatabase(outcome, "GET / dispatched from a fresh thread")
    }

    // =============================================================================================
    // Region 13 -- the PRODUCTION mount, end to end through `RingEntryPoint`.
    //
    // Everything above builds its own loader from a file path. This region drives the mechanism the
    // route map actually uses -- `metabase/compat/modules.properties` to a Maven coordinate to a
    // child loader to `ServiceLoader` to a provider -- so the chain is proven as a whole and not as
    // four separately-verified halves. The ABI, laziness, `ScopeGuard`'s three cases and the four
    // operationIds are `RingEntryPointTest`'s; what is new here is that the artifact is the REAL one.
    // =============================================================================================

    @Test
    @DisplayName("The production mount discovers the packaged provider and describes its three paths")
    fun theProductionMountResolvesThePackagedProvider() {
        // Discovery only: `OpenApiSpecFunction` asks the mount for stage 1 and never for `init`, which
        // is what keeps `bun run generate-openapi` -- a blocking gate for the whole repository, run in a
        // process that has served no request -- free of a Spring context and an application database.
        val specification = openApiSpecFn.invoke(productionHandler, MOUNTED_PREFIX)

        val paths = assertNotNull(
            (specification as? ILookup)?.valAt(ClojureRuntime.keyword(null, OPEN_API_PATHS_KEY)) as? Map<*, *>,
            "The host's documentation protocol must answer with a map carrying :paths. It answered " +
                "${specification?.javaClass?.name}: $specification"
        )
        assertEquals(
            MOUNTED_PATHS.sorted(),
            paths.keys.map(Any?::toString).sorted(),
            "The mounted handler must describe the module's three paths. Reaching this assertion at all " +
                "proves the whole production chain: the manifest key resolved to a coordinate, the " +
                "coordinate to the shaded jar, ServiceLoader to the packaged provider, and the provider " +
                "answered the host's protocol."
        )
    }

    @Test
    @DisplayName("The production mount declines an unmatched path from the packaged artifact, restoring the loader")
    fun theProductionMountDispatchesFromThePackagedArtifact() {
        // An unmatched path is chosen deliberately: `ScopeGuard` passes it straight through, so the
        // module is reached without a principal and without a database, and the assertion stays about
        // PACKAGING rather than about behaviour the differential suite owns.
        //
        // It still exercises the WHOLE chain, which is the point of this region. `MountingRingHandler`
        // resolves the mount before dispatching (`RingEntryPoint.kt:716`), and the mount is what
        // performs discovery and calls `init` (`RingEntryPoint.kt:542`) -- so reaching the decline at
        // all means the manifest key resolved to a coordinate, the coordinate to the shaded jar,
        // `ServiceLoader` to the packaged provider, and the provider's Boot context started. A mount
        // failure lands in `raise` instead, which the first assertion below reads.
        val responses = mutableListOf<Any?>()
        val failures = mutableListOf<Any?>()
        val respond = RingContinuation { value -> responses += value }
        val raise = RingContinuation { value -> failures += value }

        onFreshThreadCarryingTheParentLoader("packaging-production-dispatch") {
            val onEntry = Thread.currentThread().contextClassLoader
            productionHandler.invoke(ringRequest("get", "/nope"), respond, raise)
            assertSame(
                onEntry,
                Thread.currentThread().contextClassLoader,
                "`RingEntryPoint` installs the module loader as the thread context classloader around " +
                    "dispatch and restores the previous one in a `finally`; the host's request thread " +
                    "must be handed back exactly as it arrived."
            )
        }

        assertEquals(
            emptyList(),
            failures.toList(),
            "Nothing may reach Ring's failure continuation for an unmatched path: the module declines " +
                "it, which is an ordinary result rather than an error. A mount failure -- a missing " +
                "artifact, a provider problem, a malformed operation list -- arrives here instead, which " +
                "is why this assertion is the first one to read."
        )
        assertEquals(
            1,
            responses.size,
            "Exactly one response must be delivered: `respond` is invoked once per request, and a " +
                "decline is a `(respond nil)` rather than a silence. Got: ${responses.toList()}"
        )
        assertNull(
            responses.single(),
            "A path the packaged module does not serve must reach the host as `(respond nil)`, so " +
                "`compojure.core/routes` (`src/metabase/api/util/handlers.clj:65-71`) carries the nil to " +
                "the next handler and the host's terminal 404 answers it " +
                "(`src/metabase/api_routes/routes.clj:150-153`) -- exactly as it does for the retained " +
                "namespace, whose `build-ns-handler` calls `(respond nil)` when clout matches nothing " +
                "(`src/metabase/api/macros.clj:767-775`). A Ring map here is a status the retained stack " +
                "does not produce for this request. It was ${responses.single()}"
        )
    }

    /** A Ring request map with the two keys `RingTypes` reads for a path-only dispatch. */
    private fun ringRequest(method: String, pathInfo: String): Any? = hashMapFn.invoke(
        ClojureRuntime.keyword(null, "request-method"),
        ClojureRuntime.keyword(null, method),
        ClojureRuntime.keyword(null, "path-info"),
        pathInfo,
    )

    // =============================================================================================
    // Region 14 -- BOTH artifact-location legs, and their preference order (brief 4.5, AAP 0.6.3).
    //
    // AAP 0.6.3 requires both "so neither is discovered only in production", and `ModuleClassLoader`
    // reads the embedded copy from `hostClassLoader()` -- the loader that loaded compat. In a running
    // Java 25 test JVM that loader cannot be extended, so the embedded leg is exercised by FORKING a
    // JVM whose application classpath carries the embedded resource. Nothing in this JVM's state is
    // mutated to do it: no system property is set here and none is restored, because none is touched.
    //
    // The forked process is a test driver. It runs one static method and exits; no request is served
    // through it, so AAP 0.2.4's synchronous-dispatch rule is untouched.
    // =============================================================================================

    @Test
    @DisplayName("4.5 The uberjar-embedded copy WINS over the published coordinate")
    fun theEmbeddedCopyIsPreferredOverThePublishedCoordinate() {
        val repository = mavenRepositoryHoldingTheArtifact("prefer-embedded-repo")
        val embeddedRoot = explodedEmbeddedClasspathRoot("prefer-embedded-classes")
        val expected = embeddedRoot.resolve(EMBEDDED_MODULE_DIRECTORY).resolve(coordinate.jarFileName)

        val probe = runLocateProbe("prefer-embedded", listOf(embeddedRoot.toString()), repository)

        assertTrue(probe.succeeded, "The probe must resolve the artifact. It reported:\n$probe")
        assertEquals(
            expected.toUri().toURL().toExternalForm(),
            probe.field("locate1"),
            "With BOTH locations available the embedded copy must win -- it is the release uberjar's own " +
                "copy, and preferring the local Maven repository instead would let a developer's stale " +
                "publish decide what a shipped artifact loads."
        )
        assertEquals(
            probe.field("locate1"),
            probe.field("locate2"),
            "An embedded copy that is an ordinary file on an exploded classpath is returned DIRECTLY, so " +
                "two calls must give the same URL: extracting it would only add a copy."
        )
        assertEquals(
            sha256(shadedJar),
            probe.field("sha256"),
            "The resolved artifact must be byte-identical to the shaded jar under test."
        )
    }

    @Test
    @DisplayName("4.5 A NESTED embedded jar is extracted and validated exactly once per JVM")
    fun aNestedEmbeddedJarIsExtractedOncePerLoader() {
        val repository = mavenRepositoryHoldingTheArtifact("nested-embedded-repo")
        val outerJar = workspace.resolve("nested-embedded-uberjar.jar")
        packageJarWithBinaryEntry(
            jar = outerJar,
            entryName = EMBEDDED_MODULE_DIRECTORY + coordinate.jarFileName,
            source = shadedJar.toPath(),
            title = "synthetic-uberjar",
        )

        val probe = runLocateProbe("nested-embedded", listOf(outerJar.toString()), repository)

        assertTrue(probe.succeeded, "The probe must resolve the artifact. It reported:\n$probe")
        val extracted = probe.field("locate1")
        assertTrue(
            extracted.startsWith("file:") && extracted.contains(EXTRACTED_JAR_PREFIX),
            "A jar nested inside another jar cannot be read by a URLClassLoader, so it must be extracted " +
                "to a temporary file named \"$EXTRACTED_JAR_PREFIX...\". It resolved to $extracted"
        )
        assertFalse(
            extracted.contains(repository.toString()),
            "The extracted copy must not be the local Maven repository's -- the embedded leg wins."
        )
        assertEquals(
            probe.field("locate1"),
            probe.field("locate2"),
            "Two DIRECT calls must give the SAME extracted copy. Extracting per call was the old " +
                "behaviour; since QA finding #7 the locator validates what it extracts -- opening the jar " +
                "and reading every entry in it -- and caches the verdict against the source's identity, " +
                "so an unchanged artifact is copied and read once per JVM. Extracting again would mean " +
                "either revalidating 26 MB per call or handing back an unvalidated copy."
        )
        assertEquals(
            probe.field("loader1"),
            probe.field("loader2"),
            "A loader resolves once and therefore extracts once, however many classes it goes on to " +
                "load: `resolveArtifactUrl` double-checks a volatile field under a lock and remembers " +
                "only success."
        )
        assertEquals(
            sha256(shadedJar),
            probe.field("sha256"),
            "The extracted copy must be byte-identical to the jar embedded in the outer archive -- an " +
                "extraction that truncated would otherwise present as an obscure class-loading failure."
        )
    }

    @Test
    @DisplayName("4.5 With no embedded copy, the published coordinate resolves -- as a validated private copy")
    fun theLocalMavenRepositoryLegResolvesThePublishedCoordinate() {
        val repository = mavenRepositoryHoldingTheArtifact("repository-only-repo")
        val published = coordinate.resolveIn(repository)

        val probe = runLocateProbe("repository-only", emptyList(), repository)

        assertTrue(probe.succeeded, "The probe must resolve the artifact. It reported:\n$probe")
        val located = probe.field("locate1")
        assertNotEquals(
            published.toUri().toURL().toExternalForm(),
            located,
            "The repository file itself must NOT be handed to a classloader (QA finding #9). It is the one " +
                "file a concurrent `publishToMavenLocal` can rewrite between validation and use, so the " +
                "locator copies it privately first: what was validated and what gets loaded are then the " +
                "same file. It resolved to $located"
        )
        assertTrue(
            located.startsWith("file:") && located.contains(EXTRACTED_JAR_PREFIX),
            "The private copy must be a local file named \"$EXTRACTED_JAR_PREFIX...\", which is what makes " +
                "it recognisable in a diagnostic. It resolved to $located"
        )
        assertEquals(
            probe.field("locate1"),
            probe.field("locate2"),
            "The copy-and-validate pass runs once per JVM per artifact identity, so two calls agree."
        )
        assertEquals(
            sha256(shadedJar),
            probe.field("sha256"),
            "The private copy must be byte-identical to the published artifact under test -- resolved from " +
                "the standard layout ${coordinate.group.replace('.', '/')}/${coordinate.artifact}/" +
                "${coordinate.version}/${coordinate.jarFileName} in a temporary repository this test " +
                "populated, so the result does not depend on the developer's own ~/.m2 state."
        )
    }

    @Test
    @DisplayName("4.5 A corrupt NESTED embedded jar is reported as corruption, naming the coordinate and the fix")
    fun aCorruptNestedEmbeddedJarIsReportedAsCorruption() {
        val repository = mavenRepositoryHoldingTheArtifact("corrupt-embedded-repo")
        // A HEALTHY copy is published at the same coordinate on purpose: the embedded leg wins, and a
        // bad uberjar must fail loudly rather than quietly fall through to whatever the developer's
        // repository happens to hold. Falling through would make a shipped artifact's behaviour depend
        // on a machine's ~/.m2 -- the opposite of what embedding the module is for.
        val damaged = workspace.resolve("corrupt-embedded-module.jar")
        Files.copy(shadedJar.toPath(), damaged, StandardCopyOption.REPLACE_EXISTING)
        flipOneByte(damaged, DEEP_ENTRY_DATA_OFFSET)
        val outerJar = workspace.resolve("corrupt-embedded-uberjar.jar")
        packageJarWithBinaryEntry(
            jar = outerJar,
            entryName = EMBEDDED_MODULE_DIRECTORY + coordinate.jarFileName,
            source = damaged,
            title = "synthetic-uberjar-with-a-bad-module",
        )

        val probe = runLocateProbe("corrupt-embedded", listOf(outerJar.toString()), repository)

        assertFalse(
            probe.succeeded,
            "A nested embedded jar whose bytes are damaged must not be handed to a classloader. It " +
                "reported:\n$probe"
        )
        assertCorruptionDiagnostic(probe, "the nested embedded copy")
        val message = probe.field("message")
        assertTrue(
            message.contains("entry \"") || message.contains("central directory"),
            "The diagnostic must localise the damage -- the failing entry, or the archive structure when " +
                "it is the structure that is gone. It was: $message"
        )
    }

    @Test
    @DisplayName("4.5 A truncated published artifact is reported as corruption, not as a missing provider")
    fun aTruncatedPublishedArtifactIsReportedAsCorruption() {
        val repository = mavenRepositoryHoldingTheArtifact("truncated-repo")
        val published = coordinate.resolveIn(repository)
        val whole = Files.size(published)
        // Exactly what a reader sees while a publisher is still writing: the entries are there and the
        // central directory, which is written last, is not. This is the state QA caught 20 times in
        // 3 129 reads with two publishes racing -- and the state that used to present as "the artifact
        // declares no provider at all".
        FileChannel.open(published, StandardOpenOption.WRITE).use { channel -> channel.truncate(whole / 2) }

        val probe = runLocateProbe("truncated-repository", emptyList(), repository)

        assertFalse(
            probe.succeeded,
            "A half-written published artifact must not be handed to a classloader. It reported:\n$probe"
        )
        assertCorruptionDiagnostic(probe, "the published coordinate")
        val message = probe.field("message")
        assertTrue(
            message.contains("central directory"),
            "Truncation destroys the central directory first, and the diagnostic must say so rather than " +
                "leave an operator guessing. It was: $message"
        )
        assertTrue(
            message.contains(published.toString()),
            "The location searched must be named, so it is obvious WHICH artifact to republish. It was: " +
                "$message"
        )
    }

    /** The assertions every corruption diagnostic must satisfy, whichever leg found the artifact. */
    private fun assertCorruptionDiagnostic(probe: ProbeResult, leg: String) {
        assertEquals(
            ModuleArtifactCorruptException::class.java.name,
            probe.field("type"),
            "Corruption has its own type, distinct from ${ModuleArtifactNotFoundException::class.java.name}: " +
                "absent means \"publish it\" and unusable means \"republish it\", and $leg being unusable " +
                "must not be reported as absent. It reported:\n$probe"
        )
        val message = probe.field("message")
        listOf(
            coordinate.gav,
            "present but unusable",
            "NOT A MISSING PROVIDER",
            "backend-publish",
        ).forEach { expected ->
            assertTrue(
                message.contains(expected),
                "The corruption diagnostic must name \"$expected\" -- the coordinate, what is wrong, that it " +
                    "is NOT the module's provider registration (QA finding #7), and how to recover. It was: " +
                    "$message"
            )
        }
    }

    /** Flips one byte at [offset], leaving the file's length -- and so the zip's offsets -- intact. */
    private fun flipOneByte(file: Path, offset: Long) {
        assertTrue(
            Files.size(file) > offset,
            "The artifact under test must be larger than $offset bytes for this corruption to land inside " +
                "entry data rather than past the end of the file."
        )
        FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE).use { channel ->
            val buffer = ByteBuffer.allocate(1)
            channel.read(buffer, offset)
            buffer.flip()
            val corrupted = ByteBuffer.wrap(byteArrayOf((buffer.get() + 1).toByte()))
            channel.write(corrupted, offset)
        }
    }

    @Test
    @DisplayName("4.5 With NEITHER location available the failure names the coordinate and both places searched")
    fun neitherLocationAvailableFailsWithADiagnosticNamingBoth() {
        val emptyRepository = Files.createDirectories(workspace.resolve("empty-maven-repo"))

        val probe = runLocateProbe("neither-location", emptyList(), emptyRepository)

        assertFalse(
            probe.succeeded,
            "With no embedded copy and an empty repository the artifact cannot be found, so the probe " +
                "must NOT report success. It reported:\n$probe"
        )
        assertEquals(
            ModuleArtifactNotFoundException::class.java.name,
            probe.field("type"),
            "The failure must be the dedicated type, so an ordinary unchecked-exception handler on the " +
                "request path reports it without special-casing."
        )
        val message = probe.field("message")
        listOf(
            coordinate.gav,
            MODULES_PROPERTIES_RESOURCE,
            EMBEDDED_MODULE_DIRECTORY + coordinate.jarFileName,
            emptyRepository.toString(),
            "backend-publish",
        ).forEach { expected ->
            assertTrue(
                message.contains(expected),
                "The diagnostic must name \"$expected\" so the cause is legible without a debugger. It " +
                    "was: $message"
            )
        }
    }

    // =============================================================================================
    // Region 15 -- the forked-probe machinery for Region 14.
    // =============================================================================================

    /**
     * The compiled probe, built once for the class.
     *
     * A `lazy` rather than part of `@BeforeAll` so a run filtered down to a method that does not need
     * it pays nothing, and so the compile failure -- if there is one -- is attributed to the first
     * artifact-location test rather than to fixture construction.
     */
    private val probeClassesRoot: Path by lazy {
        val sourceRoot = Files.createDirectories(workspace.resolve("probe").resolve("src"))
        val classRoot = Files.createDirectories(workspace.resolve("probe").resolve("classes"))
        val source = writeSource(sourceRoot, PROBE_MAIN_CLASS_NAME, locateProbeSource())
        compileJava(listOf(source), classRoot, compatAndKotlinClasspathRoots(), "locate-artifact-probe")
        classRoot
    }

    /**
     * The probe: resolve one route prefix through both mechanisms and print what happened.
     *
     * It runs in a JVM of its own precisely so that its APPLICATION CLASSPATH -- which is what
     * `ModuleClassLoader.hostClassLoader()` returns, and the only loader the embedded leg consults --
     * can be composed per scenario. Written in Java for the same reason the synthetic provider is:
     * there is no in-process Kotlin compiler.
     *
     * Output is `key=value` lines after either `OK` or `FAILED`, so the parent asserts on fields
     * rather than on a rendered blob. Nothing is thrown out of `main`: a failure is REPORTED, because
     * an exception-driven non-zero exit would leave the parent guessing which of the two legs failed.
     */
    private fun locateProbeSource(): String =
        """
        package metabase.verification.probe;

        import java.io.InputStream;
        import java.net.URL;
        import java.security.MessageDigest;

        /** Resolves a module artifact and prints the outcome. Generated by ModulePackagingTest. */
        public final class LocateArtifactProbe {

            private LocateArtifactProbe() {
            }

            public static void main(String[] args) {
                String prefix = args[0];
                try {
                    URL first = metabase.compat.ModuleClassLoader.locateModuleArtifact(prefix);
                    URL second = metabase.compat.ModuleClassLoader.locateModuleArtifact(prefix);
                    metabase.compat.ModuleClassLoader loader =
                        metabase.compat.ModuleClassLoader.forRoutePrefix(prefix);
                    URL loaderFirst = loader.resolveArtifactUrl();
                    URL loaderSecond = loader.resolveArtifactUrl();
                    String digest = sha256(loaderFirst);
                    loader.close();
                    System.out.println("OK");
                    System.out.println("locate1=" + first);
                    System.out.println("locate2=" + second);
                    System.out.println("loader1=" + loaderFirst);
                    System.out.println("loader2=" + loaderSecond);
                    System.out.println("sha256=" + digest);
                } catch (Throwable failure) {
                    System.out.println("FAILED");
                    System.out.println("type=" + failure.getClass().getName());
                    System.out.println("message=" + flatten(String.valueOf(failure.getMessage())));
                }
            }

            private static String flatten(String text) {
                return text.replace('\n', ' ').replace('\r', ' ');
            }

            private static String sha256(URL url) throws Exception {
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                try (InputStream stream = url.openStream()) {
                    byte[] buffer = new byte[$DEFAULT_DIGEST_BUFFER];
                    int read;
                    while ((read = stream.read(buffer)) >= 0) {
                        digest.update(buffer, 0, read);
                    }
                }
                StringBuilder hex = new StringBuilder();
                for (byte value : digest.digest()) {
                    hex.append(String.format("%02x", value));
                }
                return hex.toString();
            }
        }
        """.trimIndent() + "\n"

    /**
     * Runs the probe in a fresh JVM and returns what it printed.
     *
     * Output is redirected to a FILE rather than read from a pipe, so the wait is genuinely bounded:
     * draining a pipe blocks until end of stream, which for a hung child is forever however short the
     * subsequent `waitFor` timeout is.
     */
    private fun runLocateProbe(
        scenario: String,
        embeddedClasspath: List<String>,
        mavenRepository: Path,
    ): ProbeResult {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        // The embedded root comes FIRST so a scenario's copy is what `getResource` finds, exactly as
        // it would inside a release uberjar.
        val classpath = (embeddedClasspath + probeClassesRoot.toString() + compatAndKotlinClasspathRoots())
            .joinToString(File.pathSeparator)
        val outputFile = Files.createDirectories(workspace.resolve("probe-output"))
            .resolve("$scenario.log")
        val process = ProcessBuilder(
            java,
            "-cp",
            classpath,
            "-Dmaven.repo.local=$mavenRepository",
            PROBE_MAIN_CLASS_NAME,
            BOOKMARK_ROUTE_PREFIX,
        )
            .redirectErrorStream(true)
            .redirectOutput(outputFile.toFile())
            .start()
        val finished = process.waitFor(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            fail(
                "The \"$scenario\" probe JVM did not finish within $PROBE_TIMEOUT_SECONDS s. Whatever it " +
                    "managed to print:\n${readTextOrEmpty(outputFile)}"
            )
        }
        return ProbeResult(process.exitValue(), readTextOrEmpty(outputFile))
    }

    private fun readTextOrEmpty(file: Path): String =
        if (Files.isRegularFile(file)) Files.readString(file, StandardCharsets.UTF_8) else ""

    /** A temporary local Maven repository holding the artifact under test at its own coordinate. */
    private fun mavenRepositoryHoldingTheArtifact(name: String): Path {
        val repository = Files.createDirectories(workspace.resolve(name))
        val target = coordinate.resolveIn(repository)
        Files.createDirectories(target.parent)
        Files.copy(shadedJar.toPath(), target, StandardCopyOption.REPLACE_EXISTING)
        return repository
    }

    /**
     * A classpath ROOT directory carrying the artifact at the embedded path, unpacked.
     *
     * This is the shape `ModuleClassLoader` returns directly rather than extracting -- "an exploded
     * classpath directory rather than a jar nested inside the uberjar" -- and asserting it separately
     * from the nested case is what keeps both branches of the embedded leg covered.
     */
    private fun explodedEmbeddedClasspathRoot(name: String): Path {
        val root = Files.createDirectories(workspace.resolve(name))
        val target = root.resolve(EMBEDDED_MODULE_DIRECTORY).resolve(coordinate.jarFileName)
        Files.createDirectories(target.parent)
        Files.copy(shadedJar.toPath(), target, StandardCopyOption.REPLACE_EXISTING)
        return root
    }

    /** Writes a jar carrying exactly one binary entry -- the synthetic stand-in for a release uberjar. */
    private fun packageJarWithBinaryEntry(jar: Path, entryName: String, source: Path, title: String) {
        val manifest = Manifest()
        manifest.mainAttributes.putValue("Manifest-Version", "1.0")
        manifest.mainAttributes.putValue("Implementation-Title", title)
        JarOutputStream(Files.newOutputStream(jar), manifest).use { stream ->
            stream.putNextEntry(JarEntry(entryName))
            Files.copy(source, stream)
            stream.closeEntry()
        }
    }

    // =============================================================================================
    // Region 16 -- artifact TRUST, against the REAL trust manifests (QA finding S7-1).
    //
    // Region 14 proves a DAMAGED artifact is refused. QA asked a different question and the answer
    // was worse: they built a structurally valid jar whose every CRC was intact, put it where the
    // manifest says the module lives, and `ServiceLoader` instantiated the provider it declared --
    // static initialiser, constructor, `routePrefix`, `operations`, `init` and `handle` -- so a
    // tampered release answered HTTP 418 from `qa.tamper.UnexpectedProvider`. Arbitrary code under
    // the Metabase service account, before any legitimate module logic.
    //
    // These tests are the ones that matter most for that finding, because unlike
    // `clojure-compat`'s own suite this module CANNOT install a trust override -- `ModuleTrustAnchor`
    // is `internal` to compat's Kotlin module, so nothing here can reach it. Every assertion below is
    // therefore measured against the digest and provider the shipped compat artifact really records,
    // over the real shaded jar, on the real location legs.
    //
    // One consequence is worth stating rather than leaving to be discovered: the digest pass runs
    // BEFORE the descriptor-name pass, so a substituted artifact is refused for its bytes here
    // whatever its descriptor says. The descriptor-name pass, and the proof that a rogue provider's
    // static initialiser never runs, are asserted in `ModuleClassLoaderTest` and `RingEntryPointTest`
    // where the digest can be stated deliberately.
    // =============================================================================================

    @Test
    @DisplayName("Trust: the shipped manifests pin THIS shaded artifact, by digest and by provider")
    fun theTrustManifestPinsTheArtifactUnderTest() {
        // The positive direction, and the assertion every other test in this region depends on: if the
        // recorded digest were not this jar's, every location leg would fail and the diagnosis would be
        // "packaging is broken" rather than "the compat jar and the module jar came from two builds".
        val recordedDigest = trustManifestValue(MODULE_DIGESTS_RESOURCE, "$BOOKMARK_MODULE_KEY.sha256")
        val recordedProvider = trustManifestValue(MODULES_PROPERTIES_RESOURCE, "$BOOKMARK_MODULE_KEY.provider")

        assertEquals(
            sha256(shadedJar),
            recordedDigest,
            "The digest `generateModuleDigests` recorded in $MODULE_DIGESTS_RESOURCE must be the digest " +
                "of the shaded artifact under test (${shadedJar.name}). The backend jars are not " +
                "byte-reproducible, so this holds only when the compat jar and the module jar come from " +
                "ONE build -- which is what `bb backend-publish` produces and what the runtime then " +
                "requires."
        )
        assertEquals(
            BOOKMARKS_MODULE_CLASS_NAME,
            recordedProvider,
            "The provider `generateModulesProperties` recorded must be the class the module's committed " +
                "META-INF/services descriptor names (AAP 0.5.1)."
        )
        assertEquals(
            serviceProviderNames(shadedJarEntryText(MODULE_HANDLER_SERVICE_RESOURCE)),
            listOf(recordedProvider),
            "The recorded provider and the descriptor INSIDE the artifact must agree: the recorded value " +
                "is read from the module's source descriptor at configuration time, and the artifact's is " +
                "packaged from the same file, so a disagreement means the two came from different trees."
        )
    }

    @Test
    @DisplayName("Trust: an intact substitute at the registered coordinate is refused, not loaded")
    fun aSubstitutedArtifactAtTheCoordinateIsRefused() {
        // Vector 1 of the five QA proved: same-GAV replacement in the local Maven repository. The
        // substitute is exactly what QA built -- a structurally valid, CRC-clean jar declaring the SPI
        // descriptor, here naming their `qa.tamper.UnexpectedProvider`.
        val repository = Files.createDirectories(workspace.resolve("substituted-repo"))
        val substitute = coordinate.resolveIn(repository)
        Files.createDirectories(substitute.parent)
        writeIntactSubstituteArtifact(substitute)

        val probe = runLocateProbe("substituted-repository", emptyList(), repository)

        assertUntrustedDiagnostic(probe, "the local Maven repository leg", substitute)
        assertTrue(
            probe.field("message").contains(sha256(substitute.toFile())),
            "The refusal must name the digest of the artifact actually on disk, so an operator can " +
                "identify it. It was: ${probe.field("message")}"
        )
    }

    @Test
    @DisplayName("Trust: a substituted EMBEDDED copy is refused without falling through to the repository")
    fun aSubstitutedEmbeddedCopyIsRefusedRatherThanFallingThrough() {
        // Vector 2: the ordinary embedded resource. A HEALTHY artifact is published at the coordinate on
        // purpose -- a bad embedded copy must fail loudly rather than quietly resolve whatever the
        // machine's repository happens to hold, which would make a shipped artifact's behaviour depend
        // on a developer's ~/.m2.
        val repository = mavenRepositoryHoldingTheArtifact("substituted-embedded-repo")
        val embeddedRoot = Files.createDirectories(workspace.resolve("substituted-embedded-classes"))
        val substitute = embeddedRoot.resolve(EMBEDDED_MODULE_DIRECTORY).resolve(coordinate.jarFileName)
        Files.createDirectories(substitute.parent)
        writeIntactSubstituteArtifact(substitute)

        val probe = runLocateProbe("substituted-embedded", listOf(embeddedRoot.toString()), repository)

        assertUntrustedDiagnostic(probe, "the embedded-resource leg", substitute)
        assertTrue(
            probe.field("message").contains(sha256(substitute.toFile())),
            "The digest named must be the SUBSTITUTE's, which is what proves the embedded leg was the " +
                "one refused rather than the healthy published copy at the same coordinate quietly " +
                "resolving instead. It was: ${probe.field("message")}"
        )
        assertFalse(
            probe.field("message").contains(SUBSTITUTE_PROVIDER_CLASS),
            "The refusal happens at the digest pass, before the descriptor is read, so the substitute's " +
                "provider name must not appear -- and the class must certainly not have been loaded. It " +
                "was: ${probe.field("message")}"
        )
    }

    @Test
    @DisplayName("Trust: a substituted NESTED embedded jar inside a release-shaped uberjar is refused")
    fun aSubstitutedNestedEmbeddedJarIsRefused() {
        // Vector 3: the nested `META-INF/metabase-modules/bookmarks-<version>.jar` inside a real
        // release uberjar -- the shape QA drove to an HTTP 418. `bin/build.sh` now verifies the module
        // jar against this same recorded digest BEFORE embedding it, so a release cannot be built this
        // way through the supported path; this asserts the runtime refuses one built any other way.
        val repository = mavenRepositoryHoldingTheArtifact("substituted-nested-repo")
        val substitute = workspace.resolve("substituted-nested-module.jar")
        writeIntactSubstituteArtifact(substitute)
        val outerJar = workspace.resolve("substituted-nested-uberjar.jar")
        packageJarWithBinaryEntry(
            jar = outerJar,
            entryName = EMBEDDED_MODULE_DIRECTORY + coordinate.jarFileName,
            source = substitute,
            title = "synthetic-uberjar-with-a-substituted-module",
        )

        val probe = runLocateProbe("substituted-nested", listOf(outerJar.toString()), repository)

        assertUntrustedDiagnostic(probe, "the nested embedded copy", null)
        assertTrue(
            probe.field("message").contains(sha256(substitute.toFile())),
            "The refusal must name the digest of the EXTRACTED copy, which is the substitute's. It was: " +
                "${probe.field("message")}"
        )
    }

    @Test
    @DisplayName("Trust: a trust manifest planted EARLIER on the classpath cannot redirect the coordinate")
    fun aPlantedTrustManifestCannotRedirectTheCoordinate() {
        // Vector 4: manifest-coordinate redirect, and the one this test exists for. Before the fix both
        // manifests were read with `getResource`, which answers with whatever copy is EARLIEST on the
        // classpath -- so a planted copy could name a coordinate of the attacker's choosing and a
        // planted digest could bless the artifact sitting there. This is the full exploit: both
        // manifests planted, consistent with each other, and placed FIRST.
        //
        // `runLocateProbe` puts the roots it is given ahead of compat's own, which is exactly the
        // ordering a release uberjar produces and the ordering a compat unit test cannot construct.
        val repository = mavenRepositoryHoldingTheArtifact("planted-manifest-repo")
        val attackerVersion = "${coordinate.version}-attacker"
        val attackerCoordinate = ParsedCoordinate(coordinate.group, coordinate.artifact, attackerVersion)
        val attackerJar = attackerCoordinate.resolveIn(repository)
        Files.createDirectories(attackerJar.parent)
        writeIntactSubstituteArtifact(attackerJar)

        val plantedRoot = Files.createDirectories(workspace.resolve("planted-manifest-classes"))
        val plantedDirectory = Files.createDirectories(plantedRoot.resolve(COMPAT_ENTRY_PREFIX))
        Files.writeString(
            plantedDirectory.resolve("modules.properties"),
            "# planted by ModulePackagingTest\n$BOOKMARK_MODULE_KEY=${attackerCoordinate.gav}\n" +
                "$BOOKMARK_MODULE_KEY.provider=$SUBSTITUTE_PROVIDER_CLASS\n",
            StandardCharsets.UTF_8,
        )
        Files.writeString(
            plantedDirectory.resolve("module-digests.properties"),
            "# planted by ModulePackagingTest\n" +
                "$BOOKMARK_MODULE_KEY.sha256=${sha256(attackerJar.toFile())}\n",
            StandardCharsets.UTF_8,
        )

        val probe = runLocateProbe("planted-manifest", listOf(plantedRoot.toString()), repository)

        assertTrue(
            probe.succeeded,
            "The planted copies must be IGNORED, leaving the genuine coordinate resolvable. A failure " +
                "here would mean the reader let a planted copy break the mount instead of ignoring it. " +
                "It reported:\n$probe"
        )
        assertEquals(
            sha256(shadedJar),
            probe.field("sha256"),
            "The artifact resolved must be the GENUINE shaded jar at ${coordinate.gav}. Resolving the " +
                "attacker's jar at ${attackerCoordinate.gav} instead is the redirect QA proved: the " +
                "manifests are read from the copy inside compat's OWN code source, so a copy planted " +
                "earlier on the classpath is inert."
        )
        assertFalse(
            probe.field("locate1").contains(attackerVersion),
            "The resolved URL must not come from the planted coordinate's directory. It was: " +
                "${probe.field("locate1")}"
        )
    }

    // ---- Region 16 helpers ----------------------------------------------------------------------

    /**
     * Writes an intact, CRC-clean jar that declares the module SPI descriptor -- QA's substitute.
     *
     * Every entry is STORED with a correct CRC and the central directory is complete, so the archive
     * passes the structural pass and the CRC pass in full: the only thing that can refuse it is the
     * digest. The descriptor names QA's own `qa.tamper.UnexpectedProvider`, which nothing in this tree
     * defines -- so had the artifact been handed to a classloader the failure would have been a load
     * attempt on that name, and there is no such failure in any assertion below.
     */
    private fun writeIntactSubstituteArtifact(jar: Path) {
        val manifest = Manifest()
        manifest.mainAttributes.putValue("Manifest-Version", "1.0")
        manifest.mainAttributes.putValue("Implementation-Title", "substituted-module-artifact")
        JarOutputStream(Files.newOutputStream(jar), manifest).use { stream ->
            mapOf(
                MODULE_HANDLER_SERVICE_RESOURCE to "# substituted descriptor\n$SUBSTITUTE_PROVIDER_CLASS\n",
                SUBSTITUTE_PAYLOAD_ENTRY to "substituted payload ${"z".repeat(SUBSTITUTE_PAYLOAD_BYTES)}",
            ).forEach { (name, body) ->
                val bytes = body.toByteArray(StandardCharsets.UTF_8)
                val entry = JarEntry(name).apply {
                    method = ZipEntry.STORED
                    size = bytes.size.toLong()
                    compressedSize = bytes.size.toLong()
                    crc = CRC32().apply { update(bytes) }.value
                }
                stream.putNextEntry(entry)
                stream.write(bytes)
                stream.closeEntry()
            }
        }
        // The premise, asserted rather than assumed: nothing about this jar is damaged. If it were, the
        // refusal below would be corruption and the test would prove the wrong control.
        JarFile(jar.toFile()).use { archive ->
            val entries = archive.entries().toList()
            assertTrue(entries.isNotEmpty(), "the substitute must be a readable archive")
            entries.forEach { entry -> archive.getInputStream(entry).use { stream -> stream.readBytes() } }
            assertNotNull(
                archive.getJarEntry(MODULE_HANDLER_SERVICE_RESOURCE),
                "the substitute must declare a provider descriptor, so it LOOKS mountable"
            )
        }
    }

    /**
     * One value out of a generated trust manifest, read from the compat jar this JVM is running.
     *
     * Read from `ModuleClassLoader`'s own code source rather than through `getResource`, for the same
     * reason the production reader anchors: this test JVM's classpath carries more than one copy of
     * `metabase/compat/modules.properties` -- `deps.edn` lists the published `clojure-compat`
     * coordinate in its top-level `:deps`, so the retained-Clojure classpath appended to this task
     * brings an older compat jar with an older manifest inside it. Reading "whatever is first" would
     * make this assertion depend on classpath order.
     */
    private fun trustManifestValue(resourceName: String, key: String): String {
        val compatJar = codeSourceOf(ModuleClassLoader::class.java)
            ?: fail("metabase.compat.ModuleClassLoader reports no code source, so its manifests cannot be read")
        val properties = Properties()
        JarFile(File(compatJar)).use { archive ->
            val entry = archive.getJarEntry(resourceName)
                ?: fail(
                    "$compatJar carries no $resourceName. It is generated into the compat jar by " +
                        "`generateModulesProperties` and `generateModuleDigests` " +
                        "(backend/clojure-compat/build.gradle.kts); without it the runtime fails closed " +
                        "and no module can be mounted at all."
                )
            archive.getInputStream(entry).use(properties::load)
        }
        return properties.getProperty(key) ?: fail(
            "$resourceName in $compatJar records no \"$key\". Recorded keys: " +
                "${properties.stringPropertyNames().sorted().joinToString()}"
        )
    }

    /**
     * Asserts a probe was refused as UNTRUSTED, with a diagnostic an operator can act on.
     *
     * Distinct from [assertCorruptionDiagnostic] because the two failures mean different things and
     * are handled differently: corruption may be a publication in flight and is retried, intact bytes
     * from elsewhere read the same way every time and are refused outright. A message that conflated
     * them would send an operator to republish when the location is compromised, or to a security
     * escalation when two builds simply disagree.
     */
    private fun assertUntrustedDiagnostic(probe: ProbeResult, leg: String, artifact: Path?) {
        assertFalse(
            probe.succeeded,
            "A substituted artifact on $leg must not be handed to a classloader. It reported:\n$probe"
        )
        assertEquals(
            UNTRUSTED_EXCEPTION_CLASS_NAME,
            probe.field("type"),
            "A substitution must be reported as untrusted rather than as corruption or absence, so it " +
                "is not retried and is not mistaken for a bad write. It reported:\n$probe"
        )
        val message = probe.field("message")
        listOf(
            "NOT THE ARTIFACT THIS BUILD PRODUCED",
            "has not been loaded",
            trustManifestValue(MODULE_DIGESTS_RESOURCE, "$BOOKMARK_MODULE_KEY.sha256"),
            coordinate.gav,
            "backend-publish",
            ".sha256",
        ).forEach { expected ->
            assertTrue(
                message.contains(expected),
                "The refusal must name \"$expected\". It was: $message"
            )
        }
        assertFalse(
            message.contains("attempted"),
            "An untrusted artifact must be refused rather than re-read: intact bytes are not transient. " +
                "It was: $message"
        )
        artifact?.let { path ->
            assertTrue(
                message.contains(path.toString()),
                "The refusal must name the location searched, so the artifact can be found. It was: $message"
            )
        }
    }
}
