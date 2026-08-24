/*
 * backend/module-verification/build.gradle.kts
 *
 * The `:module-verification` subproject of the Kotlin/JVM bookmarks pilot.
 *
 * WHAT THIS MODULE IS FOR
 * ----------------------------------------------------------------------------------------------
 * This project has NO production code. It exists for exactly one reason, stated by AAP §0.4.1:
 *
 *   "Tests that must exercise the shaded, child-loaded artifact cannot live in `backend/bookmarks`:
 *    a test source set there compiles against the module's own output and resolves Spring from
 *    Gradle's parent-loaded configurations, so it would pass while proving nothing about the
 *    packaged artifact. This module's test runtime classpath is the retained-Clojure classpath plus
 *    `clojure-compat` plus the shaded jar, and deliberately excludes the bookmarks main output and
 *    its unshaded dependencies."
 *
 * AAP §0.9.1.2 adds that `:module-verification:test` is the ONLY place `RingEntryPoint`'s real job --
 * discovering and child-loading a shaded artifact -- is exercised, "and the absence of the module's
 * own output is what makes the exercise real."
 *
 * Therefore: this module's classpath IS its purpose, and its classpath composition is an assertion,
 * not a convenience. Every other file in the pilot can be judged on what it does; this one is judged
 * on what it EXCLUDES. The exclusions below are enforced by an executable gate
 * (`verifyTestRuntimeClasspath`) wired into both `check` and `test`, because a green run over a
 * permissive classpath is worse than a red one: it retires four AAP §0.10 gates -- SQL semantic
 * identity (§0.7.1), packaging completeness (§0.4.4), cross-endpoint parity (§0.9.1.2) and the
 * differential full-response comparison (§0.10.2) -- without measuring any of them.
 *
 * The four test classes this module hosts (package `metabase.verification`):
 *   - BookmarkCrossEndpointTest   the 3 API assertions that drive another module's endpoint (§0.5.1)
 *   - BookmarksUnionQueryTest     the golden-dataset SQL comparison of AAP §0.7.1, on all 3 engines
 *   - ModulePackagingTest         keyed discovery + child-loader isolation over shaded provider jars
 *   - BookmarkDifferentialResponseTest  the differential full-response harness of AAP §0.10.2
 *
 * The fourth is a path AAP §0.5.1 does not enumerate -- §0.10.2 and §0.10.3 mandate the harness and
 * name no file for it -- and it is hosted HERE for the same reason as the other three: it runs the
 * retained Clojure implementation and the SHADED module artifact side by side in one JVM, which is
 * only possible on a classpath that carries the retained-Clojure tree AND the shaded jar AND NOT the
 * bookmarks main output. A copy of it under `:bookmarks:test` would compile against the module's own
 * classes and resolve Spring from Gradle's parent-loaded configurations, so it would compare the
 * retained implementation against something the pilot does not ship.
 *
 * STANDARDS THIS FILE IS HELD TO
 * ----------------------------------------------------------------------------------------------
 * `review_rules` reports "No user rules provided", so NO user-specified rule governs this file and
 * none is invented here. The binding constraints in their place are:
 *   - AAP §0.9.2 MUST-NOTs: nothing here modifies `permissions`, `session`, `users`, `app-db` core,
 *     the query processor, the driver system or any other content-type module; nothing touches
 *     `frontend/`; NO JDBC driver is declared, overridden or shadowed (the drivers arrive from
 *     `deps.edn` via `clojure -Spath` at the versions already pinned); no app-DB schema or migration
 *     history is touched.
 *   - AAP §0.2.4 "No schema authority": this script never enables, configures or permits DDL
 *     generation. Liquibase owns the schema and creates the tables through the Metabase test
 *     harness's `:db` initialization step. There is no Exposed `SchemaUtils` hook and no JPA here.
 *   - AAP §0.2.4 "Additive build": Gradle sits beside tools.deps. This file adds, removes and
 *     re-versions nothing in `deps.edn`, and restates no version `deps.edn` already pins.
 *
 * CONVENTIONS ARE INHERITED, NOT RESTATED
 * ----------------------------------------------------------------------------------------------
 * `backend/settings.gradle.kts` declares `mavenCentral()` and nothing else (Clojars is deliberately
 * absent project-wide, AAP §0.6.1) and sets `RepositoriesMode.FAIL_ON_PROJECT_REPOS` -- so there is
 * deliberately NO `repositories { }` block in this file; adding one fails the build.
 * `backend/build.gradle.kts` supplies `group`, the content-derived `version` (AAP §0.6.3), the
 * Kotlin/Detekt plugins and toolchain, the Kotlin `strictly("2.3.20")` constraints, and the
 * `tasks.withType<Test>` conventions. `backend/gradle.properties` supplies the daemon JVM args and
 * deliberately leaves the configuration cache off (the root build hashes sources and shells out to
 * the Clojure CLI at configuration time) -- so nothing here enables it either.
 *
 * Two inherited settings ARE restated below, deliberately and idempotently: `useJUnitPlatform()` and
 * `failOnNoDiscoveredTests`. They are the difference between "the gate ran" and "the gate silently
 * passed", and this is the one project where that difference retires AAP §0.10 gates. Every other
 * root convention is consumed as-is.
 */

import java.io.File
import java.time.Duration
import java.util.jar.JarFile
import org.gradle.api.Task
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.file.Directory
import org.gradle.api.file.FileCollection
import org.gradle.api.file.RegularFile
import org.gradle.api.file.SourceDirectorySet
import org.gradle.api.provider.Provider
import org.gradle.api.publish.maven.tasks.AbstractPublishToMaven
import org.gradle.api.publish.maven.tasks.GenerateMavenPom
import org.gradle.api.publish.tasks.GenerateModuleMetadata
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.bundling.AbstractArchiveTask
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.language.base.plugins.LifecycleBasePlugin
import org.gradle.process.CommandLineArgumentProvider

// ==================================================================================================
// 0. Fixed contract values. These are correctness requirements, not configuration knobs, so they are
//    constants rather than overridable properties.
// ==================================================================================================

/**
 * The retained-Clojure alias set whose classpath this module's tests run against.
 *
 * All four aliases are required (AAP §0.9.1.2, verified against `deps.edn`):
 *   :dev     -> extra-paths test, test_resources, dev/src, dev/resources, .clj-kondo/src, .clj-kondo/test
 *   :test    -> extra-path  test_config
 *   :ee      -> extra-path  enterprise/backend/src  -- the enterprise `check-allowed-content`
 *               implementation (enterprise/backend/src/metabase_enterprise/library/validation.clj) is
 *               the behaviour the collection-create path must match (AAP §0.7.5), so :ee is REQUIRED
 *   :ee-dev  -> extra-path  enterprise/backend/test
 */
val retainedClojureAliases = "dev:test:ee:ee-dev"

/**
 * The alias set whose combined `:jvm-opts` the test JVM inherits verbatim.
 *
 * AAP §0.9.1.2 is explicit that copying `:test`'s eight properties is NOT sufficient: `:dev`
 * additionally fixes `-Duser.timezone=UTC`, `-Dfile.encoding=UTF-8`, `-Duser.language=en`,
 * `-Duser.country=US` and the Log4j 2 context selector / `tools.logging` factory -- and timezone,
 * encoding and locale are exactly what the timestamp and error-body parity of AAP §0.10.2 measures.
 * Order matters: `:dev` first, then `:test`, so the later `-D` wins where the two overlap
 * (e.g. `mb.run.mode` becomes `test`). Authority stays with `deps.edn`; nothing is restated here.
 */
val jvmOptionAliases = "dev:test"

/** System property through which the tests receive the shaded module artifact (AAP §0.4.4). */
val shadedJarProperty = "mb.backend.bookmarks.shaded.jar"

/** System property through which the tests receive a stable directory for captured SQL. */
val artifactsDirProperty = "mb.backend.verification.artifacts.dir"

/**
 * Properties forwarded from the Gradle invocation into the test JVM.
 *   mb.db.type / mb.db.connection.uri -- the engine matrix. AAP §0.9.1.2 and `deps.edn:987-1017`
 *       confirm the `:db` engine aliases select an engine through JVM PROPERTIES, not environment
 *       variables. The two values are forwarded, never hardcoded, and no connection string or
 *       credential is written into this file: the authoritative local-development URIs are the ones
 *       `deps.edn`'s own `:db/postgres-latest` and `:db/mysql-latest` aliases already carry, and
 *       `backend/README.md` documents the commands that pair with them. H2 needs no override at all
 *       -- `-Dmb.db.in.memory=true` already arrives from `:test`. MariaDB is treated as MySQL
 *       throughout (AAP §0.4.2), which is also how `deps.edn`'s `:db/mariadb-*` aliases behave.
 *   maven.repo.local -- `ModuleClassLoader` honours it before `~/.m2/repository` (AAP §0.6.3), so the
 *       shaded-jar-by-coordinate leg of ModulePackagingTest must see the same repository Gradle
 *       published into.
 *   mb.bookmarks.impl -- the rollback switch of AAP §0.5.2, so the differential baseline leg can be
 *       driven from the same task without editing this file.
 */
val forwardedSystemProperties = listOf(
    "mb.db.type",
    "mb.db.connection.uri",
    "maven.repo.local",
    "mb.bookmarks.impl",
)

// ==================================================================================================
// 1. Repository root. `clojure -Spath` emits the `:paths`/`:extra-paths` entries as RELATIVE paths
//    (verified: "dev/src", "test", "test_config", "enterprise/backend/src", "src", "resources", ...),
//    and they are relative to the directory holding `deps.edn` -- the repository root, which is the
//    PARENT of this Gradle build's root (`backend/`). Resolving them against the Gradle project
//    directory instead would silently drop the Metabase `src` and `test` trees and leave the harness
//    unloadable, so the location is asserted rather than assumed.
// ==================================================================================================

val repoRootDir: File = rootProject.layout.projectDirectory.asFile.parentFile
    ?: error("Cannot determine the repository root: ${rootProject.layout.projectDirectory} has no parent.")

require(File(repoRootDir, "deps.edn").isFile) {
    "Expected the Metabase repository root (the directory containing deps.edn) at " +
        "'$repoRootDir', i.e. the parent of the Gradle root project '${rootProject.projectDir}'. " +
        "The retained-Clojure classpath of AAP §0.4.1 cannot be composed without it."
}

// ==================================================================================================
// 2. Plugins. The Kotlin JVM plugin is applied ONLY because a Kotlin test source set has to compile.
//
//    Deliberately NOT applied here:
//      - `maven-publish`               this module publishes nothing (see section 4)
//      - the Shadow plugin             this module consumes a shaded artifact, it never produces one
//      - the Kotlin `spring`/all-open  there are no Spring components in this project, and there is
//                                      no Spring artifact on its classpath either (section 5)
//
//    Application is conditional rather than a `plugins { }` block so that this file is correct
//    whichever way `backend/build.gradle.kts` supplies its conventions: if the root already applied
//    the plugin to every subproject (via `subprojects { }` or a convention plugin -- both of which
//    run before this script is evaluated) this is a no-op; if the root only declared the plugin
//    `apply false`, this applies it at the root's pinned version. Because there is no `plugins { }`
//    block, Gradle generates no type-safe accessors for this script, so extensions are reached
//    through `extensions.getByType` / `configure` and configurations by name below. That is a
//    deliberate trade of syntax sugar for robustness against the root build's shape.
// ==================================================================================================

val kotlinJvmPluginId = "org.jetbrains.kotlin.jvm"
if (!plugins.hasPlugin(kotlinJvmPluginId)) {
    apply(plugin = kotlinJvmPluginId)
}

val sourceSetContainer = extensions.getByType<SourceSetContainer>()

// ==================================================================================================
// 3. No main source set. AAP §0.4.1: this project has no production code, and a future contributor
//    who adds `src/main/kotlin` here must find it inert rather than discover that verification code
//    quietly became shipped code. Java, Kotlin and resource source directories are all emptied.
// ==================================================================================================

val mainSourceSet = sourceSetContainer.getByName("main")
mainSourceSet.java.setSrcDirs(emptyList<Any>())
mainSourceSet.resources.setSrcDirs(emptyList<Any>())
(mainSourceSet.extensions.findByName("kotlin") as SourceDirectorySet?)?.setSrcDirs(emptyList<Any>())

// The conventional test layout is kept: src/test/kotlin, package `metabase.verification`.

// ==================================================================================================
// 4. No publication. Nothing in this project is consumed by anything: it is not on the tools.deps
//    classpath, it is not embedded in the uberjar, and it has no main output to publish. If the root
//    build applies `maven-publish` to all subprojects, a root-level `publishToMavenLocal` -- which
//    AAP §0.6.3 makes a prerequisite of every documented entry point -- must not attempt to publish
//    a test-only module. Disabling by task type (rather than clearing publications) also covers
//    publications the root registers after this script is evaluated.
// ==================================================================================================

tasks.withType<AbstractPublishToMaven>().configureEach {
    enabled = false
    doFirst { logger.lifecycle("Skipping ${path}: :module-verification publishes nothing (AAP §0.4.1).") }
}
tasks.withType<GenerateModuleMetadata>().configureEach { enabled = false }
tasks.withType<GenerateMavenPom>().configureEach { enabled = false }

// ==================================================================================================
// 5. Dependencies -- and the far longer list of what is deliberately absent.
// ==================================================================================================

/**
 * Resolves a library from `backend/gradle/libs.versions.toml`. No literal version string appears
 * anywhere in this file; the catalog is the single authority (AAP §0.6.1).
 *
 * The catalog is consulted through the `VersionCatalogsExtension` API rather than a generated
 * type-safe accessor for two reasons: this script has no `plugins { }` block (section 2), and a
 * missing accessor is a script COMPILATION failure that would take the whole `backend/` build down,
 * whereas a missing alias here produces an actionable message naming the alias to add. Candidate
 * spellings are tried because Gradle normalises `-`/`_`/`.` in accessors but `findLibrary` matches
 * the alias as written.
 */
fun catalogLibrary(vararg aliases: String): Provider<out org.gradle.api.artifacts.MinimalExternalModuleDependency> {
    val catalogs = extensions.getByType<VersionCatalogsExtension>()
    val libs = catalogs.find("libs").orElseThrow {
        GradleException(
            "Version catalog 'libs' not found. backend/settings.gradle.kts must declare the catalog " +
                "at backend/gradle/libs.versions.toml (AAP §0.5.1)."
        )
    }
    for (alias in aliases) {
        val found = libs.findLibrary(alias)
        if (found.isPresent) return found.get()
    }
    throw GradleException(
        "None of the version-catalog aliases ${aliases.toList()} exist in backend/gradle/libs.versions.toml. " +
            "Add '${aliases.first()}' there -- versions are pinned in the catalog and never in a build script " +
            "(AAP §0.6.1). Available library aliases: ${libs.libraryAliases}"
    )
}

dependencies {
    // The JUnit Platform + kotlin-test artifacts. AAP §0.5.1 requires the JUnit Platform be selected
    // explicitly; the root build does that with `useJUnitPlatform()` (restated in section 9).
    addProvider("testImplementation", catalogLibrary("kotlin-test-junit5", "kotlinTestJunit5", "kotlin-test-junit-5"))

    // `metabase.compat.**` must be PARENT-visible. AAP §0.4.4 delegates that package parent-first,
    // and both sides of the seam must resolve `metabase.compat.ModuleHandler` to the SAME `Class`
    // object -- the classic SPI failure ModuleClassLoaderTest exists to catch is the interface being
    // loaded twice. `clojure-compat` declares Clojure `compileOnly`, so this project dependency does
    // not drag Clojure in; Clojure arrives from `clojure -Spath` (section 6, element 1) at the
    // version `deps.edn:147` pins. It also brings kotlin-stdlib 2.3.20 (declared `api` in compat),
    // which is correct and load-bearing: `kotlin.**` delegates parent-first, one Kotlin runtime
    // across two loaders (AAP §0.4.4, §0.6.2).
    "testImplementation"(project(":clojure-compat"))

    // `org.clojure:clojure`, COMPILE-TIME ONLY -- and the distinction between the compile and
    // runtime classpaths is the whole content of this declaration. It mirrors
    // `backend/clojure-compat/build.gradle.kts`, which declares the same coordinate `compileOnly`
    // for the same reason; Gradle deliberately does not extend a `compileOnly` dependency into a
    // consumer, so without this line `clojure.lang` is absent from THIS project's test COMPILE
    // classpath even though `clojure-compat` is on it.
    //
    // AAP §0.5.2's TEST-ONLY allow-list names `backend/module-verification` explicitly as a
    // permitted Clojure caller, and it has to be: the verification classes drive the retained
    // harness (`mt/user-http-request`, `initialize-if-needed!`, `bookmarks-for-user`, the
    // `test_bridge.clj` callbacks) over `clojure.lang.IFn` -- `metabase.compat.ClojureRuntime.fn`
    // returns one, so a test cannot so much as call it without the type -- and they subclass
    // `clojure.lang.AFn` to hand Kotlin bodies to the bridge's `do-with-*` wrappers, since a
    // Kotlin body reaches a callback-taking Clojure function only as an `AFn`. Those are TYPES in
    // a Kotlin source file, so they must resolve when `compileTestKotlin` runs -- and
    // `Test.classpath` in section 9 is a RUNTIME classpath the Kotlin compiler never sees. Without
    // this, the whole `metabase.verification` source set fails to compile with
    // "Cannot access class 'clojure.lang.IFn'".
    //
    // `testCompileOnly` rather than `testImplementation` because the runtime story is already
    // correct and must not change, and nothing the omission list below protects is weakened:
    //   * `testCompileOnly` is not extended by `testRuntimeClasspath`, so the gate in section 8
    //     sees exactly the same test RUNTIME classpath as before -- one Clojure, 1.12.3, arriving
    //     from `clojure -Spath` (`deps.edn:147`) as element 1 of the composed classpath. That is
    //     what the omission of a `testImplementation` Clojure was guarding, and it still holds.
    //   * this project publishes nothing (section 4), so no POM can carry it.
    //   * it is a version-catalog reference (`clojure = 1.12.3`, the same value `deps.edn` pins),
    //     so it restates no version and can drift from neither authority (AAP §0.6.1).
    // The distinction that matters is compile-visibility versus runtime-presence; only the latter
    // was ever the constraint.
    addProvider("testCompileOnly", catalogLibrary("clojure", "orgClojure", "org-clojure"))

    // ------------------------------------------------------------------------------------------
    // NOTHING ELSE IS DECLARED, AND EACH OMISSION BELOW IS LOAD-BEARING. The gate in section 8
    // fails the build if any of them reappears, whether declared here or dragged in transitively.
    //
    //  * `org.springframework:spring-test` (and any other Spring artifact). AAP §0.6.1 lists
    //    spring-test 7.0.8 as "Test-only", but it belongs to `backend/bookmarks`' unit tests.
    //    Declaring it HERE would put `spring-core` on this module's test runtime classpath -- i.e.
    //    on `ModuleClassLoader`'s PARENT -- and defeat precisely the isolation ModulePackagingTest
    //    measures ("neither loader can see the other's classes"). Its absence is deliberate. Do not
    //    "fix" it: if a verification test needs Spring types, it must reach them through the child
    //    loader over the shaded artifact, which is the thing under test.
    //
    //  * Exposed, Jackson (2 or 3), Jakarta Servlet, Jakarta Validation, Hibernate Validator.
    //    Every one of these belongs INSIDE the shaded jar and must be visible only to the child
    //    loader (AAP §0.4.4). Declaring one here would reproduce the C-11 servlet collision inside
    //    the very test meant to prove it is avoided.
    //
    //  * Toucan 2, HoneySQL, next.jdbc, Liquibase, and every JDBC driver. These arrive from
    //    `deps.edn` through `clojure -Spath` at the versions already pinned. AAP §0.9.2 forbids
    //    modifying or replacing any JDBC driver jar, and declaring any of them here would create a
    //    second, divergent version on the same classpath.
    //
    //  * `org.clojure:clojure` on any configuration that reaches a RUNTIME classpath -- so not
    //    `testImplementation` and not `testRuntimeOnly`. Same reason as the entry above: the one and
    //    only Clojure arrives from `clojure -Spath` (`deps.edn:147`), and a second copy here would be
    //    a divergent version on the same classpath. The `testCompileOnly` declaration above is the
    //    permitted form and is not an exception to this: it grants compile-visibility without
    //    contributing an artifact to any runtime classpath.
    //
    //  * `project(":bookmarks")`, in ANY configuration -- not `implementation`, not
    //    `testImplementation`, not `compileOnly`, not `testRuntimeOnly`. AAP §0.4.1: this module runs
    //    "against the shaded artifact, never against module output". A project dependency would put
    //    the module's main output AND its unshaded dependency graph on the parent classpath and make
    //    every packaging assertion vacuous. The shaded artifact is reached as a FILE instead
    //    (section 7).
    // ------------------------------------------------------------------------------------------
}

// ==================================================================================================
// 6. The retained-Clojure test host: classpath and JVM options.
//
//    A Gradle JUnit task cannot exercise any of AAP §0.9.1.2 without a real Metabase runtime, and the
//    authority for both the classpath and the JVM options is `deps.edn` -- never a restatement here.
//    `backend/build.gradle.kts` owns the shared machinery that talks to the Clojure CLI, and this
//    project CONSUMES it. Because `backend/build.gradle.kts` is authored alongside this file, the
//    handle it publishes is discovered rather than assumed: an `extra` property first, then a root
//    task producing a file, and only if neither exists does this project invoke the CLI itself. The
//    fallback exists so that a naming difference degrades to a duplicated (still lazy, still cached)
//    CLI call instead of breaking configuration of the whole `backend/` build; when the root handle
//    is present the CLI is never invoked from here.
//
//    Everything below is LAZY: no value is computed while the build is being configured. The
//    providers are queried at task execution time only.
// ==================================================================================================

/**
 * Asserts that a handle the root build exposes as a produced file actually exists by the time it is
 * read. Without this the failure is a bare `FileNotFoundException` with no indication that the real
 * problem is a missing task dependency.
 */
fun requireProducedFile(file: File?, source: Any): File {
    require(file != null && file.isFile) {
        "The root build's retained-Clojure handle '$source' has not produced its output file yet " +
            "(resolved to: $file). Whatever task writes it must run first; :module-verification wires " +
            "every discovered root-machinery task into both `test` and `verifyTestRuntimeClasspath`, so " +
            "a handle reached from anywhere else needs its own dependency."
    }
    return file
}

/** Splits a `-Spath` style classpath string, resolving relative entries against the repository root. */
fun splitClasspath(raw: String): List<File> =
    raw.split(File.pathSeparatorChar, '\n', '\r')
        .map(String::trim)
        .filter(String::isNotEmpty)
        .map { entry -> File(entry).let { if (it.isAbsolute) it else File(repoRootDir, entry) } }
        .distinct()

/**
 * Coerces a discovered classpath handle into files. A [FileCollection] or [Directory] is taken as the
 * entries themselves; a [CharSequence] as a path-separator list; a [File]/[RegularFile] as a file
 * whose CONTENT is the path-separator list (that is what "a task producing a file" means).
 */
fun toFileList(handle: Any?): List<File> = when (handle) {
    null -> emptyList()
    // A TaskProvider is a Provider, so it arrives here as the Task it resolves to.
    is Provider<*> -> toFileList(handle.orNull)
    is Task -> splitClasspath(requireProducedFile(handle.outputs.files.files.firstOrNull(), handle.path).readText())
    is FileCollection -> handle.files.toList()
    is Directory -> listOf(handle.asFile)
    is RegularFile -> splitClasspath(handle.asFile.readText())
    is File -> if (handle.isFile) splitClasspath(handle.readText()) else listOf(handle)
    is CharSequence -> splitClasspath(handle.toString())
    is Iterable<*> -> handle.flatMap { toFileList(it) }
    else -> splitClasspath(handle.toString())
}

/**
 * Coerces a discovered JVM-options handle into an ordered argument list. One option per line is the
 * canonical form (it is how the Clojure CLI writes them, and it keeps `--add-opens` and its value as
 * two separate arguments); a single line containing whitespace is split on whitespace for the same
 * reason.
 */
fun toStringList(handle: Any?): List<String> = when (handle) {
    null -> emptyList()
    is Provider<*> -> toStringList(handle.orNull)
    is Task -> toStringList(requireProducedFile(handle.outputs.files.files.firstOrNull(), handle.path))
    is RegularFile -> toStringList(handle.asFile)
    is File -> toStringList(requireProducedFile(handle, handle).readText())
    is FileCollection -> handle.files.flatMap { toStringList(it) }
    is Iterable<*> -> handle.flatMap { toStringList(it) }
    is CharSequence -> handle.lines().map(String::trim).filter(String::isNotEmpty)
        .flatMap { line -> line.split(' ', '\t').map(String::trim).filter(String::isNotEmpty) }
    else -> listOf(handle.toString())
}

/** Root-build handles are looked up under these names, in order, before any fallback is considered. */
val classpathHandleNames = listOf(
    "retainedClojureClasspath", "retainedClojureTestClasspath", "clojureTestClasspath",
    "clojureClasspath", "mbRetainedClojureClasspath", "metabaseClojureClasspath",
)
val classpathTaskNames = listOf(
    "retainedClojureClasspath", "clojureTestClasspath", "clojureClasspath",
    "writeClojureClasspath", "generateClojureClasspath",
)
val jvmOptionHandleNames = listOf(
    "retainedClojureJvmOptions", "retainedClojureJvmOpts", "clojureJvmOptions",
    "clojureJvmOpts", "mbRetainedClojureJvmOpts", "metabaseClojureJvmOpts",
)
val jvmOptionTaskNames = listOf(
    "retainedClojureJvmOptions", "clojureJvmOptions", "clojureJvmOpts",
    "writeClojureJvmOptions", "generateClojureJvmOptions",
)

fun rootExtraHandle(names: List<String>): Any? {
    val extra = rootProject.extensions.extraProperties
    return names.firstOrNull { extra.has(it) && extra.get(it) != null }?.let { extra.get(it) }
}

/** The root project is fully evaluated before any subproject script runs, so this lookup is safe. */
fun rootTaskHandle(names: List<String>): Task? = names.firstNotNullOfOrNull { rootProject.tasks.findByName(it) }

/**
 * Tasks the root build owns that must run before anything here queries a retained-Clojure handle.
 * Wired into BOTH `test` and `verifyTestRuntimeClasspath`, because the gate reads the classpath too.
 * Holds `Task` or `TaskProvider` values, both of which `dependsOn` accepts.
 */
val rootMachineryTasks = mutableListOf<Any>()

/** Records a task dependency when a discovered handle is (or resolves to) a task. */
fun recordHandleDependency(handle: Any?) {
    when (handle) {
        is TaskProvider<*> -> rootMachineryTasks += handle
        is Task -> rootMachineryTasks += handle
        else -> Unit
    }
}

val clojureExecutable: String = providers.gradleProperty("mb.backend.clojureExecutable").getOrElse("clojure")

/**
 * A lazy, build-scoped-cached invocation of the Clojure CLI in the repository root. Used only by the
 * fallback paths below. `Project.exec` was removed in Gradle 9, and `providers.exec` is the lazy
 * replacement: the process runs on first query and its output is reused thereafter.
 */
fun clojureStdout(vararg cliArgs: String): Provider<String> =
    providers.exec {
        workingDir = repoRootDir
        commandLine(listOf(clojureExecutable) + cliArgs)
    }.standardOutput.asText

val classpathFallbackOutput: Provider<String> = clojureStdout("-A:$retainedClojureAliases", "-Spath")
val jvmOptionsLocatorOutput: Provider<String> = clojureStdout("-A:$jvmOptionAliases", "-Sverbose", "-Spath")
val jvmOptionsForcedOutput: Provider<String> = clojureStdout("-Sforce", "-A:$jvmOptionAliases", "-Spath")

/**
 * ELEMENT 1 of the test classpath -- the retained-Clojure classpath for `-A:dev:test:ee:ee-dev`.
 *
 * Supplies Clojure 1.12.3, Toucan 2, HoneySQL, next.jdbc, Liquibase, the Metabase `src`, `test`,
 * `test_config`, `test_resources` and enterprise trees, and the JDBC drivers -- every one at the
 * version `deps.edn` pins, without restating a single coordinate (AAP §0.2.4 "Additive build").
 */
val retainedClojureClasspath: Provider<List<File>> = run {
    val extraHandle = rootExtraHandle(classpathHandleNames)
    val taskHandle = if (extraHandle == null) rootTaskHandle(classpathTaskNames) else null
    recordHandleDependency(extraHandle)
    if (taskHandle != null) rootMachineryTasks += taskHandle
    when {
        extraHandle != null -> provider {
            toFileList(extraHandle).also {
                logger.info("module-verification: retained-Clojure classpath from the root build's extra property.")
            }
        }
        taskHandle != null -> provider { toFileList(taskHandle.outputs.files.files.firstOrNull()) }
        else -> provider {
            logger.lifecycle(
                "module-verification: the root build published no retained-Clojure classpath handle " +
                    "(looked for extra properties $classpathHandleNames and tasks $classpathTaskNames); " +
                    "invoking 'clojure -A:$retainedClojureAliases -Spath' directly."
            )
            splitClasspath(classpathFallbackOutput.get())
        }
    }.map { entries ->
        require(entries.isNotEmpty()) {
            "The retained-Clojure classpath resolved to zero entries. Element 1 of AAP §0.4.1 " +
                "('the retained-Clojure classpath') is missing, so the Metabase test harness cannot load."
        }
        entries
    }
}

/**
 * The combined `:dev` then `:test` `:jvm-opts`, verbatim and in alias order.
 *
 * FALLBACK MECHANISM, recorded because it is not obvious and was established empirically:
 * `clojure -A:dev:test -Sdescribe` does NOT carry `:jvm-opts` (it reports version, config files,
 * cache dir and the alias names only). The authoritative combined list is written by the CLI itself
 * to its cache as `<cache-dir>/<hash>.jvm`, one option per line, already in `:dev`-then-`:test`
 * order -- including `--add-opens` and `java.base/java.nio=ALL-UNNAMED` as two separate lines, which
 * is why the list must never be re-joined. `-Sverbose` prints `cp_file = <cache-dir>/<hash>.cp`,
 * whose sibling `.jvm` is that file. If the cache does not hold it, `-Sforce` rewrites it.
 */
val retainedClojureJvmOptions: Provider<List<String>> = run {
    val extraHandle = rootExtraHandle(jvmOptionHandleNames)
    val taskHandle = if (extraHandle == null) rootTaskHandle(jvmOptionTaskNames) else null
    recordHandleDependency(extraHandle)
    if (taskHandle != null) rootMachineryTasks += taskHandle
    when {
        extraHandle != null -> provider { toStringList(extraHandle) }
        taskHandle != null -> provider { toStringList(taskHandle.outputs.files.files.firstOrNull()) }
        else -> provider {
            logger.lifecycle(
                "module-verification: the root build published no retained-Clojure JVM-options handle " +
                    "(looked for extra properties $jvmOptionHandleNames and tasks $jvmOptionTaskNames); " +
                    "reading the Clojure CLI's own '-A:$jvmOptionAliases' jvm-opts cache directly."
            )
            val verbose = jvmOptionsLocatorOutput.get()
            val cpFile = Regex("""(?m)^\s*cp_file\s*=\s*(\S.*)$""").find(verbose)?.groupValues?.get(1)?.trim()
                ?: error(
                    "Could not locate 'cp_file' in the output of " +
                        "'clojure -A:$jvmOptionAliases -Sverbose -Spath'. The combined :dev/:test :jvm-opts " +
                        "of AAP §0.9.1.2 cannot be applied without it; output was:\n$verbose"
                )
            val cp = File(cpFile).let { if (it.isAbsolute) it else File(repoRootDir, cpFile) }
            var jvmFile = File(cp.parentFile, cp.name.removeSuffix(".cp") + ".jvm")
            if (!jvmFile.isFile) {
                // Force the CLI to rewrite its cache, then look again at the same location.
                jvmOptionsForcedOutput.get()
                jvmFile = File(cp.parentFile, cp.name.removeSuffix(".cp") + ".jvm")
            }
            require(jvmFile.isFile) {
                "The Clojure CLI did not produce '$jvmFile', so the combined :dev/:test :jvm-opts " +
                    "required by AAP §0.9.1.2 (timezone, encoding, locale, Log4j 2 context selector and " +
                    "the eight :test properties) cannot be applied. Run " +
                    "'clojure -A:$jvmOptionAliases -Spath' in '$repoRootDir' and re-run the build."
            }
            toStringList(jvmFile)
        }
    }.map { options ->
        require(options.isNotEmpty()) {
            "The retained-Clojure :jvm-opts resolved to an empty list. AAP §0.9.1.2 requires the " +
                "combined ':dev' then ':test' options be applied verbatim -- timezone, encoding and locale " +
                "are exactly what the timestamp and error-body parity of AAP §0.10.2 measures."
        }
        options
    }
}

/**
 * ELEMENT 3 of the test classpath -- `test_bridge.clj`.
 *
 * The verification tests reach `metabase.test`'s MACROS through the callback-taking wrappers in
 * `backend/clojure-compat/src/test/resources/metabase/compat/test_bridge.clj`. That file lives on
 * `:clojure-compat`'s TEST classpath, which is not automatically this project's, so its resource
 * root is added explicitly. A `.clj` resource needs no compilation -- only to be findable -- so the
 * directory is enough and `:clojure-compat:processTestResources` is not involved.
 */
val testBridgeResourceRoot: Directory = project(":clojure-compat").layout.projectDirectory.dir("src/test/resources")
val testBridgeFile: File = File(testBridgeResourceRoot.asFile, "metabase/compat/test_bridge.clj")

// ==================================================================================================
// 7. ELEMENT 4 -- the shaded bookmarks jar: reachable as a FILE, never as parent-visible classes.
//
//    AAP §0.4.1/§0.5.1 describe this module's test runtime classpath as "the retained-Clojure
//    classpath plus `clojure-compat` plus the shaded bookmarks jar", while AAP §0.4.4 states that the
//    same jar "is deliberately not on the tools.deps classpath -- putting it there would place
//    Servlet 6.1 beside Jetty's 5.0 in the parent, which is the collision this design exists to
//    avoid". Those two statements meet HERE, because this module's test runtime classpath IS
//    `ModuleClassLoader`'s parent classpath, and it already carries Jetty's Servlet 5.0
//    (`deps.edn:166-167`). Making the shaded jar's CLASSES parent-visible would (a) reproduce the
//    C-11 collision inside the test meant to prove it is avoided, (b) reduce ModulePackagingTest's
//    "neither loader can see the other's classes" and "a class present in both jars at different
//    versions resolves differently on each side" assertions to measurements of a parent that already
//    holds the classes, and (c) leave the child-first delegation table untested for exactly the
//    packages it governs.
//
//    So "plus the shaded jar" is implemented as REACHABILITY, not classpath membership: the archive
//    is built and published, declared as a task input, and handed to the tests as an absolute path in
//    a system property. It is never added to any configuration or to `Test.classpath`, and the gate
//    in section 8 fails the build if it ever appears there.
// ==================================================================================================

val bookmarksProjectPath = ":bookmarks"
val shadowJarTaskPath = "$bookmarksProjectPath:shadowJar"

/**
 * The shaded artifact, resolved at EXECUTION time from the `:bookmarks` project's `shadowJar` task.
 * Resolving it this way -- rather than through a `project(":bookmarks")` dependency -- is what keeps
 * the module's own output and its unshaded dependency graph off this classpath (AAP §0.4.1), and
 * deferring to execution time keeps it independent of project evaluation order.
 */
val shadedBookmarksJar: Provider<File> = provider {
    val bookmarks = rootProject.project(bookmarksProjectPath)
    val shadow = bookmarks.tasks.findByName("shadowJar")
        ?: error(
            "Task '$shadowJarTaskPath' does not exist. AAP §0.4.4 requires `backend/bookmarks` to be " +
                "packaged by the Shadow plugin into a single no-transitive-dependency artifact; " +
                "`:module-verification` runs against that artifact and never against module output."
        )
    val archive = when (shadow) {
        is AbstractArchiveTask -> shadow.archiveFile.get().asFile
        else -> shadow.outputs.files.files.firstOrNull { it.name.endsWith(".jar") }
            ?: error("Task '$shadowJarTaskPath' produced no .jar output; the shaded artifact of AAP §0.4.4 is missing.")
    }
    archive
}

// ==================================================================================================
// 8. THE EXCLUSION GATE. AAP §0.4.1 calls the exclusions "the whole point of the module", so they are
//    an executable assertion rather than a comment, wired into `check` AND made a dependency of
//    `test` so no invocation can bypass them.
//
//    SCOPE, AND WHY IT IS WHAT IT IS. The gate examines the GRADLE-RESOLVED `testRuntimeClasspath` --
//    this project's own declared dependency graph -- because that is the only part of the composed
//    classpath this file controls, and every forbidden artifact would necessarily arrive through it.
//    The retained-Clojure element is reported but not gated, and that distinction is not laxity: it
//    is `deps.edn`'s graph, which AAP §0.9.2 forbids modifying, and it legitimately contains servlet
//    artifacts. Verified on this repository at the pinned versions, `-A:dev:test:ee:ee-dev` carries
//    BOTH `org.eclipse.jetty.toolchain:jetty-jakarta-servlet-api:5.0.2` (Servlet 5.0 -- AAP §0.4.4:
//    "the parent keeps Servlet 5.0 for Jetty and Ring", expected and correct) AND
//    `jakarta.servlet:jakarta.servlet-api:6.1.0`, which arrives transitively through the
//    opensaml/saml20-clj branch. A gate that failed on "any jakarta.servlet artifact other than the
//    Jetty toolchain one" over the COMPOSED classpath would therefore fail on the legitimate,
//    unmodifiable baseline and block the build. The Jetty toolchain artifact is additionally
//    allow-listed in the matcher below as defence in depth, in case the retained element is ever
//    folded into a configuration.
//
//    What the gate DOES assert across the whole composed classpath is the Element 4 invariant: the
//    shaded artifact must not be a classpath member anywhere, only a reachable file.
// ==================================================================================================

/** A forbidden classpath category. [matches] receives the entry's `/`-normalised lowercase path and its lowercase file name. */
class ForbiddenCategory(val label: String, val why: String, val matches: (String, String) -> Boolean)

/** Jetty's EE9 Servlet 5.0 artifact is expected on the parent classpath and must never trip the servlet check. */
val jettyToolchainServletApi = Regex("""^jetty-jakarta-servlet-api-.*\.jar$""")

/** The published or locally built `:bookmarks` artifact, shaded or not. */
val bookmarksArtifactName = Regex("""^bookmarks(-.*)?\.jar$""")

/** An `org.clojure:clojure` runtime jar, the marker that element 1 of the classpath is wired. */
val clojureRuntimeJar = Regex("""^clojure-\d.*\.jar$""")

val forbiddenCategories = listOf(
    ForbiddenCategory(
        "bookmarks module output",
        "AAP §0.4.1: this module runs against the shaded artifact, NEVER against module output. A " +
            "`project(\":bookmarks\")` dependency puts the module's main output and its unshaded " +
            "dependency graph on the parent classpath and makes every packaging assertion vacuous.",
    ) { path, name -> path.contains("/bookmarks/build/") || bookmarksArtifactName.matches(name) },
    ForbiddenCategory(
        "Spring",
        "AAP §0.4.4/§0.9.1.2: Spring must exist only inside the child loader. On this classpath -- " +
            "which IS `ModuleClassLoader`'s parent -- it defeats the isolation ModulePackagingTest " +
            "measures. `spring-test` is omitted for exactly this reason; see the dependencies block.",
    ) { path, name -> path.contains("/org/springframework/") || name.startsWith("spring-") },
    ForbiddenCategory(
        "Jakarta Servlet API",
        "AAP §0.4.4 (conflict C-11): the parent keeps Jetty's Servlet 5.0; Servlet 6.1 lives inside " +
            "the shaded jar and is visible to the child loader only. Both in the same packages on one " +
            "loader is the collision this design exists to avoid.",
    ) { path, name ->
        !jettyToolchainServletApi.matches(name) &&
            (path.contains("/jakarta/servlet/") || name.startsWith("jakarta.servlet") || name.contains("servlet-api"))
    },
    ForbiddenCategory(
        "Jakarta Validation / Hibernate Validator",
        "AAP §0.4.4: the validation provider is resolved from the child loader through the thread " +
            "context classloader. A parent-visible copy makes that lookup untestable.",
    ) { path, name ->
        path.contains("/jakarta/validation/") || name.startsWith("jakarta.validation") ||
            path.contains("/org/hibernate/validator/") || name.startsWith("hibernate-validator")
    },
    ForbiddenCategory(
        "Exposed",
        "AAP §0.4.4: Exposed is shaded into the module artifact. A parent-visible copy would let this " +
            "classpath, rather than the packaged artifact, decide which SQL the golden-dataset " +
            "comparison of AAP §0.7.1 actually compares.",
    ) { path, name -> path.contains("/org/jetbrains/exposed/") || name.startsWith("exposed-") },
    ForbiddenCategory(
        "Jackson 3 (tools.jackson)",
        "AAP §0.6.2: Jackson 3 belongs to the module and is shaded; only `jackson-annotations` is " +
            "shared, parent-first, at the host's transitively resolved 2.21.",
    ) { path, _ -> path.contains("/tools/jackson/") },
    ForbiddenCategory(
        "Logback",
        "AAP §0.6.2: SLF4J delegates parent-first so the module's logs reach Metabase's Log4j 2 " +
            "provider. A Logback binding here would capture them instead.",
    ) { path, name -> path.contains("/ch/qos/logback/") || name.startsWith("logback-") },
    ForbiddenCategory(
        "Tomcat",
        "AAP §0.4.4: nothing binds a port. Tomcat is excluded from the shaded jar and must not exist " +
            "on this classpath either, or a real servlet container could be auto-configured.",
    ) { path, name -> path.contains("/org/apache/tomcat/") || name.contains("tomcat") },
)

/** True when a jar or classes directory contains a compiled class from the Kotlin bookmarks module. */
fun containsBookmarksClasses(entry: File): Boolean = when {
    entry.isDirectory -> File(entry, "metabase/bookmarks").isDirectory
    entry.isFile && entry.name.endsWith(".jar") -> runCatching {
        JarFile(entry).use { jar ->
            jar.entries().asSequence().any { it.name.startsWith("metabase/bookmarks/") && it.name.endsWith(".class") }
        }
    }.getOrDefault(false)
    else -> false
}

val classpathReportFile = layout.buildDirectory.file("reports/module-verification/test-runtime-classpath.txt")

val verifyTestRuntimeClasspath = tasks.register("verifyTestRuntimeClasspath") {
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    description = "Fails the build if :module-verification's test runtime classpath contains anything " +
        "AAP §0.4.1 requires it to exclude, and writes the resolved classpath to a report."

    val gradleManagedClasspath: FileCollection = configurations.getByName("testRuntimeClasspath")
    val retainedEntries = retainedClojureClasspath
    val bridgeRoot = testBridgeResourceRoot.asFile
    val bridgeFile = testBridgeFile
    val reportFile = classpathReportFile

    inputs.files(gradleManagedClasspath).withPropertyName("gradleManagedTestRuntimeClasspath")
    outputs.file(reportFile)

    // The gate reads the retained-Clojure classpath for its report and its positive assertions, so it
    // needs the same root-build machinery the test task does.
    rootMachineryTasks.forEach { dependsOn(it) }

    doLast {
        val gradleManaged = gradleManagedClasspath.files.toList()
        val retained = retainedEntries.get()

        // ---- report first, so a CI failure is diagnosable without re-running anything locally ----
        val report = buildString {
            appendLine("# :module-verification test runtime classpath")
            appendLine("# AAP §0.4.1: retained-Clojure classpath + clojure-compat + (the shaded jar, by reachability)")
            appendLine()
            appendLine("## Gradle-resolved testRuntimeClasspath (${gradleManaged.size} entries) -- GATED")
            gradleManaged.forEach { appendLine("  $it") }
            appendLine()
            appendLine("## Retained-Clojure classpath, -A:$retainedClojureAliases (${retained.size} entries) -- reported, not gated")
            appendLine("## (deps.edn's graph; AAP §0.9.2 forbids modifying it, and it legitimately carries Jetty's Servlet 5.0)")
            retained.forEach { appendLine("  $it") }
            appendLine()
            appendLine("## test_bridge.clj resource root (AAP §0.9.1.2)")
            appendLine("  $bridgeRoot  (test_bridge.clj present: ${bridgeFile.isFile})")
            appendLine()
            appendLine("## Shaded module artifact -- reachable as a FILE, deliberately NOT a classpath member (AAP §0.4.4)")
            appendLine("  ${runCatching { shadedBookmarksJar.get().absolutePath }.getOrElse { "not built yet: ${it.message}" }}")
        }
        reportFile.get().asFile.also { it.parentFile.mkdirs() }.writeText(report)
        logger.lifecycle("module-verification: classpath report written to ${reportFile.get().asFile}")

        // ---- the exclusions ----
        val violations = mutableListOf<String>()
        gradleManaged.forEach { entry ->
            val path = entry.absolutePath.replace(File.separatorChar, '/').lowercase()
            val name = entry.name.lowercase()
            forbiddenCategories.forEach { category ->
                if (category.matches(path, name)) {
                    violations += "[${category.label}] $entry\n    ${category.why}"
                }
            }
            if (containsBookmarksClasses(entry)) {
                violations += "[bookmarks module classes] $entry\n    " +
                    "Contains compiled `metabase/bookmarks/**` classes. AAP §0.9.1.2: \"the absence of the " +
                    "module's own output is what makes the exercise real\" -- RingEntryPoint's discovery and " +
                    "child-loading of the shaded artifact is only exercised when those classes are NOT here."
            }
        }

        // Element 4 invariant, asserted across the WHOLE composed classpath.
        val shadedPath = runCatching { shadedBookmarksJar.get().absolutePath }.getOrNull()
        if (shadedPath != null && (gradleManaged + retained).any { it.absolutePath == shadedPath }) {
            violations += "[shaded artifact on the classpath] $shadedPath\n    " +
                "AAP §0.4.4: the shaded jar must be REACHABLE (system property '$shadedJarProperty'), never a " +
                "classpath member -- membership puts Servlet 6.1 beside Jetty's 5.0 in the parent and voids the " +
                "child-first delegation assertions of ModulePackagingTest."
        }

        // ---- positive assertions: the three elements that MUST be present ----
        if (gradleManaged.none { it.path.contains("clojure-compat") }) {
            violations += "[missing clojure-compat] \n    " +
                "AAP §0.4.4 requires `metabase.compat.**` to be parent-visible so both loaders resolve " +
                "`metabase.compat.ModuleHandler` to the same Class object. Element 2 of the classpath is absent."
        }
        if (retained.none { clojureRuntimeJar.matches(it.name) }) {
            violations += "[missing retained-Clojure runtime] \n    " +
                "No org.clojure:clojure artifact on the retained classpath. Element 1 of AAP §0.4.1 is not " +
                "wired: the Metabase test harness, Toucan 2 and the JDBC drivers all arrive with it."
        }
        if (!bridgeFile.isFile) {
            // A warning, not a failure: `test_bridge.clj` is `:clojure-compat`'s deliverable, and its
            // resource root is on the classpath either way. The tests fail loudly if it is missing.
            logger.warn(
                "module-verification: $bridgeFile does not exist yet. AAP §0.9.1.2 requires it for the " +
                    "callback wrappers over `mt/with-temp` and `mt/with-non-admin-groups-no-root-collection-perms`, " +
                    "which Kotlin cannot invoke as macros."
            )
        }

        if (violations.isNotEmpty()) {
            throw GradleException(
                buildString {
                    appendLine(":module-verification's test runtime classpath violates AAP §0.4.1.")
                    appendLine("This module's classpath IS its purpose: a green run over a permissive classpath")
                    appendLine("retires the SQL-semantic-identity (§0.7.1), packaging-completeness (§0.4.4) and")
                    appendLine("cross-endpoint-parity (§0.9.1.2) gates without measuring any of them.")
                    appendLine("Full resolved classpath: ${reportFile.get().asFile}")
                    appendLine()
                    violations.forEach { appendLine("  - $it") }
                }
            )
        }
        logger.lifecycle(
            "module-verification: classpath exclusions verified -- ${gradleManaged.size} Gradle-resolved " +
                "and ${retained.size} retained-Clojure entries, no forbidden artifact present."
        )
    }
}

tasks.named(LifecycleBasePlugin.CHECK_TASK_NAME) { dependsOn(verifyTestRuntimeClasspath) }

// ==================================================================================================
// 9. The test task.
// ==================================================================================================

/**
 * Stable directory for the SQL strings and golden-dataset diffs the tests capture. AAP §0.7.1
 * requires both implementations' SQL be "captured into the test artifact for human side-by-side
 * review" while the assertion is on results. Build directories under `backend` are git-ignored.
 */
val verificationArtifactsDir = layout.buildDirectory.dir("test-artifacts")

/** A property forwarded from the Gradle invocation: `-D` on the daemon first, then `-P`. */
fun forwardedProperty(key: String): String? =
    providers.systemProperty(key).orNull ?: providers.gradleProperty(key).orNull

tasks.named<Test>("test") {
    // The gate cannot be bypassed by invoking `test` directly.
    dependsOn(verifyTestRuntimeClasspath)

    // The shaded artifact must exist, and BOTH jar-location paths ModulePackagingTest exercises must
    // be populated: the local Maven repository resolved from `modules.properties`, and the coordinate
    // the compat jar names (AAP §0.6.3, §0.9.1.2 -- "the artifacts the shaded-jar leg resolves already
    // exist"). These are task PATHS, so no cross-project evaluation is forced.
    dependsOn(shadowJarTaskPath)
    dependsOn("$bookmarksProjectPath:publishToMavenLocal")
    dependsOn(":clojure-compat:publishToMavenLocal")
    // Whatever root-build task produced the retained-Clojure handles, if any.
    rootMachineryTasks.forEach { dependsOn(it) }

    // ---------------------------------------------------------------------------------------------
    // The composed classpath, in this order and for these reasons:
    //   0. this project's compiled tests (`metabase.verification`)
    //   1. the Gradle-resolved graph: kotlin-test/JUnit Platform, `clojure-compat` and kotlin-stdlib
    //      2.3.20. It precedes element 3 deliberately -- the retained classpath carries a transitive
    //      kotlin-stdlib 2.2.0 (via okhttp <- opentelemetry), and AAP §0.6.2 requires ONE Kotlin
    //      runtime at 2.3.20 across both loaders. First entry wins, so 2.3.20 must come first.
    //   2. `test_bridge.clj`'s resource root (element 3 of section 6)
    //   3. the retained-Clojure classpath (element 1 of section 6)
    // The shaded jar is deliberately absent -- see section 7. `testClassesDirs` keeps its default.
    // ---------------------------------------------------------------------------------------------
    classpath = files(
        sourceSetContainer.getByName("test").output,
        configurations.getByName("testRuntimeClasspath"),
        testBridgeResourceRoot,
        retainedClojureClasspath,
    )

    // The test JVM runs from the REPOSITORY ROOT, exactly as `clojure -X:dev:test` does, and not from
    // this Gradle project directory. Retained Clojure resolves relative paths against the process
    // working directory -- `metabase.util.log` slurps `.clj-kondo/config/modules/config.edn` while it
    // is being loaded, so merely requiring a Metabase namespace fails with FileNotFoundException from
    // anywhere else. This was observed, not assumed: with the default working directory the harness
    // cannot even load, let alone initialize.
    workingDir = repoRootDir

    // JVM options: the combined `:dev` then `:test` `:jvm-opts`, verbatim and in alias order.
    // `jvmArgumentProviders` keeps them lazy and correctly tracked; they are appended after Gradle's
    // own arguments, in registration order, so the block below can override them where intended.
    jvmArgumentProviders.add(CommandLineArgumentProvider { retainedClojureJvmOptions.get() })

    // Everything this build contributes on top, added last so a forwarded `-D` wins.
    jvmArgumentProviders.add(
        CommandLineArgumentProvider {
            buildList {
                add("-D$shadedJarProperty=${shadedBookmarksJar.get().absolutePath}")
                add("-D$artifactsDirProperty=${verificationArtifactsDir.get().asFile.absolutePath}")
                forwardedSystemProperties.forEach { key ->
                    forwardedProperty(key)?.let { value -> add("-D$key=$value") }
                }
            }
        }
    )

    inputs.file(shadedBookmarksJar)
        .withPropertyName("shadedBookmarksJar")
        .withPathSensitivity(PathSensitivity.NAME_ONLY)
    inputs.dir(testBridgeResourceRoot)
        .withPropertyName("testBridgeResources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .optional(true)
    outputs.dir(verificationArtifactsDir).withPropertyName("verificationArtifacts")

    // Restated deliberately (see the header): a Test task without the JUnit Platform discovers
    // nothing, and without `failOnNoDiscoveredTests` a mis-wired classpath produces a green run that
    // proved nothing. Both are idempotent if the root build already set them; neither may depend on
    // this project not having escaped a `subprojects { }` block.
    useJUnitPlatform()
    failOnNoDiscoveredTests = true

    // One test JVM, serialised. The Metabase harness is heavyweight and owns a single application
    // database, so parallel forks would fight over it; `forkEvery` is deliberately NOT set, so
    // fixture initialization happens once per task rather than once per class.
    maxParallelForks = 1
    maxHeapSize = providers.gradleProperty("mb.backend.verification.maxHeap").getOrElse("2g")

    // The harness alone allows 120 s per component for initialization, and the golden-dataset
    // comparison runs the full fixture; this bounds a hang without truncating a legitimate run.
    timeout.set(Duration.ofMinutes(90))

    testLogging {
        showStandardStreams = true          // AAP §0.7.1: the captured SQL must reach the build log
        showExceptions = true
        showCauses = true
        showStackTraces = true
        exceptionFormat = TestExceptionFormat.FULL
        events("passed", "skipped", "failed")
    }

    reports {
        junitXml.required.set(true)         // survives into CI artifacts alongside the captured SQL
        html.required.set(true)
    }

    doFirst {
        verificationArtifactsDir.get().asFile.mkdirs()
        logger.lifecycle(
            "module-verification: shaded artifact : " + shadedBookmarksJar.get().absolutePath + "\n" +
                "module-verification: artifacts dir   : " + verificationArtifactsDir.get().asFile.absolutePath + "\n" +
                "module-verification: application db  : " +
                (forwardedProperty("mb.db.type") ?: "h2 (the deps.edn :test default, in-memory)")
        )
    }
}

// ==================================================================================================
// 10. The harness contract this module ENABLES. Nothing here is work for this file -- it is recorded
//     so the authors of the four test classes are not misled, since every fact below was verified
//     against the repository and two of them contradict the obvious guess.
//
//     FIXTURE INITIALIZATION (AAP §0.9.1.2: tests initialize "through the same entry point the
//     Clojure suite uses", so Liquibase creates the tables and users/groups come from
//     `test/metabase/test/initialize/**`):
//       - `metabase.test-runner/initialize-all-fixtures` is PRIVATE (`defn-`, test_runner.clj:135).
//         It iterates `(metabase.test.initialize/all-components)` calling `mb.hawk.fixtures/initialize`.
//       - `metabase.test.initialize/initialize-if-needed!` (initialize.clj:51) and
//         `metabase.test.initialize/all-components` (initialize.clj:134) are PUBLIC, and
//         `initialize-if-needed!` is what `test/metabase/bookmarks/api_test.clj:12` itself calls
//         as `(mt/initialize-if-needed! :db)`. Prefer it.
//       - The available steps are exactly the files in `test/metabase/test/initialize/`:
//         db, mq, plugins, row_lock, test_users, test_users_personal_collections, web_server.
//       - `metabase.test.data.users/user-request` already calls
//         `initialize-if-needed! :db :test-users :web-server` on first use.
//     All of the above are on the classpath as a consequence of element 1; nothing extra is needed.
//
//     MACROS VERSUS FUNCTIONS (Kotlin can only invoke an `IFn`):
//       - MACROS, reachable only through `test_bridge.clj`'s callback-taking wrappers:
//         `mt/with-temp` (toucan2.tools.with-temp/with-temp) and
//         `mt/with-non-admin-groups-no-root-collection-perms` (test/metabase/test/util.clj:1186).
//         The macro still expands in Clojure, so its binding and cleanup semantics are preserved.
//       - NOT macros, directly `IFn`-invokable, and a bridge wrapper for them would be pointless
//         indirection: `mt/user-http-request` is a `def` of `(partial user-request client/client)`
//         (test/metabase/test/data/users.clj:225-232), `mt/user->id` is an `mu/defn`, and
//         `metabase.bookmarks.models.bookmark/bookmarks-for-user` is a public `mu/defn`.
// ==================================================================================================
