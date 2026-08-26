/*
 * backend/clojure-compat/build.gradle.kts
 *
 * Build script for the `:clojure-compat` module -- the host adapter that lets a ported Kotlin
 * module (today only `:bookmarks`) live inside the retained Clojure/Metabase JVM.
 *
 * Three statements about this module have to be true, and this file is what makes them true:
 *
 *   1. It is the ONLY module in the `backend/` tree permitted to name a Clojure type. That is
 *      expressed here as the first of the three "one seam" controls (AAP 0.2.4): Clojure is a
 *      `compileOnly` dependency, so it is compiled against but never reaches a runtime
 *      configuration, the published POM or the host classpath a second time.
 *   2. It sits on the ordinary tools.deps classpath, reached through the
 *      `metabase.backend/clojure-compat` coordinate added to the top-level `:deps` of `deps.edn`.
 *      Hence the plain `maven-publish` publication below -- no shading, no relocation.
 *   3. Its published POM declares the Kotlin runtime -- `kotlin-stdlib` and `kotlin-reflect`, both
 *      2.3.20 -- AND NOTHING ELSE. That POM is the *evidence* for the Kotlin 2.3.20 pin
 *      (AAP 0.6.2), because the `:bookmarks` publication is deliberately dependency-free and
 *      cannot serve as evidence. Together with kotlin-stdlib's own single transitive dependency
 *      it fixes this publication's closure at FOUR jars: this one, kotlin-stdlib 2.3.20,
 *      kotlin-reflect 2.3.20 and `org.jetbrains:annotations:13.0`. AAP 0.6.5 states two, written
 *      before the parent-first Kotlin reflection requirement recorded at
 *      `api(libs.kotlin.reflect)` below was known; four is the measured figure, and it is asserted
 *      rather than described -- `:clojure-compat:verifyParentClasspathContribution`, wired into
 *      `check`, fails the build on any addition or removal and names the coordinate. What the full
 *      Metabase basis does with that closure is a separate, also-measured question, recorded at
 *      that task in `backend/build.gradle.kts`: two jars are added, kotlin-stdlib moves 2.2.0 ->
 *      2.3.20, and `annotations` stays at the 24.0.1 the basis already resolves.
 *
 * Conventions this file deliberately does NOT restate (they belong to `backend/build.gradle.kts`
 * and `backend/gradle/libs.versions.toml`, which own them once): the pinned dependency versions,
 * the Kotlin plugin version, `jvmToolchain(25)`, the `strictly("2.3.20")` Kotlin constraints, the
 * Detekt configuration, and the shared `tasks.withType<Test>` conventions (`useJUnitPlatform()`,
 * `failOnNoDiscoveredTests`). Re-declaring any of them here would either apply a plugin twice at
 * two versions or duplicate a pin the AAP requires be stated exactly once.
 */

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import javax.inject.Inject

// =====================================================================================
// Plugins
// =====================================================================================
//
// The Kotlin JVM plugin is requested WITHOUT a version. The root build declares it -- at the version
// pinned once in `gradle/libs.versions.toml` -- and therefore puts it on the buildscript classpath
// that every subproject script inherits, so this request resolves from there whether the root
// declared it `apply false`, applied it to itself, or already applied it to this project through a
// `subprojects { }` convention (in that last case re-application is simply a no-op). Two reasons to
// prefer this form over `alias(libs.plugins.kotlin.jvm)`: it restates no version, and it does not
// depend on the version catalog carrying a `[plugins]` section -- the catalog's stated contract
// covers `[versions]` and `[libraries]` only, and an absent `[plugins]` table makes an `alias(...)`
// plugin request fail at script-compilation time with an unresolved reference.
//
// Deliberately absent:
//   * the Kotlin `spring`/all-open plugin -- there is no Spring here and nothing needs to be
//     non-final for CGLIB proxying (that is a `:bookmarks` concern);
//   * the Shadow plugin -- only `:bookmarks` is shaded; this module must stay a plain jar so the
//     host classpath keeps seeing exactly one Kotlin runtime and no servlet API at all.
plugins {
    kotlin("jvm")
    `maven-publish`
}

// NOTE: there is intentionally NO `repositories { }` block anywhere in this file.
// `backend/settings.gradle.kts` sets `RepositoriesMode.FAIL_ON_PROJECT_REPOS`, so a project-level
// repository declaration is a hard build failure. All resolution goes through the settings-level
// `dependencyResolutionManagement`, which declares Maven Central and nothing else -- that is what
// makes "all new dependencies resolve from Maven Central" (AAP 0.6.1) mechanically true. Clojars is
// deliberately absent: the only retained-Clojure artifact this module needs is `org.clojure:clojure`,
// which is on Maven Central, and the retained-Clojure *test* classpath is supplied by the Clojure
// CLI (see `retainedClojureBasis` below) rather than resolved by Gradle.

// =====================================================================================
// Dependencies -- three coordinates, and the omissions are load-bearing
// =====================================================================================
//
// Three coordinates only: Clojure (compile-only, in both source sets), the Kotlin standard library,
// and kotlin-test-junit5. Everything else this module needs at runtime -- Clojure itself, Toucan 2,
// Ring, the app-db pool, Log4j 2 -- is supplied by the host JVM it is loaded into, and everything
// the ported module needs -- Spring, Exposed, Jakarta Servlet 6.1, Jackson 3 -- is shaded into
// `:bookmarks` and lives behind a child-first classloader.
dependencies {
    // `compileOnly`, never `implementation`/`api`: this module is loaded INTO the running Metabase
    // JVM, which already supplies Clojure 1.12.3 (deps.edn:147) plus Toucan 2, Ring and the app-db.
    // A runtime-scoped Clojure would land in the published POM and put a second Clojure on the
    // tools.deps classpath -- the one thing an additive build must never do.
    compileOnly(libs.clojure)

    // `api`, not `implementation`, on purpose: the Kotlin standard library is a genuine runtime
    // dependency of this module and must appear in the published POM (AAP 0.6.1/0.6.2), because the
    // POM is the pin evidence and because tools.deps has to pull kotlin-stdlib alongside this jar.
    // Its version is owned by the version catalog + the root build's `strictly("2.3.20")`
    // constraints, so no `constraints { }` block appears here.
    api(libs.kotlin.stdlib)

    // `api` for the same reason, and it is NOT optional. `ModuleClassLoader` delegates `kotlin.`
    // PARENT_FIRST so both loaders share one Kotlin 2.3.20 runtime, which means the runtime the
    // parent supplies has to be COMPLETE -- a partial one cannot be completed from the child,
    // because a parent loader cannot see into its child. `kotlin-stdlib` alone is partial:
    // `kotlin.jvm.internal.Reflection` decides once, in its static initialiser, whether Kotlin
    // reflection is available by looking up `kotlin.reflect.jvm.internal.ReflectionFactoryImpl`
    // through ITS OWN loader. Resolved from the parent with only the stdlib present, that lookup
    // misses and every `KClass` member query throws `KotlinReflectionNotSupportedError` -- while
    // `kotlin.reflect.full.KClasses` still resolves, by parent-first fall-through into the shaded
    // jar, so Spring's `KotlinDetector.isKotlinReflectPresent()` reports true and takes the Kotlin
    // path anyway. The two halves of one runtime then come from two loaders and the mismatch is
    // fatal: `MethodParameter` cannot introspect a Kotlin handler method, so the module's Boot
    // context fails to refresh and `/api/bookmark` cannot be served at all. Shading reflect into
    // the module (which the module does) cannot fix it, precisely because parent-first means the
    // parent's copy is the one that answers.
    //
    // This is why the omission note below no longer lists `kotlin-reflect`: Spring is indeed what
    // needs it, but under PARENT_FIRST delegation the parent is where it has to live. It conflicts
    // with nothing the host ships -- the same argument that makes `kotlin-stdlib` safe here -- and
    // it holds the seam invariants that actually matter unchanged: no Spring, no servlet API, no
    // Jackson and no Exposed reach the parent classpath.
    //
    // MEASURED, not predicted. QA finding #3 asked whether AAP 0.6.5's stdlib-only contribution is
    // achievable, so the dependency was removed, republished and booted rather than argued about:
    //
    //   clojure -Sdeps '{:deps {metabase.backend/clojure-compat {:mvn/version "<no-reflect>"}}}' -M:run
    //   -> POST /api/setup 200, then GET /api/bookmark -> HTTP 500, and in the server log
    //      "Exception encountered during context initialization - cancelling refresh attempt:
    //       kotlin.jvm.KotlinReflectionNotSupportedError", thrown at
    //         kotlin.jvm.internal.ClassReference.getMembers            <- PARENT loader
    //         metabase-module:/bookmark//kotlin.reflect.full.KClasses.getFunctions
    //         metabase-module:/bookmark//org.springframework.core.MethodParameter$KotlinDelegate
    //           .getGenericReturnType
    //         ... OnBeanCondition -> ConfigurationClassPostProcessor -> context refresh
    //
    // The frame prefixes are the proof of the mechanism described above: `KClasses` resolves in the
    // CHILD (`metabase-module:/bookmark//`) out of the shaded jar, while `ClassReference` -- the
    // stdlib type that decides whether reflection is available -- is the PARENT's, and it is the
    // parent's answer that governs. Restoring this line and republishing turns the same request into
    // HTTP 200: `GET /api/bookmark` returns `[]`, `POST /api/bookmark/collection/2` returns the raw
    // inserted row `{"id":1,"user_id":1,"collection_id":2,"created_at":"..."}` and the following GET
    // returns the normalised `{"id":"collection-2","type":"collection",...}`, i.e. the Kotlin path.
    // So this is a DOCUMENTED DIVERGENCE from AAP 0.6.5's two-jar expectation with runtime evidence
    // behind it, not an unexamined extra dependency.
    //
    // This publication's closure is consequently FOUR jars, not the two AAP 0.6.5 anticipated:
    // this one, kotlin-stdlib 2.3.20, kotlin-reflect 2.3.20, and `org.jetbrains:annotations:13.0`
    // -- kotlin-stdlib's own single transitive dependency, a `@NotNull`/`@Nullable` annotation jar
    // with no code in it, which nothing declares and nothing can drop without dropping the stdlib.
    // Measured, not assumed: `./gradlew :clojure-compat:dependencies --configuration
    // runtimeClasspath` shows `kotlin-stdlib:2.3.20 -> org.jetbrains:annotations:13.0` plus
    // `kotlin-reflect:2.3.20`, and `clojure -Sdeps '{:deps {metabase.backend/clojure-compat
    // {:mvn/version "..."}}}' -Spath` in an empty directory resolves exactly those four. The count
    // is a gate rather than a claim in a comment -- `:clojure-compat:verifyParentClasspathContribution`
    // (defined in `backend/build.gradle.kts`, wired into `check`) asserts that exact three-artifact
    // set and fails on any addition or removal, naming the coordinate. Inside the FULL Metabase
    // basis the net effect is smaller still, and is recorded at that task: kotlin-reflect and this
    // jar are added, kotlin-stdlib moves up from the 2.2.0 that arrives through okhttp/okio, and
    // `annotations` stays at the 24.0.1 flexmark already resolves, so the 13.0 above never lands.
    api(libs.kotlin.reflect)

    // The only test dependency this module needs: kotlin-test-junit5 2.3.20 already brings
    // junit-jupiter-api, junit-jupiter-engine and junit-platform-launcher transitively (verified on
    // the resolved testRuntimeClasspath). JUnit Platform selection and the
    // `failOnNoDiscoveredTests` guard are root conventions and are not restated.
    testImplementation(libs.kotlin.test.junit5)

    // Same coordinate, same pin, second source set -- NOT a fourth dependency. Gradle deliberately
    // does not extend `compileOnly` into the test compile classpath, and this module's own tests
    // name Clojure types directly: `RingEntryPointTest` asserts the three-arity `clojure.lang.IFn`
    // invocation contract and `BoundaryFacadeParityTest` drives `test_bridge.clj` through an `IFn`.
    // It stays compile-ONLY for exactly the reason the main declaration does: at test runtime the
    // one and only Clojure comes from the retained-Clojure classpath assembled below, at the version
    // deps.edn pins, and `testCompileOnly` never reaches a runtime classpath or the published POM.
    testCompileOnly(libs.clojure)

    // DELIBERATE OMISSIONS -- do not "helpfully" add any of these (AAP 0.4.1, 0.5.1: this module
    // takes "no Spring, no servlet API, no Exposed"):
    //   * any `org.springframework*` artifact, `spring-test` included -- Spring exists only inside
    //     the child-first classloader that `:bookmarks` is shaded into (AAP 0.4.4); naming it here
    //     would drag Spring, and with it Jakarta Servlet 6.1, onto the parent classpath beside
    //     Jetty's Servlet 5.0 -- exactly the collision the child loader exists to avoid;
    //   * any `jakarta.servlet*` / `jakarta.validation*` artifact, for the same reason;
    //   * any `org.jetbrains.exposed*` artifact -- persistence is owned by `:bookmarks`;
    //   * any Jackson artifact -- the host pins Jackson 2 and the module shades Jackson 3;
    //     `jackson-annotations` is the one shared coordinate and it is resolved by the host;
    //   * any Logback or Tomcat artifact -- logging goes to the host's Log4j 2 through SLF4J, and
    //     nothing in this design binds a port;
    //   * any JDBC driver or connection pool -- connections come from the host's `ApplicationDB`,
    //     which is itself a `javax.sql.DataSource` and gates every acquisition behind a read lock;
    //   * `kotlin-reflect` is NOT in this list -- see the `api(libs.kotlin.reflect)` declaration
    //     above. Nothing in this module reflects over Kotlin metadata, but PARENT_FIRST `kotlin.`
    //     delegation makes the parent the only loader that can supply a working one.
}

// =====================================================================================
// Generated resource: metabase/compat/modules.properties
// =====================================================================================
//
// This is the classpath handoff of AAP 0.6.3. The shaded `:bookmarks` jar must be *reachable* by
// `ModuleClassLoader` but must NOT be on the parent (tools.deps) classpath, so it is not a
// dependency of anything. Instead this jar carries a manifest of module coordinates, which
// `ModuleClassLoader` reads from its own classloader
// (`getResource("metabase/compat/modules.properties")`) and resolves against the local Maven
// repository (`maven.repo.local` when set, otherwise `~/.m2/repository`).
//
// Format contract -- `ModuleClassLoader.kt` must parse it exactly this way:
//   * one `<key>=<groupId>:<artifactId>:<version>` line per hosted module;
//   * KEY CONVENTION: the key is `ModuleHandler.routePrefix` with the leading slash STRIPPED, i.e.
//     the prefix "/bookmark" is keyed as `bookmark`. A `.properties` key may legally begin with a
//     slash, but only if escaped, so stripping it keeps the file readable and keeps a naive parser
//     honest. Look-ups must therefore strip the leading slash before consulting the map;
//   * the value is written UNESCAPED (`metabase.backend:bookmarks:<version>`). This is safe for
//     `java.util.Properties.load`, which ends the key at the first unescaped separator -- here the
//     `=` -- and treats the colons that follow as literal value characters. Gradle's built-in
//     `WriteProperties` task was rejected for this file precisely because it escapes those colons
//     as `\:`, which survives `Properties.load` but corrupts a naive `split('=')` reader and makes
//     the artifact unreadable to a human inspecting the jar;
//   * the version is INTERPOLATED from `project.version` -- the root build's content-derived
//     `0.0.0-<sha256-12>` string, which is also written literally into `deps.edn`
//     and re-checked in CI. A hard-coded version here would be a build-breaking bug, not a style
//     problem.
//
// The file is generated rather than committed: AAP 0.3.1/0.4.1/0.5.1 fix this module at exactly 20
// committed files, and a committed copy would both exceed that and duplicate the generated
// resource on the classpath.

/** Hosted modules, keyed by route prefix without its leading slash; value = artifactId. */
val hostedModules: Map<String, String> = mapOf("bookmark" to "bookmarks")

/**
 * Writes the `metabase/compat/modules.properties` resource into the compat jar.
 *
 * Fully lazy and correctly incremental: the coordinates are an `@Input`, so the task re-runs when
 * the version (and therefore the content hash of the `backend/` sources) changes, and is up to date
 * otherwise.
 */
abstract class GenerateModulesProperties : DefaultTask() {

    /** Route-prefix key -> full `group:artifact:version` coordinate. */
    @get:Input
    abstract val moduleCoordinates: MapProperty<String, String>

    /** Resource root added to the main source set; the file is written at [RESOURCE_PATH] below it. */
    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val coordinates = moduleCoordinates.get()
        if (coordinates.isEmpty()) {
            throw GradleException(
                "No module coordinates configured for $name: the generated " +
                    "$RESOURCE_PATH would be empty and ModuleClassLoader could not locate any " +
                    "shaded module jar."
            )
        }
        val target = outputDirectory.get().asFile.resolve(RESOURCE_PATH)
        target.parentFile.mkdirs()
        val rendered = buildString {
            append("# Generated by the :clojure-compat Gradle build -- do not edit and do not commit.\n")
            append("# <route-prefix-without-leading-slash>=<groupId>:<artifactId>:<version>\n")
            // Sorted so the output is reproducible regardless of map iteration order.
            coordinates.toSortedMap().forEach { (prefix, coordinate) ->
                append(prefix).append('=').append(coordinate).append('\n')
            }
        }
        target.writeText(rendered, StandardCharsets.UTF_8)
        logger.info("Wrote {} module coordinate(s) to {}", coordinates.size, target)
    }

    companion object {
        /** Resource path `ModuleClassLoader` looks up; the directory nesting is part of the contract. */
        const val RESOURCE_PATH: String = "metabase/compat/modules.properties"
    }
}

// `group` and `version` are owned by the root build and are read here at configuration time -- the
// root project is always evaluated before its children, so both are already set. They are validated
// rather than defaulted: a wrong coordinate in this resource fails at runtime, inside a classloader,
// with an error that looks nothing like its cause.
val backendGroup: String = project.group.toString().also { candidate ->
    check(candidate.isNotBlank() && candidate != rootProject.name) {
        "Project group is \"$candidate\", which is Gradle's default rather than the backend group. " +
            "backend/build.gradle.kts must set `group` (AAP: metabase.backend) for all projects " +
            "before ${project.path} is configured."
    }
}
val backendVersion: String = project.version.toString().also { candidate ->
    check(candidate.isNotBlank() && candidate != Project.DEFAULT_VERSION) {
        "Project version is \"$candidate\". backend/build.gradle.kts must set the content-derived " +
            "version (0.0.0-<sha256-12>) for all projects; modules.properties and " +
            "the deps.edn coordinate both depend on it."
    }
}

val generateModulesProperties = tasks.register<GenerateModulesProperties>("generateModulesProperties") {
    description = "Generates the metabase/compat/modules.properties module manifest into the compat jar."
    group = "build"
    moduleCoordinates.set(hostedModules.mapValues { (_, artifactId) -> "$backendGroup:$artifactId:$backendVersion" })
    outputDirectory.set(layout.buildDirectory.dir("generated/modules-properties"))
}

// Wiring the generator's output directory in as a resource source directory is what puts the file
// INSIDE the jar (AAP 0.6.3: "Gradle generates metabase/compat/modules.properties into the compat
// jar"). Going through the task provider (rather than naming the build directory directly) carries
// the task dependency, so `processResources`, `jar` and `test` all depend on the generator without
// an explicit `dependsOn`.
sourceSets.named("main") {
    resources.srcDir(generateModulesProperties.flatMap { it.outputDirectory })
}

// =====================================================================================
// Publication -- the POM is the evidence
// =====================================================================================
//
// Produces `metabase.backend:clojure-compat:<version>` (groupId, artifactId and version all come
// from the root build and the project name -- nothing is restated here). Two properties of this
// publication are asserted by the AAP's gates, so they are not incidental:
//
//   * its POM declares exactly two dependencies, `org.jetbrains.kotlin:kotlin-stdlib:2.3.20` and
//     `org.jetbrains.kotlin:kotlin-reflect:2.3.20` -- the two `api` declarations above, and nothing
//     else (verified on the published artifact: `compileOnly` Clojure is absent, and the Kotlin
//     plugin's own implicit stdlib does not produce a second, runtime-scoped entry). That is the
//     AAP 0.6.2 pin evidence. It carries NO `<dependencyManagement>` block and no dependency
//     constraints in its Gradle Module Metadata either: the root build's Kotlin `strictly` pins
//     live on the `kotlinRuntimePins` dependency-scope bucket that only the four resolvable
//     classpaths extend, so they bind resolution without entering any published variant, and
//     `verifyPublishedPomShape` measures that on the generated POM and `module.json` rather than
//     trusting this comment (QA finding #3: the pins previously sat on publishable buckets, and
//     Gradle copied all ten of them into the published POM as managed versions);
//   * it carries a licence block. `bin/build/src/build.clj`'s `build-licenses!` creates its basis
//     from the BARE `deps.edn` with no aliases, runs `license/generate`, and reports every artifact
//     that lands in `without-license` as an error; AAP 0.10.3 requires that neither internal GAV
//     appears there. `name`/`description`/`url` are set so that report stays legible.
//
// No shaded artifact, no `-all` classifier and no extra classified artifacts: this module is
// published plainly, and `publishToMavenLocal` must stay non-interactive because `bb
// backend-publish`, `.github/actions/prepare-backend/action.yml` and `bin/build.sh` all invoke it
// ahead of any Clojure invocation. Note there is no `publishing { repositories { } }` block either:
// the local Maven repository (`maven.repo.local`, else `~/.m2/repository`) is where both the
// tools.deps coordinate and `ModuleClassLoader` look.
publishing {
    publications {
        // Create ours only when the root build's `maven-publish` convention has not already created
        // a Maven publication for this project, so that a root-level convention stays authoritative
        // and we never end up with two publications sharing one set of coordinates.
        if (withType<MavenPublication>().isEmpty()) {
            create<MavenPublication>("maven") {
                from(components["java"])
            }
        }
        withType<MavenPublication>().configureEach {
            pom {
                name.set("Metabase backend :: clojure-compat")
                description.set(
                    "Host adapter between the retained Metabase Clojure application and ported " +
                        "Kotlin backend modules: the boundary facade, the Ring entry point, the " +
                        "app-db DataSource, the OAuth scope guard and the child-first module " +
                        "classloader."
                )
                url.set("https://github.com/metabase/metabase")
                licenses {
                    license {
                        // Matches what the API already reports for itself in
                        // src/metabase/api/open_api.clj:337-338 and LICENSE-AGPL.txt.
                        name.set("AGPL-3.0")
                        url.set("https://www.gnu.org/licenses/agpl-3.0.html")
                    }
                }
            }
        }
    }
}

// =====================================================================================
// Retained-Clojure test runtime (AAP 0.9.1.2)
// =====================================================================================
//
// The tests in this module cannot run without a real Metabase runtime: `BoundaryFacadeParityTest`
// drives actual `mi/can-read?` / `check-allowed-content` calls against actual fixtures through
// `src/test/resources/metabase/compat/test_bridge.clj`. Both halves of that runtime -- the classpath
// and the JVM options -- are taken from `deps.edn` so its aliases stay the single authority and
// nothing drifts silently:
//
//   * `:dev` supplies test/test_resources/dev/src/.clj-kondo and the dev-only deps, `:test` supplies
//     test_config and the runner, `:ee` adds enterprise/backend/src and `:ee-dev` adds
//     enterprise/backend/test. `:ee`/`:ee-dev` are REQUIRED, not optional: the enterprise
//     `check-allowed-content` implementation in
//     enterprise/backend/src/metabase_enterprise/library/validation.clj is the behaviour the
//     `checkAllowedContent` parity cases must match.
//   * The JVM options must arrive verbatim and in alias order (`:dev` then `:test`). `:dev` fixes
//     -Duser.timezone=UTC, -Dfile.encoding=UTF-8, -Duser.language=en, -Duser.country=US and the
//     Log4j 2 context selector / tools.logging factory -- and timezone, encoding and locale are
//     exactly what the timestamp and error-body parity gate measures. `:test` contributes
//     -Dmb.run.mode=test, -Dmb.db.in.memory=true, -Dmb.api.key=test-api-key and friends. One option
//     is a two-element pair ("--add-opens", "java.base/java.nio=ALL-UNNAMED"), so the list is
//     carried as an ordered sequence and never through a set or a map.
//
//     Two normalisations Gradle applies to that list are expected, not bugs, and both preserve the
//     semantics: it renders the `--add-opens` pair as the equivalent single
//     `--add-opens=java.base/java.nio=ALL-UNNAMED` argument, and it collapses repeated `-D` options
//     by key keeping the LAST value -- which is precisely the alias-order rule, so `:test`'s
//     `-Dmb.run.mode=test` correctly supersedes `:dev`'s `-Dmb.run.mode=dev`.
//
// MECHANISM NOTE. `clojure -Sdescribe` does NOT report `:jvm-opts` (verified against Clojure CLI
// 1.12.0.1488 -- it prints only version/config/cache metadata), so this build uses the CLI's own
// classpath cache instead: `clojure -A<aliases> -Sverbose -P` prints `cp_file = .cpcache/<hash>.cp`
// and refreshes that cache, whose sibling `<hash>.jvm` file holds the combined `:jvm-opts`, one per
// line, in alias order. `:ee`/`:ee-dev` declare no `:jvm-opts`, so a single invocation with all four
// aliases yields both the `:dev:test:ee:ee-dev` classpath and the `:dev`-then-`:test` option list --
// one shell-out, zero hand-copied values. `.cpcache` is git-ignored (.gitignore:14), so this leaves
// no working-tree residue.

/** Alias set whose classpath the Kotlin tests run against; see the note above for why each is needed. */
val retainedClojureAliases = ":dev:test:ee:ee-dev"

/**
 * The Clojure project root. `backend/` is a sibling tree INSIDE the Metabase checkout, so `deps.edn`,
 * `bin/mage` and the aliases live one directory above the Gradle root. Resolved explicitly rather
 * than by assuming a working directory: a `clojure` invocation from the wrong directory yields a
 * confusing, silently-empty classpath.
 */
val clojureProjectDir: File = rootProject.projectDir.parentFile

/**
 * Resolves the retained-Clojure classpath and JVM options once, at execution time, and caches them
 * as task outputs so the Clojure CLI is not invoked during configuration or on every test run.
 *
 * Fails loudly rather than degrading: a non-zero exit, a missing `cp_file` line, a missing or blank
 * cache file, or a classpath none of whose entries exist on disk all abort the build with the
 * captured CLI output. An empty classpath would otherwise surface much later as "class not found"
 * failures that look like code bugs.
 */
abstract class RetainedClojureBasis @Inject constructor(
    private val execOperations: ExecOperations
) : DefaultTask() {

    /** Alias string passed to `-A`, e.g. `:dev:test:ee:ee-dev`. */
    @get:Input
    abstract val aliases: Property<String>

    /** Clojure CLI executable; overridable for hosts where it is not simply on `PATH`. */
    @get:Input
    abstract val clojureExecutable: Property<String>

    /**
     * `deps.edn` is the only meaningful input: it decides both the classpath and the JVM options.
     * (The Clojure project directory itself is deliberately NOT an `@InputDirectory` -- hashing the
     * entire Metabase checkout on every build would cost far more than the two-second CLI call it
     * would be guarding.)
     */
    @get:InputFile
    abstract val depsEdnFile: RegularFileProperty

    @get:Internal
    abstract val clojureProjectDirectory: DirectoryProperty

    /** One absolute classpath entry per line. */
    @get:OutputFile
    abstract val classpathFile: RegularFileProperty

    /** One JVM option per line, in `deps.edn` alias order. */
    @get:OutputFile
    abstract val jvmOptionsFile: RegularFileProperty

    @TaskAction
    fun resolve() {
        val workingDirectory = clojureProjectDirectory.get().asFile
        val depsEdn = depsEdnFile.get().asFile
        if (!depsEdn.isFile) {
            throw GradleException(
                "Cannot resolve the retained-Clojure basis: expected deps.edn at ${depsEdn.absolutePath}. " +
                    "backend/ must sit inside the Metabase checkout, alongside deps.edn."
            )
        }

        // Named `command` rather than `commandLine` on purpose: inside the `exec { }` lambda the
        // ExecSpec receiver also exposes a `commandLine` member, and the receiver would win.
        val command = listOf(clojureExecutable.get(), "-A${aliases.get()}", "-Sverbose", "-P")
        val captured = ByteArrayOutputStream()
        val execResult = execOperations.exec {
            commandLine(command)
            workingDir = workingDirectory
            // Both streams are captured together: the CLI prints its verbose header on stdout and
            // its diagnostics on stderr, and a failure needs to report both.
            standardOutput = captured
            errorOutput = captured
            isIgnoreExitValue = true
        }
        val output = captured.toString(StandardCharsets.UTF_8)
        if (execResult.exitValue != 0) {
            throw GradleException(
                "`${command.joinToString(" ")}` failed with exit code ${execResult.exitValue} " +
                    "in $workingDirectory.\n$output"
            )
        }

        val cacheFileReference = output.lineSequence()
            .mapNotNull { CP_FILE_LINE.matchEntire(it.trim())?.groupValues?.get(1) }
            .firstOrNull()
            ?.trim()
            ?: throw GradleException(
                "Could not find a `cp_file = ...` line in the output of " +
                    "`${command.joinToString(" ")}`. The Clojure CLI's verbose output format " +
                    "changed, or the CLI on PATH is not the expected one.\n$output"
            )

        val cacheClasspathFile = resolveAgainstProject(workingDirectory, cacheFileReference)
        if (!cacheClasspathFile.isFile) {
            throw GradleException(
                "The Clojure CLI reported its classpath cache at ${cacheClasspathFile.absolutePath}, " +
                    "but no such file exists.\n$output"
            )
        }
        val rawClasspath = cacheClasspathFile.readText().trim()
        if (rawClasspath.isEmpty()) {
            throw GradleException("The Clojure classpath cache ${cacheClasspathFile.absolutePath} is empty.")
        }

        // Leading entries are the aliases' source paths and are RELATIVE to the Clojure project
        // root ("test", "src", "enterprise/backend/src", ...), so they are absolutised against that
        // root rather than against this Gradle project.
        val entries = rawClasspath.split(File.pathSeparatorChar)
            .map(String::trim)
            .filter(String::isNotEmpty)
            .map { resolveAgainstProject(workingDirectory, it) }
        if (entries.none(File::exists)) {
            throw GradleException(
                "None of the ${entries.size} retained-Clojure classpath entries exist on disk; the " +
                    "classpath was resolved against the wrong root (used $workingDirectory)."
            )
        }
        val missing = entries.count { !it.exists() }
        if (missing > 0) {
            // Expected: `:dev` puts optional paths such as `local/src` on the classpath.
            logger.info(
                "{} of {} retained-Clojure classpath entries do not exist and were kept as-is.",
                missing,
                entries.size
            )
        }

        val jvmOptionsCacheFile = File(
            cacheClasspathFile.parentFile,
            cacheClasspathFile.name.substringBeforeLast('.') + ".jvm"
        )
        val jvmOptions = if (jvmOptionsCacheFile.isFile) {
            jvmOptionsCacheFile.readLines().map(String::trim).filter(String::isNotEmpty)
        } else {
            emptyList()
        }
        if (jvmOptions.isEmpty()) {
            logger.warn(
                "No :jvm-opts were found for -A{} (looked in {}). The test JVM will run without the " +
                    "timezone, encoding, locale and run-mode settings deps.edn normally supplies.",
                aliases.get(),
                jvmOptionsCacheFile
            )
        }

        write(classpathFile.get().asFile, entries.map(File::getAbsolutePath))
        write(jvmOptionsFile.get().asFile, jvmOptions)
        logger.lifecycle(
            "Retained-Clojure basis for -{}: {} classpath entries, {} JVM option(s).",
            aliases.get(),
            entries.size,
            jvmOptions.size
        )
    }

    private fun resolveAgainstProject(projectDirectory: File, path: String): File =
        File(path).let { candidate -> if (candidate.isAbsolute) candidate else projectDirectory.resolve(path) }

    private fun write(target: File, lines: List<String>) {
        target.parentFile.mkdirs()
        target.writeText(if (lines.isEmpty()) "" else lines.joinToString("\n", postfix = "\n"), StandardCharsets.UTF_8)
    }

    companion object {
        private val CP_FILE_LINE = Regex("""cp_file\s*=\s*(\S.*)""")
    }
}

val retainedClojureBasis = tasks.register<RetainedClojureBasis>("retainedClojureBasis") {
    description = "Resolves the retained-Clojure test classpath and JVM options from deps.edn via the Clojure CLI."
    group = "verification"
    aliases.set(retainedClojureAliases)
    clojureExecutable.set(
        providers.gradleProperty("metabase.clojureExecutable")
            .orElse(providers.systemProperty("metabase.clojureExecutable"))
            .orElse("clojure")
    )
    depsEdnFile.set(clojureProjectDir.resolve("deps.edn"))
    clojureProjectDirectory.set(clojureProjectDir)
    classpathFile.set(layout.buildDirectory.file("retained-clojure/classpath.txt"))
    jvmOptionsFile.set(layout.buildDirectory.file("retained-clojure/jvm-options.txt"))

    // AAP 0.6.3 puts `metabase.backend/clojure-compat` in the TOP-LEVEL `:deps` of deps.edn, so the
    // Clojure CLI itself has to resolve this module's artifact while computing that classpath.
    // Publishing first is therefore a precondition of the shell-out above, not a convenience -- and
    // it is also why every documented entry point (`bb backend-publish`, prepare-backend,
    // bin/build.sh) publishes before invoking Clojure.
    dependsOn(tasks.named("publishToMavenLocal"))
}

/** Absolute classpath entries, read lazily from the task output so the CLI is never called at configuration time. */
val retainedClojureClasspath: Provider<List<File>> = retainedClojureBasis
    .flatMap { it.classpathFile }
    .map { classpathFile ->
        classpathFile.asFile.readLines().map(String::trim).filter(String::isNotEmpty).map(::File)
    }

/** JVM options file; read at execution time by the argument provider below. */
val retainedClojureJvmOptionsFile: Provider<RegularFile> = retainedClojureBasis.flatMap { it.jvmOptionsFile }

// Application-database selection for the engine matrix. `deps.edn`'s `:db/*` aliases select an
// engine through JVM PROPERTIES rather than environment variables, so the same two properties are
// forwarded here when supplied either as Gradle properties (`-Pmb.db.type=postgres`) or as system
// properties on the Gradle invocation (`-Dmb.db.type=postgres`). With neither present the tests run
// against in-memory H2, which is what `:test`'s own `-Dmb.db.in.memory=true` already selects.
val appDbType: Provider<String> = providers.gradleProperty("mb.db.type")
    .orElse(providers.systemProperty("mb.db.type"))
val appDbConnectionUri: Provider<String> = providers.gradleProperty("mb.db.connection.uri")
    .orElse(providers.systemProperty("mb.db.connection.uri"))

tasks.named<Test>("test") {
    // The test JVM runs FROM THE CLOJURE PROJECT ROOT, exactly as `clojure -X:dev:test` does.
    // This is not cosmetic: Metabase namespaces read files relative to the process working
    // directory, and `metabase.util.log` slurps ".clj-kondo/config/modules/config.edn" while its
    // namespace is being loaded (src/metabase/util/log.clj:110). From Gradle's default working
    // directory -- this project's directory -- that read throws FileNotFoundException during
    // macroexpansion, which takes down every namespace that requires `metabase.util.log`, i.e.
    // effectively all of them, with an error that names neither the file nor the working directory.
    workingDir = clojureProjectDir

    // Module output and Gradle-resolved dependencies stay FIRST and the retained-Clojure entries are
    // appended: the retained classpath carries an older kotlin-stdlib (2.2.0, transitively via
    // okhttp/okio), and first-wins classpath order is what keeps the pinned 2.3.20 runtime
    // authoritative -- the same "one Kotlin runtime" invariant the child-first loader maintains at
    // runtime. `src/test/resources` (and with it test_bridge.clj) reaches the classpath the ordinary
    // way, as the processed test-resources output of this source set.
    classpath += files(retainedClojureClasspath)

    // Declaring the options file as an input both establishes the dependency on the resolver task
    // and makes the test task re-run when deps.edn changes the options.
    inputs.file(retainedClojureJvmOptionsFile)
        .withPropertyName("retainedClojureJvmOptions")
        .normalizeLineEndings()

    // Applied verbatim, in `deps.edn` alias order, through a lazy argument provider rather than
    // `jvmArgs` so nothing is read during configuration.
    jvmArgumentProviders.add(
        CommandLineArgumentProvider {
            retainedClojureJvmOptionsFile.get().asFile.readLines()
                .map(String::trim)
                .filter(String::isNotEmpty)
        }
    )

    // Engine overrides come last so they win over anything deps.edn set for the same property.
    jvmArgumentProviders.add(
        CommandLineArgumentProvider {
            buildList {
                appDbType.orNull?.let { add("-Dmb.db.type=$it") }
                appDbConnectionUri.orNull?.let { add("-Dmb.db.connection.uri=$it") }
            }
        }
    )
}

// =====================================================================================
// Seam checks: this module is their INSIDE, not their subject
// =====================================================================================
//
// The three controls of AAP 0.2.4 -- the Clojure-absence assertion on the resolved configurations,
// the bytecode constant-pool check enforcing the eight-type `metabase.compat` allow-list, and the
// source string-literal scan for `clojure\.` / non-allow-listed `metabase\.compat\.` -- are
// registered in the ROOT build and target `:bookmarks`. They must NOT be applied to this module:
// Clojure types appear here legitimately, in exactly five of the fifteen sources (ClojureRuntime.kt,
// RingTypes.kt, BoundaryFacadeImpl.kt, RingEntryPoint.kt and ScopeGuard.kt), and `metabase.compat`
// is this module's own package. What this file contributes to the seam is the FIRST control, stated
// positively: `org.clojure:clojure` is `compileOnly` here and absent from `:bookmarks` entirely, so
// no Clojure type can be compiled there and none is published from here.
//
// The same applies to Detekt's `ForbiddenImport` rule for `clojure.*`, which AAP 0.2.4 keeps for
// fast in-editor feedback on `:bookmarks`. Configured without an exemption it does flag this module
// -- every `import clojure.java.api.Clojure` and `import clojure.lang.IFn` in the five sources above,
// in both source sets. The fix belongs in the ROOT build's Detekt configuration: either
// `excludes: ['**/clojure-compat/**']` on that rule, or a config whose `clojure.*` entry is scoped to
// `:bookmarks`. It does NOT belong here: a project-local `detekt.yml` would be a 21st committed file
// in a module the AAP fixes at 20, and disabling Detekt wholesale for this module is not an
// acceptable substitute. Detekt is otherwise applied as a root convention and is deliberately not
// reconfigured here.
//
// Nothing in this file generates DDL, and nothing here touches the app-DB schema or migration
// history: the Exposed table definitions that mirror the Liquibase-managed schema live in
// `:bookmarks`, and this module owns no persistence code at all.
