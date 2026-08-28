// =====================================================================================
// backend/build.gradle.kts — root build script for the Metabase Kotlin/JVM backend tree
// =====================================================================================
//
// This is the root of the additive Gradle sub-tree introduced by the Clojure -> Kotlin
// `bookmarks` pilot. It owns, for the three subprojects declared in `settings.gradle.kts`
// (`clojure-compat`, `bookmarks`, `module-verification`):
//
//   1. the publication identity that `deps.edn` consumes literally (see "Publication
//      identity" below), including `printBackendVersion` — the one `-q`-clean task the CI
//      staleness check calls — and `printBackendVersionInputs`, which lists what feeds it;
//   2. the shared Kotlin/JVM conventions — toolchain, the Kotlin version pin that stops
//      Spring Boot's managed 2.3.21 from winning, and the JUnit Platform wiring;
//   3. Detekt, configured from a *generated* YAML so no committed configuration file is
//      added to the tree;
//   4. the three machine checks that enforce the pilot's central architectural
//      invariant — the one-seam rule;
//   5. the test-host wiring that lets a Gradle JUnit task run against a live Metabase
//      runtime, with the classpath and the JVM options read out of `deps.edn` rather
//      than restated here;
//   6. the third-party licence inventory for what the shaded module jar hides, and both
//      resolved-classpath conflict audits of AAP §0.6.2 — "Scope A", which verifies the
//      module's pinned versions in resolution rather than in declaration, and "Scope B",
//      which asserts the exact dependency closure the compat publication contributes to
//      the tools.deps parent classpath.
//
// -------------------------------------------------------------------------------------
// User-specified rules
// -------------------------------------------------------------------------------------
// `review_rules` reports "No user rules provided." — no project rule governs this file.
// Nothing below is written on a rule's behalf; enterprise-standard best practice applies
// instead, together with the binding constraints of the plan: the one-seam rule, no
// schema authority (nothing here can author DDL: no JPA/Exposed Gradle plugin is
// applied), an additive build (this script only ever *reads* `deps.edn` and only ever
// *writes* under `backend/build/`), Maven Central as the only repository (declared in
// `settings.gradle.kts`), no new committed file outside the tree's fixed path list, and
// no credential, token or signing key anywhere.
//
// -------------------------------------------------------------------------------------
// Version catalog contract (backend/gradle/libs.versions.toml)
// -------------------------------------------------------------------------------------
// This script depends on the catalog for exactly four *plugin* aliases, so the pinned
// versions are stated once, in the catalog, and never duplicated here:
//
//     [plugins]
//     kotlin-jvm    = { id = "org.jetbrains.kotlin.jvm",           version.ref = "kotlin" }
//     kotlin-spring = { id = "org.jetbrains.kotlin.plugin.spring", version.ref = "kotlin" }
//     shadow        = { id = "com.gradleup.shadow",                version.ref = "shadow" }
//     detekt        = { id = "io.gitlab.arturbosch.detekt",        version.ref = "detekt" }
//
// It deliberately does NOT read library versions from the catalog: the Kotlin runtime pin
// is derived from the applied compiler version (so it can never drift from it), and the
// conflict audit's expected versions are stated literally below, because an audit that
// reads its expectations from the artifact under audit proves nothing.
//
// -------------------------------------------------------------------------------------
// What this script exposes to the subproject build scripts (via `rootProject.extra`)
// -------------------------------------------------------------------------------------
//   backendVersion                 String        the shared publication version
//   backendSourceHash              String        the 12-hex source-content component
//   backendGroup                   String        "metabase.backend"
//   portedModuleNames              Set<String>   subprojects the seam rule applies to
//   retainedClojureClasspath       FileCollection the `clojure -Spath` classpath, lazily
//                                                built and carrying its task dependency
//   retainedClojureClasspathFile   Provider<RegularFile>  one absolute path per line
//   clojureJvmOptsFile             Provider<RegularFile>  one JVM option per line
//   retainedClojureMachineryTasks  List<TaskProvider<*>>  the two extraction tasks, for
//                                                ordering only — a consumer that reads any
//                                                of the three handles above must depend on
//                                                these, and `dependsOn` takes the list as-is
//   clojureJvmOptsArgumentProvider (Task) -> CommandLineArgumentProvider factory is not
//                                                exposed; every `Test` task in the build
//                                                already receives the options.
//
// -------------------------------------------------------------------------------------
// Generated output, and what `.gitignore` has to cover
// -------------------------------------------------------------------------------------
// Everything this build writes stays inside the tree and is generated: the version report
// inputs, the Detekt configuration, the Clojure classpath and JVM-option files, the seam
// reports and the licence inventory all land under `backend/build/` or
// `backend/<module>/build/`. Nothing outside `backend/` is ever written.
//
// Alongside the ignore rules the plan already lists for `backend/**/build/` and
// `backend/.gradle/`, note that Kotlin 2.x also creates a project-local `.kotlin`
// directory — observed here as `backend/.kotlin/` and, per module, `backend/<module>/.kotlin/`.
// It is build output and needs ignoring too, or it shows up as untracked on a clean
// checkout. It is not this script's to configure: the redirect knob is the
// `kotlin.project.persistent.dir` Gradle property, which lives in `backend/gradle.properties`.

// -------------------------------------------------------------------------------------
// Configuration cache
// -------------------------------------------------------------------------------------
// The build does not require `--configuration-cache`, and works with it. The version
// identity, both Clojure extraction tasks, all three seam checks and the Scope A audit are
// cache-clean: the version is nothing but tracked file reads — no `git` invocation and no
// environment lookup feeds it — so a source edit correctly invalidates the entry and
// reverting it restores the previous version. The single exception is the per-module
// licence inventory,
// which declares itself incompatible for the reason recorded at its definition; with
// `--configuration-cache` the build still succeeds and simply discards the entry.
//
// `backend/clojure-compat/build.gradle.kts` generates `metabase/compat/modules.properties`
// (`bookmark=metabase.backend:bookmarks:<version>`) into the compat jar. That generation
// belongs to compat's own script; this file only makes `backendGroup`/`backendVersion`
// available so the coordinate it writes cannot drift from what is published.
// =====================================================================================

import io.gitlab.arturbosch.detekt.Detekt
import io.gitlab.arturbosch.detekt.DetektCreateBaselineTask
import io.gitlab.arturbosch.detekt.extensions.DetektExtension
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.logging.Logging
import org.gradle.api.publish.maven.MavenArtifact
import org.gradle.api.publish.maven.internal.publication.MavenPublicationInternal
import org.gradle.api.publish.maven.tasks.GenerateMavenPom
import org.gradle.api.publish.maven.tasks.PublishToMavenLocal
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.tasks.StopExecutionException
import org.gradle.process.CommandLineArgumentProvider
import org.gradle.process.ExecOperations
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.plugin.getKotlinPluginVersion
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Arrays
import java.util.concurrent.Callable
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.xml.parsers.DocumentBuilderFactory

plugins {
    // Declared with `apply false`: the root project is not a Kotlin project. This only
    // puts the plugins on the build classpath so the subprojects (and this script's
    // `subprojects { }` conventions) can apply and configure them without restating a
    // version. Kotlin JVM and Detekt are applied to every subproject below; the Kotlin
    // `plugin.spring` (all-open) plugin is applied only by `bookmarks`, where Spring
    // components must be non-final for CGLIB proxying (AAP §0.4.4); Shadow is applied
    // only by `bookmarks`, which produces the single no-transitive-dependency artifact.
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.spring) apply false
    alias(libs.plugins.shadow) apply false
    alias(libs.plugins.detekt) apply false
}

// -------------------------------------------------------------------------------------
// A note for whoever edits the comments in this file
// -------------------------------------------------------------------------------------
// Kotlin block comments NEST. A `/*` sequence inside a `/** … */` KDoc therefore opens a
// second comment, the KDoc's own `*/` closes only that one, and everything after it —
// however many lines — is silently swallowed as comment text. Gradle reports no error for
// that: the script compiles, registers nothing, and every gate in it becomes inert. It is
// the single most dangerous typo this file can contain, and it was hit once during
// development by writing a glob such as `:db/*` in a KDoc.
//
// So: never write a `/*` sequence inside a block comment. Spell globs as `:db/<engine>`,
// `backend/<module>/src`, `metabase.compat.**`, and put file patterns that need a literal
// star in `//` line comments, which cannot nest.

// -------------------------------------------------------------------------------------
// Shared constants
// -------------------------------------------------------------------------------------

/** Publication group. Fixed: `deps.edn` names `metabase.backend/clojure-compat` literally. */
val backendGroup = "metabase.backend"

/** The repository checkout root. `backend/` is a sibling tree inside the existing checkout. */
val repositoryRootDir: File = rootProject.projectDir.parentFile

/**
 * JDK major version for every module. Matches `.github/workflows/backend.yml`'s
 * `java-version: [25]` and the exact patch `temurin-25.0.3+9.0.LTS` pinned at
 * `mise.toml`. Gradle's toolchain support selects by *major* version only — exactness
 * comes from the externally provisioned JDK, and `backend/gradle.properties` sets
 * `org.gradle.java.installations.auto-download=false` so Gradle cannot substitute one.
 * Verified: Kotlin 2.3.20 accepts this toolchain and emits class-file major version 69.
 */
val jvmToolchainVersion = 25

/**
 * The complete allow-list of `metabase.compat` types a ported module may reference — the
 * eight SPI types of AAP §0.2.4/§0.4.5. Everything else in `clojure-compat` is host
 * infrastructure and is off limits, even though `compileOnly(project(":clojure-compat"))`
 * puts every compat class on the module's compile classpath. That dependency declaration
 * is emphatically *not* what enforces this list; the bytecode check below is.
 */
val compatSpiAllowList: Set<String> = linkedSetOf(
    "ModuleHandler",
    "HostServices",
    "HostRequest",
    "HostResponse",
    "BoundaryFacade",
    "TargetKind",
    "AccessResult",
    "ContentCheck",
)

/** Package prefix guarded by the allow-list above. */
val compatPackage = "metabase.compat."

/** Packages a ported module may not reference at all, under any circumstances. */
val forbiddenPackages: List<String> = listOf("clojure.")

/**
 * Subprojects the seam rule does NOT apply to.
 *
 *  - `clojure-compat` is the *inside* of the seam: Clojure types legitimately appear in
 *    five of its files (`ClojureRuntime`, `RingTypes`, `BoundaryFacadeImpl`,
 *    `RingEntryPoint`, `ScopeGuard`), and its whole purpose is to hold them.
 *  - `module-verification` runs against the retained-Clojure classpath by design, so it
 *    names Clojure and compat internals on purpose.
 *
 * Every other subproject is a "ported module" and is checked. Adding a second ported
 * module therefore inherits all three controls with no edit here (AAP §0.9.1.3).
 */
val seamExemptModules: Set<String> = setOf("clojure-compat", "module-verification")

/**
 * The two JVM properties the `:db/<engine>` aliases in `deps.edn` use to select an
 * database. They are forwarded to every `Test` task when supplied, so the engine matrix
 * needs no build-script edit.
 */
val engineSelectionProperties: List<String> = listOf("mb.db.type", "mb.db.connection.uri")

/** Configuration names used by the classpath audits. */
val compileClasspathName = "compileClasspath"
val runtimeClasspathName = "runtimeClasspath"

/**
 * The Jackson 3 version the aligned core/databind/module set is held to, read from the
 * version catalog once, here.
 *
 * It is read at the ROOT script scope on purpose and not inside the `subprojects { }`
 * block that consumes it: the generated `libs` accessor belongs to the script whose
 * project owns the catalog extension, and inside `subprojects { }` the receiver is a
 * subproject, which registers no `libs` extension at all — that spelling fails
 * configuration with "Extension with name 'libs' does not exist" (observed here on Gradle
 * 9.5.1, and the reason this constant exists rather than an inline lookup).
 *
 * The catalog stays the single place the version is stated; the Scope A audit asserts the
 * resolved result against a literal, so this is not a circular authority. See
 * `jacksonRuntimePins` below for why the pin is needed at all
 * (GHSA-5gvw-p9qm-jgwh / CVE-2026-59889 — QA finding S8-1).
 */
val jacksonPinnedVersion: String = libs.versions.jacksonKotlin.get()

// -------------------------------------------------------------------------------------
// Build knobs — every one is off-by-default and documented; none changes a gate silently
// -------------------------------------------------------------------------------------

/**
 * `-PbackendWarningsAsErrors=true` turns Kotlin warnings into errors.
 *
 * Deliberately *not* the default. `allWarningsAsErrors` can only honestly be switched on
 * once all three modules are known to compile clean, and Spring Boot 4.1.0 / Exposed
 * 1.3.0 surface deprecation warnings that would fail the build for reasons unrelated to
 * the pilot's invariants. Turning it on blind would produce a noisy gate that masks the
 * real one (the bytecode check). The switch exists so it can be enabled — and kept
 * enabled — the moment the tree compiles clean, without weakening anything in the
 * meantime.
 */
val warningsAsErrors: Boolean =
    providers.gradleProperty("backendWarningsAsErrors").map(String::toBoolean).getOrElse(false)

/**
 * `-PbackendLicenseStrict=true` makes a missing third-party licence fail the build.
 *
 * Off by default to match the repository's own precedent: `bin/build/src/build.clj`
 * reports every artifact in its `without-license` bucket as an error but does not abort
 * the release build. The inventory always records the bucket either way, so the gate in
 * AAP §0.10.3 is checkable without a build-breaking default.
 */
val licenseStrict: Boolean =
    providers.gradleProperty("backendLicenseStrict").map(String::toBoolean).getOrElse(false)

/** `-PbackendClojureExecutable=...` overrides the Clojure CLI used by the test-host tasks. */
val clojureCliExecutable: String =
    providers.gradleProperty("backendClojureExecutable").getOrElse("clojure")

/**
 * Highest Gradle-daemon JVM on which Detekt 1.23.8 can run.
 *
 * Detekt 1.23.8 — the version AAP §0.6.1 pins, and the newest release — embeds
 * intellij-core, whose `JavaVersion.parse` throws `IllegalArgumentException: 25.0.3` when
 * it inspects the *running* JVM, and the Gradle plugin has no process isolation, so the
 * analysis always happens inside the daemon. Verified in this repository: with a JDK 25
 * daemon `:bookmarks:detekt` fails with `> 25.0.3`, and `ignoreFailures = true` does not
 * rescue it because the task throws rather than reporting findings. With a JDK 21 daemon
 * (`JAVA_HOME=<jdk21> ./gradlew -Dorg.gradle.java.installations.paths=<jdk25>,<jdk21>`)
 * the whole build, Detekt included, succeeds while still compiling for JVM 25.
 */
val detektMaxDaemonJvm: JavaVersion = JavaVersion.VERSION_21

// =====================================================================================
// 1. Publication identity
// =====================================================================================
//
// One version string, shared by both publications: `0.0.0-<sha256-12>`.
//
// The hash is computed here, at configuration time, from the *contents* of the module's
// source inputs — never from a finished jar, which would be circular. Identical sources
// therefore produce an identical coordinate on any machine, and a changed source produces
// a coordinate the local Maven cache has never seen. That is what removes the stale-jar
// problem without a `-SNAPSHOT`, and it is exactly what AAP §0.6.3 asks for: "identical
// sources produce an identical version on any machine".
//
// Nothing about the clone contributes to the version — no `git describe`, no tag, no
// branch, no property override. That is a deliberate correction, not an omission. An
// earlier revision prefixed the hash with the nearest reachable tag (`git describe
// --tags --abbrev=0`, falling back to the literal `notag`), and the combination is
// unsound for one concrete reason: tools.deps does not interpolate, so `deps.edn` has to
// carry the coordinate LITERALLY, and no publish hook can supply the tag component —
// `bb.edn`'s `backend-publish`, the publish step in
// `.github/actions/prepare-backend/action.yml` and `bin/build.sh` all invoke
// `publishToMavenLocal` bare. A clone with a reachable tag therefore published
// `0.0.0-<tag>-<hash>` while `deps.edn` pinned `0.0.0-notag-<hash>`, and every documented
// entry point failed to resolve the facade — while a tag-less CI checkout stayed green,
// because the staleness gate could only compare the hash half against a coordinate whose
// other half it had to tolerate. Content-only removes both halves of that problem: the
// coordinate the gate recomputes *is* the coordinate that gets published, on every clone,
// so `.github/workflows/backend.yml` compares the whole string and one publish command
// serves every entry point.

/**
 * Every file whose content contributes to the publication version.
 *
 * The set is exactly AAP §0.6.3's list: every file under `backend/<module>/src`, the
 * build scripts, the version catalog and the wrapper descriptor. Generated output is
 * excluded by construction — nothing under `backend/build`, `backend/.gradle` or
 * `backend/<module>/build` is reachable from these roots — because including it would
 * make the version self-referential and therefore unstable.
 *
 * Paths are collected as repository-relative strings in a `sortedSetOf`, i.e. ordered by
 * `String.compareTo`, which is a fixed code-unit comparator and locale-independent.
 */
fun collectVersionInputPaths(): List<String> {
    val paths = sortedSetOf<String>()
    fun add(candidate: File) {
        if (candidate.isFile) {
            paths += candidate.relativeTo(rootProject.projectDir).invariantSeparatorsPath
        }
    }
    add(rootProject.file("settings.gradle.kts"))
    add(rootProject.file("build.gradle.kts"))
    add(rootProject.file("gradle/libs.versions.toml"))
    add(rootProject.file("gradle/wrapper/gradle-wrapper.properties"))
    rootProject.subprojects.sortedBy { it.path }.forEach { module ->
        add(module.file("build.gradle.kts"))
        val sourceRoot = module.file("src")
        if (sourceRoot.isDirectory) {
            sourceRoot.walkTopDown().filter { it.isFile }.forEach(::add)
        }
    }
    return paths.toList()
}

/** First 12 hex characters of a SHA-256 over `(relative path, contents)` for every input. */
fun computeSourceHash(relativePaths: List<String>): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val separator = 0.toByte()
    relativePaths.forEach { relative ->
        digest.update(relative.toByteArray(Charsets.UTF_8))
        digest.update(separator)
        digest.update(rootProject.file(relative).readBytes())
        digest.update(separator)
    }
    return digest.digest().joinToString(separator = "") { "%02x".format(it) }.substring(0, 12)
}

val backendSourceHash: String = computeSourceHash(collectVersionInputPaths())
val backendVersion: String = "0.0.0-$backendSourceHash"

// `printBackendVersion` prints exactly one line to stdout and nothing else, so it is
// usable verbatim under `-q` by the CI check in `.github/workflows/backend.yml` that
// compares the coordinate committed in `deps.edn` against what this build would publish.
// That comparison is now a whole-string equality, because the version is content-derived
// end to end — there is no clone-dependent component left for a check to tolerate, and
// therefore no second reporting task that prints a "half" of it.
tasks.register("printBackendVersion") {
    group = "help"
    description = "Prints the shared publication version of the backend/ tree (one line, -q clean)."
    val value = backendVersion
    doLast { println(value) }
}

tasks.register("printBackendVersionInputs") {
    group = "help"
    description = "Prints every file whose content feeds the source hash, one repository-relative path per line."
    val inputs = collectVersionInputPaths()
    doLast { inputs.forEach(::println) }
}

// =====================================================================================
// 2. Test-host wiring — the retained-Clojure classpath and JVM options
// =====================================================================================
//
// A Gradle JUnit task cannot exercise the facade, the classloader or the union query
// without a live Metabase runtime. Both halves of that runtime are read out of `deps.edn`
// rather than restated here, so `deps.edn` stays the single authority for versions,
// source roots and JVM settings (AAP §0.9.1.2).

/**
 * Writes the retained-Clojure classpath, one absolute path per line.
 *
 * `:ee:ee-dev` is included because the enterprise `check-allowed-content` implementation
 * is the behaviour the collection-create path must match; `:dev:test` supply Clojure,
 * Toucan 2, the Metabase `src`/`test` trees, `test_config` and the JDBC drivers at the
 * versions `deps.edn` already pins.
 *
 * The CLI emits the source roots as entries *relative to the repository root*
 * (`src`, `resources`, `test`, `dev/src`, `enterprise/backend/src`, …). They are
 * re-rooted here so the file is directly consumable by a subproject build script that
 * lives two directories down.
 */
abstract class ExtractClojureClasspath @Inject constructor(
    private val execOperations: ExecOperations,
) : DefaultTask() {

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val depsEdn: RegularFileProperty

    @get:Input
    abstract val aliases: ListProperty<String>

    @get:Input
    abstract val clojureExecutable: Property<String>

    @get:Internal
    abstract val repositoryRoot: DirectoryProperty

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    @TaskAction
    fun extract() {
        val root = repositoryRoot.get().asFile
        val aliasArgument = "-A" + aliases.get().joinToString(separator = "") { ":$it" }
        val captured = ByteArrayOutputStream()
        execOperations.exec {
            commandLine(clojureExecutable.get(), aliasArgument, "-Spath")
            workingDir = root
            standardOutput = captured
        }
        val entries = captured.toString(Charsets.UTF_8.name())
            .trim()
            .split(File.pathSeparatorChar)
            .map(String::trim)
            .filter(String::isNotEmpty)
            .map { entry -> if (File(entry).isAbsolute) File(entry) else File(root, entry) }
            .map { it.absolutePath }
        if (entries.isEmpty()) {
            throw GradleException(
                "`${clojureExecutable.get()} $aliasArgument -Spath` produced an empty classpath in $root. " +
                    "The Clojure CLI must be installed and the repository checkout intact before the Kotlin " +
                    "test tasks can run; see backend/README.md."
            )
        }
        val target = outputFile.get().asFile
        target.parentFile.mkdirs()
        target.writeText(entries.joinToString(separator = "\n", postfix = "\n"))
        logger.info("Retained-Clojure classpath: {} entries written to {}", entries.size, target)
    }
}

/**
 * Writes the combined `:jvm-opts` of the named aliases, one option per line, in alias
 * order.
 *
 * Mechanism, and why this one. AAP §0.9.1.2 phrases the requirement as
 * `clojure -A:dev:test -Sdescribe`, but `-Sdescribe` emits config and path information
 * and carries no `:jvm-opts` at all — verified against the CLI. This task therefore
 * implements the *intent* with the plan's preferred alternative: it asks the Clojure CLI
 * to read `deps.edn` as EDN and print the options itself. Authority stays with
 * `deps.edn`, nothing is hard-coded, and it costs one short-lived base-deps JVM (~3 s)
 * rather than a full `:dev:test` classpath resolution.
 *
 * `:dev` contributes the timezone, encoding, locale and logging settings and `:test` the
 * eight `mb.*`/`macaw.*` properties. Copying only `:test` would be insufficient:
 * timezone, encoding and locale are exactly what the timestamp and error-body parity of
 * AAP §0.10.2 measures.
 */
abstract class ExtractClojureJvmOpts @Inject constructor(
    private val execOperations: ExecOperations,
) : DefaultTask() {

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val depsEdn: RegularFileProperty

    @get:Input
    abstract val aliases: ListProperty<String>

    @get:Input
    abstract val clojureExecutable: Property<String>

    @get:Internal
    abstract val repositoryRoot: DirectoryProperty

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    @TaskAction
    fun extract() {
        val root = repositoryRoot.get().asFile
        val aliasVector = aliases.get().joinToString(separator = " ", prefix = "[", postfix = "]") { "\"$it\"" }
        // Passed as a single argv element, so no shell quoting is involved anywhere.
        val snippet = """
            (let [deps (clojure.edn/read-string {:default (fn [_ v] v)} (slurp "deps.edn"))]
              (doseq [alias $aliasVector]
                (doseq [opt (get-in deps [:aliases (keyword alias) :jvm-opts])]
                  (println opt))))
        """.trimIndent()
        val captured = ByteArrayOutputStream()
        execOperations.exec {
            commandLine(clojureExecutable.get(), "-M", "-e", snippet)
            workingDir = root
            standardOutput = captured
        }
        val options = captured.toString(Charsets.UTF_8.name())
            .lines()
            .map(String::trim)
            .filter(String::isNotEmpty)
        if (options.isEmpty()) {
            throw GradleException(
                "No :jvm-opts were read from $root/deps.edn for aliases ${aliases.get()}. Refusing to fall back " +
                    "to hard-coded options: deps.edn is the single authority for the test JVM's timezone, " +
                    "encoding, locale and mb.* settings (AAP §0.9.1.2)."
            )
        }
        val target = outputFile.get().asFile
        target.parentFile.mkdirs()
        target.writeText(options.joinToString(separator = "\n", postfix = "\n"))
        logger.info("Retained-Clojure JVM options: {} entries written to {}", options.size, target)
    }
}

/**
 * Feeds a file of one-argument-per-line into a `Test` task's JVM arguments at execution
 * time, so the options are a tracked task input and the extraction runs once per build
 * rather than once per configuration.
 */
abstract class FileLinesArgumentProvider : CommandLineArgumentProvider {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val argumentsFile: RegularFileProperty

    override fun asArguments(): Iterable<String> =
        argumentsFile.get().asFile
            .readLines()
            .map(String::trim)
            .filter(String::isNotEmpty)
}

val extractClojureClasspath = tasks.register<ExtractClojureClasspath>("extractClojureClasspath") {
    group = "build setup"
    description = "Writes the `clojure -A:dev:test:ee:ee-dev -Spath` classpath to build/clojure-classpath.txt."
    depsEdn.set(File(repositoryRootDir, "deps.edn"))
    aliases.set(listOf("dev", "test", "ee", "ee-dev"))
    clojureExecutable.set(clojureCliExecutable)
    repositoryRoot.set(repositoryRootDir)
    outputFile.set(layout.buildDirectory.file("clojure-classpath.txt"))
}

val extractClojureJvmOpts = tasks.register<ExtractClojureJvmOpts>("extractClojureJvmOpts") {
    group = "build setup"
    description = "Writes the combined :dev then :test :jvm-opts from deps.edn to build/clojure-jvm-opts.txt."
    depsEdn.set(File(repositoryRootDir, "deps.edn"))
    aliases.set(listOf("dev", "test"))
    clojureExecutable.set(clojureCliExecutable)
    repositoryRoot.set(repositoryRootDir)
    outputFile.set(layout.buildDirectory.file("clojure-jvm-opts.txt"))
}

// The classpath the composed-stack suites resolve against must contain artifacts that
// actually exist, so the classpath extraction is ordered after every module has been
// published to the local Maven repository. `module-verification` locates the shaded
// bookmarks jar through `modules.properties` and the local repository at run time, which
// is the same resolution order `metabase.compat.ModuleClassLoader` uses in production.
// (No cycle: publishing depends on jar/shadowJar tasks, never on tests.)
//
// BOTH extraction tasks need this ordering, not just the classpath one, and the reason is
// easy to miss. `deps.edn` lists `metabase.backend/clojure-compat` in its top-level
// `:deps` map (AAP §0.6.3), so tools.deps must RESOLVE that coordinate before it will do
// anything at all -- including answer `-Sdescribe`. Any `clojure` invocation therefore
// fails while the coordinate is unpublished, and `extractClojureJvmOpts` invokes `clojure`
// exactly as `extractClojureClasspath` does. Because the version is a hash of the
// `backend/` sources, the coordinate changes whenever those sources change, so the very
// first build after any edit here is the one that would fail -- observed as
// "Process 'command 'clojure'' finished with non-zero exit value 1" from
// `:extractClojureJvmOpts`, which names neither the coordinate nor the publication as the
// cause. Ordering both tasks the same way removes the hazard rather than documenting it.
listOf(extractClojureClasspath, extractClojureJvmOpts).forEach { extraction ->
    extraction.configure {
        dependsOn(rootProject.subprojects.map { "${it.path}:publishToMavenLocal" })
    }
}

/**
 * The retained-Clojure classpath as a lazily built `FileCollection`, carrying its own
 * task dependency. `clojure-compat` and `module-verification` build their test runtime
 * classpaths from this.
 *
 * The `builtBy` below travels with the COLLECTION and with anything that keeps the
 * collection itself — a `files(…)` wrapper, `dependsOn(collection)`,
 * `inputs.files(collection)`. It is lost the moment a consumer re-wraps the collection's
 * *value* in a plain `provider { }`, and that loss is silent: Gradle evaluates such a
 * provider while it computes task dependencies, so the consumer sees the not-yet-produced
 * state and nothing schedules the producer. That is why the Callable answers "nothing yet"
 * rather than throwing, and why the ordering contract is ALSO published explicitly as
 * `retainedClojureMachineryTasks` below.
 */
val retainedClojureClasspath: FileCollection = files(
    Callable {
        val file = extractClojureClasspath.get().outputFile.get().asFile
        if (file.isFile) {
            file.readLines().map(String::trim).filter(String::isNotEmpty).map(::File)
        } else {
            emptyList()
        }
    }
).builtBy(extractClojureClasspath)

extra["backendGroup"] = backendGroup
extra["backendVersion"] = backendVersion
extra["backendSourceHash"] = backendSourceHash
extra["portedModuleNames"] = rootProject.subprojects.map { it.name }.filterNot { it in seamExemptModules }.toSet()
extra["retainedClojureClasspath"] = retainedClojureClasspath
extra["retainedClojureClasspathFile"] = extractClojureClasspath.flatMap { it.outputFile }
extra["clojureJvmOptsFile"] = extractClojureJvmOpts.flatMap { it.outputFile }

// The ORDERING contract, published separately from the three value handles above: these are the two
// tasks that have to run before any of those handles reads anything. It is a list of `TaskProvider`s,
// which is exactly what `Task.dependsOn` accepts as-is, and it is deliberately independent of which
// handle a consumer chose for its value — a consumer reading a value through its own `provider { }`
// keeps no producer information at all (observed as `check` failing with "Could not determine the
// dependencies of task ':module-verification:test'" on a build tree where neither output file
// existed yet), so ordering must be reachable without inspecting a value.
extra["retainedClojureMachineryTasks"] = listOf(extractClojureClasspath, extractClojureJvmOpts)


// =====================================================================================
// 3. Detekt — configured from a generated YAML, and advisory by design
// =====================================================================================
//
// Detekt is retained for fast in-editor feedback on the seam rule, NOT as the gate
// (AAP §0.2.4). A source-level import rule cannot see a fully-qualified reference, a type
// used only as a local, or a type that appears only in a method signature; the bytecode
// check in section 4 can, and that is the control that fails the build.
//
// A future reader tempted to "strengthen" Detekt by flipping `ignoreFailures` should
// know what that trades away: `buildUponDefaultConfig = true` brings the whole default
// rule set, so the first unrelated style finding would then fail `check` and the
// architectural gate would be lost in the noise. Strengthen the bytecode check instead.
//
// The rule needs YAML, and the tree's committed path list contains no `detekt.yml` — so
// the configuration is generated into `backend/build/detekt/`, which is git-ignored. Two
// variants are produced because Detekt's configuration is per-project while the seam rule
// is not: ported modules get the rule, the two exempt modules do not.

/** Generates the Detekt YAML. `enforceSeamRule` controls whether `ForbiddenImport` is active. */
abstract class GenerateDetektConfig : DefaultTask() {

    @get:Input
    abstract val enforceSeamRule: Property<Boolean>

    @get:Input
    abstract val allowedCompatTypes: SetProperty<String>

    @get:Input
    abstract val forbiddenPackages: ListProperty<String>

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    @TaskAction
    fun generate() {
        val enforce = enforceSeamRule.get()
        val allowed = allowedCompatTypes.get().toList()
        val importGlobs = forbiddenPackages.get().flatMap { pkg ->
            val base = pkg.trimEnd('.')
            listOf("$base.*", "$base.**")
        }
        // Regex over the imported name: any `metabase.compat.<X>` where X is not one of
        // the allow-listed SPI types, including anything in a compat sub-package. The
        // negative lookahead is followed by a boundary so `HostRequestFactory` cannot be
        // mistaken for the allow-listed `HostRequest`.
        val compatPattern =
            "^metabase\\.compat\\.(?!(?:" + allowed.joinToString("|") + ")(?:\\.|\$)).*\$"
        val yaml = buildString {
            appendLine("# GENERATED FILE — do not edit.")
            appendLine("# Written by the :generateDetektConfig* tasks in backend/build.gradle.kts.")
            appendLine("# Detekt is advisory here: every Detekt task runs with ignoreFailures = true and the")
            appendLine("# failing seam control is the bytecode reference check (:verifySeamBytecode).")
            appendLine("style:")
            appendLine("  ForbiddenImport:")
            appendLine("    active: $enforce")
            appendLine("    imports:")
            importGlobs.forEach { appendLine("      - '$it'") }
            appendLine("    forbiddenPatterns: '$compatPattern'")
        }
        val target = outputFile.get().asFile
        target.parentFile.mkdirs()
        target.writeText(yaml)
    }
}

// Captured in a local because the task's own `forbiddenPackages` property shadows the
// script-level list inside the configuration lambda.
val seamForbiddenPackages: List<String> = forbiddenPackages

val generateDetektConfigPortedModule = tasks.register<GenerateDetektConfig>("generateDetektConfig") {
    group = "build setup"
    description = "Generates the Detekt configuration used by the ported modules (seam rule active)."
    enforceSeamRule.set(true)
    allowedCompatTypes.set(compatSpiAllowList)
    forbiddenPackages.set(seamForbiddenPackages)
    outputFile.set(layout.buildDirectory.file("detekt/config.yml"))
}

val generateDetektConfigExempt = tasks.register<GenerateDetektConfig>("generateDetektConfigExempt") {
    group = "build setup"
    description = "Generates the Detekt configuration used by clojure-compat and module-verification."
    enforceSeamRule.set(false)
    allowedCompatTypes.set(compatSpiAllowList)
    forbiddenPackages.set(seamForbiddenPackages)
    outputFile.set(layout.buildDirectory.file("detekt/config-exempt.yml"))
}

/**
 * `-PbackendDetekt=true|false` forces Detekt on or off; otherwise it runs only on a
 * daemon JVM it can survive (see `detektMaxDaemonJvm`). When it is skipped the tasks stay
 * in the `check` graph — `check --dry-run` still enumerates them — but do no work, which
 * is the only arrangement that keeps `check` green on a JDK 25 daemon without pretending
 * the analysis happened.
 */
val detektEnabled: Boolean = providers.gradleProperty("backendDetekt")
    .map(String::toBoolean)
    .getOrElse(JavaVersion.current() <= detektMaxDaemonJvm)

if (!detektEnabled) {
    logger.warn(
        "backend: Detekt is DISABLED because the Gradle daemon runs on JDK {} and Detekt 1.23.8 cannot analyse " +
            "inside a JVM newer than {} (intellij-core's JavaVersion.parse rejects it, and the plugin has no " +
            "process isolation). Run Gradle with JAVA_HOME set to a JDK {} and " +
            "-Dorg.gradle.java.installations.paths=<jdk{}>,<jdk{}> to include it, or force it with " +
            "-PbackendDetekt=true. This does not weaken the seam gate: :verifySeamBytecode and " +
            ":verifySeamStringLiterals are unaffected and remain wired into `check`.",
        JavaVersion.current(),
        detektMaxDaemonJvm,
        detektMaxDaemonJvm,
        jvmToolchainVersion,
        detektMaxDaemonJvm.majorVersion,
    )
}

// =====================================================================================
// 4. The three seam checks — "one seam, enforced on bytecode" (AAP §0.2.4)
// =====================================================================================
//
// Control 1 — dependency scope.       Complete for Clojure, deliberately silent about compat.
// Control 2 — bytecode references.    THE GATE. Complete by construction.
// Control 3 — source string literals. The one thing bytecode cannot show.

/**
 * Control 1 and the Scope A audit share one task type: both are assertions over the
 * component identifiers a module's configurations actually resolve to.
 *
 * Component identifiers arrive as `"<configuration>|<group>:<module>:<version>"` entries
 * so a single task can cover several configurations and still report which one carried a
 * violation. Only external modules are collected — project components are not
 * `ModuleComponentIdentifier`s — so first-party dependencies never register as findings.
 */
abstract class VerifyResolvedClasspath : DefaultTask() {

    @get:Input
    abstract val scopeDescription: Property<String>

    @get:Input
    abstract val componentIds: SetProperty<String>

    /** `group:module` globs (`*` allowed in either half) that must not resolve at all. */
    @get:Input
    abstract val forbiddenModules: ListProperty<String>

    /** `group:module` -> exact version that must resolve when the module is present. */
    @get:Input
    abstract val requiredVersions: MapProperty<String, String>

    /** `group:module` glob -> exact version; exactly one distinct module must match. */
    @get:Input
    abstract val uniqueModules: MapProperty<String, String>

    /** `group:module` entries that must be present at all. */
    @get:Input
    abstract val requiredModules: ListProperty<String>

    /**
     * Optional EXHAUSTIVE assertion: the exact `group:module:version` set the audited
     * configuration must resolve to — nothing added, nothing removed. Empty (the default)
     * leaves it switched off, so the two audits that only need presence/absence rules are
     * unaffected.
     *
     * Only meaningful when a single configuration is audited, because `componentIds` is a
     * union across configurations and this compares the union. `verifyParentClasspathContribution`
     * is the one user, and it audits exactly one.
     */
    @get:Input
    abstract val exactComponents: SetProperty<String>

    @get:OutputFile
    abstract val report: RegularFileProperty

    private fun globToRegex(glob: String): Regex =
        Regex("^" + glob.split("*").joinToString(".*") { Regex.escape(it) } + "$")

    @TaskAction
    fun verify() {
        data class Component(val configuration: String, val group: String, val module: String, val version: String) {
            val gm: String get() = "$group:$module"
            val gav: String get() = "$group:$module:$version"
        }

        val components = componentIds.get().mapNotNull { raw ->
            val (configuration, gav) = raw.split('|', limit = 2).let {
                if (it.size == 2) it[0] to it[1] else return@mapNotNull null
            }
            val parts = gav.split(':')
            if (parts.size < 3) null else Component(configuration, parts[0], parts[1], parts[2])
        }.sortedBy { "${it.configuration}|${it.gav}" }

        val failures = mutableListOf<String>()

        forbiddenModules.get().forEach { glob ->
            val pattern = globToRegex(glob)
            components.filter { pattern.matches(it.gm) }.forEach { found ->
                failures += "forbidden module '$glob' resolved as ${found.gav} on ${found.configuration}"
            }
        }

        requiredModules.get().forEach { gm ->
            if (components.none { it.gm == gm }) {
                failures += "required module '$gm' does not resolve on any audited configuration"
            }
        }

        requiredVersions.get().forEach { (gm, expected) ->
            components.filter { it.gm == gm }.forEach { found ->
                if (found.version != expected) {
                    failures += "expected $gm at $expected but ${found.configuration} resolved ${found.version}"
                }
            }
        }

        // The exhaustive check, when switched on. Both directions are failures and both are
        // named individually: an ADDITION means the parent classpath silently gained a jar,
        // and a REMOVAL means a documented jar is no longer there — either way the counts
        // stated in the build scripts and in backend/README.md have gone out of date.
        val expectedExact = exactComponents.get()
        if (expectedExact.isNotEmpty()) {
            val resolvedGavs = components.map { it.gav }.toSortedSet()
            (resolvedGavs - expectedExact).sorted().forEach { unexpected ->
                failures += "unexpected artifact '$unexpected' resolved; the audited set is exactly " +
                    "[${expectedExact.sorted().joinToString(", ")}]. If the addition is intended, update the " +
                    "jar count and the artifact list in backend/build.gradle.kts (verifyParentClasspathContribution), " +
                    "backend/clojure-compat/build.gradle.kts and backend/README.md, then add it here"
            }
            (expectedExact - resolvedGavs).sorted().forEach { missing ->
                failures += "expected artifact '$missing' no longer resolves; the audited set is exactly " +
                    "[${expectedExact.sorted().joinToString(", ")}]. If the removal is intended, update the " +
                    "jar count and the artifact list in backend/build.gradle.kts (verifyParentClasspathContribution), " +
                    "backend/clojure-compat/build.gradle.kts and backend/README.md, then drop it here"
            }
        }

        uniqueModules.get().forEach { (glob, expected) ->
            val pattern = globToRegex(glob)
            val matched = components.filter { pattern.matches(it.gm) }
            val distinct = matched.map { it.gm }.distinct()
            when {
                distinct.isEmpty() ->
                    failures += "expected exactly one module matching '$glob' at $expected, found none"
                distinct.size > 1 ->
                    failures += "expected exactly one module matching '$glob' but found ${distinct.size}: " +
                        matched.map { it.gav }.distinct().sorted().joinToString(", ")
                else -> matched.filter { it.version != expected }.forEach { found ->
                    failures += "expected the single '$glob' module at $expected but ${found.configuration} " +
                        "resolved ${found.gav}"
                }
            }
        }

        val target = report.get().asFile
        target.parentFile.mkdirs()
        target.writeText(
            buildString {
                appendLine("# ${scopeDescription.get()}")
                appendLine("# ${components.size} resolved external component(s)")
                appendLine()
                components.forEach { appendLine("${it.configuration}\t${it.gav}") }
                appendLine()
                if (failures.isEmpty()) {
                    appendLine("# RESULT: pass")
                } else {
                    appendLine("# RESULT: ${failures.size} failure(s)")
                    failures.forEach { appendLine("# - $it") }
                }
            }
        )

        if (failures.isNotEmpty()) {
            throw GradleException(
                buildString {
                    appendLine("${scopeDescription.get()}: ${failures.size} failure(s).")
                    failures.forEach { appendLine("  - $it") }
                    append("Full resolved inventory: $target")
                }
            )
        }
    }
}


/**
 * The PUBLICATION shape gate (QA finding #3).
 *
 * ### Why a separate gate, when `verifyResolvedClasspathPins` already exists
 *
 * The two audits look similar and measure opposite directions. `VerifyResolvedClasspath`
 * asks what *this build* resolves — an inward question, answered by the dependency graph.
 * This task asks what *a consumer* is told, which is answered only by the bytes of the
 * generated POM and Gradle Module Metadata. Those two answers diverged: resolution was
 * correct while the published POM carried a ten-entry `<dependencyManagement>` block that
 * AAP §0.6.2 does not commission, because Gradle copies constraints declared on a
 * publishable bucket into the published model. Nothing in the build measured the published
 * side, so the leak was invisible until QA parsed the artifact in `~/.m2`.
 *
 * ### What it asserts, and why each assertion is here
 *
 *  - **The coordinate**, so a version-scheme regression is caught at the artifact rather
 *    than in `deps.edn`.
 *  - **The exact `<dependencies>` set**, both directions. An addition is a jar silently
 *    added to the tools.deps parent classpath (Scope B, AAP §0.6.2); a removal is a
 *    runtime dependency that consumers will no longer get.
 *  - **No `<dependencyManagement>` at all.** This is the finding. Dependency management
 *    contributes no artifact, so it cannot break Scope B — but a POM is a contract with
 *    every consumer that reads it, and a Maven build depending on this artifact would
 *    inherit five kotlin-test versions it never asked for.
 *  - **No `<parent>`**, because a parent POM is the other way managed versions arrive.
 *  - **No `<optional>` and no `<exclusions>`**, both of which change what a consumer
 *    resolves without appearing in the dependency list.
 *  - **The same set in Gradle Module Metadata, with no `dependencyConstraints`.** GMM is
 *    what Gradle consumers actually read — `deps.edn` does not, but a reviewer checking
 *    only the POM would have missed that constraints reach the module metadata too, so
 *    both files are asserted and both are recorded in the report.
 *  - **Whether GMM should exist at all.** The shaded `bookmarks` publication deliberately
 *    publishes none (its `generateMetadataFileFor…` task is SKIPPED, because a Shadow
 *    publication carries no software component), and an artifact that started advertising
 *    a richer model would be a change in what the host resolves.
 *
 * Expected values are stated LITERALLY by the caller, exactly as the two resolution audits
 * state their versions literally: deriving them from the catalog or from the publication
 * would make the gate circular — a wrong pin would then audit itself as correct.
 *
 * Module metadata is taken as a `FileCollection` rather than an `@InputFile` on purpose:
 * for a publication that produces none the declared path never materialises, and an
 * `@InputFile` would fail with "file does not exist" instead of letting this task report
 * the absence as the expectation it is.
 */
abstract class VerifyPublishedPomShape : DefaultTask() {

    @get:Input
    abstract val publicationDescription: Property<String>

    /** `group:artifact:version` the POM must declare for itself. */
    @get:Input
    abstract val expectedCoordinate: Property<String>

    /** The exact `group:artifact:version` set the POM's `<dependencies>` must declare. */
    @get:Input
    abstract val expectedDependencies: SetProperty<String>

    /** POM scopes a declared dependency may carry. Anything else is a finding. */
    @get:Input
    abstract val allowedScopes: SetProperty<String>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val pomFile: RegularFileProperty

    /** The generated `module.json`, if the publication produces one. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val moduleMetadataFiles: ConfigurableFileCollection

    /** True when the publication is expected to publish Gradle Module Metadata. */
    @get:Input
    abstract val moduleMetadataExpected: Property<Boolean>

    @get:OutputFile
    abstract val report: RegularFileProperty

    /** Parses a POM with DOCTYPE and external entities refused, closing the XXE surface. */
    private fun parse(file: File): org.w3c.dom.Document {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = false
        runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        return factory.newDocumentBuilder().parse(file)
    }

    private fun Element.childText(tag: String): String? =
        (0 until childNodes.length)
            .mapNotNull { childNodes.item(it) as? Element }
            .firstOrNull { it.nodeName == tag }
            ?.textContent
            ?.trim()

    private fun Element.childElements(tag: String): List<Element> =
        (0 until childNodes.length)
            .mapNotNull { childNodes.item(it) as? Element }
            .filter { it.nodeName == tag }

    @TaskAction
    fun verify() {
        val failures = mutableListOf<String>()
        val pom = pomFile.get().asFile
        val document = parse(pom)
        val project = document.documentElement

        // ---- the coordinate ----------------------------------------------------------
        val coordinate = listOf("groupId", "artifactId", "version")
            .map { project.childText(it) ?: "(missing)" }
            .joinToString(":")
        if (coordinate != expectedCoordinate.get()) {
            failures += "the POM declares coordinate '$coordinate' but '${expectedCoordinate.get()}' was expected"
        }

        // ---- managed versions and inherited models must not appear -------------------
        // `getElementsByTagName` walks the whole document, which is what is wanted here:
        // a <dependencyManagement> block anywhere in the model is a finding, whether it
        // sits under <project> or inside a <profile>.
        val managementBlocks = document.getElementsByTagName("dependencyManagement").length
        if (managementBlocks > 0) {
            val managed = document.getElementsByTagName("dependencyManagement").let { blocks ->
                (0 until blocks.length)
                    .mapNotNull { blocks.item(it) as? Element }
                    .flatMap { block ->
                        block.getElementsByTagName("dependency").let { entries ->
                            (0 until entries.length).mapNotNull { entries.item(it) as? Element }
                        }
                    }
                    .map { entry ->
                        listOf("groupId", "artifactId", "version")
                            .map { entry.childText(it) ?: "?" }
                            .joinToString(":")
                    }
                    .sorted()
            }
            failures += "the POM carries $managementBlocks <dependencyManagement> block(s) with " +
                "${managed.size} managed version(s) [${managed.joinToString(", ")}]. AAP §0.6.2 commissions a " +
                "POM that declares this publication's runtime dependencies and nothing more. Gradle writes " +
                "constraints declared on a PUBLISHABLE bucket (implementation, runtimeOnly, api) into the POM " +
                "as dependency management and into Gradle Module Metadata as dependencyConstraints; declare " +
                "them on a dependency-scope bucket the resolvable classpaths extend instead — see " +
                "`kotlinRuntimePins` in backend/build.gradle.kts"
        }
        if (project.childElements("parent").isNotEmpty()) {
            failures += "the POM declares a <parent>, which imports a managed dependency model into every " +
                "consumer. AAP §0.6.2 commissions a self-contained POM"
        }

        // ---- the declared dependency set, exactly ------------------------------------
        val declared = project.childElements("dependencies")
            .flatMap { it.childElements("dependency") }
        val declaredGavs = declared.map { entry ->
            listOf("groupId", "artifactId", "version")
                .map { entry.childText(it) ?: "(missing)" }
                .joinToString(":")
        }
        val expected = expectedDependencies.get()
        (declaredGavs.toSortedSet() - expected).forEach { unexpected ->
            failures += "unexpected published dependency '$unexpected'; the contracted set is " +
                (if (expected.isEmpty()) "EMPTY (this publication must declare no dependency at all)"
                else "exactly [${expected.sorted().joinToString(", ")}]") +
                ". A published dependency is a jar every consumer resolves, so an addition changes the " +
                "tools.deps parent classpath (Scope B, AAP §0.6.2)"
        }
        (expected - declaredGavs.toSortedSet()).forEach { missing ->
            failures += "contracted published dependency '$missing' is not declared by the POM; consumers " +
                "would resolve this publication without it"
        }
        val scopes = allowedScopes.get()
        declared.forEach { entry ->
            val gav = listOf("groupId", "artifactId", "version")
                .map { entry.childText(it) ?: "(missing)" }
                .joinToString(":")
            val scope = entry.childText("scope") ?: "compile"
            if (scope !in scopes) {
                failures += "published dependency '$gav' has scope '$scope'; only " +
                    "[${scopes.sorted().joinToString(", ")}] put an artifact on a consumer's classpath the way " +
                    "this publication requires"
            }
            if (entry.childText("optional")?.equals("true", ignoreCase = true) == true) {
                failures += "published dependency '$gav' is <optional>true</optional>, so a consumer silently " +
                    "resolves this publication without it"
            }
            if (entry.childElements("exclusions").isNotEmpty()) {
                failures += "published dependency '$gav' carries <exclusions>, which changes what a consumer " +
                    "resolves without appearing in the dependency list"
            }
        }

        // ---- Gradle Module Metadata --------------------------------------------------
        // Parsed as text rather than as JSON: the two assertions are the presence of a
        // key and the set of `group`/`module`/`requires` triples, both of which a small
        // regex answers exactly, and the build takes on no JSON dependency for it. The
        // file is generated by Gradle, so its formatting is not a variable.
        val metadata = moduleMetadataFiles.files.filter { it.isFile }
        val metadataLines = mutableListOf<String>()
        if (moduleMetadataExpected.get()) {
            if (metadata.isEmpty()) {
                failures += "no Gradle Module Metadata was generated, but this publication is expected to " +
                    "publish it: Gradle consumers would silently fall back to the POM"
            }
            metadata.forEach { file ->
                val text = file.readText()
                if (text.contains("\"dependencyConstraints\"")) {
                    val constrained = Regex("\"module\"\\s*:\\s*\"([^\"]+)\"")
                        .findAll(text.substringAfter("\"dependencyConstraints\""))
                        .map { it.groupValues[1] }
                        .take(12)
                        .toList()
                    failures += "${file.name} carries \"dependencyConstraints\" (first modules: " +
                        "${constrained.joinToString(", ")}). Gradle Module Metadata is what Gradle consumers " +
                        "read, so a constraint here is as binding as a published dependency; move the pins to " +
                        "a dependency-scope bucket (see `kotlinRuntimePins` in backend/build.gradle.kts)"
                }
                // Variant dependencies, as `group:module:requires` triples. Object order
                // inside a GMM dependency entry is fixed by the generator.
                val metadataGavs = Regex(
                    "\"group\"\\s*:\\s*\"([^\"]+)\"\\s*,\\s*\"module\"\\s*:\\s*\"([^\"]+)\"\\s*," +
                        "\\s*\"version\"\\s*:\\s*\\{\\s*\"requires\"\\s*:\\s*\"([^\"]+)\""
                ).findAll(text).map { "${it.groupValues[1]}:${it.groupValues[2]}:${it.groupValues[3]}" }
                    .toSortedSet()
                metadataLines += metadataGavs.map { "${file.name}\t$it" }
                (metadataGavs - expected).forEach { unexpected ->
                    failures += "${file.name} declares dependency '$unexpected', which is not in the " +
                        "contracted set [${expected.sorted().joinToString(", ")}]"
                }
                (expected - metadataGavs).forEach { missing ->
                    failures += "${file.name} does not declare contracted dependency '$missing', so a Gradle " +
                        "consumer and a Maven consumer of the same artifact would resolve different graphs"
                }
            }
        } else if (metadata.isNotEmpty()) {
            failures += "Gradle Module Metadata was generated (${metadata.joinToString { it.name }}) for a " +
                "publication contracted to publish none. The shaded module jar is resolved by coordinate from " +
                "the local repository and must stay dependency-free in every model it publishes (AAP §0.6.3)"
        }

        val target = report.get().asFile
        target.parentFile.mkdirs()
        target.writeText(
            buildString {
                appendLine("# ${publicationDescription.get()}")
                appendLine("# POM: $pom")
                appendLine("# coordinate: $coordinate")
                appendLine("# <dependencyManagement> blocks: $managementBlocks (contract: 0)")
                appendLine(
                    "# Gradle Module Metadata: " +
                        (if (metadata.isEmpty()) "none" else metadata.joinToString { it.name }) +
                        " (expected: ${if (moduleMetadataExpected.get()) "yes" else "none"})"
                )
                appendLine()
                appendLine("# published dependencies (${declaredGavs.size})")
                declared.forEach { entry ->
                    val gav = listOf("groupId", "artifactId", "version")
                        .map { entry.childText(it) ?: "(missing)" }
                        .joinToString(":")
                    appendLine("pom\t$gav\tscope=${entry.childText("scope") ?: "compile"}")
                }
                metadataLines.sorted().forEach { appendLine(it) }
                appendLine()
                appendLine("# contracted dependencies (${expected.size})")
                expected.sorted().forEach { appendLine("contract\t$it") }
                appendLine()
                if (failures.isEmpty()) {
                    appendLine("# RESULT: pass")
                } else {
                    appendLine("# RESULT: ${failures.size} failure(s)")
                    failures.forEach { appendLine("# - $it") }
                }
            }
        )

        if (failures.isNotEmpty()) {
            throw GradleException(
                buildString {
                    appendLine("${publicationDescription.get()}: ${failures.size} failure(s).")
                    failures.forEach { appendLine("  - $it") }
                    append("Full publication shape report: $target")
                }
            )
        }
        logger.lifecycle(
            "{}: {} published dependency/dependencies, no managed versions, no constraints -> {}",
            publicationDescription.get(),
            declaredGavs.size,
            target,
        )
    }
}


/**
 * Serialises every write into the local Maven repository, across processes as well as within this
 * build (QA finding #9).
 *
 * ### The failure this exists to remove
 *
 * `publishToMavenLocal` writes each artifact into `~/.m2/repository/<group>/<artifact>/<version>/`
 * IN PLACE. For a moment the jar there is the length the writer has got to rather than the length
 * the archive needs, and anything reading it in that moment reads a truncated zip. QA hit exactly
 * that: two `publishToMavenLocal` runs against one local repository while a locator probe read the
 * artifact, 20 unusable reads out of 3 129. The reader side is now hardened separately -- see
 * `ModuleArtifactLocator`, which copies the file privately and reads it end to end before a
 * classloader sees it -- but hardening the reader alone leaves the window open for every OTHER
 * reader of that repository: a running Metabase JVM resolving the coordinate through tools.deps,
 * `clojure -Spath`, a sibling Gradle build. So the writer is made exclusive too.
 *
 * ### Why a `BuildService`, and why two locks
 *
 * A `BuildService` is the only Gradle construct with a lifetime longer than a task and shorter than
 * the machine: it is instantiated once per build, shared by every task that declares `usesService`,
 * and closed when the build finishes -- which is what makes [close] a reliable last-resort release
 * for a publish that failed while holding the lock.
 *
 *  - **The in-process semaphore** guarantees this JVM never asks for the file lock twice.
 *    `backend/gradle.properties` sets `org.gradle.parallel=true`, so `:clojure-compat` and
 *    `:bookmarks` do publish concurrently, and a second `FileChannel.tryLock()` from the same JVM
 *    raises `OverlappingFileLockException` rather than waiting -- the lock is owned by the JVM, not
 *    by the thread. `maxParallelUsages = 1` on the service registration asks Gradle's scheduler for
 *    the same thing; the semaphore is what makes it true regardless of how the scheduler behaves.
 *  - **The file lock** is what reaches other processes: two `./gradlew publishToMavenLocal`
 *    invocations, or this build and a sibling checkout's build, sharing one `~/.m2`.
 *
 * ### Why it cannot deadlock
 *
 * There is exactly one lock, it is never acquired while another is held, and no task waits on a
 * task that needs it. So there is no cycle to deadlock on; the worst case is waiting, and that is
 * bounded by [Parameters.waitSeconds] and reported with the holder named rather than hanging for
 * ever. The bound matters because the holder may be a process this build cannot see.
 */
abstract class LocalMavenPublicationGuard :
    BuildService<LocalMavenPublicationGuard.Parameters>, AutoCloseable {

    interface Parameters : BuildServiceParameters {
        /** Absolute path of the lock file; it lives beside the repository it guards. */
        val lockFile: Property<String>

        /** How long to wait for the lock before failing with the holder named. */
        val waitSeconds: Property<Int>
    }

    private val serviceLogger = Logging.getLogger(LocalMavenPublicationGuard::class.java)

    /** Fair, so a queue of publish tasks is served in order rather than by luck. */
    private val inProcess = Semaphore(1, true)

    @Volatile
    private var channel: FileChannel? = null

    @Volatile
    private var lock: FileLock? = null

    /** Task path of the current holder, for diagnostics and to reject a foreign release. */
    @Volatile
    private var holder: String? = null

    /**
     * Takes the repository lock for [owner], blocking until it is free.
     *
     * On any failure the in-process permit is released again, so a timeout does not wedge the rest
     * of the build: the next publish task gets a clean attempt and its own diagnostic.
     */
    fun acquire(owner: String) {
        val waitSeconds = parameters.waitSeconds.get()
        if (!inProcess.tryAcquire(waitSeconds.toLong(), TimeUnit.SECONDS)) {
            throw GradleException(
                "$owner waited ${waitSeconds}s for the local Maven repository lock held by " +
                    "${holder ?: "another task in this build"} and gave up. Publication into " +
                    "${parameters.lockFile.get()}'s repository is serialised so no reader can see a " +
                    "half-written artifact; a publish that FAILED while holding the lock keeps it " +
                    "until the build finishes, so check for an earlier publication failure first."
            )
        }
        try {
            val lockPath = Paths.get(parameters.lockFile.get())
            lockPath.parent?.let { Files.createDirectories(it) }
            val opened = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            try {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(waitSeconds.toLong())
                var held: FileLock? = null
                var waitedForAnotherProcess = false
                while (held == null) {
                    // `tryLock` returns null when ANOTHER PROCESS holds the lock and raises when this
                    // JVM already does. The semaphore above rules the second case out; catching it
                    // anyway keeps a scheduling surprise a wait rather than a build failure.
                    held = try {
                        opened.tryLock()
                    } catch (overlapping: OverlappingFileLockException) {
                        serviceLogger.info(
                            "$owner found this JVM already holding ${parameters.lockFile.get()}; waiting",
                            overlapping,
                        )
                        null
                    }
                    if (held == null) {
                        waitedForAnotherProcess = true
                        if (System.nanoTime() >= deadline) {
                            throw GradleException(
                                "$owner waited ${waitSeconds}s for ${parameters.lockFile.get()}, which " +
                                    "another process holds, and gave up. Another publication into the same " +
                                    "local Maven repository is in progress; publication is serialised so no " +
                                    "reader sees a half-written artifact. Wait for it to finish and retry, " +
                                    "or publish into a private repository with -Dmaven.repo.local=<dir>."
                            )
                        }
                        Thread.sleep(LOCK_POLL_MILLISECONDS)
                    }
                }
                if (waitedForAnotherProcess) {
                    serviceLogger.lifecycle(
                        "$owner acquired the local Maven repository lock after waiting for another publisher."
                    )
                }
                channel = opened
                lock = held
                holder = owner
            } catch (failure: Throwable) {
                opened.close()
                throw failure
            }
        } catch (failure: Throwable) {
            inProcess.release()
            throw failure
        }
    }

    /**
     * Releases the lock taken by [owner].
     *
     * A release from anything that is not the current holder is logged and ignored rather than
     * acted on: over-releasing the permit would let two publishers write at once, which is the
     * defect this class exists to prevent.
     */
    fun release(owner: String) {
        if (holder != owner) {
            serviceLogger.info(
                "$owner asked to release the local Maven repository lock, which is held by " +
                    "${holder ?: "nobody"}; ignored."
            )
            return
        }
        releaseHeld(owner)
    }

    private fun releaseHeld(owner: String) {
        try {
            lock?.takeIf { it.isValid }?.release()
        } catch (failure: IOException) {
            // Reported, never silent: a lock that could not be released is released by the OS when
            // this JVM exits, so the build's own result stands, but the next publisher may wait.
            serviceLogger.warn("Could not release the local Maven repository lock held by $owner", failure)
        }
        try {
            channel?.close()
        } catch (failure: IOException) {
            serviceLogger.warn("Could not close the local Maven repository lock file after $owner", failure)
        }
        lock = null
        channel = null
        holder = null
        inProcess.release()
    }

    /**
     * Last-resort release at build finish.
     *
     * A `doLast` action does not run when the task's own action threw, and Gradle offers no
     * per-task `finally`, so a publish that fails mid-write would otherwise leave the lock held for
     * as long as this JVM lives -- which for a warm daemon is a long time. Closing the service is
     * the one hook that always runs.
     */
    override fun close() {
        val stranded = holder
        if (stranded != null) {
            serviceLogger.warn(
                "Releasing the local Maven repository lock still held by $stranded at build finish; " +
                    "that publication must have failed while holding it."
            )
            releaseHeld(stranded)
        }
    }

    private companion object {
        /** Poll interval while another PROCESS holds the lock. Short: publishing takes ~1 s. */
        const val LOCK_POLL_MILLISECONDS: Long = 100L
    }
}

/**
 * The local Maven repository this build publishes into and `ModuleClassLoader` reads from.
 *
 * Resolved the same way on both sides -- `maven.repo.local` when set, otherwise
 * `~/.m2/repository` -- which is also what Gradle's `publishToMavenLocal` does in the absence of a
 * `settings.xml` naming a different `localRepository`. If one did, Gradle would publish there while
 * this function named the default: the lock would still serialise correctly, because every build
 * computes the same lock path from the same property, and the byte comparison below would simply
 * find nothing to compare and publish. Wrong in the safe direction, by construction.
 */
fun localMavenRepositoryRoot(): File {
    val configured = System.getProperty("maven.repo.local")
    return if (configured.isNullOrBlank()) {
        File(System.getProperty("user.home"), ".m2/repository")
    } else {
        File(configured)
    }
}

/** Maven-local file name of a publication artifact: `<artifact>-<version>[-<classifier>].<ext>`. */
private fun mavenLocalFileName(artifactId: String, version: String, artifact: MavenArtifact): String =
    buildString {
        append(artifactId).append('-').append(version)
        artifact.classifier?.takeIf { it.isNotEmpty() }?.let { append('-').append(it) }
        artifact.extension?.takeIf { it.isNotEmpty() }?.let { append('.').append(it) }
    }

/** True when both files hold exactly the same bytes. Length first, so the common answer is cheap. */
private fun fileContentsEqual(left: File, right: File): Boolean {
    if (left.length() != right.length()) {
        return false
    }
    val leftBuffer = ByteArray(CONTENT_COMPARISON_BUFFER_BYTES)
    val rightBuffer = ByteArray(CONTENT_COMPARISON_BUFFER_BYTES)
    left.inputStream().buffered().use { leftStream ->
        right.inputStream().buffered().use { rightStream ->
            while (true) {
                val leftRead = leftStream.readNBytes(leftBuffer, 0, leftBuffer.size)
                val rightRead = rightStream.readNBytes(rightBuffer, 0, rightBuffer.size)
                if (leftRead != rightRead) {
                    return false
                }
                if (leftRead == 0) {
                    return true
                }
                if (!Arrays.equals(leftBuffer, 0, leftRead, rightBuffer, 0, rightRead)) {
                    return false
                }
            }
        }
    }
}

/** 64 KiB: one pass over the 26 MB shaded jar in a few hundred reads. */
private val CONTENT_COMPARISON_BUFFER_BYTES: Int = 64 * 1024

/**
 * True when the local Maven repository already holds byte-identical files for EVERY artifact this
 * publication would write, so writing them again would only reopen the window a reader can fall
 * into (QA finding #9).
 *
 * ### Why comparing bytes is the right test here, and a marker file is not
 *
 * The publication version is a hash of this tree's sources (AAP §0.6.3), so a source change moves
 * the coordinate and lands in a directory that holds nothing. The case this skips is therefore the
 * common one: publishing an unchanged tree again, which `bb backend-publish`, `bin/build.sh`, the
 * CI action and every `check` on a fresh workspace all do. What makes the test safe is that it
 * compares the bytes that WOULD be written against the bytes that ARE there -- so a jar that
 * differs for a reason the version cannot see (a different JDK, a different Gradle, a hand-edited
 * repository) is republished rather than assumed current. A "I published this before" marker would
 * have skipped exactly that case.
 *
 * `maven-metadata-local.xml` is checked separately and only for the version's presence: it carries
 * `<lastUpdated>` and a `<latest>`, so it is never byte-identical between two publishes and cannot
 * be part of the comparison. Requiring the version to be listed is what keeps a repository whose
 * metadata was deleted from being left inconsistent by a skip; its `<latest>` may name a different
 * version afterwards, which no consumer here reads -- `deps.edn` and `modules.properties` both name
 * exact versions (AAP §0.6.3).
 *
 * Any doubt publishes: a missing source file, an unreadable target, an empty artifact list.
 */
private fun localMavenRepositoryAlreadyHolds(
    repositoryRoot: File,
    groupId: String,
    artifactId: String,
    version: String,
    artifacts: List<MavenArtifact>,
    explain: (String) -> Unit,
): Boolean {
    if (artifacts.isEmpty()) {
        explain("the publication declares no artifact, so nothing can be compared")
        return false
    }
    val artifactDirectory = File(repositoryRoot, groupId.replace('.', '/')).resolve(artifactId)
    val versionDirectory = File(artifactDirectory, version)
    if (!versionDirectory.isDirectory) {
        explain("$versionDirectory does not exist yet")
        return false
    }
    artifacts.forEach { artifact ->
        val source = artifact.file
        val target = File(versionDirectory, mavenLocalFileName(artifactId, version, artifact))
        if (!source.isFile) {
            explain("the artifact to publish, $source, is not a file")
            return false
        }
        if (!target.isFile) {
            explain("$target is missing")
            return false
        }
        val identical = try {
            fileContentsEqual(source, target)
        } catch (unreadable: IOException) {
            explain("$target could not be compared with $source ($unreadable)")
            return false
        }
        if (!identical) {
            explain("$target differs from $source (${target.length()} vs ${source.length()} bytes)")
            return false
        }
    }
    val metadata = File(artifactDirectory, "maven-metadata-local.xml")
    val listsVersion = try {
        metadata.isFile && metadata.readText().contains("<version>$version</version>")
    } catch (unreadable: IOException) {
        explain("$metadata could not be read ($unreadable)")
        return false
    }
    if (!listsVersion) {
        explain("$metadata does not list version $version")
        return false
    }
    return true
}


/**
 * Control 2 — the bytecode reference check. **This is the gate.**
 *
 * It reads every `.class` file the module compiles and collects the type names its
 * constant pool references, failing the build on any `clojure.*` name and on any
 * `metabase.compat.*` name outside the eight SPI types.
 *
 * Operating on compiled output rather than source is what makes the control complete: it
 * catches an import, a fully-qualified reference, a type used only as a local, and a type
 * that appears only in a method signature alike — none of which a source-level import
 * rule sees.
 *
 * The class file is parsed directly rather than through a bytecode library, so the build
 * takes on no new dependency for it. Two kinds of entry are collected:
 *
 *  - `CONSTANT_Class` entries, which carry an internal name (`a/b/C`) or an array
 *    descriptor (`[La/b/C;`);
 *  - every `CONSTANT_Utf8` entry, scanned for object descriptors of the form
 *    `La/b/C;`. Field and method descriptors and generic `Signature` attributes live
 *    there and *not* in `CONSTANT_Class`, so a type that only ever appears in a signature
 *    would otherwise be invisible. Scanning all Utf8 entries over-approximates slightly
 *    — a string literal that happens to spell a descriptor is also caught — which is the
 *    safe direction, and it costs no false negatives.
 */
abstract class VerifySeamBytecode : DefaultTask() {

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val classDirectories: ConfigurableFileCollection

    @get:Input
    abstract val allowedCompatTypes: SetProperty<String>

    @get:Input
    abstract val compatPackagePrefix: Property<String>

    @get:Input
    abstract val forbiddenPackagePrefixes: ListProperty<String>

    @get:OutputFile
    abstract val report: RegularFileProperty

    private data class Reference(val type: String, val kind: String)

    private data class Violation(val classFile: String, val type: String, val kind: String, val reason: String)

    /** Object descriptors: `La/b/C;`. Kotlin emits `-` in some mangled names, so allow it. */
    private val descriptorRegex =
        Regex("""L([A-Za-z_$][A-Za-z0-9_$\-]*(?:/[A-Za-z0-9_$\-]+)*);""")

    private val primitiveDescriptors = setOf('B', 'C', 'D', 'F', 'I', 'J', 'S', 'Z', 'V')

    /** Turn a `CONSTANT_Class` value into a dotted binary name, or `null` for primitive arrays. */
    private fun normaliseClassEntry(raw: String): String? {
        var name = raw.trimStart('[')
        if (name.length == 1 && name.first() in primitiveDescriptors) return null
        if (name.startsWith("L") && name.endsWith(";")) name = name.substring(1, name.length - 1)
        if (name.isEmpty()) return null
        return name.replace('/', '.')
    }

    /**
     * Reads the constant pool of a class file. Returns the `CONSTANT_Class` values and
     * every `CONSTANT_Utf8` value. `DataInputStream.readUTF` is used for Utf8 entries
     * because it implements exactly the JVM's modified-UTF-8 encoding, length prefix
     * included.
     */
    private fun readConstantPool(bytes: ByteArray): Pair<List<String>, List<String>> {
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val magic = input.readInt()
            require(magic == -0x35014542) { "not a class file (magic 0x%08x)".format(magic) }
            input.readUnsignedShort() // minor version
            input.readUnsignedShort() // major version
            val entryCount = input.readUnsignedShort()
            val utf8 = HashMap<Int, String>(entryCount)
            val classNameIndices = ArrayList<Int>()
            var index = 1
            while (index < entryCount) {
                when (val tag = input.readUnsignedByte()) {
                    1 -> utf8[index] = input.readUTF()
                    7 -> classNameIndices += input.readUnsignedShort()
                    8, 16, 19, 20 -> input.skipBytes(2)
                    3, 4, 9, 10, 11, 12, 17, 18 -> input.skipBytes(4)
                    5, 6 -> {
                        input.skipBytes(8)
                        index++ // long and double occupy two constant-pool slots
                    }
                    15 -> input.skipBytes(3)
                    else -> throw GradleException("unsupported constant-pool tag $tag at index $index")
                }
                index++
            }
            return classNameIndices.mapNotNull { utf8[it] } to utf8.values.toList()
        }
    }

    private fun referencesIn(bytes: ByteArray): Set<Reference> {
        val (classEntries, utf8Entries) = readConstantPool(bytes)
        val references = LinkedHashSet<Reference>()
        classEntries.forEach { raw ->
            normaliseClassEntry(raw)?.let { references += Reference(it, "CONSTANT_Class entry") }
        }
        utf8Entries.forEach { value ->
            descriptorRegex.findAll(value).forEach { match ->
                references += Reference(match.groupValues[1].replace('/', '.'), "descriptor or generic signature")
            }
        }
        return references
    }

    private fun reasonFor(type: String, allowed: Set<String>, compatPrefix: String, forbidden: List<String>): String? {
        forbidden.forEach { prefix ->
            if (type == prefix.trimEnd('.') || type.startsWith(prefix)) {
                return "package '${prefix.trimEnd('.')}' may not be referenced outside backend/clojure-compat"
            }
        }
        if (type.startsWith(compatPrefix)) {
            val remainder = type.removePrefix(compatPrefix)
            val topLevel = remainder.substringBefore('$')
            if (topLevel.contains('.') || topLevel !in allowed) {
                return "not one of the ${allowed.size} allow-listed ${compatPrefix.trimEnd('.')} SPI types " +
                    "(${allowed.sorted().joinToString(", ")})"
            }
        }
        return null
    }

    @TaskAction
    fun verify() {
        val allowed = allowedCompatTypes.get()
        val compatPrefix = compatPackagePrefix.get()
        val forbidden = forbiddenPackagePrefixes.get()
        val violations = mutableListOf<Violation>()
        var inspected = 0

        classDirectories.filter { it.isDirectory }.forEach { root ->
            root.walkTopDown()
                .filter { it.isFile && it.name.endsWith(".class") }
                .sortedBy { it.invariantSeparatorsPath }
                .forEach { classFile ->
                    inspected++
                    val relative = classFile.relativeTo(root).invariantSeparatorsPath
                    referencesIn(classFile.readBytes()).forEach { reference ->
                        reasonFor(reference.type, allowed, compatPrefix, forbidden)?.let { reason ->
                            violations += Violation(relative, reference.type, reference.kind, reason)
                        }
                    }
                }
        }

        val target = report.get().asFile
        target.parentFile.mkdirs()
        target.writeText(
            buildString {
                appendLine("# Seam bytecode reference check")
                appendLine("# $inspected class file(s) inspected across ${classDirectories.files.size} output location(s)")
                appendLine("# allow-listed ${compatPrefix.trimEnd('.')} types: ${allowed.sorted().joinToString(", ")}")
                appendLine("# forbidden packages: ${forbidden.joinToString(", ") { it.trimEnd('.') }}")
                appendLine()
                if (violations.isEmpty()) {
                    appendLine("# RESULT: pass")
                } else {
                    appendLine("# RESULT: ${violations.size} violation(s)")
                    violations.forEach { appendLine("${it.classFile}\t${it.type}\t${it.kind}\t${it.reason}") }
                }
            }
        )

        if (inspected == 0) {
            logger.info("Seam bytecode reference check: no class files found — nothing to verify.")
        }

        if (violations.isNotEmpty()) {
            // Every violation is reported, not just the first: a check that stops at one
            // makes a genuine breach expensive to fix.
            throw GradleException(
                buildString {
                    appendLine("Seam violation: ${violations.size} forbidden type reference(s) in compiled output.")
                    violations.forEach {
                        appendLine("  - ${it.classFile}")
                        appendLine("      references ${it.type} (${it.kind})")
                        appendLine("      ${it.reason}")
                    }
                    appendLine("Only these types may cross the seam: ${allowed.sorted().joinToString(", ")}.")
                    append("Full report: $target")
                }
            )
        }
    }
}

/**
 * Control 3 — the string-literal scan.
 *
 * Reflective lookup by name leaves no constant-pool *type* reference, so it is the one
 * evasion the bytecode check cannot see. This task extracts the string literals from the
 * module's Kotlin sources and rejects `clojure.` anywhere and `metabase.compat.<X>` for
 * any X outside the allow-list.
 *
 * Literals are extracted with a small lexer rather than by grepping the file, so a
 * comment or KDoc that legitimately *describes* the seam — as several in this tree do —
 * does not fail the build. Two limitations are deliberate and worth knowing:
 *
 *  - a name assembled at run time (`"clo" + "jure.lang.IFn"`, or a name read from a
 *    resource) is not detectable by any source-level scan;
 *  - the text inside a `${…}` template expression is treated as literal text, so a
 *    forbidden name appearing there is reported by this task rather than by the bytecode
 *    check. That direction is safe.
 */
abstract class VerifySeamStringLiterals : DefaultTask() {

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Input
    abstract val allowedCompatTypes: SetProperty<String>

    @get:Input
    abstract val compatPackagePrefix: Property<String>

    @get:Input
    abstract val forbiddenPackagePrefixes: ListProperty<String>

    /** Used only to render module-relative paths in the report; not an input. */
    @get:Internal
    abstract val baseDirectory: DirectoryProperty

    @get:OutputFile
    abstract val report: RegularFileProperty

    private data class Literal(val line: Int, val text: String)

    private data class Violation(val file: String, val line: Int, val match: String, val reason: String)

    /** Extracts Kotlin string literals, skipping comments (nesting included) and char literals. */
    private fun extractLiterals(source: String): List<Literal> {
        val literals = mutableListOf<Literal>()
        var index = 0
        var line = 1
        var blockCommentDepth = 0
        val length = source.length

        fun advance(count: Int) {
            repeat(count) {
                if (index < length && source[index] == '\n') line++
                index++
            }
        }

        while (index < length) {
            val ch = source[index]
            when {
                blockCommentDepth > 0 -> when {
                    source.startsWith("/*", index) -> { blockCommentDepth++; advance(2) }
                    source.startsWith("*/", index) -> { blockCommentDepth--; advance(2) }
                    else -> advance(1)
                }
                source.startsWith("/*", index) -> { blockCommentDepth = 1; advance(2) }
                source.startsWith("//", index) -> {
                    while (index < length && source[index] != '\n') advance(1)
                }
                source.startsWith("\"\"\"", index) -> {
                    val startLine = line
                    advance(3)
                    val builder = StringBuilder()
                    while (index < length && !source.startsWith("\"\"\"", index)) {
                        builder.append(source[index]); advance(1)
                    }
                    advance(3)
                    literals += Literal(startLine, builder.toString())
                }
                ch == '"' -> {
                    val startLine = line
                    advance(1)
                    val builder = StringBuilder()
                    while (index < length && source[index] != '"') {
                        if (source[index] == '\\' && index + 1 < length) {
                            // Keep the escaped character; the escape marker itself is not
                            // part of the value and must not terminate the literal.
                            builder.append(source[index + 1]); advance(2)
                        } else if (source[index] == '\n') {
                            break // unterminated literal; do not run past the line
                        } else {
                            builder.append(source[index]); advance(1)
                        }
                    }
                    if (index < length && source[index] == '"') advance(1)
                    literals += Literal(startLine, builder.toString())
                }
                ch == '\'' -> {
                    advance(1)
                    while (index < length && source[index] != '\'') {
                        if (source[index] == '\\') advance(2) else advance(1)
                    }
                    if (index < length) advance(1)
                }
                else -> advance(1)
            }
        }
        return literals
    }

    @TaskAction
    fun verify() {
        val allowed = allowedCompatTypes.get()
        val compatPrefix = compatPackagePrefix.get()
        val compatRegex = Regex(Regex.escape(compatPrefix) + """([A-Za-z_$][A-Za-z0-9_$]*)""")
        val forbiddenRegexes = forbiddenPackagePrefixes.get().map { it to Regex(Regex.escape(it)) }
        val violations = mutableListOf<Violation>()
        var inspected = 0

        val base = baseDirectory.orNull?.asFile
        sources.files.filter { it.isFile && it.name.endsWith(".kt") }
            .sortedBy { it.invariantSeparatorsPath }
            .forEach { sourceFile ->
                inspected++
                val relative = if (base == null) {
                    sourceFile.invariantSeparatorsPath
                } else {
                    sourceFile.relativeTo(base).invariantSeparatorsPath
                }
                extractLiterals(sourceFile.readText()).forEach { literal ->
                    forbiddenRegexes.forEach { (prefix, regex) ->
                        regex.findAll(literal.text).forEach { _ ->
                            violations += Violation(
                                relative,
                                literal.line,
                                prefix,
                                "a string literal naming '${prefix.trimEnd('.')}' is a reflective reference " +
                                    "across the seam",
                            )
                        }
                    }
                    compatRegex.findAll(literal.text).forEach { match ->
                        val simpleName = match.groupValues[1]
                        if (simpleName !in allowed) {
                            violations += Violation(
                                relative,
                                literal.line,
                                match.value,
                                "a string literal naming a non-allow-listed ${compatPrefix.trimEnd('.')} type " +
                                    "is a reflective reference across the seam",
                            )
                        }
                    }
                }
            }

        val target = report.get().asFile
        target.parentFile.mkdirs()
        target.writeText(
            buildString {
                appendLine("# Seam string-literal scan")
                appendLine("# $inspected Kotlin source file(s) inspected")
                appendLine()
                if (violations.isEmpty()) {
                    appendLine("# RESULT: pass")
                } else {
                    appendLine("# RESULT: ${violations.size} violation(s)")
                    violations.forEach { appendLine("${it.file}:${it.line}\t${it.match}\t${it.reason}") }
                }
            }
        )

        if (violations.isNotEmpty()) {
            throw GradleException(
                buildString {
                    appendLine("Seam violation: ${violations.size} forbidden string literal(s) in module sources.")
                    violations.forEach { appendLine("  - ${it.file}:${it.line} contains '${it.match}' — ${it.reason}") }
                    append("Full report: $target")
                }
            )
        }
    }
}


// =====================================================================================
// 5. Licence inventory helpers (AAP §0.6.3)
// =====================================================================================
//
// The shaded module jar hides Spring, Exposed, Jackson, Kotlin and Hibernate Validator
// from the basis-walking licence report in `bin/build/src/build.clj`, which can no longer
// see them because they are not in the tools.deps basis. The task registered per module
// below resolves that module's `runtimeClasspath`, reads each POM's `licenses` block, and
// writes the inventory `bin/build.sh` appends to
// `resources/license-backend-third-party.txt`.
//
// The reusable logic lives HERE so ownership is unambiguous and the task is never defined
// twice: `backend/bookmarks/build.gradle.kts` only *configures* the instance it inherits
// (for example `tasks.named("generateLicenseInventory") { … }`).

/** Reads `<licenses><license>` names from a POM, following `<parent>` when the POM declares none. */
fun licenceNamesFrom(pomFile: File, resolvePom: (String, String, String) -> File?, depth: Int = 0): List<String> {
    if (depth > 5) return emptyList()
    val document = runCatching {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = false
        // POMs never carry a DOCTYPE; refusing one closes the XXE surface entirely.
        runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        factory.newDocumentBuilder().parse(pomFile)
    }.getOrNull() ?: return emptyList()

    val licenceNodes = document.getElementsByTagName("license")
    val names = (0 until licenceNodes.length).mapNotNull { position ->
        val element = licenceNodes.item(position) as? Element ?: return@mapNotNull null
        val name = element.getElementsByTagName("name").item(0)?.textContent?.trim()
        val url = element.getElementsByTagName("url").item(0)?.textContent?.trim()
        when {
            name.isNullOrEmpty() -> null
            url.isNullOrEmpty() -> name
            else -> "$name ($url)"
        }
    }.distinct()
    if (names.isNotEmpty()) return names

    val parentNodes = document.getElementsByTagName("parent")
    val parent = (0 until parentNodes.length)
        .mapNotNull { parentNodes.item(it) as? Element }
        .firstOrNull { it.parentNode?.nodeName == "project" }
        ?: return emptyList()
    fun child(tag: String) = parent.getElementsByTagName(tag).item(0)?.textContent?.trim()
    val group = child("groupId") ?: return emptyList()
    val artifact = child("artifactId") ?: return emptyList()
    val version = child("version") ?: return emptyList()
    val parentPom = resolvePom(group, artifact, version) ?: return emptyList()
    return licenceNamesFrom(parentPom, resolvePom, depth + 1)
}

/** Component ids a configuration actually resolves to, tagged with the configuration name. */
fun resolvedComponentIds(target: Project, configurationName: String): Provider<Set<String>> =
    target.configurations.named(configurationName).flatMap { configuration ->
        configuration.incoming.artifacts.resolvedArtifacts.map { artifacts ->
            artifacts
                .mapNotNull { it.id.componentIdentifier as? ModuleComponentIdentifier }
                .map { "$configurationName|${it.group}:${it.module}:${it.version}" }
                .toSet()
        }
    }

// =====================================================================================
// 6. Shared conventions and per-module wiring
// =====================================================================================

allprojects {
    group = backendGroup
    version = backendVersion
}

// =====================================================================================
// The local-Maven publication guard (QA finding #9)
// =====================================================================================
//
// One shared service, registered here so every module's `PublishToMavenLocal` task uses the same
// instance and the same lock file. `maxParallelUsages = 1` asks Gradle's scheduler not to run two
// of those tasks at once -- `org.gradle.parallel=true` in `gradle.properties` means it otherwise
// would -- and the service's own semaphore makes that true regardless.
//
// The wait bound is generous on purpose: publishing this tree takes a second or two, but the lock
// is shared with every other process using the same `~/.m2`, so the bound is there to turn a
// genuinely stuck holder into a diagnosable failure rather than to police normal contention. It is
// overridable for a constrained machine with `-PbackendPublishLockWaitSeconds=<n>`.
val publicationLockWaitSeconds: Int =
    (findProperty("backendPublishLockWaitSeconds") as String?)?.toIntOrNull() ?: 600

val localMavenPublicationGuard: Provider<LocalMavenPublicationGuard> =
    gradle.sharedServices.registerIfAbsent(
        "localMavenPublicationGuard",
        LocalMavenPublicationGuard::class.java,
    ) {
        // Beside the repository it guards, so two builds sharing a repository share the lock and a
        // build pointed at its own `-Dmaven.repo.local` locks only itself.
        parameters.lockFile.set(File(localMavenRepositoryRoot(), ".metabase-backend-publish.lock").absolutePath)
        parameters.waitSeconds.set(publicationLockWaitSeconds)
        maxParallelUsages.set(1)
    }

subprojects {
    val moduleProject = this

    // Kotlin JVM, Detekt and maven-publish are conventions of every module. The Kotlin
    // `plugin.spring` (all-open) plugin and Shadow are applied by the one module that
    // needs each, because making every module's classes non-final or shaded would be
    // wrong for `clojure-compat` (parent classpath, ordinary POM) and meaningless for
    // `module-verification` (no main source set).
    apply(plugin = "org.jetbrains.kotlin.jvm")
    apply(plugin = "io.gitlab.arturbosch.detekt")
    apply(plugin = "maven-publish")

    // Publications themselves are declared by each module's own build script: compat
    // publishes an ordinary POM carrying kotlin-stdlib, and `bookmarks` publishes the
    // shaded artifact with NO dependencies. Declaring a default `from(components["java"])`
    // publication here would silently put Spring and Jakarta Servlet 6.1 on the tools.deps
    // parent classpath beside Jetty EE9's Servlet 5.0 — the exact collision the
    // child-first classloader exists to avoid — so this script deliberately declares none.

    /** True for every module the one-seam rule applies to. See `seamExemptModules`. */
    val isPortedModule = moduleProject.name !in seamExemptModules

    extensions.configure<KotlinJvmProjectExtension>("kotlin") {
        jvmToolchain(jvmToolchainVersion)
        compilerOptions {
            allWarningsAsErrors.set(warningsAsErrors)
            // No explicit jvmTarget: the toolchain above already fixes it, and restating
            // it is the standard way to get the two out of step. No `-Xjvm-default` and no
            // opt-in flags are set, because nothing in the tree requires them.
        }
    }

    // ---- The Kotlin runtime pin -------------------------------------------------------
    //
    // AAP §0.6.2: a catalog entry is not a constraint and a project property does not
    // override a BOM imported through `platform(...)`, so Spring Boot 4.1.0's managed
    // Kotlin 2.3.21 would otherwise win over the pinned 2.3.20. Two things make the pin
    // stick: no module imports the Boot BOM as a platform for the Kotlin coordinates, and
    // these `strictly` constraints, inherited by every module.
    //
    // The constrained version is read from the *applied compiler*, not from the catalog,
    // so the runtime artifacts can never drift from the compiler that produced the
    // bytecode. The catalog still owns the pin — it is what selects the plugin version —
    // and the Scope A audit below asserts the resolved result against a literal 2.3.20,
    // which is what catches a catalog that pins the wrong version.
    val kotlinRuntimeVersion = moduleProject.getKotlinPluginVersion()
    val pinnedKotlinArtifacts = listOf(
        "kotlin-stdlib",
        "kotlin-stdlib-common",
        "kotlin-stdlib-jdk7",
        "kotlin-stdlib-jdk8",
        "kotlin-reflect",
        "kotlin-test",
        "kotlin-test-common",
        "kotlin-test-annotations-common",
        "kotlin-test-junit",
        "kotlin-test-junit5",
    )
    // WHERE the constraints go, and why not on the obvious buckets (QA finding #3).
    //
    // Declaring them on `implementation`/`runtimeOnly` — which is what this did — pins
    // resolution correctly and then LEAKS: Gradle copies constraints from a publishable
    // bucket into the published POM as a <dependencyManagement> block and into Gradle
    // Module Metadata as `dependencyConstraints`, so the compat POM carried ten managed
    // Kotlin versions (four stdlib variants, reflect and five kotlin-test artifacts) on top
    // of its real dependencies. AAP §0.6.2/§0.10.3 commission a compat POM that declares
    // the Kotlin runtime and nothing more, and a POM is a contract with every consumer that
    // reads it — a Maven build depending on this artifact would silently inherit five
    // test-framework versions it never asked for. The measured contract, not the prose one,
    // is what `verifyPublishedPomShape` (below) now asserts.
    //
    // The fix is a bucket that resolution sees and publication does not. `kotlinRuntimePins`
    // is a dependency-scope configuration — never consumable, never resolvable, so it belongs
    // to no variant and reaches neither the POM nor the module metadata — and the four
    // resolvable classpaths extend it. Constraints are inherited through `extendsFrom`, so
    // `strictly` keeps exactly the force it had: a dependency requesting Boot's managed
    // 2.3.21 still fails the build with a version-conflict message rather than being
    // silently downgraded (which is what `resolutionStrategy.force` would have done, and why
    // it was not used). Declaring the constraints directly on the resolvable classpaths is
    // not an option either — Gradle 9 rejects that with "Dependency constraints can not be
    // declared against the `compileClasspath` configuration".
    //
    // The compat publication's own closure is unchanged by this: four jars — itself, the
    // Kotlin runtime artifacts it declares and `org.jetbrains:annotations`, which
    // kotlin-stdlib brings transitively. That set is asserted rather than asserted-in-prose;
    // see `verifyParentClasspathContribution` below, which also records what the *full
    // Metabase basis* does with it.
    val kotlinRuntimePins = moduleProject.configurations.dependencyScope("kotlinRuntimePins") {
        description = "Kotlin runtime version pins (strictly $kotlinRuntimeVersion). A dependency-scope " +
            "bucket on purpose: the four resolvable classpaths extend it, so the pin binds resolution, " +
            "while no published variant does, so nothing reaches the POM or the module metadata."
    }
    // Exactly the four classpaths the Java/Kotlin plugin creates. `compileClasspath` and
    // `runtimeClasspath` cover the main source set (and, through `runtimeClasspath`, what the
    // Shadow plugin folds into the shaded jar); the two test classpaths cover the test source
    // set. Matched by name rather than by role so this cannot accidentally attach the bucket
    // to a consumable variant.
    val pinnedClasspathNames = setOf(
        "compileClasspath",
        "runtimeClasspath",
        "testCompileClasspath",
        "testRuntimeClasspath",
    )
    // ---- The Jackson 3 security pin (QA finding S8-1) ---------------------------------
    //
    // Boot 4.1.0 MANAGES Jackson 3.1.4, and `tools.jackson.core:jackson-databind` 3.0.0
    // through 3.1.4 is affected by GHSA-5gvw-p9qm-jgwh / CVE-2026-59889 (CVSS 6.5,
    // CWE-863): `@JsonView` authorization is bypassed for an `@JsonUnwrapped` container
    // property during deserialization. Fixed in 3.1.5 — confirmed against OSV, which gives
    // the `tools.jackson.core:jackson-databind` range as introduced 3.0.0, fixed 3.1.5, and
    // confirmed present on Central for all three coordinates below.
    //
    // WHY THE VERSION MOVES AND THE BOOT VERSION DOES NOT. Jackson is not one of the four
    // versions the port request pins (Kotlin 2.3.20, Gradle 9.5.1, Spring Boot 4.1.0,
    // Exposed 1.3.0); AAP §0.6.1 records 3.1.4 only as the version Boot 4.1.0 manages. The
    // obvious-looking alternative — moving to Boot 4.1.1, which manages 3.1.5 — would break
    // a request pin in order to fix a dependency that can be pinned directly, so it is
    // rejected. Boot stays at 4.1.0 and the Scope A audit below asserts that literally.
    //
    // WHY A SEPARATE BUCKET AND NOT THE CATALOG ENTRY. Exactly the reason AAP §0.6.2 gives
    // for Kotlin, and it applies verbatim: a catalog entry is not a constraint, and only
    // `jackson-module-kotlin` is DECLARED — `jackson-core` and `jackson-databind` arrive
    // transitively through `spring-boot-jackson`, at Boot's managed version, so the catalog
    // key alone would move one coordinate of three and leave the vulnerable databind in
    // place. `strictly` on all three is what binds RESOLUTION, which is the only evidence a
    // pin has any force here (the shaded module's POM is intentionally empty).
    //
    // WHY IT IS ITS OWN dependencyScope BUCKET rather than constraints on the classpaths, or
    // entries added to `kotlinRuntimePins`: Gradle 9 rejects a constraint declared directly
    // against `compileClasspath`, a publishable bucket would copy the constraints into the
    // published POM as <dependencyManagement> and into module metadata as
    // dependencyConstraints (the defect `verifyPublishedPomShape` exists to catch), and
    // keeping the two pins in separate buckets keeps each one's `because` reason and its
    // failure message about a single subject. The bucket is inherited by every module, like
    // the Kotlin one: only `bookmarks` resolves Jackson at all, and a constraint adds no
    // dependency, so it is inert everywhere else — including `module-verification`, whose
    // classpath gate forbids `tools.jackson` outright.
    //
    // The version is read from the catalog rather than restated, because the catalog is where
    // this fact is stated once (see `jacksonPinnedVersion` in the shared constants, which is
    // where the read has to happen — the `libs` accessor does not exist on a subproject); the
    // Scope A audit asserts the resolved result against a literal 3.1.5, which is what would
    // catch a catalog moved back to an affected version.
    val pinnedJacksonArtifacts = listOf(
        // The vulnerable artifact itself.
        "tools.jackson.core:jackson-databind",
        // Streaming core: Jackson requires the aligned set at one version, and a 3.1.4 core
        // beside a 3.1.5 databind is an unsupported combination rather than a smaller change.
        "tools.jackson.core:jackson-core",
        // The one Jackson coordinate this tree declares; it must not be the artifact that
        // drags the managed 3.1.4 back in through its own databind requirement.
        "tools.jackson.module:jackson-module-kotlin",
    )
    val jacksonRuntimePins = moduleProject.configurations.dependencyScope("jacksonRuntimePins") {
        description = "Jackson 3 version pins (strictly $jacksonPinnedVersion, the fix for " +
            "GHSA-5gvw-p9qm-jgwh / CVE-2026-59889). A dependency-scope bucket for the same reason as " +
            "kotlinRuntimePins: the four resolvable classpaths extend it, so the pin binds resolution, " +
            "while no published variant does, so nothing reaches the POM or the module metadata."
    }
    moduleProject.configurations
        .matching { candidate -> candidate.name in pinnedClasspathNames }
        .configureEach { extendsFrom(kotlinRuntimePins.get(), jacksonRuntimePins.get()) }
    dependencies {
        constraints {
            pinnedKotlinArtifacts.forEach { artifactName ->
                add(kotlinRuntimePins.name, "org.jetbrains.kotlin:$artifactName") {
                    version { strictly(kotlinRuntimeVersion) }
                    because(
                        "Kotlin is pinned at $kotlinRuntimeVersion by the version catalog; Spring Boot " +
                            "4.1.0 manages a newer Kotlin and must not win (AAP §0.6.2)."
                    )
                }
            }
            pinnedJacksonArtifacts.forEach { coordinate ->
                add(jacksonRuntimePins.name, coordinate) {
                    version { strictly(jacksonPinnedVersion) }
                    because(
                        "Spring Boot 4.1.0 manages Jackson 3.1.4, and tools.jackson.core:jackson-databind " +
                            "3.0.0-3.1.4 is affected by GHSA-5gvw-p9qm-jgwh / CVE-2026-59889 (@JsonView " +
                            "bypass on an @JsonUnwrapped container during deserialization). $jacksonPinnedVersion " +
                            "carries the fix; the aligned core/databind/module set moves together, and the " +
                            "request-pinned Spring Boot 4.1.0 does not move (QA finding S8-1)."
                    )
                }
            }
        }
    }
    // `com.fasterxml.jackson.core:jackson-annotations` is deliberately NOT pinned here. It is
    // the one Jackson type shared across the seam — the child loader delegates it parent-first
    // — so its version is the HOST's, transitively resolved 2.21 (`deps.edn` pins jackson-core
    // and jackson-databind at 2.21.5 but not annotations, and no 2.21.5 annotations release
    // exists). jackson-bom 3.1.5 keeps `jackson.version.annotations` at 2.21, so the upgrade
    // above does not move it; a constraint here could only ever move it away from the host's
    // version, which is the one thing that must not happen.

    // ---- Detekt ----------------------------------------------------------------------
    val detektConfigTask = if (isPortedModule) generateDetektConfigPortedModule else generateDetektConfigExempt
    extensions.configure<DetektExtension>("detekt") {
        buildUponDefaultConfig = true
        // Advisory by design — see section 3. The failing seam control is the bytecode check.
        ignoreFailures = true
        autoCorrect = false
        config.setFrom(detektConfigTask.flatMap { it.outputFile })
    }
    tasks.withType<Detekt>().configureEach {
        jvmTarget = detektMaxDaemonJvm.majorVersion
        dependsOn(detektConfigTask)
        enabled = detektEnabled
    }
    tasks.withType<DetektCreateBaselineTask>().configureEach {
        jvmTarget = detektMaxDaemonJvm.majorVersion
        dependsOn(detektConfigTask)
        enabled = detektEnabled
    }

    // ---- Test conventions ------------------------------------------------------------
    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        // Required verbatim by AAP §0.5.1: this is what stops a mis-wired classpath from
        // producing a green run that proved nothing, which is precisely the failure mode
        // `module-verification` is exposed to.
        failOnNoDiscoveredTests = true

        // The test JVM's timezone, encoding, locale, logging and mb.* settings come from
        // `deps.edn`'s `:dev` then `:test` aliases, read at execution time. Nothing is
        // restated here: timezone, encoding and locale are exactly what the timestamp and
        // error-body parity of AAP §0.10.2 measures.
        dependsOn(extractClojureJvmOpts)
        jvmArgumentProviders.add(
            moduleProject.objects.newInstance<FileLinesArgumentProvider>().apply {
                argumentsFile.set(extractClojureJvmOpts.flatMap { it.outputFile })
            }
        )

        // Application-database selection. The `:db/<engine>` aliases select an engine through
        // JVM properties, not environment variables, so the same two properties are
        // forwarded here — supplied either as system properties (`-Dmb.db.type=…`) or as
        // Gradle properties (`-Pmb.db.type=…`). Gradle emits system properties after
        // `jvmArgs`, so these win over anything the aliases contributed, which is the
        // same precedence `-A:dev:test:db/postgres-latest` produces. `./gradlew check`
        // can therefore be run on H2, PostgreSQL and MySQL with no build-script edit.
        // MariaDB is treated as MySQL throughout, matching the repository's own matrix.
        engineSelectionProperties.forEach { propertyName ->
            val supplied = moduleProject.providers.systemProperty(propertyName)
                .orElse(moduleProject.providers.gradleProperty(propertyName))
            if (supplied.isPresent) {
                systemProperty(propertyName, supplied.get())
            }
        }

        // A per-project temporary directory, so nothing a test JVM writes — or reclaims — reaches
        // the host's shared one. Two independent reasons, both of them concrete:
        //
        //  - `ModuleClassLoader` takes a 26 MB private copy of the module artifact before it loads
        //    from it (the TOCTOU fix for QA finding S7-1), and `locateModuleArtifact` is driven for
        //    real by `ModulePackagingTest`, `BookmarkConcurrentCreateTest` and `BookmarksUnionQueryTest`.
        //    With the platform default those copies land in the host's temporary directory, which on a
        //    shared build host belongs to everyone.
        //  - the same class now sweeps stale copies of its own on first use (QA finding Issue 3), and a
        //    test run must not be able to reclaim a file it did not create. The sweep is careful — an
        //    age threshold plus a live-holder probe — but "careful about someone else's directory" is a
        //    weaker property than "confined to its own", and this is what makes it the latter.
        //
        // The directory is created eagerly because the JVM does not create `java.io.tmpdir` and every
        // `Files.createTempFile` in the run would otherwise fail.
        val testTemporaryDirectory = layout.buildDirectory.dir("tmp/test-jvm").get().asFile
        doFirst { testTemporaryDirectory.mkdirs() }
        systemProperty("java.io.tmpdir", testTemporaryDirectory.absolutePath)

        testLogging {
            events("failed", "skipped")
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showStackTraces = true
        }
    }

    // ---- Licence inventory -----------------------------------------------------------
    val inventoryFile = rootProject.layout.buildDirectory
        .file("licenses/${moduleProject.name}-third-party.txt")
    val licenceInventory = tasks.register("generateLicenseInventory") {
        group = "verification"
        description = "Writes the third-party licence inventory for this module's runtimeClasspath into " +
            "backend/build/licenses/${moduleProject.name}-third-party.txt."
        outputs.file(inventoryFile)
        // Resolution is only meaningful against the current dependency graph, and the
        // inventory is cheap, so it is never considered up to date.
        outputs.upToDateWhen { false }
        // This is the one task in the tree that is not configuration-cache compatible, and
        // it is so by necessity: reading a POM's <licenses> block — and following <parent>
        // to find it — requires resolving artifacts that are only known once the graph has
        // been resolved, which means the DependencyHandler at execution time. Gradle's
        // supported escape hatch is to declare it, so `--configuration-cache check`
        // succeeds and merely discards the entry rather than failing. Everything else here
        // (the version identity, both Clojure extraction tasks, all three seam checks and
        // the Scope A audit) is cache-clean and verified as such.
        notCompatibleWithConfigurationCache(
            "Resolves Maven POM artifacts, including parent POMs, through detached configurations, which " +
                "requires the project's DependencyHandler at execution time."
        )
        val configurations = moduleProject.configurations
        val dependencyHandler = moduleProject.dependencies
        val modulePath = moduleProject.path
        val moduleGroup = backendGroup
        val reportVersion = backendVersion
        val strict = licenseStrict
        doLast {
            val classpath = configurations.findByName(runtimeClasspathName)
                ?: throw GradleException(
                    "$modulePath has no '$runtimeClasspathName' configuration, so no licence inventory can be " +
                        "produced for it."
                )
            val resolvePom: (String, String, String) -> File? = { group, artifact, version ->
                runCatching {
                    val notation = dependencyHandler.create("$group:$artifact:$version@pom")
                    configurations.detachedConfiguration(notation)
                        .apply { isTransitive = false }
                        .resolve()
                        .firstOrNull()
                }.getOrNull()
            }
            val components = classpath.incoming.artifacts.resolvedArtifacts.get()
                .mapNotNull { it.id.componentIdentifier as? ModuleComponentIdentifier }
                .distinctBy { "${it.group}:${it.module}:${it.version}" }
                // First-party Gradle modules are excluded: they are covered by the
                // repository's own licence and are not third-party dependencies. This is
                // also why neither internal GAV can ever land in the without-licence
                // bucket below.
                .filterNot { it.group == moduleGroup }
                .sortedBy { "${it.group}:${it.module}:${it.version}" }

            val licensed = linkedMapOf<String, String>()
            val withoutLicence = mutableListOf<String>()
            components.forEach { component ->
                val gav = "${component.group}:${component.module}:${component.version}"
                val pom = resolvePom(component.group, component.module, component.version)
                val names = if (pom == null) emptyList() else licenceNamesFrom(pom, resolvePom)
                if (names.isEmpty()) withoutLicence += gav else licensed[gav] = names.joinToString("; ")
            }

            val target = inventoryFile.get().asFile
            target.parentFile.mkdirs()
            target.writeText(
                buildString {
                    appendLine("Third-party licence inventory for Gradle module $modulePath")
                    appendLine("Backend publication version: $reportVersion")
                    appendLine("Configuration: $runtimeClasspathName")
                    appendLine(
                        "Every artifact below is embedded in the module's shaded jar, so it is invisible to the " +
                            "tools.deps basis walked by bin/build/src/build.clj. bin/build.sh appends this file " +
                            "to resources/license-backend-third-party.txt."
                    )
                    appendLine(
                        "First-party components in group '$moduleGroup' are omitted: they are covered by the " +
                            "repository's own licence and are not third-party dependencies."
                    )
                    appendLine()
                    licensed.forEach { (gav, licence) -> appendLine("$gav\t$licence") }
                    appendLine()
                    appendLine("# without-license: ${withoutLicence.size}")
                    withoutLicence.forEach { appendLine("# $it") }
                }
            )

            if (withoutLicence.isNotEmpty()) {
                withoutLicence.forEach {
                    logger.error("Missing License: {} (module {})", it, modulePath)
                }
                if (strict) {
                    throw GradleException(
                        "${withoutLicence.size} artifact(s) on $modulePath's $runtimeClasspathName have no " +
                            "declared licence: ${withoutLicence.joinToString(", ")}. Full inventory: $target"
                    )
                }
                logger.warn(
                    "backend: {} artifact(s) on {}'s {} have no declared licence; they are recorded in {}. " +
                        "Reported rather than fatal, matching bin/build/src/build.clj. Use " +
                        "-PbackendLicenseStrict=true to fail the build instead.",
                    withoutLicence.size,
                    modulePath,
                    runtimeClasspathName,
                    target,
                )
            }
            logger.lifecycle("Licence inventory for {}: {} third-party artifact(s) -> {}", modulePath, licensed.size, target)
        }
    }

    // ---- Publication into the local Maven repository: exclusive, and a no-op when current -----
    //
    // QA finding #9. `publishToMavenLocal` overwrites the artifact IN PLACE, so for a moment the
    // jar in `~/.m2` is shorter than its own central directory says -- and QA measured a reader
    // falling into that window 20 times in 3 129 reads while two publishes raced. Two changes here,
    // and they cover different halves of the problem:
    //
    //   1. Each publish holds an exclusive, cross-process lock on the repository for its whole
    //      duration, so two publishers can never interleave their writes. This is what protects the
    //      FIRST write of a coordinate, which nothing else can.
    //   2. A publish whose artifacts are already there, byte for byte, does not write at all. This
    //      is what removes the common case entirely: `bb backend-publish`, `bin/build.sh`, the CI
    //      action and every `check` on a fresh workspace all publish an unchanged tree, and each one
    //      of those was previously an in-place rewrite that a reader could fall into. Readers that
    //      know nothing about the lock -- a running Metabase JVM, `clojure -Spath`, a sibling
    //      checkout's build -- are protected only by this half.
    //
    // The comparison happens INSIDE the critical section, after the lock is taken: deciding to skip
    // and then not holding the lock would mean deciding against bytes another publisher was already
    // rewriting. `StopExecutionException` is how a `doFirst` skips the publish action itself; it also
    // skips the `doLast`, which is why the release is issued before the throw, and the service's
    // `close()` covers the remaining case of a publish that fails while holding the lock.
    tasks.withType<PublishToMavenLocal>().configureEach {
        val publishTask = this
        val taskPath = publishTask.path
        val guard = localMavenPublicationGuard
        val repositoryRoot = localMavenRepositoryRoot()
        usesService(guard)

        doFirst {
            val taskLogger = logger
            val service = guard.get()
            service.acquire(taskPath)
            val reasons = mutableListOf<String>()
            val alreadyCurrent = try {
                val normalised = (publishTask.publication as MavenPublicationInternal).asNormalisedPublication()
                localMavenRepositoryAlreadyHolds(
                    repositoryRoot = repositoryRoot,
                    groupId = normalised.groupId,
                    artifactId = normalised.artifactId,
                    version = normalised.version,
                    artifacts = normalised.allArtifacts.toList(),
                ) { reason -> reasons += reason }
            } catch (failure: Exception) {
                // Publishing is always the safe answer, so a comparison that cannot be made is not
                // a build failure -- but it is reported, because a comparison that never succeeds
                // silently turns this optimisation off.
                taskLogger.info(
                    "$taskPath could not compare the local Maven repository with what it would " +
                        "publish; publishing unconditionally.",
                    failure,
                )
                false
            }
            if (alreadyCurrent) {
                service.release(taskPath)
                taskLogger.lifecycle(
                    "$taskPath: $repositoryRoot already holds byte-identical artifacts for this " +
                        "coordinate; not rewriting them (a rewrite is a window a reader can fall into)."
                )
                throw StopExecutionException(
                    "The local Maven repository already holds this publication byte for byte."
                )
            }
            reasons.firstOrNull()?.let { reason ->
                taskLogger.info("$taskPath is writing to $repositoryRoot because $reason.")
            }
        }

        doLast { guard.get().release(taskPath) }
    }

    // ---- The publication shape gate (QA finding #3) -----------------------------------
    //
    // What a consumer is told is a separate measurement from what this build resolves, and
    // only the second one was gated. The published compat POM carried a ten-entry
    // <dependencyManagement> block that AAP §0.6.2 does not commission — Gradle had copied
    // the Kotlin `strictly` constraints out of the publishable buckets they were declared on
    // — and no task in the tree looked at the published model, so it took QA parsing the
    // artifact in ~/.m2 to find it. The constraints now live on `kotlinRuntimePins` (see
    // above) and this gate is what keeps that true: the contract is measured on the
    // generated POM and module metadata rather than described in a comment.
    //
    // Expected values are stated literally, for the same reason the two resolution audits
    // state their versions literally — deriving them from the catalog or from the
    // publication itself would make the gate circular.
    val publicationContract: Triple<String, Set<String>, Boolean>? = when (moduleProject.name) {
        // AAP §0.6.2: the compat POM declares the Kotlin runtime and nothing else. Both
        // entries are `api` in the module's own script, which Gradle publishes at POM scope
        // `compile`. Gradle Module Metadata is expected: compat is an ordinary library and
        // Gradle consumers should read the richer model.
        "clojure-compat" -> Triple(
            "maven",
            setOf(
                "org.jetbrains.kotlin:kotlin-stdlib:2.3.20",
                "org.jetbrains.kotlin:kotlin-reflect:2.3.20",
            ),
            true,
        )
        // AAP §0.4.4/§0.6.3: the shaded module publishes NO dependency in any model. A
        // declared dependency here would put Spring and Jakarta Servlet 6.1 on the
        // tools.deps parent classpath beside Jetty EE9's Servlet 5.0. The Shadow
        // publication carries no software component, so Gradle skips module metadata
        // generation entirely — asserted rather than assumed, because an artifact that
        // started advertising a richer model would change what the host resolves.
        "bookmarks" -> Triple("shadow", emptySet<String>(), false)
        else -> null
    }
    if (publicationContract != null) {
        val (publicationName, contractedDependencies, expectsModuleMetadata) = publicationContract
        val publicationSuffix = publicationName.replaceFirstChar { it.uppercaseChar() }
        val publicationShapeGate = tasks.register<VerifyPublishedPomShape>("verifyPublishedPomShape") {
            group = "verification"
            description = "Asserts the shape of the '$publicationName' publication's generated POM and Gradle " +
                "module metadata: the contracted dependency set exactly, no managed versions, no constraints."
            val pomTask = moduleProject.tasks.named<GenerateMavenPom>(
                "generatePomFileFor${publicationSuffix}Publication"
            )
            val metadataTask = moduleProject.tasks.named(
                "generateMetadataFileFor${publicationSuffix}Publication"
            )
            dependsOn(pomTask, metadataTask)
            publicationDescription.set(
                "Publication shape of ${moduleProject.path} ('$publicationName')"
            )
            expectedCoordinate.set("$backendGroup:${moduleProject.name}:$backendVersion")
            expectedDependencies.set(contractedDependencies)
            // `compile` is what Gradle publishes for `api`, `runtime` for `implementation`.
            // Anything else — `provided`, `test`, `system`, `import` — would mean a consumer
            // does not get the artifact on the classpath this publication requires.
            allowedScopes.set(setOf("compile", "runtime"))
            // Read eagerly from the realised task: `destination` is fixed at configuration
            // time, and capturing a plain File keeps this task configuration-cache clean
            // (a provider closing over a Task is not serialisable into the cache entry).
            pomFile.set(pomTask.get().destination)
            moduleMetadataFiles.from(metadataTask)
            moduleMetadataExpected.set(expectsModuleMetadata)
            report.set(
                moduleProject.layout.buildDirectory.file("reports/publication/published-pom-shape.txt")
            )
        }
        tasks.named("check") { dependsOn(publicationShapeGate) }
    }

    // ---- The three seam checks, plus the Scope A conflict audit -----------------------
    if (isPortedModule) {
        val moduleSourceSets = moduleProject.extensions.getByType<SourceSetContainer>()

        // Control 1 — dependency scope. Complete for Clojure (the module cannot compile a
        // Clojure type that is not on its classpath) and deliberately silent about compat,
        // which `compileOnly(project(":clojure-compat"))` exposes in full.
        val dependencyScopeCheck = tasks.register<VerifyResolvedClasspath>("verifySeamDependencyScope") {
            group = "verification"
            description = "Fails if any org.clojure artifact resolves on ${moduleProject.path}'s compile or " +
                "runtime classpath (seam control 1)."
            scopeDescription.set("Seam dependency scope for ${moduleProject.path}")
            componentIds.addAll(resolvedComponentIds(moduleProject, compileClasspathName))
            componentIds.addAll(resolvedComponentIds(moduleProject, runtimeClasspathName))
            forbiddenModules.set(listOf("org.clojure:*"))
            report.set(moduleProject.layout.buildDirectory.file("reports/seam/dependency-scope.txt"))
        }

        // Control 2 — the gate.
        val bytecodeCheck = tasks.register<VerifySeamBytecode>("verifySeamBytecode") {
            group = "verification"
            description = "Fails on any clojure.* reference, or any metabase.compat.* reference outside the " +
                "eight SPI types, in ${moduleProject.path}'s compiled output (seam control 2 — the gate)."
            classDirectories.from(moduleSourceSets.named("main").map { it.output.classesDirs })
            classDirectories.from(moduleSourceSets.named("test").map { it.output.classesDirs })
            allowedCompatTypes.set(compatSpiAllowList)
            compatPackagePrefix.set(compatPackage)
            forbiddenPackagePrefixes.set(forbiddenPackages)
            report.set(moduleProject.layout.buildDirectory.file("reports/seam/bytecode-references.txt"))
        }

        // Control 3 — reflective lookup by name, which bytecode cannot show.
        val stringLiteralCheck = tasks.register<VerifySeamStringLiterals>("verifySeamStringLiterals") {
            group = "verification"
            description = "Fails on a forbidden type name inside a Kotlin string literal in " +
                "${moduleProject.path} (seam control 3)."
            sources.from(
                moduleSourceSets.named("main").map { set -> set.allSource.matching { include("**/*.kt") } }
            )
            sources.from(
                moduleSourceSets.named("test").map { set -> set.allSource.matching { include("**/*.kt") } }
            )
            baseDirectory.set(moduleProject.layout.projectDirectory)
            allowedCompatTypes.set(compatSpiAllowList)
            compatPackagePrefix.set(compatPackage)
            forbiddenPackagePrefixes.set(forbiddenPackages)
            report.set(moduleProject.layout.buildDirectory.file("reports/seam/string-literals.txt"))
        }

        // Scope A conflict audit (AAP §0.6.2, §0.10.3): the pinned versions are verified
        // in *resolution*, not in declaration. The shaded module's POM is intentionally
        // empty and is therefore not evidence; the licence inventory above is the manifest
        // of what Shadow actually folded in, and this task is the assertion over it.
        //
        // The expected versions are stated literally here, on purpose. Reading them from
        // the version catalog would make the audit circular — a catalog with the wrong
        // pin would then audit itself as correct.
        val resolvedPinAudit = tasks.register<VerifyResolvedClasspath>("verifyResolvedClasspathPins") {
            group = "verification"
            description = "Scope A conflict audit of ${moduleProject.path}'s resolved runtimeClasspath: no " +
                "Clojure, no Tomcat artifact of any kind (container or EL), no Logback, exactly one Jakarta " +
                "Servlet API at 6.1.0, the pinned Kotlin, Spring Boot and Exposed versions, and the aligned " +
                "Jackson 3 set at the version that fixes GHSA-5gvw-p9qm-jgwh."
            scopeDescription.set("Scope A conflict audit for ${moduleProject.path}")
            componentIds.addAll(resolvedComponentIds(moduleProject, runtimeClasspathName))
            // Exactly the assertions AAP §0.6.2 states, and no stricter: no Clojure, no
            // Tomcat servlet container, no Logback artifact. `spring-boot-starter-logging` is
            // deliberately absent from this list — it is a dependency aggregator, and what
            // matters (and what is asserted) is that no Logback *artifact* resolves, which
            // an `exclude(group = "ch.qos.logback")` in the module achieves whether or not
            // the aggregator is on the graph. Forbidding the aggregator as well would fail
            // a module that is compliant with the plan.
            //
            // The Tomcat entries ban the WHOLE `org.apache.tomcat.embed` group, and that is a
            // correction of this audit rather than a tightening of the plan (QA finding S7-2).
            // An earlier revision named only the servlet-container artifacts — `tomcat-embed-core`
            // and `tomcat-embed-websocket` — and argued in this very comment that
            // `org.apache.tomcat.embed:tomcat-embed-el` had to be allowed because Hibernate
            // Validator needs Jakarta EL for message interpolation and removing it "would break
            // the validation-400 bodies the REST parity gate compares". Both halves of that
            // argument were wrong. AAP §0.10.3 states the assertion without a carve-out — this
            // module's `runtimeClasspath` "contains no Tomcat artifact, no Logback artifact, and
            // exactly one Jakarta Servlet API at 6.1.0" — so the narrowing was the deviation. And
            // the module never used EL interpolation: every constraint declares a literal
            // `message`, so `config/WebConfig.kt` now fixes an EL-free
            // `ParameterMessageInterpolator` (which ships inside hibernate-validator, adding no
            // dependency) and the 400 bodies are unchanged, as `BookmarkControllerTest` and the
            // differential suite measure.
            //
            // What the narrowing cost while it stood: 107 `org/apache/el/**` classes shaded into
            // the child artifact, where child-first delegation made `ExpressionFactoryImpl` the
            // copy that loads — an expression-language engine inside the module, reachable from
            // request validation, that nothing in the module needed. This audit passed throughout,
            // because it was asked the wrong question; the class-entry gate in
            // `backend/bookmarks/build.gradle.kts` (`verifyShadedModuleArtifact`) is the other
            // half, and it reads the produced jar's entries rather than the resolved coordinates.
            forbiddenModules.set(
                listOf(
                    "org.clojure:*",
                    "org.apache.tomcat:*",
                    // Group-wide: the container, the EL engine and anything else Tomcat ever
                    // publishes under it. Named coordinates are deliberately NOT listed
                    // alongside — a list of exceptions is what let tomcat-embed-el through.
                    "org.apache.tomcat.embed:*",
                    "org.springframework.boot:spring-boot-starter-tomcat",
                    "ch.qos.logback:*",
                    "*:logback-*",
                )
            )
            requiredModules.set(
                listOf(
                    "org.jetbrains.kotlin:kotlin-stdlib",
                    "org.jetbrains.kotlin:kotlin-reflect",
                    "org.springframework.boot:spring-boot",
                    "org.jetbrains.exposed:exposed-core",
                    "jakarta.servlet:jakarta.servlet-api",
                    // Jackson 3 (QA finding S8-1). Present in `requiredModules` as well as in
                    // `requiredVersions` because an absent artifact and a wrong version are
                    // different regressions: dropping `spring-boot-jackson` would silently take
                    // databind off the classpath, and a version-only assertion cannot see that.
                    "tools.jackson.core:jackson-databind",
                    "tools.jackson.core:jackson-core",
                    "tools.jackson.module:jackson-module-kotlin",
                )
            )
            requiredVersions.set(
                mapOf(
                    "org.jetbrains.kotlin:kotlin-stdlib" to "2.3.20",
                    "org.jetbrains.kotlin:kotlin-reflect" to "2.3.20",
                    "org.springframework.boot:spring-boot" to "4.1.0",
                    "org.jetbrains.exposed:exposed-core" to "1.3.0",
                    // The whole aligned Jackson 3 set at the fix for GHSA-5gvw-p9qm-jgwh /
                    // CVE-2026-59889 (affected: databind 3.0.0-3.1.4). Boot 4.1.0 manages
                    // 3.1.4, so these three assert that `jacksonRuntimePins`' strictly()
                    // constraints actually bound resolution — and, read together with the
                    // spring-boot 4.1.0 line above, that the fix was taken WITHOUT moving the
                    // request-pinned Boot version to 4.1.1. Stated literally for the same
                    // non-circularity reason as every other version here.
                    "tools.jackson.core:jackson-databind" to "3.1.5",
                    "tools.jackson.core:jackson-core" to "3.1.5",
                    "tools.jackson.module:jackson-module-kotlin" to "3.1.5",
                )
            )
            // Any second servlet API — including Jetty's `jetty-jakarta-servlet-api` —
            // is a failure, not merely a wrong version.
            uniqueModules.set(mapOf("*:*servlet-api" to "6.1.0"))
            report.set(moduleProject.layout.buildDirectory.file("reports/seam/resolved-classpath-pins.txt"))
        }

        tasks.named("check") {
            dependsOn(dependencyScopeCheck, bytecodeCheck, stringLiteralCheck, resolvedPinAudit, licenceInventory)
        }
    }

    // ---- Scope B: what the tools.deps parent classpath actually gains --------------------
    //
    // The Scope A audit above covers the *module's* classpath. Scope B is the other half of
    // AAP §0.6.2 — the retained-Clojure classpath the compat publication is added to — and it
    // is asserted here rather than described in a comment, because a prose count is exactly
    // what went stale: three separate comments in this change set claimed two, three and two
    // jars respectively, and none of the three matched resolution.
    //
    // TWO figures, both measured, because they answer different questions. Do not conflate
    // them, and do not restate either from memory — the commands are given so each can be
    // reproduced.
    //
    // (a) What the publication CONTRIBUTES — its own dependency closure. That is what this
    //     task asserts, and what the published POM commits to: FOUR jars, namely
    //     `clojure-compat` itself plus the three external artifacts named below.
    //       * `kotlin-stdlib` 2.3.20 — a real runtime dependency, declared `api` so it reaches
    //         the published POM (AAP §0.6.1/§0.6.2).
    //       * `kotlin-reflect` 2.3.20 — also `api`, and NOT optional: `ModuleClassLoader`
    //         delegates `kotlin.` parent-first, so the Kotlin runtime the parent supplies has
    //         to be complete or Spring's `KotlinDetector` takes the Kotlin path against a
    //         stdlib that cannot answer reflection queries. Full argument at the
    //         `api(libs.kotlin.reflect)` declaration in
    //         `backend/clojure-compat/build.gradle.kts`.
    //       * `org.jetbrains:annotations` 13.0 — kotlin-stdlib's own single transitive
    //         dependency (`@NotNull`/`@Nullable` for Java consumers, no code). Nothing
    //         declares it and nothing can drop it without dropping the stdlib; it is named
    //         because an undisclosed artifact in this closure is what the audit exists to
    //         prevent. Reproduce in an EMPTY directory, so nothing else can contribute:
    //           clojure -Sdeps '{:deps {metabase.backend/clojure-compat {:mvn/version "…"}}}' -Spath
    //
    // (b) What the METABASE basis actually CHANGES when the coordinate is added — not the same
    //     thing, because tools.deps resolves a version conflict in favour of the newer artifact
    //     (`clojure -Stree` marks the loser `:older-version`):
    //       * two jars are ADDED: `clojure-compat` and `kotlin-reflect` 2.3.20;
    //       * one moves UP: `kotlin-stdlib` 2.2.0 -> 2.3.20. The 2.2.0 arrives transitively
    //         through `opentelemetry-exporter-sender-okhttp` -> `okhttp-jvm` -> `okio-jvm`, and
    //         AAP §0.6.2 requires ONE Kotlin runtime at the pinned 2.3.20, so this bump is the
    //         intended outcome rather than a side effect;
    //       * `org.jetbrains:annotations` does NOT change: the basis already resolves 24.0.1
    //         through `com.vladsch.flexmark`, so compat's transitive 13.0 is superseded and
    //         never lands on the classpath.
    //
    // Nothing else may appear in (a): no Spring, no Jakarta Servlet API, no Exposed, no Jackson,
    // no second Clojure. Those live in the shaded jar behind the child-first loader, which is
    // the whole reason the parent contribution is this small — so the assertion is an EXACT set,
    // and an addition or a removal fails the build with the coordinate named.
    if (moduleProject.name == "clojure-compat") {
        val parentClasspathAudit = tasks.register<VerifyResolvedClasspath>("verifyParentClasspathContribution") {
            group = "verification"
            description = "Scope B audit: asserts the exact dependency closure the ${moduleProject.path} " +
                "publication contributes to the tools.deps parent classpath (this jar plus 3 external = 4)."
            scopeDescription.set(
                "Scope B contribution of ${moduleProject.path} to the tools.deps parent classpath " +
                    "(this publication plus the artifacts below: 4 jars; inside the full Metabase basis " +
                    "kotlin-reflect is added, kotlin-stdlib moves 2.2.0 -> 2.3.20 and annotations stays at " +
                    "the 24.0.1 the basis already resolves)"
            )
            componentIds.addAll(resolvedComponentIds(moduleProject, runtimeClasspathName))
            // Stated literally, exactly as the Scope A audit states its versions literally:
            // reading them from the version catalog would make the audit circular.
            exactComponents.set(
                setOf(
                    "org.jetbrains.kotlin:kotlin-stdlib:2.3.20",
                    "org.jetbrains.kotlin:kotlin-reflect:2.3.20",
                    "org.jetbrains:annotations:13.0",
                )
            )
            // Belt and braces on the two categories a regression would most plausibly add,
            // so the failure says *what kind* of mistake was made rather than only naming a
            // coordinate. Neither can fire without the exact-set check firing too.
            forbiddenModules.set(
                listOf(
                    "org.clojure:*",
                    "org.springframework*:*",
                    "jakarta.*:*",
                    "org.jetbrains.exposed:*",
                    "com.fasterxml.jackson*:*",
                    "tools.jackson*:*",
                )
            )
            report.set(moduleProject.layout.buildDirectory.file("reports/seam/parent-classpath-contribution.txt"))
        }

        tasks.named("check") {
            dependsOn(parentClasspathAudit)
        }
    }
}

