/*
 * backend/clojure-compat/src/test/kotlin/metabase/compat/ModuleClassLoaderTest.kt
 *
 * The gate on the per-package delegation table of AAP 0.4.4 -- the single mechanism that lets a
 * shaded Kotlin module run inside the retained Metabase Clojure JVM.
 *
 * WHY THIS TEST EXISTS (AAP 0.9.3 conflict C-11)
 * -------------------------------------------------------------------------------------------------
 * Spring Framework 7.0.8 compiles against Jakarta Servlet 6.1.0, while Metabase's Jetty EE9 stack
 * supplies Servlet 5.0 IN THE SAME `jakarta.servlet` packages (deps.edn:168-169), and the EE9
 * artifact cannot be dropped because the websocket server needs it. The delegation table is the
 * whole resolution: the parent keeps Servlet 5.0 for Jetty and Ring, the child carries 6.1, and
 * neither loader sees the other's. Get a row wrong and the symptom is a LinkageError or a
 * NoSuchMethodError deep inside a request -- never a build failure -- so the table is asserted here,
 * exhaustively, row by row.
 *
 * Two `Class` objects with the same name is the exact bug being hunted. Every assertion below is
 * therefore an IDENTITY assertion (`assertSame` / `assertNotSame`) plus an origin marker read
 * reflectively; a name comparison would pass while the bug remained.
 *
 * WHAT IS UNDER TEST, AND WHAT IS NOT
 * -------------------------------------------------------------------------------------------------
 * Under test, and nothing else:
 *   1. class delegation -- the six child-first rows and the seven parent-first rows;
 *   2. the SPI single-`Class` invariant, without which `ServiceLoader.load(ModuleHandler, loader)`
 *      silently finds nothing (AAP 0.4.4);
 *   3. one child loader per artifact, never a shared loader over several jars (AAP 0.9.1.3);
 *   4. resource delegation, which class delegation alone does not cover;
 *   5. the thread-context-classloader install/restore helper, including the exception path -- "the
 *      failure that otherwise appears only under load, on a thread nobody tested" (AAP 0.4.4).
 *
 * Deliberately NOT here, because AAP 0.4.1 and 0.9.1.2 place them in `backend/module-verification`,
 * whose test runtime classpath is the retained-Clojure classpath plus the SHADED jar and excludes
 * the module's own output: anything touching the real shaded bookmarks artifact, ServiceLoader
 * discovery across real artifacts, the Jakarta Validation provider or `application.properties`
 * resolving during `init` and dispatch, the uberjar-embedded versus local-Maven-repository
 * resolution legs, and any Spring context. Nor is anything here about `RingEntryPoint` (that is
 * `RingEntryPointTest`) or about the facade (`BoundaryFacadeParityTest`).
 *
 * THE SYNTHETIC ARTIFACTS ARE A DESIGN CHOICE, NOT A SHORTCUT
 * -------------------------------------------------------------------------------------------------
 * AAP 0.4.4 requires this test to assert the table "directly, over a synthetic two-class jar rather
 * than the real module so the unit test stays independent of packaging". This file therefore
 * generates Java sources as strings, compiles them in-process with `javax.tools`, and packages three
 * jars per run:
 *
 *   * a HOST artifact, loaded by a plain `URLClassLoader` that becomes the PARENT of every
 *     `ModuleClassLoader` built here. It is what makes a genuine two-version scenario available for
 *     every row without depending on which libraries happen to be on the real classpath;
 *   * two MODULE artifacts, A and B, carrying the same fully-qualified names with different origin
 *     markers, which is how "the child's copy won" is proved rather than assumed, and how the
 *     one-loader-per-artifact isolation of AAP 0.9.1.3 is proved with two artifacts rather than two
 *     classes on one classpath.
 *
 * Two consequences of that mechanism are recorded because they shape the assertions:
 *
 *   * `javac` refuses to compile a class into a package that belongs to a named platform module
 *     ("package exists in another module: java.sql"), so there is no synthetic `java.` or
 *     `javax.sql.` probe. Those two parent-first rows are asserted against the real
 *     `java.lang.String` and `javax.sql.DataSource` instead, which is stronger evidence anyway;
 *   * every OTHER package named below -- Spring, Jakarta Servlet and Validation, Jackson 3, Exposed,
 *     Hibernate Validator -- appears ONLY as a string literal and as generated Java source. It can
 *     appear no other way: this module's three dependencies are Clojure (compile-only),
 *     kotlin-stdlib and kotlin-test-junit5 (backend/clojure-compat/build.gradle.kts), so none of
 *     those libraries is on the classpath and a compile-time reference would not compile. A later
 *     reader must NOT "helpfully" add a dependency to make one resolve.
 *
 * Naming `clojure.lang` types here is legitimate: `backend/clojure-compat` is the INSIDE of the
 * three seam checks of AAP 0.2.4, and `backend/build.gradle.kts` exempts it from them explicitly.
 *
 * TEST-LIBRARY CONSTRAINTS
 * -------------------------------------------------------------------------------------------------
 * The only test dependency is kotlin-test-junit5 2.3.20, which brings `kotlin.test` and
 * junit-jupiter 5.10.1. `junit-jupiter-params` is absent, so `@ParameterizedTest`, `@ValueSource`
 * and `@MethodSource` are unavailable and every table is a `@TestFactory` producing `DynamicTest`s.
 * No mocking framework exists anywhere in the build, so every double here is a hand-written
 * construct. `backend/build.gradle.kts` sets `failOnNoDiscoveredTests = true`, so each case below is
 * a genuinely discovered, independently executing test.
 *
 * No user-specified rule governs this file: `review_rules` reports that no rules were provided for
 * this project (AAP 0.8, 0.11.2), so enterprise-standard JUnit 5 practice applies and the AAP
 * sections cited above are what bind.
 *
 * EDITING NOTE. Kotlin block comments NEST, unlike Java's, so package globs are written here as
 * trailing-dot prefixes ("jakarta.servlet.") rather than in glob form.
 */
package metabase.compat

import clojure.lang.IFn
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
import java.io.File
import java.io.IOException
import java.net.URL
import java.net.URLClassLoader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.Properties
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import javax.sql.DataSource
import javax.tools.DiagnosticCollector
import javax.tools.JavaFileObject
import javax.tools.ToolProvider
import kotlin.test.assertContentEquals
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

@Suppress("LargeClass")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("ModuleClassLoader: the AAP 0.4.4 delegation table, one loader per artifact, and TCCL install/restore")
class ModuleClassLoaderTest {
    // `LargeClass` is suppressed rather than fixed, and the reason is structural rather than a
    // preference: AAP 0.3.1, 0.4.1 and 0.5.1 fix this module at exactly three test sources plus one
    // test resource, so the synthetic-artifact fixture -- source generation, in-process compilation
    // and jar packaging -- has to live inside this class as private members. The alternative is a
    // fourth committed file, which the plan does not allow. The same suppression, for the same
    // reason, appears on the sibling BoundaryFacadeParityTest. Detekt is advisory in this build
    // (`ignoreFailures = true`); the failing seam control is the bytecode reference check.

    // =============================================================================================
    // The delegation table, restated as data so a failure names the row it broke
    // =============================================================================================

    /**
     * One row of AAP 0.4.4's table, paired with the synthetic probe class that proves it.
     *
     * @param rulePrefix the package prefix `ModuleClassLoader` matches on, trailing dot included.
     * @param probeClass a fully-qualified probe name UNDER that prefix, present in every synthetic
     *   artifact with an artifact-specific origin marker. Deliberately in a sub-package where one
     *   exists, so the assertion also proves the rule covers everything beneath the prefix.
     * @param reason why the row exists, quoted into the test name so CI output explains itself.
     */
    private class DelegationRow(val rulePrefix: String, val probeClass: String, val reason: String) {
        val displayName: String get() = "$rulePrefix -> $probeClass ($reason)"
    }

    /**
     * A parent-first row asserted against a REAL type this module's test runtime already carries,
     * rather than against a synthetic probe.
     *
     * @param expected the one `Class` object both sides must agree on.
     */
    private class RealTypeRow(val rulePrefix: String, val expected: Class<*>, val reason: String) {
        val displayName: String get() = "$rulePrefix -> ${expected.name} ($reason)"
    }

    /**
     * A parent-first row where the module artifact deliberately carries a class of the SAME
     * fully-qualified name as a real host type -- the shaded-copy-cannot-shadow-the-host case.
     *
     * The expected value is resolved by name through the host loader rather than named as a type,
     * because SLF4J and jackson-annotations are supplied by the retained-Clojure test runtime and are
     * not on this module's compile classpath.
     */
    private class ShadowRow(val rulePrefix: String, val className: String, val reason: String) {
        val displayName: String get() = "$rulePrefix -> $className ($reason)"
    }

    /** The six child-first rows: the module's version must win because the parent's is wrong or absent. */
    private val childFirstRows: List<DelegationRow> = listOf(
        DelegationRow(
            "jakarta.servlet.",
            "jakarta.servlet.http.DelegationProbe",
            "Jetty EE9 supplies Servlet 5.0 in these packages; Spring 7.0.8 needs 6.1.0 -- conflict C-11"
        ),
        DelegationRow(
            "jakarta.validation.",
            "jakarta.validation.constraints.DelegationProbe",
            "validation and its provider exist only inside the shaded jar"
        ),
        DelegationRow(
            "org.springframework.",
            "org.springframework.web.servlet.DelegationProbe",
            "the host classpath has no Spring at all"
        ),
        DelegationRow(
            "tools.jackson.",
            "tools.jackson.databind.DelegationProbe",
            "Jackson 3 belongs to the module; the host pins Jackson 2 under a different groupId"
        ),
        DelegationRow(
            "org.jetbrains.exposed.",
            "org.jetbrains.exposed.v1.core.DelegationProbe",
            "Exposed is the module's DSL and is absent from the host, which keeps Toucan 2 untouched"
        ),
        DelegationRow(
            "org.hibernate.validator.",
            "org.hibernate.validator.internal.DelegationProbe",
            "the shaded validation provider must never bind on the parent"
        ),
    )

    /**
     * The five parent-first rows whose packages can be synthesised, each asserted with a probe
     * present in BOTH the host artifact and the module artifact so the assertion is about
     * precedence rather than about mere availability.
     *
     * `java.` and `javax.sql.` are absent by necessity and appear in [realTypeRows] instead: `javac`
     * rejects a class compiled into a package owned by a named platform module.
     */
    private val parentFirstRows: List<DelegationRow> = listOf(
        DelegationRow(
            "clojure.",
            "clojure.lang.DelegationProbe",
            "one Clojure runtime: the facade reads the bindings the request thread already carries"
        ),
        DelegationRow(
            "kotlin.",
            "kotlin.collections.DelegationProbe",
            "one Kotlin 2.3.20 runtime across both loaders"
        ),
        DelegationRow(
            "org.slf4j.",
            "org.slf4j.spi.DelegationProbe",
            "SLF4J routes the module's logs to Metabase's Log4j 2 provider"
        ),
        DelegationRow(
            "com.fasterxml.jackson.annotation.",
            "com.fasterxml.jackson.annotation.DelegationProbe",
            "annotations are the one Jackson package shared across the seam and must be ONE type"
        ),
        DelegationRow(
            "metabase.compat.",
            "metabase.compat.DelegationProbe",
            "the SPI both sides implement"
        ),
    )

    /** Parent-first rows asserted against real types, including the two that cannot be synthesised. */
    private val realTypeRows: List<RealTypeRow> = listOf(
        RealTypeRow(
            "java.",
            String::class.java,
            "JDK types are always the platform's; no synthetic java. probe is possible"
        ),
        RealTypeRow(
            "javax.sql.",
            DataSource::class.java,
            "ApplicationDB crosses the boundary AS A VALUE, so two copies would make it uncastable"
        ),
        RealTypeRow(
            "clojure.",
            IFn::class.java,
            "a second Clojure would give the module Vars that are not the host's"
        ),
        RealTypeRow(
            "kotlin.",
            Unit::class.java,
            "the compat POM declares kotlin-stdlib and the shaded jar contains it too"
        ),
    )

    /** Real host types the module artifact shadows by name; the host's copy must still win. */
    private val shadowRows: List<ShadowRow> = listOf(
        ShadowRow("clojure.", "clojure.lang.IFn", "the host's Clojure runtime"),
        ShadowRow("kotlin.", "kotlin.Unit", "the host's Kotlin 2.3.20 runtime"),
        ShadowRow("org.slf4j.", "org.slf4j.Logger", "the host's SLF4J API, bound to Log4j 2"),
        ShadowRow(
            "com.fasterxml.jackson.annotation.",
            "com.fasterxml.jackson.annotation.JsonInclude",
            "jackson-annotations at the host's transitively resolved 2.21"
        ),
        ShadowRow("metabase.compat.", "metabase.compat.ModuleHandler", "the SPI interface itself"),
    )

    /**
     * The eight types AAP 0.2.4 allows a ported module to reference. Every one crosses the seam, so
     * every one must be a single `Class` object however many loaders are live -- widening the
     * allow-list later must not be able to break that silently.
     */
    private val serviceProviderInterfaceTypes: List<Class<*>> = listOf(
        ModuleHandler::class.java,
        HostServices::class.java,
        HostRequest::class.java,
        HostResponse::class.java,
        BoundaryFacade::class.java,
        TargetKind::class.java,
        AccessResult::class.java,
        ContentCheck::class.java,
    )

    // =============================================================================================
    // Fixture state
    // =============================================================================================

    /** The synthetic host artifact: the parent of every [ModuleClassLoader] built here. */
    private lateinit var hostArtifact: Path

    /** Module artifact A -- the "real" module under test. */
    private lateinit var moduleArtifactA: Path

    /** Module artifact B -- a second, independent module, for the isolation assertions. */
    private lateinit var moduleArtifactB: Path

    private lateinit var hostLoader: URLClassLoader
    private lateinit var moduleLoaderA: ModuleClassLoader
    private lateinit var moduleLoaderB: ModuleClassLoader

    /**
     * The thread context classloader as this test found it, captured per test and restored
     * afterwards so no ordering between tests -- or between this class and its two siblings in the
     * same Gradle task -- can leak a TCCL.
     */
    private var contextClassLoaderOnEntry: ClassLoader? = null

    /**
     * The directory this class spends the JVM's ONE stale-private-copy sweep on (region 10).
     *
     * It exists so the sweep cannot be spent on `java.io.tmpdir`, which is shared with processes this
     * suite knows nothing about. See
     * [consumeTheOnceGateSoNoTestCanSweepTheSharedTemporaryDirectory].
     */
    private lateinit var gateDirectory: Path

    /** What the gate's single sweep did, or `null` if something else in this JVM had already spent it. */
    private var gateOutcome: PrivateCopySweepReport? = null

    /** The orphan planted in [gateDirectory] before the gate was called, so its outcome is observable. */
    private var gateOrphan: Path? = null

    // =============================================================================================
    // Fixture lifecycle
    // =============================================================================================

    /**
     * Compiles and packages the three synthetic artifacts once for the class, then builds the loader
     * graph `test classpath <- hostLoader <- {moduleLoaderA, moduleLoaderB}`.
     *
     * `@TempDir` on a lifecycle-method parameter under `Lifecycle.PER_CLASS` yields one directory for
     * the whole class, removed after `@AfterAll` has closed the loaders.
     */
    @BeforeAll
    fun buildSyntheticArtifacts(@TempDir workspace: Path) {
        hostArtifact = buildArtifact(
            workspace = workspace,
            artifactName = "synthetic-host",
            origin = HOST_ORIGIN,
            classNames = hostClassNames(),
            resources = hostResources(),
        )
        moduleArtifactA = buildArtifact(
            workspace = workspace,
            artifactName = "synthetic-module-a",
            origin = MODULE_A_ORIGIN,
            classNames = moduleClassNames(listOf(ONLY_IN_MODULE_A_CLASS, PARENT_FIRST_ONLY_IN_MODULE_CLASS)),
            resources = moduleResources(MODULE_A_ORIGIN),
        )
        moduleArtifactB = buildArtifact(
            workspace = workspace,
            artifactName = "synthetic-module-b",
            origin = MODULE_B_ORIGIN,
            classNames = moduleClassNames(listOf(ONLY_IN_MODULE_B_CLASS)),
            resources = moduleResources(MODULE_B_ORIGIN),
        )

        // A plain URLClassLoader, hand-written rather than mocked -- no mocking framework exists in
        // this build, and none is wanted: the parent has to be a real loader for identity to mean
        // anything. Its own parent is this test's classloader, which is where the retained-Clojure
        // classpath (Clojure, SLF4J, jackson-annotations, both Jakarta Servlet API versions) lives.
        hostLoader = URLClassLoader(
            "synthetic-host-artifact",
            arrayOf(hostArtifact.toUri().toURL()),
            javaClass.classLoader,
        )
        moduleLoaderA = ModuleClassLoader(moduleArtifactA.toUri().toURL(), hostLoader)
        moduleLoaderB = ModuleClassLoader(moduleArtifactB.toUri().toURL(), hostLoader)
    }

    /**
     * Spends this JVM's single stale-private-copy sweep on a directory of this class's own, before any
     * test can reach the production entry point (QA finding #3, region 10).
     *
     * This is a safety measure and not a fixture convenience. The production sweep looks in
     * `java.io.tmpdir`, which on this build's CI agents and on a developer machine is shared with
     * other processes -- including other JVMs of this same suite -- and a test must act only on files
     * it planted itself. `ModuleClassLoader.locateModuleArtifact` is driven around thirty times in
     * regions 8 and 9 and again by `RingEntryPointTest`; every one of those would otherwise be a
     * chance for the gated sweep to walk that shared directory. Two mechanisms close it: the
     * production entry declines while a `ModuleTrustAnchor` override is installed (the state every
     * one of those tests creates), and this method claims the gate outright so that even the cases
     * that install no override find it closed.
     *
     * A stale orphan is planted first so the sweep the gate performs is observable rather than
     * merely consumed, which is what [theOnceGateLetsAtMostOneSweepThrough] asserts.
     */
    @BeforeAll
    fun consumeTheOnceGateSoNoTestCanSweepTheSharedTemporaryDirectory(@TempDir gateWorkspace: Path) {
        gateDirectory = Files.createDirectory(gateWorkspace.resolve("once-gate"))
        gateOrphan = plantPrivateCopy(gateDirectory, "before-the-gate", STALE_COPY_BYTES, Duration.ofHours(8))
        gateOutcome = ModuleClassLoader.sweepStalePrivateCopiesOnce(gateDirectory)
    }

    /**
     * Closes every loader this class opened, so the jar handles are released before the temporary
     * directory is removed and nothing leaks into the two sibling test classes in this task.
     */
    @AfterAll
    fun closeLoaders() {
        moduleLoaderA.close()
        moduleLoaderB.close()
        hostLoader.close()
    }

    @BeforeEach
    fun captureContextClassLoader() {
        contextClassLoaderOnEntry = Thread.currentThread().contextClassLoader
    }

    @AfterEach
    fun restoreContextClassLoader() {
        Thread.currentThread().contextClassLoader = contextClassLoaderOnEntry
    }

    /**
     * Restores the generated trust manifests as the artifact-trust source after every test.
     *
     * [publishSyntheticModuleJar] installs a `ModuleTrustAnchor` override, because the artifacts this
     * class publishes are synthetic and the recorded digest belongs to the real shaded bookmarks jar
     * (which `clojure-compat` must not depend on -- AAP 0.4.1). The override is process-wide state, so
     * it is cleared here for the same reason `maven.repo.local` is restored: nothing in this class may
     * leak into another test, or into the two sibling classes in this Gradle task.
     */
    @AfterEach
    fun clearArtifactTrustOverride() {
        ModuleTrustAnchor.clear()
    }

    // =============================================================================================
    // Synthetic artifact construction -- generate, compile in-process, package
    // =============================================================================================

    /** Every class the host artifact carries. */
    private fun hostClassNames(): List<String> =
        childFirstRows.map { it.probeClass } +
            parentFirstRows.map { it.probeClass } +
            ONLY_IN_HOST_CLASS

    /**
     * Every class a module artifact carries: one probe per delegation row, a same-named shadow of
     * each real host type, a synthetic `jakarta.servlet.Servlet` for the C-11 assertion, and whatever
     * [extras] the caller wants exclusive to this artifact.
     */
    private fun moduleClassNames(extras: List<String>): List<String> =
        childFirstRows.map { it.probeClass } +
            parentFirstRows.map { it.probeClass } +
            shadowRows.map { it.className } +
            SYNTHETIC_SERVLET_CLASS +
            extras

    /** Resources the host artifact carries; the module-owned names are deliberately duplicated. */
    private fun hostResources(): Map<String, String> = mapOf(
        BOOT_PROPERTIES_RESOURCE to "origin=$HOST_ORIGIN",
        MODULE_HANDLER_SERVICE_RESOURCE to "$HOST_ORIGIN.HostModuleHandler",
        HOST_ONLY_SERVICE_RESOURCE to "$HOST_ORIGIN.HostOnlyProvider",
        UNCLAIMED_RESOURCE to HOST_ORIGIN,
        CLOJURE_NAMESPACE_RESOURCE to HOST_ORIGIN,
    )

    /** The same resource names in a module artifact, so "which copy won" is answerable. */
    private fun moduleResources(origin: String): Map<String, String> = mapOf(
        BOOT_PROPERTIES_RESOURCE to "origin=$origin",
        MODULE_HANDLER_SERVICE_RESOURCE to "$origin.ModuleHandlerProvider",
        UNCLAIMED_RESOURCE to origin,
        CLOJURE_NAMESPACE_RESOURCE to origin,
    )

    /**
     * Generates, compiles and packages one synthetic artifact, returning the jar's path.
     *
     * Compilation is in-process through `javax.tools`, against an isolated classpath containing only
     * the output directory, so `javac` cannot see the real `clojure.lang.IFn`, `kotlin.Unit`,
     * `org.slf4j.Logger` or `metabase.compat.ModuleHandler` and therefore raises no duplicate-class
     * error while compiling their same-named shadows.
     */
    private fun buildArtifact(
        workspace: Path,
        artifactName: String,
        origin: String,
        classNames: List<String>,
        resources: Map<String, String>,
    ): Path {
        val sourceRoot = Files.createDirectories(workspace.resolve(artifactName).resolve("src"))
        val classRoot = Files.createDirectories(workspace.resolve(artifactName).resolve("classes"))
        val sources = classNames.distinct().sorted().map { className ->
            writeProbeSource(sourceRoot, className, origin)
        }
        compileProbes(sources, classRoot, artifactName)
        val jar = workspace.resolve("$artifactName.jar")
        packageJar(classRoot, resources, jar, artifactName, origin)
        return jar
    }

    /**
     * Writes one probe class. The body is deliberately minimal -- a private constructor and a static
     * `origin()` -- so nothing outside the JDK is referenced and the artifact stays independent of
     * every library the delegation table mentions.
     *
     * `origin()` is a method rather than a `public static final String`, so the marker is always read
     * from the class that actually loaded and can never be answered by a folded compile-time constant
     * in a caller.
     */
    private fun writeProbeSource(sourceRoot: Path, className: String, origin: String): File {
        val packageName = className.substringBeforeLast('.')
        val simpleName = className.substringAfterLast('.')
        val directory = Files.createDirectories(sourceRoot.resolve(packageName.replace('.', '/')))
        val source = """
            package $packageName;

            /** Synthetic delegation probe generated by ModuleClassLoaderTest: the $origin copy. */
            public final class $simpleName {

                private static final String ORIGIN = "$origin";

                private $simpleName() {
                }

                public static String origin() {
                    return ORIGIN;
                }
            }
        """.trimIndent() + "\n"
        val file = directory.resolve("$simpleName.java")
        Files.writeString(file, source, StandardCharsets.UTF_8)
        return file.toFile()
    }

    /** Compiles [sources] into [classRoot], failing the test with every diagnostic on any error. */
    private fun compileProbes(sources: List<File>, classRoot: Path, artifactName: String) {
        // Asserted rather than dereferenced: a JRE-only image has no compiler, and the resulting NPE
        // would say nothing about why. The build's `jvmToolchain(25)` provisions a full JDK, so this
        // is a guard rather than an expected path.
        val compiler = ToolProvider.getSystemJavaCompiler()
            ?: fail(
                "javax.tools.ToolProvider.getSystemJavaCompiler() returned null, so the synthetic " +
                    "delegation artifacts cannot be built. This test requires a JDK (the Gradle " +
                    "toolchain pins JDK 25), not a JRE."
            )
        val diagnostics = DiagnosticCollector<JavaFileObject>()
        compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8).use { fileManager ->
            val options = listOf(
                "-d", classRoot.toString(),
                // The isolated classpath. Anything else here would let javac see the real types the
                // shadows deliberately share names with.
                "-classpath", classRoot.toString(),
                "-proc:none",
                "-nowarn",
            )
            val units = fileManager.getJavaFileObjectsFromFiles(sources)
            val succeeded = compiler.getTask(null, fileManager, diagnostics, options, null, units).call()
            if (succeeded != true) {
                fail(
                    "javac failed while building the synthetic artifact \"$artifactName\":\n" +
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
        artifactName: String,
        origin: String,
    ) {
        val manifest = Manifest()
        manifest.mainAttributes.putValue("Manifest-Version", "1.0")
        manifest.mainAttributes.putValue("Implementation-Title", artifactName)
        manifest.mainAttributes.putValue("Implementation-Version", origin)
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
    // Assertion helpers
    // =============================================================================================

    /** Reads a probe's origin marker reflectively, which is the only way to know WHICH copy loaded. */
    private fun originOf(type: Class<*>): String =
        assertNotNull(
            type.getMethod(PROBE_ORIGIN_METHOD).invoke(null) as String?,
            "${type.name} loaded by ${type.classLoader} returned no origin marker"
        )

    /** Reads a resource's body, for the resource-delegation assertions. */
    private fun bodyOf(resource: URL): String =
        resource.openStream().use { stream -> String(stream.readBytes(), StandardCharsets.UTF_8) }

    // =============================================================================================
    // 1. Child-first rows: the module's copy must win
    // =============================================================================================

    @TestFactory
    @DisplayName("Child-first: for every package the ported module owns, the module's copy wins")
    fun childFirstRowsResolveFromTheModuleArtifact(): List<DynamicNode> =
        childFirstRows.map { row ->
            DynamicTest.dynamicTest("child-first ${row.displayName}") {
                val fromModule = moduleLoaderA.loadClass(row.probeClass)
                val fromHost = hostLoader.loadClass(row.probeClass)
                assertSame(
                    moduleLoaderA,
                    fromModule.classLoader,
                    "${row.probeClass} must be defined by the module loader, not by ${fromModule.classLoader}"
                )
                assertEquals(
                    MODULE_A_ORIGIN,
                    originOf(fromModule),
                    "the copy that loaded through the module loader must be the module artifact's"
                )
                // The two-version proof: the same fully-qualified name IS available on the parent, so
                // this is precedence being asserted rather than mere availability.
                assertNotSame(
                    fromHost,
                    fromModule,
                    "${row.probeClass} must be two distinct Class objects, one per side of the seam"
                )
                assertEquals(
                    HOST_ORIGIN,
                    originOf(fromHost),
                    "the host's own copy must be unaffected by the module loader"
                )
                assertSame(hostLoader, fromHost.classLoader, "the host's copy must come from the host artifact")
            }
        }

    @Test
    @DisplayName("C-11: jakarta.servlet resolves from the module even though the host classpath has Servlet 5.0")
    fun jakartaServletResolvesFromTheModuleArtifactRatherThanTheHostServletApi() {
        // The retained-Clojure classpath really does carry jakarta.servlet.Servlet -- Jetty EE9's
        // Servlet 5.0 toolchain artifact (deps.edn:168-169) -- so this is conflict C-11 asserted
        // against a genuine host type rather than against another synthetic probe.
        val fromModule = moduleLoaderA.loadClass(SYNTHETIC_SERVLET_CLASS)
        val fromHost = hostLoader.loadClass(SYNTHETIC_SERVLET_CLASS)
        assertSame(
            moduleLoaderA,
            fromModule.classLoader,
            "the module's servlet API must win: this row IS the resolution of conflict C-11"
        )
        assertEquals(MODULE_A_ORIGIN, originOf(fromModule), "the module's own $SYNTHETIC_SERVLET_CLASS must load")
        assertNotSame(fromHost, fromModule, "the host's Servlet API and the module's must stay distinct types")
        assertTrue(
            fromHost.isInterface,
            "the host's $SYNTHETIC_SERVLET_CLASS is the real Servlet API interface supplied by Jetty EE9, " +
                "so the parent keeps Servlet 5.0 while the child carries its own"
        )
        assertNotSame(
            moduleLoaderA,
            fromHost.classLoader,
            "the host's Servlet API must not be attributed to the module loader"
        )
    }

    @Test
    @DisplayName("Child-first is precedence, not visibility: a host-only class under a child-first prefix still loads")
    fun childFirstFallsBackToTheHostWhenTheModuleDoesNotCarryTheClass() {
        val loaded = moduleLoaderA.loadClass(ONLY_IN_HOST_CLASS)
        assertSame(
            hostLoader.loadClass(ONLY_IN_HOST_CLASS),
            loaded,
            "a child-first package the module does not actually carry must fall back to the parent"
        )
        assertSame(hostLoader, loaded.classLoader, "the fallback copy must be the parent's")
        assertEquals(HOST_ORIGIN, originOf(loaded), "the fallback must not fabricate a module-side copy")
    }

    // =============================================================================================
    // 2. Parent-first rows: a shared type must be exactly ONE type
    // =============================================================================================

    @TestFactory
    @DisplayName("Parent-first: for every shared package, the host's copy wins even though the module carries one")
    fun parentFirstRowsResolveFromTheHost(): List<DynamicNode> =
        parentFirstRows.map { row ->
            DynamicTest.dynamicTest("parent-first ${row.displayName}") {
                val throughModuleLoader = moduleLoaderA.loadClass(row.probeClass)
                val fromHost = hostLoader.loadClass(row.probeClass)
                assertSame(
                    fromHost,
                    throughModuleLoader,
                    "${row.probeClass} must be ONE Class object on both sides of the seam"
                )
                assertSame(
                    hostLoader,
                    throughModuleLoader.classLoader,
                    "${row.probeClass} must be defined by the parent, not by the module loader"
                )
                assertEquals(
                    HOST_ORIGIN,
                    originOf(throughModuleLoader),
                    "the module artifact also carries ${row.probeClass}; the host's copy must still win"
                )
            }
        }

    @TestFactory
    @DisplayName("Parent-first, real types: the platform, Clojure and Kotlin runtimes stay the host's")
    fun parentFirstRowsResolveRealHostTypes(): List<DynamicNode> =
        realTypeRows.map { row ->
            DynamicTest.dynamicTest("parent-first ${row.displayName}") {
                assertSame(
                    row.expected,
                    moduleLoaderA.loadClass(row.expected.name),
                    "${row.expected.name} must resolve to the one Class object this JVM already has"
                )
                assertSame(
                    row.expected,
                    moduleLoaderB.loadClass(row.expected.name),
                    "${row.expected.name} must be the same Class object for every module loader"
                )
            }
        }

    @Test
    @DisplayName("javax.sql is parent-first because the app-DB DataSource crosses the boundary as a value")
    fun theDataSourceHostServicesHandsOverStaysOneType() {
        // HostServices.appDb is the ApplicationDB the host hands the module at init: it implements
        // javax.sql.DataSource itself and takes a reentrant read lock around every acquisition
        // (src/metabase/app_db/connection.clj:45-57). Two copies of the interface would make that
        // value uncastable inside the module, which is why the row exists.
        val throughModuleLoader = moduleLoaderA.loadClass("javax.sql.DataSource")
        assertSame(DataSource::class.java, throughModuleLoader, "javax.sql.DataSource must be one type")
        assertSame(
            throughModuleLoader,
            HostServices::class.java.getMethod("getAppDb").returnType,
            "the type HostServices exposes must be the same type a module loader resolves"
        )
    }

    @TestFactory
    @DisplayName("A shaded copy cannot shadow a shared host type, however the module artifact names it")
    fun sameNamedModuleCopiesDoNotShadowSharedHostTypes(): List<DynamicNode> =
        shadowRows.map { row ->
            DynamicTest.dynamicTest("shadowed ${row.displayName}") {
                val expected = hostLoader.loadClass(row.className)
                val actual = moduleLoaderA.loadClass(row.className)
                assertSame(
                    expected,
                    actual,
                    "${row.className} is present in the module artifact too; the host's copy must win"
                )
                assertNotSame(
                    moduleLoaderA,
                    actual.classLoader,
                    "${row.className} must not be defined by the module loader"
                )
            }
        }

    @Test
    @DisplayName("Parent-first is precedence, not invisibility: a module-only class under a shared prefix loads")
    fun parentFirstStillSeesAClassOnlyTheModuleCarries() {
        val loaded = moduleLoaderA.loadClass(PARENT_FIRST_ONLY_IN_MODULE_CLASS)
        assertSame(
            moduleLoaderA,
            loaded.classLoader,
            "a parent-first prefix orders the search; it does not hide the module's own classes"
        )
        assertEquals(MODULE_A_ORIGIN, originOf(loaded), "the module's copy is the only one that exists")
        assertFailsWith<ClassNotFoundException>(
            "the host genuinely does not carry $PARENT_FIRST_ONLY_IN_MODULE_CLASS, which is what makes " +
                "the assertion above meaningful"
        ) {
            hostLoader.loadClass(PARENT_FIRST_ONLY_IN_MODULE_CLASS)
        }
    }

    // =============================================================================================
    // 3. The SPI single-Class invariant -- the headline case
    // =============================================================================================

    @TestFactory
    @DisplayName("SPI identity: each of the eight allow-listed metabase.compat types is ONE Class object")
    fun serviceProviderInterfaceTypesAreLoadedExactlyOnce(): List<DynamicNode> =
        serviceProviderInterfaceTypes.map { type ->
            DynamicTest.dynamicTest("SPI ${type.name} resolves to the same Class on both sides") {
                assertSame(
                    type,
                    moduleLoaderA.loadClass(type.name),
                    "${type.name} loaded twice is the classic SPI failure: ServiceLoader would then find nothing"
                )
                assertSame(
                    type,
                    moduleLoaderB.loadClass(type.name),
                    "${type.name} must also be the host's type for a second, independent module"
                )
                assertNotSame(
                    moduleLoaderA,
                    moduleLoaderA.loadClass(type.name).classLoader,
                    "${type.name} must never be defined by a module loader"
                )
            }
        }

    @Test
    @DisplayName("Fixture honesty: the module artifact really does carry the shadow classes")
    fun theModuleArtifactContainsTheShadowEntries() {
        val expectedEntries = (shadowRows.map { it.className } + SYNTHETIC_SERVLET_CLASS)
            .map { className -> className.replace('.', '/') + ".class" }
        JarFile(moduleArtifactA.toFile()).use { jar ->
            expectedEntries.forEach { entry ->
                assertNotNull(
                    jar.getJarEntry(entry),
                    "$entry must be inside ${moduleArtifactA.fileName}, otherwise the delegation " +
                        "assertions above would pass for the trivial reason that there was nothing to shadow"
                )
            }
        }
    }

    // =============================================================================================
    // 4. One loader per artifact (AAP 0.9.1.3)
    // =============================================================================================

    @Test
    @DisplayName("One loader per artifact: two modules get their own child-first Class objects")
    fun eachArtifactGetsItsOwnLoaderAndItsOwnChildFirstClasses() {
        assertNotSame(moduleLoaderA, moduleLoaderB, "each artifact must have its own loader")
        childFirstRows.forEach { row ->
            val fromA = moduleLoaderA.loadClass(row.probeClass)
            val fromB = moduleLoaderB.loadClass(row.probeClass)
            assertNotSame(
                fromA,
                fromB,
                "a shared loader over several jars would merge two modules' private graphs and let one " +
                    "module's ${row.rulePrefix} version decide the other's behaviour"
            )
            assertSame(moduleLoaderA, fromA.classLoader, "${row.probeClass} for A must come from A's loader")
            assertSame(moduleLoaderB, fromB.classLoader, "${row.probeClass} for B must come from B's loader")
            assertEquals(MODULE_A_ORIGIN, originOf(fromA), "A must see its own copy of ${row.probeClass}")
            assertEquals(MODULE_B_ORIGIN, originOf(fromB), "B must see its own copy of ${row.probeClass}")
        }
    }

    @Test
    @DisplayName("One loader per artifact: neither loader can see the other artifact's classes")
    fun neitherModuleLoaderSeesTheOtherArtifactsClasses() {
        assertSame(
            moduleLoaderA,
            moduleLoaderA.loadClass(ONLY_IN_MODULE_A_CLASS).classLoader,
            "A must load its own exclusive class"
        )
        assertSame(
            moduleLoaderB,
            moduleLoaderB.loadClass(ONLY_IN_MODULE_B_CLASS).classLoader,
            "B must load its own exclusive class"
        )
        assertFailsWith<ClassNotFoundException>("B must not see A's classes") {
            moduleLoaderB.loadClass(ONLY_IN_MODULE_A_CLASS)
        }
        assertFailsWith<ClassNotFoundException>("A must not see B's classes") {
            moduleLoaderA.loadClass(ONLY_IN_MODULE_B_CLASS)
        }
    }

    @Test
    @DisplayName("One loader per artifact: the shared types stay shared, which is what keeps two modules interoperable")
    fun bothModuleLoadersAgreeOnEveryParentFirstType() {
        assertSame(
            ModuleHandler::class.java,
            moduleLoaderA.loadClass("metabase.compat.ModuleHandler"),
            "the SPI must be the host's type for A"
        )
        assertSame(
            ModuleHandler::class.java,
            moduleLoaderB.loadClass("metabase.compat.ModuleHandler"),
            "the SPI must be the host's type for B"
        )
        assertSame(
            IFn::class.java,
            moduleLoaderA.loadClass("clojure.lang.IFn"),
            "one Clojure runtime, however many module loaders are live"
        )
        assertSame(
            moduleLoaderA.loadClass("clojure.lang.IFn"),
            moduleLoaderB.loadClass("clojure.lang.IFn"),
            "isolation between modules must not fragment the host's runtime"
        )
        parentFirstRows.forEach { row ->
            assertSame(
                moduleLoaderA.loadClass(row.probeClass),
                moduleLoaderB.loadClass(row.probeClass),
                "${row.probeClass} is parent-first, so both loaders must agree on it"
            )
        }
    }

    // =============================================================================================
    // 5. The thread-context-classloader helper
    // =============================================================================================
    //
    // `loadClass` delegation alone does not cover this. AAP 0.4.4: "Spring's resource loading and the
    // Jakarta Validation provider lookup both consult the thread context classloader, and the request
    // thread arrives carrying the parent -- so a child-only Hibernate Validator or a child-only
    // application.properties would be invisible."

    @Test
    @DisplayName("TCCL: the module loader is installed for the block and the caller's loader restored after it")
    fun theContextClassLoaderIsInstalledAndRestored() {
        URLClassLoader("tccl-sentinel", emptyArray<URL>(), javaClass.classLoader).use { sentinel ->
            Thread.currentThread().contextClassLoader = sentinel
            val insideBlock = moduleLoaderA.withContextClassLoader { Thread.currentThread().contextClassLoader }
            assertSame(
                moduleLoaderA,
                insideBlock,
                "the module loader must be the TCCL for the duration of the block"
            )
            assertSame(
                sentinel,
                Thread.currentThread().contextClassLoader,
                "the loader the request thread arrived with must be restored, by identity"
            )
        }
    }

    @Test
    @DisplayName("TCCL: the helper returns the block's value unchanged")
    fun theContextClassLoaderHelperReturnsTheBlocksValue() {
        val handle = Any()
        assertSame(
            handle,
            moduleLoaderA.withContextClassLoader { handle },
            "the helper is how a module's handler is obtained and dispatched, so it must be transparent"
        )
        assertEquals(
            42,
            moduleLoaderA.withContextClassLoader { 21 * 2 },
            "the helper must be generic over the block's result type"
        )
    }

    @Test
    @DisplayName("TCCL: a throwing block still restores the previous loader, and the exception propagates unchanged")
    fun theContextClassLoaderIsRestoredWhenTheBlockThrows() {
        URLClassLoader("tccl-sentinel-throwing", emptyArray<URL>(), javaClass.classLoader).use { sentinel ->
            Thread.currentThread().contextClassLoader = sentinel
            val failure = IllegalStateException("dispatch failed inside the module")
            val thrown = assertFailsWith<IllegalStateException> {
                moduleLoaderA.withContextClassLoader<Unit> { throw failure }
            }
            assertSame(failure, thrown, "the helper must not wrap, replace or swallow the module's failure")
            assertSame(
                sentinel,
                Thread.currentThread().contextClassLoader,
                "restoration happens in a finally: this is the failure that otherwise appears only under " +
                    "load, on a thread nobody tested"
            )
        }
    }

    @Test
    @DisplayName("TCCL: a null previous loader -- the bootstrap loader -- is restored as null, not as a default")
    fun aNullContextClassLoaderIsRestoredAsNull() {
        Thread.currentThread().contextClassLoader = null
        val insideBlock = ModuleClassLoader.withContextClassLoader(moduleLoaderA) {
            Thread.currentThread().contextClassLoader
        }
        assertSame(moduleLoaderA, insideBlock, "the companion form must install the loader it is given")
        assertNull(
            Thread.currentThread().contextClassLoader,
            "null is a legitimate TCCL value meaning the bootstrap loader and must be restored as such"
        )
    }

    @Test
    @DisplayName("TCCL: nested installs unwind in order, so a module dispatching through another is safe")
    fun nestedContextClassLoaderInstallsUnwindInOrder() {
        URLClassLoader("tccl-sentinel-nested", emptyArray<URL>(), javaClass.classLoader).use { sentinel ->
            Thread.currentThread().contextClassLoader = sentinel
            val observed = mutableListOf<ClassLoader?>()
            moduleLoaderA.withContextClassLoader {
                observed += Thread.currentThread().contextClassLoader
                moduleLoaderB.withContextClassLoader {
                    observed += Thread.currentThread().contextClassLoader
                }
                observed += Thread.currentThread().contextClassLoader
            }
            observed += Thread.currentThread().contextClassLoader
            assertEquals(
                listOf<ClassLoader?>(moduleLoaderA, moduleLoaderB, moduleLoaderA, sentinel),
                observed,
                "each install must restore exactly what it displaced, in reverse order"
            )
        }
    }

    // =============================================================================================
    // 6. Resource delegation -- what class delegation cannot cover
    // =============================================================================================

    @Test
    @DisplayName("Resources: the module's own configuration wins, even though the host carries the same name")
    fun moduleOwnedResourcesResolveFromTheModuleArtifact() {
        val resource = assertNotNull(
            moduleLoaderA.getResource(BOOT_PROPERTIES_RESOURCE),
            "$BOOT_PROPERTIES_RESOURCE must be resolvable through the module loader"
        )
        assertEquals(
            "origin=$MODULE_A_ORIGIN",
            bodyOf(resource),
            "a host jar carrying the same name must not supply the module's configuration"
        )
        assertEquals(
            "origin=$HOST_ORIGIN",
            bodyOf(assertNotNull(hostLoader.getResource(BOOT_PROPERTIES_RESOURCE))),
            "the host's own copy must be unaffected, which is what makes the assertion above a precedence claim"
        )
    }

    @Test
    @DisplayName("Resources: service descriptors are offered module-first, with the host's still reachable")
    fun serviceDescriptorsAreEnumeratedModuleFirst() {
        val bodies = moduleLoaderA.getResources(MODULE_HANDLER_SERVICE_RESOURCE).toList().map(::bodyOf)
        assertEquals(
            "$MODULE_A_ORIGIN.ModuleHandlerProvider",
            bodies.firstOrNull(),
            "the module's provider descriptor must be offered first, which is how ServiceLoader finds it"
        )
        assertTrue(
            bodies.contains("$HOST_ORIGIN.HostModuleHandler"),
            "child-first ORDER, never child-only: the host's descriptors must stay reachable, found $bodies"
        )
    }

    @Test
    @DisplayName("Resources: a module-owned name the module does not carry falls back to the host")
    fun moduleOwnedResourceNamesFallBackToTheHost() {
        val resource = assertNotNull(
            moduleLoaderA.getResource(HOST_ONLY_SERVICE_RESOURCE),
            "a descriptor only the host carries must still resolve through the module loader"
        )
        assertEquals("$HOST_ORIGIN.HostOnlyProvider", bodyOf(resource), "the host's descriptor must be returned")
    }

    @Test
    @DisplayName("Resources: an unclaimed resource name keeps the JDK's parent-first order")
    fun unclaimedResourceNamesStayParentFirst() {
        val resource = assertNotNull(
            moduleLoaderA.getResource(UNCLAIMED_RESOURCE),
            "$UNCLAIMED_RESOURCE must be resolvable through the module loader"
        )
        assertEquals(
            HOST_ORIGIN,
            bodyOf(resource),
            "a resource the module does not OWN must resolve parent-first, even when the module has one"
        )
    }

    @Test
    @DisplayName("Resources: a Clojure namespace stays reachable while this loader is the TCCL")
    fun clojureNamespaceResourcesStayReachableFromTheHost() {
        // Clojure's own loading path resolves namespaces through the thread context classloader, so a
        // `.clj` under a parent-first package must come from the host while this loader is installed.
        val resource = assertNotNull(
            moduleLoaderA.getResource(CLOJURE_NAMESPACE_RESOURCE),
            "$CLOJURE_NAMESPACE_RESOURCE must be resolvable through the module loader"
        )
        assertEquals(
            HOST_ORIGIN,
            bodyOf(resource),
            "the retained runtime's namespaces must not be shadowed by a module copy"
        )
        val insideBlock = moduleLoaderA.withContextClassLoader {
            bodyOf(assertNotNull(Thread.currentThread().contextClassLoader.getResource(CLOJURE_NAMESPACE_RESOURCE)))
        }
        assertEquals(
            HOST_ORIGIN,
            insideBlock,
            "the same must hold through the TCCL, which is how the retained runtime looks a namespace up"
        )
    }

    // =============================================================================================
    // 7. Hygiene: the loader's own contract, and no collateral damage
    // =============================================================================================

    @Test
    @DisplayName("A loader built over a known jar reports exactly that one artifact")
    fun aLoaderBuiltOverAKnownJarExposesThatArtifact() {
        val artifactUrl = moduleArtifactA.toUri().toURL()
        assertEquals(artifactUrl, moduleLoaderA.resolveArtifactUrl(), "the artifact URL must be the one supplied")
        assertEquals(
            listOf(artifactUrl),
            moduleLoaderA.getURLs().toList(),
            "ONE artifact per loader: a loader over several jars is what AAP 0.9.1.3 forbids"
        )
        assertTrue(
            moduleLoaderA.artifactDescription.contains(artifactUrl.toExternalForm()),
            "the description must name the artifact, so a diagnostic is legible without a debugger"
        )
        assertTrue(
            moduleLoaderA.toString().contains(hostLoader.toString()),
            "toString must name the parent, which is the other half of any delegation diagnostic"
        )
    }

    @Test
    @DisplayName("Closing a module loader leaves the parent and every other loader intact")
    fun closingOneLoaderDoesNotDisturbTheParentOrItsSiblings() {
        val probe = childFirstRows.first().probeClass
        val throwaway = ModuleClassLoader(moduleArtifactB.toUri().toURL(), hostLoader)
        val fromThrowaway = throwaway.loadClass(probe)
        assertEquals(MODULE_B_ORIGIN, originOf(fromThrowaway), "the throwaway loader must serve its own artifact")
        throwaway.close()

        assertEquals(
            HOST_ORIGIN,
            originOf(hostLoader.loadClass(probe)),
            "closing a child must not close or corrupt the parent"
        )
        assertEquals(
            MODULE_A_ORIGIN,
            originOf(moduleLoaderA.loadClass(probe)),
            "closing one module's loader must not affect another module's"
        )
        assertSame(
            ModuleHandler::class.java,
            moduleLoaderA.loadClass("metabase.compat.ModuleHandler"),
            "the SPI must still be one type after a loader has been closed"
        )
    }

    @Test
    @DisplayName("Construction is lazy: naming a route prefix locates no jar and reads no manifest")
    fun constructingALoaderForARoutePrefixPerformsNoInputOutput() {
        // `RingEntryPoint.ringHandler` is evaluated while the route map is built -- including at
        // AOT-compile time, before the uberjar's embedded copy exists -- and the rollback arm
        // (-Dmb.bookmarks.impl=clojure) names the class without ever calling it. Construction must
        // therefore not fail, and must not resolve anything. Which of the two location legs would
        // eventually serve this prefix is asserted in module-verification, not here.
        val prefix = "/module-that-this-test-never-resolves"
        ModuleClassLoader.forRoutePrefix(prefix, hostLoader).use { lazyLoader ->
            assertTrue(
                lazyLoader.getURLs().isEmpty(),
                "no artifact may be added until the module is first used"
            )
            assertTrue(
                lazyLoader.artifactDescription.contains(prefix),
                "the description must name the route prefix while the jar is still unknown"
            )
            assertSame(
                ModuleHandler::class.java,
                lazyLoader.loadClass("metabase.compat.ModuleHandler"),
                "a parent-first type must resolve without the artifact being located at all"
            )
        }
    }

    // =============================================================================================
    // 8. Artifact integrity: located means validated (QA findings #7 and #9)
    // =============================================================================================
    //
    // These drive the PUBLIC locator -- `ModuleClassLoader.locateModuleArtifact` -- against a private
    // local Maven repository built per test, because the repository leg is the one a concurrent
    // `publishToMavenLocal` can rewrite underneath a reader and the one QA caught handing out a
    // half-written jar. The coordinate is read from the same `metabase/compat/modules.properties`
    // production reads, so these tests cannot drift from the manifest the compat jar ships.
    //
    // The synthetic artifacts use STORED (uncompressed) entries on purpose: flipping one byte of a
    // stored payload leaves the zip structure and the central directory valid while making the
    // entry's CRC wrong, which is exactly the shape of corruption that `ZipFile.getEntry` cannot see
    // and only a full inflate-and-close pass detects. That is the defect behind finding #7 -- a
    // bad-CRC entry that survived being copied out of an uberjar and then presented as "the artifact
    // declares no provider".

    @Test
    @DisplayName("A healthy published artifact is located as a validated private copy, cached per JVM")
    fun aHealthyPublishedArtifactIsLocatedAsAValidatedPrivateCopy(@TempDir repository: Path) {
        val coordinate = registeredBookmarkCoordinate()
        assertNoEmbeddedCopyOnThisClasspath(coordinate)
        val published = publishSyntheticModuleJar(repository, coordinate, healthyModuleJarEntries())

        val located = withLocalMavenRepository(repository) {
            ModuleClassLoader.locateModuleArtifact(BOOKMARK_ROUTE_PREFIX)
        }

        val copy = Path.of(located.toURI())
        assertNotEquals(
            published.toAbsolutePath(),
            copy.toAbsolutePath(),
            "the repository file itself must never be handed to a classloader: a publisher can rewrite " +
                "it after it was validated, which is the time-of-check/time-of-use gap in finding #9"
        )
        assertTrue(Files.isReadable(copy), "the private copy must be readable: $copy")
        assertContentEquals(
            Files.readAllBytes(published),
            Files.readAllBytes(copy),
            "the validated copy must hold exactly the published bytes"
        )
        JarFile(copy.toFile()).use { jar ->
            assertNotNull(
                jar.getJarEntry(MODULE_HANDLER_SERVICE_RESOURCE),
                "the copy must carry the provider descriptor the locator required"
            )
        }

        val again = withLocalMavenRepository(repository) {
            ModuleClassLoader.locateModuleArtifact(BOOKMARK_ROUTE_PREFIX)
        }
        assertEquals(
            located,
            again,
            "an unchanged artifact must be copied and read once per JVM, not once per call"
        )

        // Republishing the coordinate -- what the corruption message tells an operator to do -- must
        // be picked up by a live JVM rather than masked by the remembered verdict.
        publishSyntheticModuleJar(
            repository,
            coordinate,
            healthyModuleJarEntries() + mapOf("data/extra.txt" to "x".repeat(EXTRA_ENTRY_BYTES)),
        )
        val afterRepublish = withLocalMavenRepository(repository) {
            ModuleClassLoader.locateModuleArtifact(BOOKMARK_ROUTE_PREFIX)
        }
        assertNotEquals(
            located,
            afterRepublish,
            "a republished artifact must be revalidated: the cache key is the source's identity, not the coordinate"
        )
        assertContentEquals(
            Files.readAllBytes(published),
            Files.readAllBytes(Path.of(afterRepublish.toURI())),
            "the second copy must hold the republished bytes"
        )
    }

    @Test
    @DisplayName("A truncated published artifact is reported as corruption, not as a missing provider")
    fun aTruncatedPublishedArtifactIsReportedAsCorruption(@TempDir repository: Path) {
        val coordinate = registeredBookmarkCoordinate()
        val published = publishSyntheticModuleJar(repository, coordinate, healthyModuleJarEntries())
        val whole = Files.readAllBytes(published)
        // Half a jar: the central directory and the END record are written last, so this is exactly
        // what a reader sees while a publisher is still writing.
        Files.write(published, whole.copyOf(whole.size / 2))

        val failure = assertFailsWith<ModuleArtifactCorruptException> {
            withLocalMavenRepository(repository) {
                ModuleClassLoader.locateModuleArtifact(BOOKMARK_ROUTE_PREFIX)
            }
        }
        val message = assertNotNull(failure.message)
        assertTrue(
            message.contains("central directory"),
            "the message must say the archive structure could not be read: $message"
        )
        assertTrue(
            message.contains(coordinate.gav),
            "the message must name the coordinate so an operator knows what to republish: $message"
        )
        assertTrue(
            message.contains(published.toString()),
            "the message must name the location searched: $message"
        )
        assertTrue(
            message.contains("backend-publish"),
            "the message must name the recovery action: $message"
        )
        assertTrue(
            message.contains("NOT A MISSING PROVIDER"),
            "corruption reported as \"no provider\" is finding #7: it points at the module's provider " +
                "registration instead of at the bytes on disk. Message: $message"
        )
        assertTrue(
            message.contains("attempted 3 times"),
            "a permanently unusable artifact must say how many times it was re-read, so it is not read " +
                "as a publication caught in flight: $message"
        )
    }

    @Test
    @DisplayName("An artifact repaired while a reader is retrying resolves, without the reader failing")
    fun anArtifactRepairedWhileTheReaderRetriesResolves(@TempDir repository: Path) {
        // The residual window finding #9 cannot close: the FIRST publication of a coordinate is
        // Gradle's own in-place write, and a reader that arrives mid-write sees a file that is real,
        // incomplete, and complete a fraction of a second later. The reader is given a bounded retry
        // chain for exactly that, so a mount that coincides with a publication pauses instead of
        // failing. Timing here is deliberately loose: the repair lands after the first backoff and
        // well before the last, so the test does not depend on how fast this machine is.
        val coordinate = registeredBookmarkCoordinate()
        val published = publishSyntheticModuleJar(repository, coordinate, healthyModuleJarEntries())
        val healthy = Files.readAllBytes(published)
        Files.write(published, healthy.copyOf(healthy.size / 2))

        val repair = Thread {
            Thread.sleep(REPAIR_DELAY_MILLISECONDS)
            // Staged and moved, so the repair itself never presents a partial file: this test must
            // measure the locator's retry, not its own write.
            val staged = repository.resolve("staged-repair.jar")
            Files.write(staged, healthy)
            Files.move(staged, published, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
        repair.start()
        val located = try {
            withLocalMavenRepository(repository) {
                ModuleClassLoader.locateModuleArtifact(BOOKMARK_ROUTE_PREFIX)
            }
        } finally {
            repair.join()
        }

        assertContentEquals(
            healthy,
            Files.readAllBytes(Path.of(located.toURI())),
            "the copy handed to the classloader must be the REPAIRED artifact, read after the write " +
                "finished -- not the truncated bytes the first attempt saw"
        )
    }

    @Test
    @DisplayName("A bad-CRC entry is reported by name, which opening the archive alone cannot detect")
    fun aBadCrcEntryIsReportedByName(@TempDir repository: Path) {
        val coordinate = registeredBookmarkCoordinate()
        val published = publishSyntheticModuleJar(repository, coordinate, healthyModuleJarEntries())
        val raw = Files.readAllBytes(published)
        val markerAt = indexOf(raw, PAYLOAD_MARKER.toByteArray(StandardCharsets.UTF_8))
        assertTrue(markerAt >= 0, "the stored payload must appear verbatim in the jar for this test to corrupt it")
        raw[markerAt] = (raw[markerAt] + 1).toByte()
        Files.write(published, raw)

        // The premise: this damage is invisible to the cheap check. `ZipFile` parses the central
        // directory and finds every entry, including the descriptor -- so a locator that stopped
        // there would hand this jar to a classloader.
        JarFile(published.toFile()).use { jar ->
            assertNotNull(
                jar.getJarEntry(MODULE_HANDLER_SERVICE_RESOURCE),
                "the corrupted jar must still LOOK intact from its central directory"
            )
        }

        val failure = assertFailsWith<ModuleArtifactCorruptException> {
            withLocalMavenRepository(repository) {
                ModuleClassLoader.locateModuleArtifact(BOOKMARK_ROUTE_PREFIX)
            }
        }
        val message = assertNotNull(failure.message)
        assertTrue(
            message.contains(PAYLOAD_ENTRY),
            "the failing entry must be named, so the diagnosis points at the damage: $message"
        )
        assertTrue(
            message.contains("CRC"),
            "the underlying zip failure must be reported verbatim: $message"
        )
        assertTrue(
            failure.cause is ZipException,
            "the cause must be the zip failure itself rather than a re-wrapped summary"
        )
    }

    @Test
    @DisplayName("A readable artifact that declares no provider descriptor is reported as a packaging fault")
    fun aReadableArtifactWithoutTheProviderDescriptorIsReportedAsAPackagingFault(@TempDir repository: Path) {
        val coordinate = registeredBookmarkCoordinate()
        publishSyntheticModuleJar(
            repository,
            coordinate,
            mapOf(PAYLOAD_ENTRY to "$PAYLOAD_MARKER-no-descriptor"),
        )

        val failure = assertFailsWith<ModuleArtifactCorruptException> {
            withLocalMavenRepository(repository) {
                ModuleClassLoader.locateModuleArtifact(BOOKMARK_ROUTE_PREFIX)
            }
        }
        val message = assertNotNull(failure.message)
        assertTrue(
            message.contains(MODULE_HANDLER_SERVICE_RESOURCE),
            "the message must name the descriptor the artifact lacks: $message"
        )
        assertTrue(
            message.contains("packaging fault"),
            "a missing descriptor is a different fault from a bad write and must be said to be: $message"
        )
    }

    @Test
    @DisplayName("An artifact that is absent is still reported as absent, naming both location legs")
    fun anAbsentArtifactIsReportedAsAbsentRatherThanCorrupt(@TempDir repository: Path) {
        val coordinate = registeredBookmarkCoordinate()

        val failure = assertFailsWith<ModuleArtifactNotFoundException> {
            withLocalMavenRepository(repository) {
                ModuleClassLoader.locateModuleArtifact(BOOKMARK_ROUTE_PREFIX)
            }
        }
        val message = assertNotNull(failure.message)
        assertTrue(message.contains(coordinate.gav), "absence must name the coordinate too: $message")
        assertTrue(
            message.contains("META-INF/metabase-modules/"),
            "both legs must be named, embedded first: $message"
        )
        assertTrue(
            message.contains("Publish the module"),
            "absence and corruption have different remedies and must give different advice: $message"
        )
    }

    // =============================================================================================
    // 9. Artifact TRUST: intact is not the same as ours (QA finding S7-1)
    // =============================================================================================
    //
    // Region 8 establishes that a damaged artifact is refused. That is a different question from the
    // one QA asked, and answering it is not enough: QA built a structurally valid jar whose every CRC
    // was intact, put it at the coordinate `modules.properties` names, and watched `ServiceLoader`
    // instantiate the provider it declared -- static initialiser, constructor, `routePrefix`,
    // `operations`, `init` and `handle` all ran, and the tampered release answered HTTP 418 from
    // `qa.tamper.UnexpectedProvider`. A zip's CRCs are written by whoever wrote the zip, so no amount
    // of structural checking can distinguish "intact" from "ours".
    //
    // These tests drive the same public locator region 8 uses, and each one states which of the five
    // vectors QA proved it closes. The local-repository leg is exercised here because it is the one a
    // compat unit test can construct; the embedded-resource and nested-uberjar legs are exercised
    // against the real shaded artifact in `ModulePackagingTest`, which forks a JVM per classpath shape.

    @Test
    @DisplayName("An intact, CRC-clean artifact substituted at the registered coordinate is refused")
    fun anIntactArtifactSubstitutedAtTheCoordinateIsRefused(@TempDir repository: Path) {
        // Vector: same-GAV replacement in the local Maven repository. The digest recorded for this
        // key is the one the FIRST publication produced; the second is a different artifact.
        val coordinate = registeredBookmarkCoordinate()
        assertNoEmbeddedCopyOnThisClasspath(coordinate)
        publishSyntheticModuleJar(repository, coordinate, healthyModuleJarEntries())
        val substituted = republishWithoutTrusting(
            repository,
            coordinate,
            healthyModuleJarEntries() + mapOf("data/attacker.txt" to "attacker payload"),
        )

        // The premise, asserted rather than assumed: this jar is not damaged in any way region 8 can
        // see. Its central directory parses and every entry inflates to its recorded CRC, so the
        // structural and CRC passes both succeed and only the digest can refuse it.
        JarFile(substituted.toFile()).use { jar ->
            val entries = jar.entries().toList()
            assertTrue(entries.isNotEmpty(), "the substituted jar must be a readable archive")
            entries.forEach { entry ->
                jar.getInputStream(entry).use { stream -> stream.readBytes() }
            }
            assertNotNull(
                jar.getJarEntry(MODULE_HANDLER_SERVICE_RESOURCE),
                "the substituted jar must declare a provider descriptor, so it LOOKS mountable"
            )
        }

        val startedAt = System.nanoTime()
        val failure = assertFailsWith<ModuleArtifactUntrustedException> {
            withLocalMavenRepository(repository) {
                ModuleClassLoader.locateModuleArtifact(BOOKMARK_ROUTE_PREFIX)
            }
        }
        val elapsedMilliseconds = (System.nanoTime() - startedAt) / 1_000_000

        val message = assertNotNull(failure.message)
        assertTrue(
            message.contains("NOT THE ARTIFACT THIS BUILD PRODUCED"),
            "the refusal must say what is wrong -- these are intact bytes from elsewhere: $message"
        )
        assertTrue(
            message.contains("has not been loaded"),
            "the message must state that nothing from the artifact ran: $message"
        )
        assertTrue(
            message.contains(sha256Hex(substituted)),
            "the ACTUAL digest must be named, so an operator can identify the artifact on disk: $message"
        )
        assertTrue(
            message.contains(coordinate.gav),
            "the coordinate must be named: $message"
        )
        assertTrue(
            message.contains(substituted.toString()),
            "the location searched must be named: $message"
        )
        assertTrue(
            message.contains("backend-publish"),
            "the likeliest cause is two builds, so the republish command must be given: $message"
        )
        assertTrue(
            message.contains(".sha256"),
            "the message must point at the release sidecar for the case a republish does not fix: $message"
        )

        // Not retried, and this is a behavioural difference from corruption rather than a nicety: a
        // publication caught in flight is transient, intact-but-foreign bytes read the same way every
        // time. A retried failure would sleep through the whole backoff chain (250 ms + 1000 ms, see
        // RETRY_BACKOFF_MILLISECONDS in ModuleClassLoader.kt) and would say so in its message.
        assertFalse(
            message.contains("attempted"),
            "an untrusted artifact must not be reported as having been re-read: $message"
        )
        assertTrue(
            elapsedMilliseconds < UNTRUSTED_MUST_FAIL_WITHIN_MILLISECONDS,
            "the refusal must be immediate rather than retried: took $elapsedMilliseconds ms, and the " +
                "first two backoffs alone are ${UNTRUSTED_MUST_FAIL_WITHIN_MILLISECONDS} ms"
        )

        // And the module is genuinely unusable, not merely reported: the same call fails again, so no
        // remembered verdict from the trusted first publication is left standing.
        assertFailsWith<ModuleArtifactUntrustedException> {
            withLocalMavenRepository(repository) {
                ModuleClassLoader.locateModuleArtifact(BOOKMARK_ROUTE_PREFIX)
            }
        }
    }

    @Test
    @DisplayName("An artifact whose descriptor names an unexpected provider is refused as inert text")
    fun anArtifactDeclaringAnUnexpectedProviderIsRefused(@TempDir repository: Path) {
        // Vector: the payload QA actually executed -- a descriptor naming `qa.tamper.UnexpectedProvider`.
        // Staged with the digest deliberately RIGHT and the descriptor wrong, because that is the only
        // way to reach this pass: pass 3 would otherwise refuse the artifact one step earlier. It is
        // the state an attacker who also rewrote the digest record would engineer, and the state a
        // half-republished pair of jars produces, so it is worth a pass of its own.
        val coordinate = registeredBookmarkCoordinate()
        val rogue = republishWithoutTrusting(
            repository,
            coordinate,
            mapOf(
                MODULE_HANDLER_SERVICE_RESOURCE to "# repackaged\n$ROGUE_PROVIDER_CLASS\n",
                PAYLOAD_ENTRY to "$PAYLOAD_MARKER-rogue",
            ),
        )
        ModuleTrustAnchor.trustLiterally(
            BOOKMARK_MANIFEST_KEY,
            sha256Hex(rogue),
            listOf(SYNTHETIC_PROVIDER_CLASS),
        )

        val failure = assertFailsWith<ModuleArtifactUntrustedException> {
            withLocalMavenRepository(repository) {
                ModuleClassLoader.locateModuleArtifact(BOOKMARK_ROUTE_PREFIX)
            }
        }
        val message = assertNotNull(failure.message)
        assertTrue(
            message.contains(ROGUE_PROVIDER_CLASS),
            "the class the artifact declares must be named: $message"
        )
        assertTrue(
            message.contains(SYNTHETIC_PROVIDER_CLASS),
            "the class this build recorded must be named alongside it: $message"
        )
        assertTrue(
            message.contains("THE DECLARED CLASS HAS NOT BEEN LOADED"),
            "the message must state the one fact that makes this control worth having: $message"
        )
        assertTrue(
            message.contains("before any classloader was given this jar"),
            "the message must say WHY nothing ran -- the descriptor was read as text: $message"
        )

        // The proof that nothing from the artifact ran is structural rather than observational: the
        // name refused does not exist anywhere on this classpath, so had the locator handed the jar to
        // `ServiceLoader` the failure would have been a ClassNotFoundException from a load attempt
        // instead of this refusal. `RingEntryPointTest` makes the same point observationally, with a
        // real provider class whose static initialiser would have written a marker.
        assertNull(
            javaClass.classLoader.getResource("${ROGUE_PROVIDER_CLASS.replace('.', '/')}.class"),
            "this test's premise is that the rogue class is not loadable at all"
        )
    }

    @Test
    @DisplayName("A module with no trust record is refused rather than accepted for being readable")
    fun aModuleWithNoTrustRecordFailsClosed(@TempDir repository: Path) {
        // Vector: the pre-fix state itself. Before S7-1 an artifact was accepted on the strength of
        // being readable; the control has to fail closed when the expectation is MISSING, or deleting
        // one manifest line would turn it off. Staged through the override because that is the only
        // trust source a test can empty -- the production branch reaches the same `trustFor` refusal
        // when `<key>.provider` or `<key>.sha256` is absent from the generated manifests, and
        // [theShippedManifestsPinThisTreesModule] asserts the shipped pair is not in that state.
        val coordinate = registeredBookmarkCoordinate()
        publishSyntheticModuleJar(repository, coordinate, healthyModuleJarEntries())
        ModuleTrustAnchor.install(emptyMap())

        val failure = assertFailsWith<ModuleArtifactUntrustedException> {
            withLocalMavenRepository(repository) {
                ModuleClassLoader.locateModuleArtifact(BOOKMARK_ROUTE_PREFIX)
            }
        }
        val message = assertNotNull(failure.message)
        assertTrue(
            message.contains(BOOKMARK_MANIFEST_KEY),
            "the module refused must be named: $message"
        )
        assertTrue(
            message.contains("refused"),
            "an absent record must be reported as a refusal, not as an unchecked pass: $message"
        )
    }

    @Test
    @DisplayName("The shipped manifests pin this tree's module: provider and digest are both recorded")
    fun theShippedManifestsPinThisTreesModule() {
        // The other half of failing closed. Every negative test above installs an override, so none of
        // them would notice the generated manifests losing a record -- and losing one takes the
        // production path straight to the refusal above, which looks like a broken build rather than a
        // build that lost its trust manifest. This asserts the two Gradle tasks in
        // backend/clojure-compat/build.gradle.kts really did write both records for the one hosted
        // module, and that the digest is a well-formed SHA-256.
        val coordinate = registeredBookmarkCoordinate()
        val modules = loadTestClasspathProperties(MODULES_PROPERTIES_RESOURCE)
        val digests = loadTestClasspathProperties(MODULE_DIGESTS_RESOURCE)

        val provider = assertNotNull(
            modules.getProperty("$BOOKMARK_MANIFEST_KEY.provider"),
            "$MODULES_PROPERTIES_RESOURCE must record the provider `generateModulesProperties` read " +
                "out of the module's committed META-INF/services descriptor"
        )
        assertEquals(
            "metabase.bookmarks.BookmarksModule",
            provider,
            "the recorded provider must be the class backend/bookmarks' committed descriptor names " +
                "(AAP 0.5.1); a different value means the generator read the wrong file"
        )

        val digest = assertNotNull(
            digests.getProperty("$BOOKMARK_MANIFEST_KEY.sha256"),
            "$MODULE_DIGESTS_RESOURCE must record a digest for \"$BOOKMARK_MANIFEST_KEY\": it is " +
                "written by `generateModuleDigests` over :bookmarks:shadowJar's output"
        )
        assertEquals(
            SHA256_HEX_CHARACTERS,
            digest.length,
            "a digest that is not 64 hex characters cannot be compared against anything: \"$digest\""
        )
        assertTrue(
            digest.all { character -> character in "0123456789abcdef" },
            "the digest must be lower-case hex: \"$digest\""
        )
        assertTrue(
            modules.getProperty(BOOKMARK_MANIFEST_KEY)?.endsWith(":${coordinate.version}") == true,
            "the coordinate and the pin must describe one build: ${modules.getProperty(BOOKMARK_MANIFEST_KEY)}"
        )
    }

    @Test
    @DisplayName("The trust manifest read is this compat artifact's own copy, not the first on the classpath")
    fun theTrustManifestReadIsThisArtifactsOwnCopy() {
        // Vector: manifest-coordinate redirect. Before the fix the manifest was read with
        // `getResource`, which answers with whatever copy sits earliest on the classpath -- so a
        // planted copy could rewrite the coordinate and point the loader at an artifact of the
        // attacker's choosing. The reader now enumerates `getResources` and reads the copy that belongs
        // to `ModuleClassLoader`'s own code source.
        //
        // This JVM really does have more than one copy, and not by contrivance: `deps.edn` lists the
        // published `metabase.backend/clojure-compat` coordinate in its top-level `:deps`, so the
        // retained-Clojure classpath this Gradle task appends (`clojure -A:dev:test:ee:ee-dev -Spath`)
        // carries an OLDER compat jar whose manifest names an OLDER version of the module. That is why
        // the reader ignores foreign copies with a warning rather than counting them: counting would
        // refuse every mount in this suite, while anchoring makes a planted copy inert.
        //
        // What this test can and cannot show, stated rather than implied: it asserts the SELECTION
        // RULE -- the value used is the one in compat's own copy, whatever else is visible -- against a
        // classpath that genuinely holds a differing copy. It does not control the enumeration order,
        // so it cannot by itself prove the rule beats a copy planted EARLIER than compat's own; that
        // ordering is constructed deliberately in `ModulePackagingTest`, which forks a JVM per
        // classpath shape and can put the planted copy first.
        val copies = javaClass.classLoader.getResources(MODULES_PROPERTIES_RESOURCE).toList()
        assertTrue(copies.isNotEmpty(), "the generated manifest must be on the test classpath")

        val selected = assertNotNull(
            ModuleClassLoader.readModuleCoordinates()[BOOKMARK_MANIFEST_KEY],
            "the reader must resolve the one hosted module"
        )
        val ownCopyValue = assertNotNull(
            copies.firstOrNull { url -> url.protocol == "file" && !url.path.endsWith(".jar") }
                ?.let { url ->
                    Properties().also { properties -> url.openStream().use(properties::load) }
                }
                ?.getProperty(BOOKMARK_MANIFEST_KEY),
            "this Gradle test runtime resolves compat from exploded directories, so exactly one copy " +
                "is expected to sit outside a jar: ${copies.joinToString()}"
        )
        assertEquals(
            ownCopyValue,
            selected,
            "the coordinate used must come from this build's own manifest copy, whatever else is on " +
                "the classpath. Copies visible: ${copies.joinToString()}"
        )

        val foreignValues = copies
            .filter { url -> url.path.endsWith(".jar") || url.protocol == "jar" }
            .mapNotNull { url ->
                Properties().also { properties -> url.openStream().use(properties::load) }
                    .getProperty(BOOKMARK_MANIFEST_KEY)
            }
            .filter { value -> value != ownCopyValue }
        // Not a precondition of the test -- it passes either way -- but when a differing copy IS
        // present the assertion above is discriminating rather than tautological, and saying so keeps
        // the next reader from assuming it always is.
        if (foreignValues.isNotEmpty()) {
            assertFalse(
                selected in foreignValues,
                "a differing copy is visible on this classpath and must not have been used: $foreignValues"
            )
        }
    }

    // =============================================================================================
    // 10. Reclaiming the private copies an abnormal termination stranded (QA finding #3)
    // =============================================================================================
    //
    // `createPrivateCopy` registers `deleteOnExit`, which runs on an orderly exit and cannot run on
    // `kill -9` or a cgroup OOM kill -- so every killed JVM stranded a 26 MB copy that nothing would
    // ever remove (QA measured three orphans, ~78 MB, and 130 MB across five copies). The sweep added
    // for that finding reclaims them on the next start.
    //
    // EVERY case below drives `ModuleClassLoader.sweepStalePrivateCopies` against a directory the test
    // created and planted itself, and NONE of them touches `java.io.tmpdir`. That is a hard
    // requirement rather than tidiness: the host temporary directory is shared with other processes
    // and other agents, and a test that swept it could delete a file it knows nothing about. The
    // production entry point declines to sweep at all while a `ModuleTrustAnchor` override is
    // installed, which is the state every locate-driving test in this suite creates, and
    // [consumeTheOnceGateSoNoTestCanSweepTheSharedTemporaryDirectory] additionally spends this JVM's
    // single sweep on a directory of this class's own, so nothing later in the run can reach it.
    //
    // The policy is never restated here: the staleness threshold comes from
    // `ModuleClassLoader.stalePrivateCopyMinimumAge()` and the file-name prefix from
    // `ModuleClassLoader.privateCopyPrefix()`, so a test cannot pass against a threshold or a name
    // production does not use.

    @Test
    @DisplayName("Sweep: a private copy no process holds, older than the threshold, is reclaimed with its bytes counted")
    fun aStalePrivateCopyIsReclaimedWithItsBytesCounted(@TempDir directory: Path) {
        val olderCopy = plantPrivateCopy(directory, "boot-one", STALE_COPY_BYTES, Duration.ofHours(6))
        val newerCopy = plantPrivateCopy(directory, "boot-two", STALE_COPY_BYTES * 2, Duration.ofHours(2))

        val report = sweep(directory)

        assertFalse(Files.exists(olderCopy), "an orphan nobody holds must be reclaimed: $olderCopy")
        assertFalse(Files.exists(newerCopy), "an orphan nobody holds must be reclaimed: $newerCopy")
        assertEquals(2, report.examined, "both planted copies must have been examined: ${report.summary}")
        assertEquals(2, report.reclaimed, "both planted copies must have been reclaimed: ${report.summary}")
        assertEquals(
            (STALE_COPY_BYTES * 3).toLong(),
            report.bytesReclaimed,
            "the reclaimed bytes must be the sum of the two files' sizes: ${report.summary}"
        )
        assertEquals(0, report.failed, "nothing here can fail: ${report.summary}")
        assertTrue(
            report.summary.contains("${report.bytesReclaimed}") && report.summary.contains("$directory"),
            "the one line an operator reads must name the bytes and the directory, or a silent " +
                "reclamation of 78 MB is indistinguishable from a broken sweep: ${report.summary}"
        )
    }

    @Test
    @DisplayName("Sweep: a copy younger than the threshold is left alone -- that window is a sibling JVM's boot")
    fun aPrivateCopyYoungerThanTheThresholdIsLeftAlone(@TempDir directory: Path) {
        val threshold = ModuleClassLoader.stalePrivateCopyMinimumAge()
        // A copy a sibling JVM created seconds ago and has not opened yet, and one just short of the
        // threshold. Unlinking either is not an inconvenience to that JVM: it is a
        // ModuleArtifactNotFoundException naming a path its operator cannot explain.
        val justCreated = plantPrivateCopy(directory, "sibling-creating", STALE_COPY_BYTES, Duration.ZERO)
        val almostStale = plantPrivateCopy(
            directory,
            "sibling-running",
            STALE_COPY_BYTES,
            threshold.minus(Duration.ofMinutes(5)),
        )

        val report = sweep(directory)

        assertTrue(Files.exists(justCreated), "a copy created seconds ago must survive: $justCreated")
        assertTrue(Files.exists(almostStale), "a copy inside the threshold must survive: $almostStale")
        assertEquals(0, report.reclaimed, "nothing may be reclaimed here: ${report.summary}")
        assertEquals(2, report.retainedRecent, "both must be retained as too recent: ${report.summary}")
    }

    @Test
    @DisplayName("Sweep: the threshold is exclusive -- a copy exactly at the cutoff is retained")
    fun theStalenessCutoffIsExclusive(@TempDir directory: Path) {
        val cutoff = Instant.now().minus(Duration.ofHours(3))
        val exactlyAtCutoff = plantPrivateCopyAt(directory, "exactly-at-cutoff", cutoff)
        val oneSecondOlder = plantPrivateCopyAt(directory, "one-second-older", cutoff.minusSeconds(1))

        val report = ModuleClassLoader.sweepStalePrivateCopies(
            directory = directory,
            staleBefore = cutoff,
            ownedSince = Instant.now(),
            retain = emptySet(),
            holders = { emptySet() },
        )

        assertTrue(
            Files.exists(exactlyAtCutoff),
            "the cutoff must be exclusive, so a copy modified exactly at it survives: $exactlyAtCutoff"
        )
        assertFalse(Files.exists(oneSecondOlder), "a copy older than the cutoff is reclaimed: $oneSecondOlder")
        assertEquals(1, report.reclaimed, "exactly one file is older than the cutoff: ${report.summary}")
        assertEquals(1, report.retainedRecent, "the boundary file is retained: ${report.summary}")
    }

    @TestFactory
    @DisplayName("Sweep: a name the locator does not write is never removed, however old it is")
    fun aFileWithoutThePrivateCopyPrefixIsNeverRemoved(@TempDir directory: Path): List<DynamicNode> {
        val prefix = ModuleClassLoader.privateCopyPrefix()
        val foreignNames = listOf(
            "another-agent-workspace.jar" to "a file belonging to something else entirely",
            "${prefix.dropLast(1)}.jar" to "a near miss: the prefix without its trailing separator",
            "not-a-$prefix-copy.jar" to "the prefix present but not at the start of the name",
            "junit-upload-8613709.tmp" to "the kind of temporary file a test harness leaves",
        )
        val planted = foreignNames.associate { (name, _) ->
            name to plantForeignFile(directory, name, Duration.ofDays(2))
        }

        val report = sweep(directory)

        return foreignNames.map { (name, why) ->
            DynamicTest.dynamicTest("$name -- $why") {
                assertTrue(
                    Files.exists(planted.getValue(name)),
                    "the sweep must act only on names the locator itself writes; $name survived? no: " +
                        report.summary
                )
            }
        } + DynamicTest.dynamicTest("none of them is even examined") {
            assertEquals(
                0,
                report.examined,
                "a name outside the prefix must not be examined at all: ${report.summary}"
            )
            assertEquals(0, report.reclaimed, "nothing may be reclaimed: ${report.summary}")
        }
    }

    @Test
    @DisplayName("Sweep: a directory or a symbolic link carrying the prefix is neither followed nor removed")
    fun aDirectoryOrSymbolicLinkCarryingThePrefixIsNeverRemoved(@TempDir workspace: Path) {
        val directory = Files.createDirectory(workspace.resolve("sweep-me"))
        val prefix = ModuleClassLoader.privateCopyPrefix()
        // A directory whose NAME matches, holding a file that also matches: proof that there is no
        // recursion and that `deleteIfExists` is never asked to remove a directory.
        val matchingDirectory = Files.createDirectory(directory.resolve("${prefix}stale-directory"))
        val nestedCopy = plantPrivateCopy(matchingDirectory, "nested", STALE_COPY_BYTES, Duration.ofDays(1))
        // A symbolic link whose name matches, pointing OUTSIDE the swept directory. Following it would
        // reclaim a file the sweep was never given.
        val linkTarget = plantForeignFile(workspace, "link-target.jar", Duration.ofDays(1))
        val matchingLink = Files.createSymbolicLink(directory.resolve("${prefix}link.jar"), linkTarget)
        Files.setLastModifiedTime(
            matchingDirectory,
            FileTime.from(Instant.now().minus(Duration.ofDays(1))),
        )

        val report = sweep(directory)

        assertTrue(Files.isDirectory(matchingDirectory), "a directory is never removed: $matchingDirectory")
        assertTrue(Files.exists(nestedCopy), "there is no recursion, so a nested copy survives: $nestedCopy")
        assertTrue(
            Files.exists(matchingLink, LinkOption.NOFOLLOW_LINKS),
            "a symbolic link is not a regular file and must survive: $matchingLink"
        )
        assertTrue(Files.exists(linkTarget), "a link must never be followed to its target: $linkTarget")
        assertEquals(0, report.reclaimed, "nothing here is a private copy: ${report.summary}")
        assertEquals(
            2,
            report.retainedNotRegular,
            "the directory and the link must both be retained as non-regular: ${report.summary}"
        )
    }

    @Test
    @DisplayName("Sweep: a copy this JVM validated is retained however old it is")
    fun aCopyThisJvmOwnsIsRetainedHoweverOldItIs(@TempDir directory: Path) {
        val ownCopy = plantPrivateCopy(directory, "this-jvm", STALE_COPY_BYTES, Duration.ofHours(9))
        val orphan = plantPrivateCopy(directory, "dead-jvm", STALE_COPY_BYTES, Duration.ofHours(9))

        val report = sweep(directory, retain = setOf(ownCopy))

        assertTrue(
            Files.exists(ownCopy),
            "the artifact this JVM's classes are loading from must never be a candidate: $ownCopy"
        )
        assertFalse(Files.exists(orphan), "the orphan beside it must still be reclaimed: $orphan")
        assertEquals(1, report.reclaimed, "exactly the orphan: ${report.summary}")
    }

    @Test
    @DisplayName("Sweep: a copy created during this JVM's lifetime is retained even past the threshold")
    fun aCopyCreatedDuringThisJvmsLifetimeIsRetained(@TempDir directory: Path) {
        val madeByThisJvm = plantPrivateCopy(directory, "made-after-start", STALE_COPY_BYTES, Duration.ofHours(4))
        val madeBeforeThisJvm = plantPrivateCopy(directory, "made-before-start", STALE_COPY_BYTES, Duration.ofHours(9))

        // "This JVM started six hours ago": a copy modified four hours ago is past the staleness
        // threshold and is still this JVM's own, which is the case a long-running instance produces.
        val report = ModuleClassLoader.sweepStalePrivateCopies(
            directory = directory,
            staleBefore = Instant.now().minus(ModuleClassLoader.stalePrivateCopyMinimumAge()),
            ownedSince = Instant.now().minus(Duration.ofHours(6)),
            retain = emptySet(),
            holders = { emptySet() },
        )

        assertTrue(Files.exists(madeByThisJvm), "a copy this JVM could have made must survive: $madeByThisJvm")
        assertFalse(Files.exists(madeBeforeThisJvm), "a copy predating this JVM is an orphan: $madeBeforeThisJvm")
        assertEquals(1, report.reclaimed, "exactly the older one: ${report.summary}")
        assertEquals(1, report.retainedRecent, "the younger one is retained as this JVM's: ${report.summary}")
    }

    @Test
    @DisplayName("Sweep: a copy a live process holds open is retained, however far past the threshold")
    fun aCopyALiveProcessHoldsOpenIsRetained(@TempDir directory: Path) {
        // QA's own inventory is this case: of six copies in /tmp, the one 69 minutes old -- already
        // past the threshold -- belonged to a running instance and was held open by it, while five
        // older ones were held by nobody.
        val heldOpen = plantPrivateCopy(directory, "running-instance", STALE_COPY_BYTES, Duration.ofHours(5))
        val orphan = plantPrivateCopy(directory, "killed-instance", STALE_COPY_BYTES, Duration.ofHours(5))

        val report = sweep(directory, holders = { setOf(heldOpen.toAbsolutePath().normalize()) })

        assertTrue(Files.exists(heldOpen), "a copy a live process holds open must survive: $heldOpen")
        assertFalse(Files.exists(orphan), "the copy nobody holds is reclaimed: $orphan")
        assertTrue(report.holderProbeAvailable, "the probe answered here: ${report.summary}")
        assertEquals(1, report.retainedInUse, "the held copy is retained as in use: ${report.summary}")
        assertEquals(1, report.reclaimed, "exactly the orphan: ${report.summary}")
    }

    @Test
    @DisplayName("Sweep: an unavailable holder probe means 'cannot tell', so age alone decides")
    fun anUnavailableHolderProbeFallsBackToAgeAlone(@TempDir directory: Path) {
        val orphan = plantPrivateCopy(directory, "orphan", STALE_COPY_BYTES, Duration.ofHours(8))
        val recent = plantPrivateCopy(directory, "recent", STALE_COPY_BYTES, Duration.ZERO)

        // No /proc, or a non-root user that sees only its own processes: `null`, never an empty set.
        val report = sweep(directory, holders = { null })

        assertFalse(Files.exists(orphan), "with no probe, the age rule still reclaims an orphan: $orphan")
        assertTrue(Files.exists(recent), "and still protects a recent copy: $recent")
        assertFalse(
            report.holderProbeAvailable,
            "the report must say the probe could not answer rather than implying nobody held anything: " +
                report.summary
        )
    }

    @TestFactory
    @DisplayName("Sweep: a failing holder probe is 'cannot tell' too, and never propagates")
    fun aFailingHolderProbeDoesNotPropagate(@TempDir workspace: Path): List<DynamicNode> {
        val failures: List<Pair<String, () -> Set<Path>?>> = listOf(
            "IOException -- /proc unreadable" to { throw IOException("simulated /proc failure") },
            "RuntimeException -- a broken probe" to { throw IllegalStateException("simulated probe defect") },
        )
        return failures.mapIndexed { index, (name, probe) ->
            DynamicTest.dynamicTest(name) {
                val directory = Files.createDirectory(workspace.resolve("probe-failure-$index"))
                val orphan = plantPrivateCopy(directory, "orphan", STALE_COPY_BYTES, Duration.ofHours(8))

                val report = sweep(directory, holders = probe)

                assertFalse(Files.exists(orphan), "the age rule must still reclaim the orphan: $orphan")
                assertFalse(report.holderProbeAvailable, "a failed probe is 'cannot tell': ${report.summary}")
                assertEquals(0, report.failed, "the probe's failure is not the file's: ${report.summary}")
            }
        }
    }

    @TestFactory
    @DisplayName("Sweep: a directory it cannot walk is reported, never thrown -- a boot must not fail on hygiene")
    fun aDirectoryThatCannotBeWalkedIsReportedRatherThanThrown(@TempDir workspace: Path): List<DynamicNode> = listOf(
        DynamicTest.dynamicTest("a directory that does not exist") {
            val absent = workspace.resolve("no-such-directory")

            val report = sweep(absent)

            assertEquals(absent, report.directory, "the report must name the directory it was given")
            assertEquals(0, report.examined, "there is nothing to examine: ${report.summary}")
            assertEquals(0, report.failed, "an unwalkable directory is not a per-file failure: ${report.summary}")
        },
        DynamicTest.dynamicTest("a path that is a regular file rather than a directory") {
            val notADirectory = plantForeignFile(workspace, "a-regular-file.txt", Duration.ZERO)

            val report = sweep(notADirectory)

            assertEquals(0, report.examined, "there is nothing to examine: ${report.summary}")
            assertEquals(0, report.failed, "the NotDirectoryException is caught, not counted: ${report.summary}")
            assertTrue(Files.exists(notADirectory), "and the file itself is untouched: $notADirectory")
        },
        DynamicTest.dynamicTest("a directory this process may not list") {
            val unreadable = Files.createDirectory(workspace.resolve("unreadable"))
            val hidden = plantPrivateCopy(unreadable, "invisible", STALE_COPY_BYTES, Duration.ofHours(8))
            unreadable.toFile().setReadable(false, false)
            // Running as root -- which every container in this build's CI does -- no directory is
            // unlistable, so both outcomes are asserted rather than one being assumed. Either way the
            // property the boot depends on is the same: the sweep returns a report instead of raising.
            val listable = Files.isReadable(unreadable)
            try {
                val report = sweep(unreadable)

                assertEquals(0, report.failed, "an unlistable directory is not a per-file failure: ${report.summary}")
                if (listable) {
                    assertEquals(1, report.reclaimed, "a listable directory sweeps normally: ${report.summary}")
                } else {
                    assertEquals(0, report.examined, "an unlistable directory yields an empty report: ${report.summary}")
                    assertEquals(0, report.reclaimed, "and reclaims nothing: ${report.summary}")
                }
            } finally {
                // Restored so `@TempDir` can remove the tree whichever branch ran.
                unreadable.toFile().setReadable(true, false)
                Files.deleteIfExists(hidden)
            }
        },
    )

    @Test
    @DisplayName("Sweep: only the directory it was given -- a sibling directory is never walked")
    fun theSweepNeverLooksOutsideTheDirectoryItWasGiven(@TempDir workspace: Path) {
        val swept = Files.createDirectory(workspace.resolve("swept"))
        val untouched = Files.createDirectory(workspace.resolve("untouched"))
        val inside = plantPrivateCopy(swept, "inside", STALE_COPY_BYTES, Duration.ofHours(8))
        val outside = plantPrivateCopy(untouched, "outside", STALE_COPY_BYTES, Duration.ofHours(8))

        val report = sweep(swept)

        assertFalse(Files.exists(inside), "the copy in the swept directory is reclaimed: $inside")
        assertTrue(Files.exists(outside), "a copy in any other directory is not even seen: $outside")
        assertEquals(1, report.examined, "exactly one entry was examined: ${report.summary}")
    }

    @Test
    @DisplayName("Sweep: the once-per-JVM gate lets at most one sweep through, whoever asks")
    fun theOnceGateLetsAtMostOneSweepThrough() {
        // Two independent claims, and the branch is the point rather than a weakness: the gate is
        // JVM-wide, so whether THIS class was the one that spent it depends on what else ran in this
        // Gradle test JVM first. Both outcomes are fully asserted, and in either case the invariant
        // -- at most one walk, ever -- holds.
        if (gateOutcome != null) {
            val report = assertNotNull(gateOutcome)
            assertEquals(gateDirectory, report.directory, "the gate must have swept the directory it was given")
            assertEquals(1, report.reclaimed, "the orphan planted before the gate call must be gone: ${report.summary}")
            assertFalse(
                Files.exists(assertNotNull(gateOrphan)),
                "the gate's own sweep must have reclaimed the planted orphan"
            )
        } else {
            assertTrue(
                Files.exists(assertNotNull(gateOrphan)),
                "the gate had already been spent by something else in this JVM, so nothing may have " +
                    "been swept on this class's behalf"
            )
        }

        // Whatever happened above, the gate is now closed and a further call walks nothing.
        val planted = plantPrivateCopy(gateDirectory, "after-the-gate", STALE_COPY_BYTES, Duration.ofHours(8))
        val second = ModuleClassLoader.sweepStalePrivateCopiesOnce(gateDirectory)
        val third = ModuleClassLoader.sweepStalePrivateCopiesOnce(gateDirectory)

        assertNull(second, "the second call through the gate must report nothing, because it must not sweep")
        assertNull(third, "and so must every call after it")
        assertTrue(
            Files.exists(planted),
            "a closed gate must not walk the directory: an orphan planted after it survives -- $planted"
        )
    }

    // ---- Region 8 helpers -----------------------------------------------------------------------

    /** `group:artifact:version` for the one module this tree publishes, as the manifest states it. */
    private class RegisteredCoordinate(val group: String, val artifact: String, val version: String) {
        val gav: String get() = "$group:$artifact:$version"
        val jarFileName: String get() = "$artifact-$version.jar"
    }

    /**
     * Reads the bookmarks coordinate out of the generated manifest on this test's own classpath.
     *
     * Deliberately NOT hard-coded: the version is a hash of this tree's sources (AAP 0.6.3), so a
     * literal here would be stale on the next edit, and reading the same resource production reads
     * keeps the test honest about what the compat jar actually ships.
     */
    private fun registeredBookmarkCoordinate(): RegisteredCoordinate {
        val resource = assertNotNull(
            javaClass.classLoader.getResource(MODULES_PROPERTIES_RESOURCE),
            "$MODULES_PROPERTIES_RESOURCE must be on the test classpath: it is generated into the " +
                "compat jar and is how production locates a module"
        )
        val properties = Properties()
        resource.openStream().use(properties::load)
        val raw = assertNotNull(
            properties.getProperty(BOOKMARK_MANIFEST_KEY),
            "$MODULES_PROPERTIES_RESOURCE must register the \"$BOOKMARK_MANIFEST_KEY\" key"
        )
        val parts = raw.split(':')
        assertEquals(3, parts.size, "a manifest value must be group:artifact:version, not \"$raw\"")
        return RegisteredCoordinate(parts[0], parts[1], parts[2])
    }

    /**
     * Fails loudly if an embedded copy is on this classpath.
     *
     * The locator checks the embedded leg FIRST, so an embedded copy would make every assertion in
     * this region test the wrong leg while still passing. Asserting the premise is cheaper than
     * discovering that later.
     */
    private fun assertNoEmbeddedCopyOnThisClasspath(coordinate: RegisteredCoordinate) {
        assertNull(
            javaClass.classLoader.getResource("META-INF/metabase-modules/${coordinate.jarFileName}"),
            "this region drives the local-repository leg, so no embedded copy may be on the test classpath"
        )
    }

    /** The entries a healthy module artifact must have for the locator to accept it. */
    private fun healthyModuleJarEntries(): Map<String, String> = mapOf(
        MODULE_HANDLER_SERVICE_RESOURCE to "$SYNTHETIC_PROVIDER_CLASS\n",
        PAYLOAD_ENTRY to "$PAYLOAD_MARKER-${"y".repeat(PAYLOAD_ENTRY_BYTES)}",
    )

    /**
     * Writes a synthetic artifact into standard Maven layout under [repositoryRoot], and trusts it.
     *
     * Trusting it is not a convenience: since QA finding S7-1 the locator refuses any artifact whose
     * SHA-256 is not the one `metabase/compat/module-digests.properties` records, and that generated
     * digest belongs to the real shaded bookmarks jar -- which `clojure-compat` neither depends on nor
     * may depend on (AAP 0.4.1, 0.6.1). Every artifact this class publishes is therefore untrusted by
     * construction, and without an override every test in region 8 would fail on the digest instead of
     * on the property it exists to measure.
     *
     * What is installed is exact and derived, never asserted:
     *  - the digest is computed by `ModuleTrustAnchor.trust` from the bytes just written, so a test
     *    cannot pass by naming a digest it also invented; and
     *  - the provider list is parsed out of the descriptor this call is writing, so an artifact that
     *    declares an unexpected provider is still refused (see the mismatch test below), because the
     *    override describes what was published rather than blessing whatever turns up.
     *
     * Tests that then DAMAGE the file on disk stay honest: the locator's passes run structural, then
     * CRC, then digest (`ModuleClassLoader.validateArtifact`), so truncation and a flipped payload byte
     * are still reported as corruption -- they never reach the digest comparison. A test that wants the
     * digest to be the failing pass must republish with a matching descriptor and then repack, which is
     * exactly what [republishWithoutTrusting] is for.
     *
     * @param trustPublishedBytes false to write the artifact and deliberately LEAVE the previously
     *        installed trust in place, which is how an intact-but-substituted artifact is staged.
     */
    private fun publishSyntheticModuleJar(
        repositoryRoot: Path,
        coordinate: RegisteredCoordinate,
        entries: Map<String, String>,
        trustPublishedBytes: Boolean = true,
    ): Path {
        val jar = writeSyntheticModuleJar(repositoryRoot, coordinate, entries)
        if (trustPublishedBytes) {
            ModuleTrustAnchor.trust(BOOKMARK_MANIFEST_KEY, jar, declaredProvidersIn(entries))
        }
        return jar
    }

    /**
     * Publishes [entries] over an existing coordinate WITHOUT updating the installed trust.
     *
     * The substitution QA proved: an artifact that is structurally valid, whose every CRC is intact,
     * and which sits at the coordinate the manifest names -- but is not the artifact the shipped
     * `clojure-compat` recorded a digest for.
     */
    private fun republishWithoutTrusting(
        repositoryRoot: Path,
        coordinate: RegisteredCoordinate,
        entries: Map<String, String>,
    ): Path = writeSyntheticModuleJar(repositoryRoot, coordinate, entries)

    /**
     * The provider classes a descriptor body declares, in order, by the `ServiceLoader` rules.
     *
     * Mirrors what the locator reads out of the zip, so the override cannot describe a different list
     * from the one the artifact carries. An artifact with no descriptor at all is trusted for the
     * provider this class's healthy artifacts declare, so the missing-descriptor test still fails on
     * the descriptor -- the pass it is about -- rather than one pass later.
     */
    private fun declaredProvidersIn(entries: Map<String, String>): List<String> {
        val body = entries[MODULE_HANDLER_SERVICE_RESOURCE] ?: return listOf(SYNTHETIC_PROVIDER_CLASS)
        return body.lineSequence()
            .map { line -> line.substringBefore('#').trim() }
            .filter(String::isNotEmpty)
            .toList()
    }

    /** Writes the jar itself; trust is a separate decision, made by the two callers above. */
    private fun writeSyntheticModuleJar(
        repositoryRoot: Path,
        coordinate: RegisteredCoordinate,
        entries: Map<String, String>,
    ): Path {
        var directory = repositoryRoot
        coordinate.group.split('.').forEach { segment -> directory = directory.resolve(segment) }
        directory = directory.resolve(coordinate.artifact).resolve(coordinate.version)
        Files.createDirectories(directory)
        val jar = directory.resolve(coordinate.jarFileName)
        // STORED, so the payload appears verbatim and one flipped byte breaks the CRC and nothing
        // else. A DEFLATED entry would break the inflate stream instead, which is a different and
        // less interesting failure.
        JarOutputStream(Files.newOutputStream(jar), Manifest()).use { stream ->
            entries.forEach { (name, body) ->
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
        return jar
    }

    /**
     * Runs [block] with `maven.repo.local` pointed at [root], restoring the previous value.
     *
     * The property is process-wide, which is why it is restored in a `finally` and why nothing in
     * this class configures parallel test execution.
     */
    private fun <T> withLocalMavenRepository(root: Path, block: () -> T): T {
        val previous = System.getProperty(MAVEN_REPO_LOCAL_PROPERTY)
        System.setProperty(MAVEN_REPO_LOCAL_PROPERTY, root.toString())
        return try {
            block()
        } finally {
            if (previous == null) {
                System.clearProperty(MAVEN_REPO_LOCAL_PROPERTY)
            } else {
                System.setProperty(MAVEN_REPO_LOCAL_PROPERTY, previous)
            }
        }
    }

    // ---- Region 9 helpers -----------------------------------------------------------------------

    /**
     * Lower-case hex SHA-256 of [file], computed independently of the production helper.
     *
     * Deliberately its own implementation rather than a call into `ModuleArtifactLocator.sha256Hex`:
     * these tests assert that the locator's message names the digest of the file on disk, and reusing
     * the locator's own arithmetic to check its own arithmetic would assert nothing.
     */
    private fun sha256Hex(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))
        return digest.joinToString("") { byte -> "%02x".format(byte) }
    }

    // ---- Region 10 helpers ----------------------------------------------------------------------

    /**
     * Runs the production sweep worker over [directory] under the PRODUCTION staleness threshold.
     *
     * The threshold and the file-name prefix are read from `ModuleClassLoader` rather than restated,
     * so no case here can pass against a policy production does not apply. What the caller states is
     * only what a test must control: the clock (as the `staleBefore` cutoff the threshold produces),
     * this JVM's boundary, the retained set and the live-holder probe.
     *
     * `ownedSince` is "now", which is the strictest possible reading of "created during this JVM's
     * lifetime": every planted file is back-dated, so this parameter cannot mask an age-rule defect.
     */
    private fun sweep(
        directory: Path,
        retain: Set<Path> = emptySet(),
        holders: () -> Set<Path>? = { emptySet() },
    ): PrivateCopySweepReport =
        ModuleClassLoader.sweepStalePrivateCopies(
            directory = directory,
            staleBefore = Instant.now().minus(ModuleClassLoader.stalePrivateCopyMinimumAge()),
            ownedSince = Instant.now(),
            retain = retain,
            holders = holders,
        )

    /**
     * Plants a file named the way `createPrivateCopy` names a private copy, back-dated by [age].
     *
     * The name is `<prefix><artifact>-<version>-<marker>.jar`, which is the shape production writes
     * (`Files.createTempFile("metabase-module-bookmarks-<version>-", ".jar")`), so a case cannot pass
     * against a name the locator would never produce. The body is [bytes] zero bytes: the sweep reads
     * the SIZE from the file's attributes and never opens it, which is deliberate -- a copy stranded
     * by a kill is frequently truncated, and refusing to reclaim one because it is not a valid jar
     * would defeat the purpose.
     */
    private fun plantPrivateCopy(directory: Path, marker: String, bytes: Int, age: Duration): Path =
        plantPrivateCopyAt(directory, marker, Instant.now().minus(age), bytes)

    /** As [plantPrivateCopy], with the modification time stated outright rather than as an age. */
    private fun plantPrivateCopyAt(
        directory: Path,
        marker: String,
        modified: Instant,
        bytes: Int = STALE_COPY_BYTES,
    ): Path {
        val name = "${ModuleClassLoader.privateCopyPrefix()}$PLANTED_COORDINATE-$marker.jar"
        val file = Files.write(directory.resolve(name), ByteArray(bytes))
        Files.setLastModifiedTime(file, FileTime.from(modified))
        return file
    }

    /** Plants a file the sweep must never recognise, whatever its age. */
    private fun plantForeignFile(directory: Path, name: String, age: Duration): Path {
        val file = Files.write(
            directory.resolve(name),
            FOREIGN_FILE_BODY.toByteArray(StandardCharsets.UTF_8),
        )
        Files.setLastModifiedTime(file, FileTime.from(Instant.now().minus(age)))
        return file
    }

    /** Loads a generated `.properties` resource from this test's own classpath. */
    private fun loadTestClasspathProperties(resourceName: String): Properties {
        val resource = assertNotNull(
            javaClass.classLoader.getResource(resourceName),
            "$resourceName must be on the test classpath: it is generated into the compat jar and " +
                "attached to this source set by backend/clojure-compat/build.gradle.kts"
        )
        return Properties().also { properties -> resource.openStream().use(properties::load) }
    }

    /** First index of [needle] in [haystack], or -1. */
    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (start in 0..(haystack.size - needle.size)) {
            for (offset in needle.indices) {
                if (haystack[start + offset] != needle[offset]) {
                    continue@outer
                }
            }
            return start
        }
        return -1
    }

    private companion object {

        /** Origin markers, one per synthetic artifact; the whole point is that they differ. */
        const val HOST_ORIGIN = "host"
        const val MODULE_A_ORIGIN = "module-a"
        const val MODULE_B_ORIGIN = "module-b"

        /** The static accessor every generated probe exposes. */
        const val PROBE_ORIGIN_METHOD = "origin"

        /** A child-first package class that only the host artifact carries. */
        const val ONLY_IN_HOST_CLASS = "org.springframework.web.servlet.OnlyInHostArtifact"

        /** Child-first package classes exclusive to one module artifact, for the isolation assertions. */
        const val ONLY_IN_MODULE_A_CLASS = "org.springframework.web.servlet.OnlyInModuleArtifactA"
        const val ONLY_IN_MODULE_B_CLASS = "org.springframework.web.servlet.OnlyInModuleArtifactB"

        /** A parent-first package class only module A carries: precedence is not invisibility. */
        const val PARENT_FIRST_ONLY_IN_MODULE_CLASS = "clojure.lang.OnlyInModuleArtifact"

        /**
         * The conflict C-11 probe: a name the retained classpath genuinely occupies with Jetty EE9's
         * Servlet 5.0 API, so the child-first row is asserted against a real host type.
         */
        const val SYNTHETIC_SERVLET_CLASS = "jakarta.servlet.Servlet"

        /** Module-owned resources, per the loader's resource table. */
        const val BOOT_PROPERTIES_RESOURCE = "application.properties"
        const val MODULE_HANDLER_SERVICE_RESOURCE = "META-INF/services/metabase.compat.ModuleHandler"
        const val HOST_ONLY_SERVICE_RESOURCE = "META-INF/services/metabase.compat.HostOnlyService"

        /** A resource no row claims, so the JDK's parent-first order must apply. */
        const val UNCLAIMED_RESOURCE = "metabase-module-probe/shared-resource.txt"

        /** A Clojure namespace resource, which must keep resolving from the host. */
        const val CLOJURE_NAMESPACE_RESOURCE = "clojure/module_probe_namespace.clj"

        // ---- Region 8: artifact integrity -------------------------------------------------------

        /** The route prefix the one published module claims; `RingEntryPoint` resolves by this. */
        const val BOOKMARK_ROUTE_PREFIX = "/bookmark"

        /** The manifest key for that prefix -- the prefix without its leading slash. */
        const val BOOKMARK_MANIFEST_KEY = "bookmark"

        /** The generated manifest that names each module's coordinate (AAP 0.6.3). */
        const val MODULES_PROPERTIES_RESOURCE = "metabase/compat/modules.properties"

        /** Honoured by the locator before `~/.m2/repository`, and by the Gradle publication. */
        const val MAVEN_REPO_LOCAL_PROPERTY = "maven.repo.local"

        /** The generated manifest that pins each module's SHA-256 (QA finding S7-1). */
        const val MODULE_DIGESTS_RESOURCE = "metabase/compat/module-digests.properties"

        /** The provider a healthy synthetic artifact declares; it is never loaded, only compared. */
        const val SYNTHETIC_PROVIDER_CLASS = "metabase.bookmarks.SyntheticModule"

        /**
         * The provider an ATTACKER's artifact declares, in the substitution QA demonstrated.
         *
         * `qa.tamper.UnexpectedProvider` is the class QA's own tampered release answered HTTP 418
         * from; the name is reused here so the test reads against the finding. Nothing in this tree
         * defines it, which is part of the assertion: the locator must refuse the artifact by reading
         * the descriptor as text, so a class that does not exist is never looked up.
         */
        const val ROGUE_PROVIDER_CLASS = "qa.tamper.UnexpectedProvider"

        /** A stored entry the corruption tests damage; it is not the descriptor, on purpose. */
        const val PAYLOAD_ENTRY = "data/payload.txt"

        /** Appears verbatim in a STORED entry, so a test can find the payload in the raw jar. */
        const val PAYLOAD_MARKER = "METABASE-MODULE-PAYLOAD-MARKER"

        /** Big enough that the truncation test's half-jar cannot accidentally still be a valid zip. */
        const val PAYLOAD_ENTRY_BYTES = 4096

        /** Makes a republished artifact a different SIZE, so its identity differs whatever the clock did. */
        const val EXTRA_ENTRY_BYTES = 2048

        /**
         * When the repair lands in the retry test: after the locator's first 250 ms backoff and far
         * short of the second, so the third attempt succeeds on any machine.
         */
        const val REPAIR_DELAY_MILLISECONDS = 400L

        // ---- Region 9: artifact trust -----------------------------------------------------------

        /**
         * The wall-clock budget an untrusted artifact must be refused inside.
         *
         * Set to the locator's first two retry backoffs (250 ms + 1000 ms, `RETRY_BACKOFF_MILLISECONDS`
         * in ModuleClassLoader.kt): a retried refusal cannot come in under this, and the work actually
         * done -- copying a few kilobytes and hashing them -- is three orders of magnitude below it, so
         * the margin is enormous in the direction that matters and the test discriminates the one thing
         * it is about.
         */
        const val UNTRUSTED_MUST_FAIL_WITHIN_MILLISECONDS = 1_250L

        /** Characters in a hex SHA-256, which is the shape a recorded digest must have. */
        const val SHA256_HEX_CHARACTERS = 64

        // ---- Region 10: stale private-copy reclamation -------------------------------------------

        /**
         * Bytes in a planted private copy. Small on purpose: the sweep reads the size from the file's
         * attributes and never opens the file, so a realistic 26 MB would cost the suite 26 MB per
         * case and prove nothing extra. The byte accounting is asserted against this figure, so it
         * must not be zero.
         */
        const val STALE_COPY_BYTES = 4096

        /**
         * The artifact-and-version segment production puts between the prefix and the random suffix
         * (`metabase-module-bookmarks-<version>-<random>.jar`), so a planted name has the shape the
         * locator writes rather than merely the right prefix.
         */
        const val PLANTED_COORDINATE = "bookmarks-0.0.0-planted"

        /** A body for a file the sweep must never recognise: its content is irrelevant, its name is not. */
        const val FOREIGN_FILE_BODY = "not a metabase module private copy"
    }
}
