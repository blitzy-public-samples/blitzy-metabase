/*
 * ============================================================================
 *  :bookmarks — the Kotlin / Spring Boot / Exposed port of Metabase's
 *               `bookmarks` module (the Clojure -> Kotlin fidelity pilot)
 * ============================================================================
 *
 *  This module owns the four `/api/bookmark` operations and the bookmark-owned
 *  SQL that `src/metabase/bookmarks/api.clj` and
 *  `src/metabase/bookmarks/models/bookmark.clj` issue today. It is loaded into
 *  the running Metabase JVM by `metabase.compat.ModuleClassLoader`, from a
 *  SHADED artifact, inside a CHILD-FIRST classloader — never from the
 *  tools.deps parent classpath. Every packaging decision below follows from
 *  that one fact:
 *
 *    - the artifact is self-contained (Spring, Exposed, Jakarta Servlet 6.1,
 *      Jakarta Validation + Hibernate Validator and Jackson 3 are packaged
 *      inside it), and
 *    - its published POM declares NO dependencies, so nothing here can leak
 *      onto the parent classpath and collide with the Jetty EE9 stack's
 *      Jakarta Servlet 5.0 (`deps.edn` pulls
 *      `org.eclipse.jetty.ee9/jetty-ee9-servlet`, which cannot be dropped
 *      because the websocket server needs it).
 *
 *  What the ROOT build (`backend/build.gradle.kts`) owns, and this file
 *  therefore does not restate: `group`, the content-derived `version`
 *  (`0.0.0-<sha256-12>`, which `deps.edn` names literally),
 *  `jvmToolchain(25)`, the Kotlin `strictly("2.3.20")` constraints that beat
 *  Spring Boot 4.1.0's managed Kotlin 2.3.21, Detekt, the `Test` conventions
 *  (`useJUnitPlatform()`, `failOnNoDiscoveredTests`, the `-Dmb.db.type` /
 *  `-Dmb.db.connection.uri` engine-matrix pass-through), the three seam checks
 *  and the licence-inventory task.
 *
 *  Version-catalog aliases consumed here — `backend/gradle/libs.versions.toml`
 *  is the single place the pinned versions are stated, so this file states none:
 *
 *      plugins   shadow
 *      libs      spring-boot, spring-boot-autoconfigure, spring-boot-webmvc,
 *                spring-boot-jackson, spring-boot-starter-validation,
 *                jackson-module-kotlin, exposed-core, exposed-jdbc,
 *                exposed-java-time, kotlin-reflect, jakarta-servlet-api,
 *                kotlin-test-junit5, spring-test
 *
 *  Repositories are declared once, in `backend/settings.gradle.kts`, which sets
 *  `RepositoriesMode.FAIL_ON_PROJECT_REPOS`. There is deliberately no
 *  `repositories { }` block here; adding one fails configuration outright.
 *
 *  This module keeps the conventional `src/main/kotlin`, `src/main/resources`,
 *  `src/test/kotlin` and `src/test/resources` layout and does not remap
 *  `layout.buildDirectory`, so the root build's seam checks (which read this
 *  project's compiled classes and its Kotlin sources) and its licence
 *  inventory (which resolves this project's `runtimeClasspath`) find their
 *  inputs by convention.
 */

import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import com.github.jengelman.gradle.plugins.shadow.transformers.PropertiesFileTransformer
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedArtifactResult
import org.gradle.api.publish.maven.tasks.AbstractPublishToMaven
import java.util.zip.ZipFile
import javax.inject.Inject

plugins {
    // Applied WITHOUT versions on purpose. The root build puts these on the shared
    // build classpath at the catalog-pinned versions; requesting a version again
    // here is the classic multi-project Gradle failure. The Kotlin `spring`
    // (all-open) plugin is not optional: `@Configuration` classes and Spring
    // components must be non-final for CGLIB proxying, and it is also what lets
    // the hermetic unit tests subclass a repository or facade collaborator.
    kotlin("jvm")
    kotlin("plugin.spring")
    alias(libs.plugins.shadow)
    `maven-publish`
}

description = "Metabase backend module: bookmarks (/api/bookmark) — Kotlin, Spring Boot WebMVC and Exposed"

// ---------------------------------------------------------------------------
// Kotlin compilation — one added argument, and only this module gets it
// ---------------------------------------------------------------------------
//
// The root build owns `jvmToolchain(25)`, `allWarningsAsErrors` and the Kotlin
// `strictly("2.3.20")` constraints, and it deliberately sets no opt-in compiler
// flags. This block ADDS to that rather than replacing it: extension-level
// `compilerOptions` supply the defaults for every compilation in this project, and
// `freeCompilerArgs.add` appends to whatever the root configured.
//
// WHY `-Xemit-jvm-type-annotations` (QA finding Issue 7)
// ---------------------------------------------------------------------------
// Jakarta Bean Validation cascades into the ELEMENTS of a container when `@Valid`
// annotates the container's TYPE ARGUMENT — `List<@Valid Element>`. Hibernate
// Validator reads that from the field's `RuntimeVisibleTypeAnnotations` attribute,
// and Kotlin emits JVM type annotations only under this flag. Without it,
// `web/dto/ReorderRequest`'s type-use `@Valid` was invisible in the bytecode
// (measured: `javap -v` showed `RuntimeVisibleAnnotations` for `NotNull` and
// `Valid` and NO `RuntimeVisibleTypeAnnotations` at all), so the class had to
// declare the cascade a second time as a container-level `@field:Valid` — which
// works, and which Hibernate Validator 9.1.0.Final reports as deprecated on every
// run: `HV000271: Using @Valid on a container (java.util.List) is deprecated. You
// should apply the annotation on the type argument(s). Affected element:
// orderings`. Setting the flag makes the type-use form the one the validator reads,
// so the deprecated declaration is gone rather than suppressed.
//
// SCOPE, deliberately narrow
// ---------------------------------------------------------------------------
// Module-scoped and not in the root script, because `ReorderRequest`'s `@Valid` is
// the ONLY type-use annotation site in the whole `backend/` tree — so the blast
// radius of this argument is exactly that one annotation, and `clojure-compat` and
// `module-verification` keep compiling with the root's unmodified defaults. It
// changes only which attribute the annotation lands in; it opts into no language
// feature and relaxes no check. `BookmarkControllerTest` reads the emitted attributes
// back through reflection, so this argument cannot be dropped without a test failing.
kotlin {
    compilerOptions {
        freeCompilerArgs.add("-Xemit-jvm-type-annotations")
    }
}

// ---------------------------------------------------------------------------
// Dependencies — a closed set. Nothing is added that AAP section 0.6.1 did not
// verify against Maven Central, and every deliberate omission is recorded so a
// later reader does not "helpfully" restore it.
// ---------------------------------------------------------------------------
dependencies {
    // ── The interop seam ────────────────────────────────────────────────────
    //
    // `compileOnly` here is NOT an access-control mechanism, and reading it as
    // one is the mistake this comment exists to prevent: it puts EVERY
    // `metabase.compat` class on the compile classpath, not merely the eight SPI
    // types the seam rule allows (ModuleHandler, HostServices, HostRequest,
    // HostResponse, BoundaryFacade, TargetKind, AccessResult, ContentCheck).
    // The allow-list is enforced by the root build's bytecode constant-pool
    // reference check and its string-literal scan; Detekt's ForbiddenImport is
    // fast editor feedback, not the gate.
    //
    // `compileOnly` is chosen because compat must NOT be shaded into this
    // artifact: `metabase.compat.**` delegates PARENT-first, so both sides must
    // resolve those names to the same `Class` objects. A shaded copy would give
    // this module its own `ModuleHandler` interface and the host's
    // `ServiceLoader.load(ModuleHandler::class.java, moduleLoader)` would find
    // no provider at all.
    compileOnly(project(":clojure-compat"))

    // The unit tests substitute a recording `BoundaryFacade`, so the SPI must be
    // on the test compile *and* test runtime classpath. `testImplementation`
    // never reaches `runtimeClasspath`, so it cannot pull compat into the jar.
    testImplementation(project(":clojure-compat"))

    // ── Spring Boot 4.1.0, coordinate by coordinate ─────────────────────────
    //
    // Declared as individual coordinates rather than `spring-boot-starter-web`,
    // which transitively pulls `spring-boot-starter-tomcat`: this module binds no
    // port and is dispatched with `service(request, response)` on the caller's
    // thread, so a real `ServletWebServerFactory` must not be auto-configurable.
    // No Boot BOM is imported as a `platform(...)`; that is precisely the
    // mechanism that would reintroduce Boot's managed Kotlin 2.3.21 over the
    // pinned 2.3.20.
    implementation(libs.spring.boot)
    // Required, not incidental: the container-free bootstrap depends on
    // DispatcherServletAutoConfiguration, WebMvcAutoConfiguration,
    // JacksonAutoConfiguration and ValidationAutoConfiguration all applying.
    implementation(libs.spring.boot.autoconfigure)
    // The `ServletWebServerFactory` SPI and the servlet application context. Declared
    // explicitly because the `spring-boot-tomcat` exclusion below — which exists to stop a
    // REAL container being auto-configured — also severs the only transitive path to this
    // artifact, taking the interface `NoOpWebServerFactory` implements with it. Verified from
    // its POM: it brings only `spring-boot` and `spring-web`, both already here, so it
    // reintroduces no container, no listener and no port. See the catalog entry for the full
    // account.
    implementation(libs.spring.boot.web.server)
    implementation(libs.spring.boot.webmvc)
    // `spring-boot-webmvc` does NOT bring Jackson (verified from its POM), so the
    // message converters would be missing without this.
    implementation(libs.spring.boot.jackson)
    // jakarta.validation + Hibernate Validator, both child-loaded. The validation
    // provider is discovered through the thread context classloader, which is why
    // the entry point installs the module loader as TCCL around init and dispatch.
    implementation(libs.spring.boot.starter.validation)

    // Jackson 3 (group `tools.jackson.module`). Without the Kotlin module, Boot 4
    // cannot deserialize a Kotlin data class through its primary constructor —
    // `ReorderRequest` would fail to bind.
    implementation(libs.jackson.module.kotlin)

    // ── Exposed 1.3.0 — the replacement for Toucan 2 + HoneySQL ─────────────
    //
    // DSL only. `exposed-spring-boot-starter:1.3.0` and `spring-transaction:1.3.0`
    // are deliberately absent: the starter declares `spring-boot-starter-jdbc` and
    // `spring-boot-autoconfigure` at 3.5.8 and `spring-transaction` declares
    // `spring-jdbc` and `spring-context` at 6.2.18, both against the pinned Boot
    // 4.1.0 and its managed Spring Framework 7.0.8. Leaving them out is also what
    // guarantees no auto-configuration can generate DDL: the schema is
    // Liquibase-owned and this module has no schema authority.
    //
    // `exposed-dao:1.3.0` is absent too — the DSL is sufficient, and the DAO layer
    // would introduce an entity-identity concept the Clojure implementation does
    // not have.
    implementation(libs.exposed.core)
    implementation(libs.exposed.jdbc)
    // `created_at` mapping: the column is a zoned timestamp on PostgreSQL and H2
    // and a naive `timestamp(6)` on MySQL/MariaDB, so `db/Dialect.kt` maps it
    // through java.time rather than assuming one engine.
    implementation(libs.exposed.java.time)

    // Spring needs constructor and parameter metadata at runtime.
    implementation(libs.kotlin.reflect)

    // ── The crux of the child-first design ──────────────────────────────────
    //
    // Jakarta Servlet 6.1 is `implementation`, NOT `compileOnly`, so it is
    // PACKAGED. The parent classpath already carries Jetty EE9's Servlet 5.0 in
    // the same `jakarta.servlet.*` packages and that artifact cannot be dropped,
    // so the child loader has to supply its own 6.1 — which it can only do if the
    // shaded jar actually contains it. Marking this `compileOnly` would compile
    // cleanly and then fail at runtime with NoClassDefFoundError or, worse, bind
    // Spring 7 against Servlet 5.0.
    implementation(libs.jakarta.servlet.api)

    // ── Deliberately ABSENT: org.clojure:clojure ────────────────────────────
    //
    // Not `compileOnly`, not `testCompileOnly` — absent from every configuration.
    // This is the first of the three seam controls: a Clojure type cannot be
    // compiled in this module because the artifact is nowhere on its classpath.
    // The module reaches retained Clojure only through `BoundaryFacade`, whose
    // implementation lives in `clojure-compat`. Do not add it back to "make a
    // test easier"; add the capability to the facade instead.

    // ── Tests ───────────────────────────────────────────────────────────────
    //
    // No JDBC driver and no connection pool: the catalog declares neither, and
    // FAIL_ON_PROJECT_REPOS means one cannot be fetched from here either. That is
    // an architectural constraint, not an oversight — `:bookmarks:test` runs
    // hermetically, with collaborators substituted through constructor injection.
    // Everything that needs a live database (the golden-dataset SQL comparison,
    // the shaded-artifact and child-loader tests) belongs to
    // `:module-verification:test`, which is given the retained-Clojure classpath.
    //
    // `kotlin-test-junit5` brings junit-jupiter-api plus the jupiter engine and
    // the platform launcher at runtime scope, which is what makes the root
    // build's `useJUnitPlatform()` / `failOnNoDiscoveredTests` conventions work
    // here without restating them.
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.spring.test)
}

// ---------------------------------------------------------------------------
// Configuration-wide exclusions.
//
// Applied across every configuration rather than per dependency, so a future
// transitive path cannot quietly reintroduce them.
//
//  - Tomcat's servlet container: nothing may auto-configure a real
//    `ServletWebServerFactory` in place of `NoOpWebServerFactory`.
//  - EVERY Tomcat artifact, group-wide — QA finding S7-2. An earlier revision of
//    this file excluded only the *starter* and deliberately let
//    `org.apache.tomcat.embed:tomcat-embed-el` through, on the grounds that
//    Hibernate Validator needs Jakarta EL for message interpolation. That
//    narrowing was the deviation, not the requirement: AAP §0.10.3 states the
//    Scope A audit asserts this module's `runtimeClasspath` "contains no Tomcat
//    artifact, no Logback artifact, and exactly one Jakarta Servlet API at
//    6.1.0", with no carve-out. QA measured the consequence: 107
//    `org/apache/el/**` classes (plus 63 `jakarta/el/**`) were shaded into the
//    child artifact, where `org.apache.el.ExpressionFactoryImpl` loads
//    child-first and instantiates — an expression-language engine inside the
//    module, reachable from constraint-message interpolation, for no behaviour
//    this module actually uses.
//
//    How it arrived, measured from the resolved POMs rather than recalled:
//    `spring-boot-starter-validation:4.1.0` -> `spring-boot-validation:4.1.0`,
//    whose POM declares `org.apache.tomcat.embed:tomcat-embed-el:11.0.22` at
//    compile scope. Nothing else supplies EL:
//    `hibernate-validator:9.1.0.Final` declares `jakarta.el:jakarta.el-api` as
//    `provided` + `optional`, so it never joins the graph, and no other artifact
//    on this classpath depends on either. Excluding the group therefore removes
//    the EL API and its implementation together, and leaves the Jakarta
//    Validation API and Hibernate Validator itself in place.
//
//    Why removing it is safe, and why it is not merely safe but correct: every
//    constraint this module declares carries a LITERAL `message` — see the
//    `MESSAGE_*` constants in `web/dto/BookmarkOrderingDto.kt` and
//    `web/dto/ReorderRequest.kt` — so no `${...}` expression is ever
//    interpolated, and `web/BookmarkExceptionHandler.kt` prefers its own
//    per-path text over the constraint message in any case. Hibernate Validator
//    9.1.0.Final references `jakarta.el` from exactly ten classes, all of them on
//    the EL interpolation path (`ResourceBundleMessageInterpolator`,
//    `ElTermResolver` and the internal `messageinterpolation.el` package); its
//    bootstrap does not. `config/WebConfig.kt` therefore declares the validator
//    itself with `ParameterMessageInterpolator`, which is EL-free by
//    construction, so the removal is a decision this module states rather than a
//    capability it silently loses. No replacement EL artifact is declared: with
//    the interpolator fixed in code, an `org.glassfish.expressly` (or any other)
//    EL implementation would add an unused expression evaluator to the artifact,
//    which is the thing this exclusion exists to remove.
//  - Logback, in every shape: the module's logs must reach Metabase's Log4j 2
//    through the parent-first `org.slf4j.**` delegation, so no logging backend
//    is shaded in. `spring-boot-starter-logging` is excluded as well because it
//    is the only reason logback appears at all.
//
// Two gates hold this in place, and both are outside this block on purpose: the
// GAV gate is `verifyResolvedClasspathPins` in `backend/build.gradle.kts`, which
// forbids the whole `org.apache.tomcat.embed` group on the resolved
// `runtimeClasspath`, and the CLASS-ENTRY gate is `verifyShadedModuleArtifact`
// below, which reads the produced jar's entry list. The GAV gate alone was what
// let this through: no task had ever looked at the entries.
// ---------------------------------------------------------------------------
configurations.configureEach {
    exclude(group = "org.springframework.boot", module = "spring-boot-starter-tomcat")
    exclude(group = "org.springframework.boot", module = "spring-boot-tomcat")
    // Group-wide rather than `module = "tomcat-embed-el"`: the artifact reached this
    // classpath through a transitive path nobody declared, and `tomcat-embed-core` or
    // `tomcat-embed-websocket` could arrive the same way. One exclusion covers every
    // member of the group, present and future.
    exclude(group = "org.apache.tomcat.embed")
    exclude(group = "org.springframework.boot", module = "spring-boot-starter-logging")
    exclude(group = "ch.qos.logback")
}

// ---------------------------------------------------------------------------
// Per-artifact legal text and un-mergeable tooling metadata.
//
// Shading flattens every dependency into one tree, and a single path can hold
// only one artifact's copy of `META-INF/LICENSE`. Merging the texts loses
// attribution, dropping them is a licence-compliance failure, and no
// transformer available can merge JSON — so each artifact's legal files and
// Spring configuration metadata are extracted to their own directory and
// re-added to the archive under
// `META-INF/metabase-embedded/<group>.<artifact>-<version>/`.
//
// This is the runtime-visible companion to the licence inventory the root build
// generates: the inventory says which GAV is inside and under what licence, and
// these files carry the licence texts and notices themselves.
// ---------------------------------------------------------------------------
abstract class ExtractEmbeddedArtifactMetadata @Inject constructor(
    private val archiveOperations: ArchiveOperations,
    private val fileSystemOperations: FileSystemOperations,
) : DefaultTask() {

    /** Every jar the Shadow plugin will fold into the module artifact. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val embeddedArtifacts: ConfigurableFileCollection

    /** Jar file name -> `<group>.<artifact>-<version>`, the per-artifact directory name. */
    @get:Input
    abstract val artifactLabels: MapProperty<String, String>

    /** Ant-style patterns, matched against entry paths inside each jar. */
    @get:Input
    abstract val resourcePatterns: ListProperty<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun extract() {
        val labels = artifactLabels.get()
        val patterns = resourcePatterns.get()
        val target = outputDirectory.get().asFile

        // Stale attribution is worse than none, so the tree is rebuilt from scratch.
        fileSystemOperations.delete { delete(target) }
        target.mkdirs()

        val jars = embeddedArtifacts.files.filter { it.isFile && it.name.endsWith(".jar") }
        jars.forEach { jar ->
            val label = labels[jar.name] ?: jar.name.removeSuffix(".jar")
            fileSystemOperations.copy {
                duplicatesStrategy = DuplicatesStrategy.INCLUDE
                includeEmptyDirs = false
                into(target.resolve(label))
                from(archiveOperations.zipTree(jar)) {
                    include(patterns)
                    // Drop the leading `META-INF/` segment: the per-artifact directory
                    // already carries the attribution, and the archive re-roots the
                    // whole tree under `META-INF` again.
                    eachFile {
                        relativePath = RelativePath(true, *relativePath.segments.drop(1).toTypedArray())
                    }
                }
            }
        }

        val preserved = target.walkTopDown().count { it.isFile }
        logger.lifecycle(
            "Preserved {} legal/metadata resource(s) from {} embedded artifact(s) in {}",
            preserved,
            jars.size,
            target,
        )
    }
}

/**
 * `<group>.<artifact>-<version>` for a resolved module, falling back to a
 * filesystem-safe rendering of the component identifier for anything that is not
 * a Maven module (a project dependency, for instance).
 */
val embeddedArtifactLabel: (ResolvedArtifactResult) -> String = { artifact ->
    when (val component = artifact.id.componentIdentifier) {
        is ModuleComponentIdentifier -> "${component.group}.${component.module}-${component.version}"
        else -> component.displayName.replace(Regex("[^A-Za-z0-9._-]+"), "-")
    }
}

/**
 * The resources that cannot be merged and must not be silently dropped, matched
 * against entry paths inside each embedded jar. Ant patterns are case-sensitive
 * and real artifacts ship both spellings, so both are listed.
 *
 * This one declaration drives BOTH the extraction task below and the `shadowJar`
 * exclusions, because keeping two hand-maintained lists in step is precisely the
 * kind of drift that ends with a licence text quietly missing from the artifact.
 */
/**
 * Archive path the per-artifact legal texts are re-added under.
 *
 * Stated once because two things depend on it: `shadowJar` re-roots the extracted tree
 * here, and the packaging self-check skips this tree when scanning entries for forbidden
 * packages. The directory names beneath it are `<group>.<artifact>-<version>`,
 * dot-separated, so they cannot match a slash-separated package prefix today — skipping it
 * keeps that true if the label scheme ever changes, and keeps a NOTICE file from ever being
 * reported as a class.
 */
val embeddedMetadataRoot = "META-INF/metabase-embedded"

val perArtifactResourcePatterns = listOf(
    // Legal texts and notices: merging them into one file loses attribution and
    // dropping them is a compliance failure, so each artifact keeps its own.
    "META-INF/LICENSE", "META-INF/LICENSE.*", "META-INF/LICENSE/**",
    "META-INF/license", "META-INF/license.*", "META-INF/license/**",
    "META-INF/licenses/**",
    "META-INF/NOTICE", "META-INF/NOTICE.*", "META-INF/NOTICE/**",
    "META-INF/notice", "META-INF/notice.*", "META-INF/notice/**",
    "META-INF/AL2.0", "META-INF/LGPL2.1", "META-INF/DEPENDENCIES",
    // IDE-facing Spring metadata: one JSON per artifact, and no transformer can
    // merge JSON, so every copy is preserved rather than one arbitrarily winning.
    "META-INF/spring-configuration-metadata.json",
    "META-INF/additional-spring-configuration-metadata.json",
    // Servlet web fragments: only a container deploying a war reads these, and this
    // module registers its DispatcherServlet programmatically and binds no port.
    // Merging two fragment descriptors would invent a document neither jar shipped.
    "META-INF/web-fragment.xml",
)

val extractEmbeddedArtifactMetadata =
    tasks.register<ExtractEmbeddedArtifactMetadata>("extractEmbeddedArtifactMetadata") {
        group = "build"
        description = "Extracts the legal files and un-mergeable metadata of every shaded artifact, per artifact."

        // Resolved lazily through a provider chain so configuration stays cheap and
        // dependency resolution happens when the task actually runs.
        val runtimeArtifacts = configurations.named("runtimeClasspath")
            .flatMap { it.incoming.artifacts.resolvedArtifacts }

        embeddedArtifacts.from(runtimeArtifacts.map { artifacts -> artifacts.map { it.file } })
        artifactLabels.set(
            runtimeArtifacts.map { artifacts ->
                artifacts.associate { it.file.name to embeddedArtifactLabel(it) }
            },
        )
        resourcePatterns.set(perArtifactResourcePatterns)
        outputDirectory.set(layout.buildDirectory.dir("embedded-artifact-metadata"))
    }

// ---------------------------------------------------------------------------
// Packaging.
//
// One artifact, `bookmarks-<version>.jar`, containing Spring, Exposed, Jakarta
// Servlet 6.1, Jakarta Validation with Hibernate Validator, Jackson 3 and this
// module's own classes. `metabase.compat` is absent (it is `compileOnly` and
// must resolve from the parent loader), and `bin/build.sh` copies this exact
// file into the release uberjar at
// `META-INF/metabase-modules/bookmarks-<version>.jar`.
// ---------------------------------------------------------------------------
tasks.named<Jar>("jar") {
    // The shaded jar is the published artifact, so the thin jar is reclassified out
    // of its way rather than disabled: `shadowJar` inherits its manifest, and
    // `:module-verification` must be able to tell the two files apart on sight.
    archiveClassifier.set("plain")
}

tasks.named<ShadowJar>("shadowJar") {
    // No classifier: this is the artifact published at
    // `metabase.backend:bookmarks:<version>`, which is the coordinate
    // `modules.properties` gives the host as `bookmark=metabase.backend:bookmarks:<version>`.
    archiveClassifier.set("")

    manifest {
        attributes(
            mapOf(
                "Implementation-Title" to "metabase-bookmarks",
                "Implementation-Version" to providers.provider { project.version.toString() },
                // Provenance for the copy embedded in the uberjar, where the file name
                // is the only other clue about what this jar is.
                "Metabase-Module-Handler" to "metabase.bookmarks.BookmarksModule",
                "Metabase-Module-Route-Prefix" to "/bookmark",
            ),
        )
    }

    // Shadow's default strategy here is EXCLUDE, which drops a colliding entry
    // BEFORE the transformer that exists to merge it ever sees it — every merge
    // below would silently do nothing, and the build would warn rather than fail.
    // INCLUDE lets each copy reach its transformer; whatever the transformers do
    // not claim is then caught by `failOnDuplicateEntries` at the end of this
    // block instead of being settled by classpath order.
    duplicatesStrategy = DuplicatesStrategy.INCLUDE

    // `ServiceLoader` descriptors, this module's own
    // `META-INF/services/metabase.compat.ModuleHandler` among them. Merged rather
    // than first-wins: Spring and Hibernate Validator ship their own descriptors,
    // and one silently overwriting another is exactly how the host ends up finding
    // no provider and every request 404s.
    mergeServiceFiles()

    // Spring Boot 4 splits auto-configuration across modules, so
    // `spring-boot-autoconfigure`, `spring-boot-webmvc`, `spring-boot-jackson` and
    // the validation module each ship their own
    // `META-INF/spring/*.imports`. Unmerged, one wins and every auto-configuration
    // the others declare is silently never applied — the failure that presents as
    // "my bean isn't there".
    // The include is narrowed to the newline-delimited list files (`*.imports` and
    // their `*.includes` siblings) so that `META-INF/spring/aot.factories`, which
    // is a properties file, is left to the properties transformer below rather
    // than being concatenated by this one.
    mergeServiceFiles {
        path = "META-INF/spring"
        include("META-INF/spring/*.imports", "META-INF/spring/*.includes")
    }

    // Every other Spring descriptor that collides is a properties file, so it is
    // merged key by key rather than concatenated — concatenation produces a file
    // with duplicate keys in which the last one silently wins. Each of these is
    // load-bearing: `spring.factories` and `aot.factories` register extensions,
    // `spring-autoconfigure-metadata.properties` is what lets Boot filter
    // auto-configurations without loading their classes, and `spring.handlers` /
    // `spring.schemas` are how XML namespaces resolve.
    transform(PropertiesFileTransformer::class.java) {
        paths.set(
            listOf(
                "META-INF/spring.factories",
                "META-INF/spring/aot.factories",
                "META-INF/spring-autoconfigure-metadata.properties",
                "META-INF/spring-devtools.properties",
                "META-INF/spring.handlers",
                "META-INF/spring.schemas",
            ),
        )
        mergeStrategy.set(PropertiesFileTransformer.MergeStrategy.Append)
        mergeSeparator.set(",")
    }

    // `spring.tooling` is the exception. Its values are single scalars — an icon
    // path, a namespace prefix — rather than lists, so if two jars ever describe
    // the same namespace, appending would produce "aop,aop" and describe nothing.
    // Keys are namespace-scoped and distinct today, so First keeps the union of
    // them and simply refuses to invent a comma-joined value later.
    transform(PropertiesFileTransformer::class.java) {
        paths.set(listOf("META-INF/spring.tooling"))
        mergeStrategy.set(PropertiesFileTransformer.MergeStrategy.First)
    }

    // Legal text and the un-mergeable descriptors are excluded from the flattened
    // tree and re-added per artifact by the task above, from the same single list
    // of patterns, for the reasons recorded there.
    exclude(perArtifactResourcePatterns)

    // A shaded jar cannot be a valid JPMS module, and a signature cannot survive
    // repackaging — keeping either would only make the artifact lie about itself.
    exclude("module-info.class", "META-INF/versions/*/module-info.class")
    exclude("META-INF/INDEX.LIST", "META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")

    from(extractEmbeddedArtifactMetadata) { into(embeddedMetadataRoot) }

    // Nothing is relocated, deliberately: isolation is the child-first
    // classloader's job. Repackaging Spring, Exposed or Jackson package names
    // would break their own reflective and resource lookups, which are how
    // auto-configuration, the validation provider and the Kotlin module all find
    // each other.

    // Every remaining duplicate is one resource silently losing to another, so it
    // fails the build here instead of surfacing in production.
    failOnDuplicateEntries.set(true)
}

// ---------------------------------------------------------------------------
// Packaging self-check.
//
// Three invariants of the artifact cannot be expressed as configuration, and each
// fails at runtime in a way that is hard to attribute: a missing provider
// descriptor makes the host's `ServiceLoader` find nothing (every `/api/bookmark`
// request 404s), a shaded copy of `metabase.compat` gives the module a second
// `ModuleHandler` interface (the same symptom, from the opposite cause), and a
// forbidden CLASS ENTRY is a dependency that reached the artifact even though the
// exclusions above and the Scope A GAV audit both say it did not.
//
// That third assertion is QA finding S7-2's other half, and it is here because
// this is the only task in the tree that reads the produced artifact's entry
// list. The GAV gates were satisfied while 107 `org/apache/el/**` and 63
// `jakarta/el/**` entries sat inside the jar, because a GAV gate answers "which
// coordinates resolved" and never "what is in the file". A class-entry gate over
// the artifact answers the second question directly, and it is also the only gate
// that would catch a package arriving under a coordinate whose name says nothing
// about it (a relocated, renamed or fat dependency).
// ---------------------------------------------------------------------------

/** How many offending entry names a violation message lists before the count speaks for itself. */
val forbiddenEntrySampleSize = 5

/**
 * Package prefixes that must not appear as an entry in the shaded artifact, with the
 * reason each is forbidden. Matched against `/`-separated entry paths, so a prefix
 * covers every class and resource beneath it.
 *
 * Kept beside the exclusions it verifies rather than shared with
 * `:module-verification`: that project gates its own *classpath* and cannot see this
 * artifact's entries, and two gates over two different subjects are clearer than one
 * abstraction over both.
 */
val forbiddenShadedPackages: Map<String, String> = linkedMapOf(
    // QA finding S7-2. The Jakarta EL implementation `spring-boot-validation` used to
    // drag in through `org.apache.tomcat.embed:tomcat-embed-el`. Child-first
    // delegation means a shaded copy is the copy that loads, so
    // `org.apache.el.ExpressionFactoryImpl` was instantiable inside the module.
    "org/apache/el/" to
        "the Tomcat Jakarta EL implementation (org.apache.el.**). AAP §0.10.3 requires no Tomcat " +
        "artifact on this module's classpath, and config/WebConfig.kt fixes an EL-free " +
        "ParameterMessageInterpolator, so no expression evaluator belongs in the artifact",
    // The EL *API* travels in the same artifact as the implementation above. Forbidden
    // separately because a different EL provider would bring the API under its own
    // package path, and an API with no implementation is still an unused evaluator
    // surface inside the child loader.
    "jakarta/el/" to
        "the Jakarta EL API, which tomcat-embed-el packages alongside its implementation. Hibernate " +
        "Validator declares jakarta.el:jakarta.el-api provided+optional, so nothing on this " +
        "classpath needs it once the interpolator is EL-free",
    // Everything else Tomcat: the servlet container itself is the artifact AAP §0.4.4
    // forbids outright, because a real ServletWebServerFactory would bind a second
    // listener inside the host's JVM.
    "org/apache/tomcat/" to
        "Tomcat itself. Nothing in this module binds a port: NoOpWebServerFactory satisfies Boot's " +
        "servlet lifecycle and dispatch happens on the caller's thread (AAP §0.4.4)",
    "org/apache/catalina/" to
        "the Tomcat servlet container's own package, which arrives with tomcat-embed-core",
    "org/apache/coyote/" to
        "Tomcat's connector layer, which exists only to accept connections on a port",
    "org/apache/jasper/" to
        "Tomcat's JSP engine, which would bring a second expression-language and compiler surface",
    // Logging backends: the module's logs must reach the host's Log4j 2 through the
    // parent-first org.slf4j.** delegation.
    "ch/qos/logback/" to
        "a Logback binding, which would capture the module's logs instead of letting them reach " +
        "Metabase's Log4j 2 provider through the parent-first org.slf4j.** delegation (AAP §0.6.2)",
    // The seam: compat resolves parent-first and both sides must see one Class.
    "metabase/compat/" to
        "compat classes, which resolve from the parent loader — a shaded copy would give this module " +
        "a second ModuleHandler interface and the host's ServiceLoader would find no provider",
)

val verifyShadedModuleArtifact = tasks.register("verifyShadedModuleArtifact") {
    group = "verification"
    description = "Asserts the shaded artifact keeps its provider descriptor and contains no compat, Tomcat, " +
        "Jakarta EL or Logback class entries."

    val shadedArtifact = tasks.named<ShadowJar>("shadowJar").flatMap { it.archiveFile }
    val report = layout.buildDirectory.file("verification/shaded-module-artifact.txt")
    val forbiddenPackages = forbiddenShadedPackages
    inputs.file(shadedArtifact).withPropertyName("shadedArtifact")
    // An input, so a change to the forbidden list re-runs the gate instead of reporting
    // UP-TO-DATE against an artifact it has never actually examined under this list.
    inputs.property("forbiddenShadedPackages", forbiddenPackages.keys.toList())
    outputs.file(report).withPropertyName("report")

    doLast {
        val artifact = shadedArtifact.get().asFile
        val providerDescriptor = "META-INF/services/metabase.compat.ModuleHandler"
        val handlerName = "metabase.bookmarks.BookmarksModule"

        ZipFile(artifact).use { jar ->
            val entries = jar.entries().asSequence().map { it.name }.toList()

            // Every forbidden package is evaluated before anything is thrown, and each
            // violation names a bounded sample plus the total: "107 entries under
            // org/apache/el/" is the diagnosis, where the first name alone is a symptom.
            // The per-artifact legal-text tree is excluded from the scan; see
            // `embeddedMetadataRoot` for why.
            val scanned = entries.filterNot { it.startsWith("$embeddedMetadataRoot/") }
            val violations = forbiddenPackages.mapNotNull { (prefix, why) ->
                val matches = scanned.filter { it.startsWith(prefix) }
                if (matches.isEmpty()) {
                    null
                } else {
                    "${matches.size} entry/entries under '$prefix' — $why. First: " +
                        matches.take(forbiddenEntrySampleSize).joinToString()
                }
            }
            require(violations.isEmpty()) {
                buildString {
                    append(artifact)
                    appendLine(" packages ${violations.size} forbidden package(s):")
                    violations.forEach { appendLine("  - $it") }
                    append(
                        "Exclusions are declared in this module's `configurations.configureEach` block; the " +
                            "coordinate that carried these entries is also named by " +
                            ":bookmarks:dependencies --configuration runtimeClasspath and by the licence " +
                            "inventory, which lists every GAV Shadow folded in."
                    )
                }
            }

            val descriptor = jar.getEntry(providerDescriptor)
            requireNotNull(descriptor) { "$artifact is missing $providerDescriptor; the host would find no module." }
            val declared = jar.getInputStream(descriptor).bufferedReader().readText()
            require(declared.lineSequence().any { it.trim() == handlerName }) {
                "$providerDescriptor must name $handlerName, found: ${declared.trim()}"
            }

            val reportFile = report.get().asFile
            reportFile.parentFile.mkdirs()
            reportFile.writeText(
                buildString {
                    appendLine("artifact=${artifact.name}")
                    appendLine("entries=${entries.size}")
                    appendLine("scanned=${scanned.size} (excludes $embeddedMetadataRoot/**, which holds legal texts)")
                    appendLine("provider=$handlerName")
                    appendLine("# forbidden package -> entry count in this artifact (all must be 0)")
                    forbiddenPackages.keys.forEach { prefix ->
                        appendLine("$prefix\t${scanned.count { it.startsWith(prefix) }}")
                    }
                },
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Publication.
//
// The shaded jar, at `metabase.backend:bookmarks:<version>`, with a POM that
// declares NO dependencies. That emptiness is load-bearing rather than lazy: the
// jar is resolved from the local Maven repository by
// `metabase.compat.ModuleClassLoader` and must never be able to drag Spring or
// Jakarta Servlet 6.1 onto the tools.deps parent classpath, which is the exact
// collision the child-first loader exists to prevent. Because the POM is silent,
// the evidence that Kotlin 2.3.20, Spring Boot 4.1.0 and Exposed 1.3.0 are the
// resolved versions is `:bookmarks:dependencies --configuration runtimeClasspath`
// and the licence inventory, never this POM.
//
// The licence block is not decoration: `bin/build/src/build.clj` reports every
// coordinate whose POM (or jar) yields no licence under "Missing License".
// ---------------------------------------------------------------------------
publishing {
    publications {
        create<MavenPublication>("shadow") {
            artifactId = project.name
            artifact(tasks.named<ShadowJar>("shadowJar"))
            pom {
                name.set("Metabase backend module: bookmarks")
                description.set(
                    "The /api/bookmark REST surface and bookmark-owned data access, in Kotlin on " +
                        "Spring Boot WebMVC and Exposed. Loaded by the Metabase host in a child-first " +
                        "classloader; not intended for the application classpath.",
                )
                url.set("https://github.com/metabase/metabase")
                licenses {
                    license {
                        // Everything outside the top-level `enterprise` directory, this
                        // module included, is AGPL — see LICENSE.txt.
                        name.set("GNU Affero General Public License, Version 3")
                        url.set("https://www.gnu.org/licenses/agpl-3.0.txt")
                        distribution.set("repo")
                    }
                }
                organization {
                    name.set("Metabase")
                    url.set("https://www.metabase.com")
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Gates the ROOT build owns.
//
// The seam checks and the licence inventory are defined in
// `backend/build.gradle.kts` and are not redefined here. Their task names belong
// to the root build, not to this module, so this file wires whatever the root
// registered on this project instead of hard-coding a name it does not own: a
// hard reference to a name that turned out to be spelled differently would fail
// configuration, and a name that quietly disappeared would leave a gate
// unwired. Matching is empty-safe, so this stays correct when the root has
// already wired them itself.
// ---------------------------------------------------------------------------
val rootOwnedSeamChecks = tasks.matching { it.name.contains("seam", ignoreCase = true) }

val rootOwnedLicenceInventory = tasks.matching {
    it.name.contains("licence", ignoreCase = true) || it.name.contains("license", ignoreCase = true)
}

tasks.named("check") {
    dependsOn(rootOwnedSeamChecks, rootOwnedLicenceInventory, verifyShadedModuleArtifact)
}

// The inventory is the only record of what the shaded jar hides from the
// basis-walking licence report, so the artifact is never published without a
// current one.
tasks.withType<AbstractPublishToMaven>().configureEach {
    dependsOn(rootOwnedLicenceInventory)
}
