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
 *  (`0.0.0-<git-describe>-<sha256-12>`, which `deps.edn` names literally),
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
//    `ServletWebServerFactory` in place of `NoOpWebServerFactory`. Only the
//    *starter* is excluded, never `org.apache.tomcat.embed:tomcat-embed-el`,
//    which `spring-boot-starter-validation` depends on directly and which
//    Hibernate Validator needs for EL message interpolation.
//  - Logback, in every shape: the module's logs must reach Metabase's Log4j 2
//    through the parent-first `org.slf4j.**` delegation, so no logging backend
//    is shaded in. `spring-boot-starter-logging` is excluded as well because it
//    is the only reason logback appears at all.
// ---------------------------------------------------------------------------
configurations.configureEach {
    exclude(group = "org.springframework.boot", module = "spring-boot-starter-tomcat")
    exclude(group = "org.springframework.boot", module = "spring-boot-tomcat")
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

    from(extractEmbeddedArtifactMetadata) { into("META-INF/metabase-embedded") }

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
// Two invariants of the artifact cannot be expressed as configuration, and both
// fail at runtime in ways that are hard to attribute: a missing provider
// descriptor makes the host's `ServiceLoader` find nothing (every `/api/bookmark`
// request 404s), and a shaded copy of `metabase.compat` gives the module a
// second `ModuleHandler` interface (the same symptom, from the opposite cause).
// ---------------------------------------------------------------------------
val verifyShadedModuleArtifact = tasks.register("verifyShadedModuleArtifact") {
    group = "verification"
    description = "Asserts the shaded artifact keeps its provider descriptor and contains no compat classes."

    val shadedArtifact = tasks.named<ShadowJar>("shadowJar").flatMap { it.archiveFile }
    val report = layout.buildDirectory.file("verification/shaded-module-artifact.txt")
    inputs.file(shadedArtifact).withPropertyName("shadedArtifact")
    outputs.file(report).withPropertyName("report")

    doLast {
        val artifact = shadedArtifact.get().asFile
        val providerDescriptor = "META-INF/services/metabase.compat.ModuleHandler"
        val handlerName = "metabase.bookmarks.BookmarksModule"

        ZipFile(artifact).use { jar ->
            val entries = jar.entries().asSequence().map { it.name }.toList()

            val leakedCompatClasses = entries.filter { it.startsWith("metabase/compat/") }
            require(leakedCompatClasses.isEmpty()) {
                "$artifact must not package compat classes (they resolve from the parent loader), found: " +
                    leakedCompatClasses.joinToString()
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
                "artifact=${artifact.name}\nentries=${entries.size}\nprovider=$handlerName\n",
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
