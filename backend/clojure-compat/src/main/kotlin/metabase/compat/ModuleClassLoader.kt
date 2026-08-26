/*
 * backend/clojure-compat/src/main/kotlin/metabase/compat/ModuleClassLoader.kt
 *
 * The child-first classloader that lets a ported Kotlin module run inside the retained Metabase
 * Clojure JVM without either side's dependency graph deciding the other's behaviour.
 *
 * WHY THIS FILE EXISTS (AAP 0.4.4, conflict C-11)
 * -------------------------------------------------------------------------------------------------
 * Spring Framework 7.0.8 compiles against Jakarta Servlet 6.1.0, while Metabase's Jetty EE9 stack
 * supplies Servlet 5.0 IN THE SAME PACKAGES (`deps.edn:166-169` -- jetty-ee9-servlet and
 * jetty-ee9-websocket-jetty-server, and the EE9 artifact cannot be dropped because the websocket
 * server needs it). Spring Boot 4.1.0 also manages Jackson 3 while Metabase pins Jackson 2, and
 * Boot's starters carry Logback bindings against Metabase's Log4j 2.
 *
 * Rather than resolving those three collisions as three separate measures, the design resolves them
 * as consequences of ONE delegation table: the ported module is shaded into a single jar carrying
 * its own Spring, Servlet 6.1, Validation, Jackson 3 and Exposed, that jar is deliberately NOT on the
 * tools.deps classpath, and this loader decides -- per package -- which side wins. Two servlet API
 * versions then coexist because neither loader sees the other's; Jetty and Ring keep Servlet 5.0;
 * Spring gets 6.1; Tomcat is simply excluded from the shaded jar because nothing binds a port.
 *
 * The two table entries that are easiest to overlook are the ones that are not about isolation at
 * all: `javax.sql.**` and `metabase.compat.**` are parent-first precisely so that values and
 * interfaces can cross the boundary as ONE type.
 *
 * WHAT THIS FILE DOES, AND ONLY THIS
 * -------------------------------------------------------------------------------------------------
 *   1. implements the delegation table for classes and for resources;
 *   2. installs itself as the thread context classloader around a caller-supplied block, because
 *      `loadClass` delegation alone does not cover Spring's resource loading or the Jakarta
 *      Validation provider lookup (both consult the TCCL);
 *   3. locates the module's shaded jar -- lazily, on first use -- from the module manifest the
 *      compat jar carries;
 *   4. validates that jar exactly once per JVM before anything loads from it, and takes a private
 *      copy of it where a concurrent publisher could otherwise replace it mid-read. A jar that is
 *      present but unreadable is reported as corruption naming the failing entry, rather than being
 *      left to present as "no provider" three frames later.
 *
 * It does NOT discover module handlers (that is `RingEntryPoint`'s job, through `ServiceLoader`), it
 * never touches Spring, a Metabase namespace or a database, and it holds no static registry of
 * loaders. It names no Clojure type either: AAP 0.4.1 permits those in exactly five files of this
 * module and this is not one of them, so `clojure.` appears below only as a package-name STRING in
 * the delegation table.
 *
 * SOURCES OF TRUTH
 * -------------------------------------------------------------------------------------------------
 *   * AAP 0.4.4  -- the delegation table and the thread-context-classloader paragraph;
 *   * AAP 0.6.3  -- the classpath handoff: `metabase/compat/modules.properties`, the embedded
 *                   uberjar copy, and the local Maven repository fallback;
 *   * AAP 0.9.1.3 -- one child loader per artifact, never a shared loader over several jars;
 *   * AAP 0.9.2  -- no JDBC driver jar is modified or replaced and `app-db` core is untouched, which
 *                   is why every driver and `javax.sql.**` stay on the parent;
 *   * AAP 0.10.3 -- classloader completeness, including the TCCL cases that only appear under load.
 *
 * No user-specified rule governs this file: `review_rules` reports that no rules were provided for
 * this project, so enterprise-standard practice applies and the constraints above are what bind.
 *
 * EDITING NOTE. Kotlin block comments NEST, unlike Java's, so a slash-star sequence inside a comment
 * opens a nested comment and swallows everything up to the next matching close. Resource and package
 * globs are therefore written here without a trailing star ("META-INF/services", not the glob form).
 */
package metabase.compat

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URISyntaxException
import java.net.URL
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.util.Collections
import java.util.Enumeration
import java.util.Properties
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

// =================================================================================================
// The delegation table (AAP 0.4.4)
// =================================================================================================

/** Which side of the seam wins for a package. */
private enum class Delegation {
    /** Try this loader's own URLs first, fall back to the parent. */
    CHILD_FIRST,

    /** Ask the parent first, exactly as the JDK default does. */
    PARENT_FIRST,
}

/**
 * One row of the delegation table: a package-name prefix and the side that wins for it.
 *
 * Rows are matched longest-prefix-first (see [PACKAGE_RULES]) so a more specific rule can never be
 * shadowed by a shorter one -- today no two prefixes overlap, but the ordering makes adding an
 * overlapping row safe rather than subtly wrong.
 */
private class PackageRule(val prefix: String, val delegation: Delegation)

/**
 * The table itself, written as one ordered structure so it reads the way AAP 0.4.4 states it. Each
 * row carries the reason it exists, because every row is load-bearing and none is a default.
 *
 * A package matching NO row keeps the JDK's parent-first behaviour. That silence is deliberate and
 * conservative: anything not named here is either a JDK type or something the host owns, and
 * preferring the parent for it can only ever produce ONE version of a shared type.
 */
private val PACKAGE_RULES: List<PackageRule> = listOf(
    // ---- CHILD-FIRST: the module's version must win --------------------------------------------
    //
    // The parent has an incompatible Servlet API and no Spring at all, so for these packages the
    // shaded jar is authoritative and the parent is only a fallback.

    // Jetty EE9 puts Servlet 5.0 in exactly these packages (`deps.edn:166-169`), and Spring
    // Framework 7.0.8 compiles against 6.1.0. This row IS the resolution of conflict C-11.
    PackageRule("jakarta.servlet.", Delegation.CHILD_FIRST),

    // Jakarta Validation and its provider exist only inside the shaded jar; the host has none. The
    // provider lookup also consults the TCCL, which is why `withContextClassLoader` exists below.
    PackageRule("jakarta.validation.", Delegation.CHILD_FIRST),

    // The host classpath has no Spring whatsoever. The module's Boot 4.1.0 / Framework 7.0.8 graph
    // must therefore be the only one, and must not be able to leak onto the parent.
    PackageRule("org.springframework.", Delegation.CHILD_FIRST),

    // Jackson 3 (`tools.jackson.*`) belongs to the module. The host pins Jackson 2 under
    // `com.fasterxml.jackson.*`, a different groupId AND a different package, so the two databind
    // lines are disjoint -- with the single exception of annotations, see the parent-first row.
    PackageRule("tools.jackson.", Delegation.CHILD_FIRST),

    // Exposed is the module's persistence DSL and is absent from the host, which keeps Toucan 2 and
    // HoneySQL untouched on the retained side.
    PackageRule("org.jetbrains.exposed.", Delegation.CHILD_FIRST),

    // Hibernate Validator is the validation provider the module shades. It must be visible to the
    // child (and to a TCCL-based provider lookup) and must never bind on the parent.
    PackageRule("org.hibernate.validator.", Delegation.CHILD_FIRST),

    // ---- PARENT-FIRST: a shared type must be exactly ONE type ----------------------------------

    // JDK types are always the platform's. A child copy would be rejected by the JVM anyway, and
    // naming the rule explicitly documents that this loader never tries.
    PackageRule("java.", Delegation.PARENT_FIRST),

    // `javax.sql.DataSource` crosses the boundary AS A VALUE: the host hands the module its
    // `ApplicationDB`, which implements `javax.sql.DataSource` itself and takes a reentrant read
    // lock around every acquisition (`src/metabase/app_db/connection.clj:45-58`) -- the lock
    // `metabase.testing-api` holds exclusively while restoring the application database. Two copies
    // of the interface would make that value uncastable at init. It also keeps every JDBC driver on
    // the host side, which AAP 0.9.2 requires: no driver jar is modified or replaced.
    PackageRule("javax.sql.", Delegation.PARENT_FIRST),

    // The retained application owns the one and only Clojure runtime. A second copy would give the
    // module a Clojure whose Vars are not the host's, and the facade's identity and permission
    // answers depend on reading the bindings the request thread already carries (AAP 0.7.3).
    // Expressed as a package-name string, never as a named type: see the file header.
    PackageRule("clojure.", Delegation.PARENT_FIRST),

    // One Kotlin 2.3.20 runtime across both loaders. The compat POM declares `kotlin-stdlib` and the
    // shaded jar also contains it; the parent copy must win so both sides share one runtime.
    PackageRule("kotlin.", Delegation.PARENT_FIRST),

    // SLF4J routes the module's logs to Metabase's Log4j 2 provider. A child-loaded SLF4J API -- or a
    // shaded Logback binding behind it -- would bind to a different provider, and the module's
    // output would simply vanish from the application log.
    PackageRule("org.slf4j.", Delegation.PARENT_FIRST),

    // Jackson 3 databind still depends on the 2.x-groupId annotations artifact, so annotations are
    // the one Jackson package shared across the seam and must be ONE type. `deps.edn:35-36` pins
    // jackson-core and jackson-databind at 2.21.5 but NOT annotations, and no `jackson-annotations`
    // 2.21.5 release exists -- the host resolves 2.21 transitively, and that is the version both
    // sides get.
    PackageRule("com.fasterxml.jackson.annotation.", Delegation.PARENT_FIRST),

    // The SPI both sides implement. `ServiceLoader.load(ModuleHandler::class.java, moduleLoader)`
    // only works when the interface is the SAME `Class` object on both sides, which is also why the
    // shaded module jar excludes `metabase.compat` and depends on it `compileOnly`.
    PackageRule("metabase.compat.", Delegation.PARENT_FIRST),
).sortedByDescending { it.prefix.length }

/**
 * Resources the ported module owns, for which the child's copy wins.
 *
 * Class delegation cannot cover these: they are not package paths, so [PACKAGE_RULES] never matches
 * them, yet a host jar carrying a same-named resource would otherwise silently supply Spring's
 * configuration or hide a service descriptor. Everything NOT matched here keeps parent-first
 * behaviour, which is what keeps `.clj` resources reachable while this loader is installed as the
 * thread context classloader -- Clojure's own loading path resolves namespaces through the TCCL, and
 * a namespace it cannot find mid-request is the failure this list is deliberately narrow to avoid.
 *
 * @param prefix resource-path prefix, matched against the '/'-separated resource name.
 * @param suffix optional required suffix, so a single row can cover a family such as
 *   `application.properties` and `application-test.properties`.
 */
private class ModuleResourceRule(val prefix: String, val suffix: String = "")

private val MODULE_OWNED_RESOURCES: List<ModuleResourceRule> = listOf(
    // Boot's own configuration, including profile variants. Only `.properties` is claimed because
    // that is what the module carries; a YAML file would be host-first and is deliberately not
    // silently redirected.
    ModuleResourceRule(prefix = "application", suffix = ".properties"),

    // Service descriptors -- `META-INF/services/metabase.compat.ModuleHandler`, which is how
    // `RingEntryPoint` finds the module at all, and the Jakarta Validation provider descriptor.
    ModuleResourceRule(prefix = "META-INF/services/"),

    // Spring Boot 4 auto-configuration imports
    // (`META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`).
    ModuleResourceRule(prefix = "META-INF/spring/"),

    // The legacy factories file some Spring components still read.
    ModuleResourceRule(prefix = "META-INF/spring.factories"),
)

/** The delegation for a class name, or `null` when no row matches and the JDK default applies. */
private fun delegationForClass(className: String): Delegation? =
    PACKAGE_RULES.firstOrNull { className.startsWith(it.prefix) }?.delegation

/**
 * The delegation for a resource name: module-owned resources first, then the package table applied
 * to the resource's directory path (so `jakarta/validation/x.properties` follows
 * `jakarta.validation.`), then `null` for the JDK default.
 */
private fun delegationForResource(resourceName: String): Delegation? {
    val path = resourceName.removePrefix("/")
    if (MODULE_OWNED_RESOURCES.any { path.startsWith(it.prefix) && path.endsWith(it.suffix) }) {
        return Delegation.CHILD_FIRST
    }
    return delegationForClass(path.replace('/', '.'))
}

/**
 * Drains [found] into [target], preserving first-seen order and dropping duplicates.
 *
 * Keyed by external form rather than by `URL` identity on purpose: `URL.equals` resolves host names,
 * which is pointless for a `file:` URL and blocking for anything else. Used by
 * [ModuleClassLoader.getResources] to concatenate the module's entries and the host's without
 * offering the same URL twice.
 */
private fun collectInto(target: MutableMap<String, URL>, found: Enumeration<URL>) {
    while (found.hasMoreElements()) {
        val url = found.nextElement()
        target.putIfAbsent(url.toExternalForm(), url)
    }
}

// =================================================================================================
// Diagnostics
// =================================================================================================

/**
 * Deliberately `System.Logger` rather than SLF4J: this module's only dependencies are the Kotlin
 * standard library and (compile-only) Clojure, and the host's logging stack is not this class's to
 * assume. Initialised lazily so that merely loading this class -- which happens at AOT-compile time,
 * see [ModuleClassLoader.forRoutePrefix] -- initialises no logging subsystem.
 */
private val logger: System.Logger by lazy { System.getLogger("metabase.compat.ModuleClassLoader") }

// =================================================================================================
// Failure type
// =================================================================================================

/**
 * Raised when a module's shaded jar cannot be resolved to a readable file.
 *
 * It is thrown at FIRST USE rather than at construction (AAP 0.6.3): `RingEntryPoint.ringHandler` is
 * evaluated while the route map is being built -- including at AOT-compile time, when the uberjar's
 * embedded copy does not exist yet because `bin/build.sh` inserts it only after `uberjar` completes --
 * and the rollback arm (`-Dmb.bookmarks.impl=clojure`) names this class without ever calling it.
 * Failing during construction would break both.
 *
 * Every message names the coordinate, both locations searched and the `modules.properties` key, so
 * the cause is legible without a debugger. An `IllegalStateException` subclass so an ordinary
 * unchecked-exception handler on the request path reports it without special-casing.
 */
class ModuleArtifactNotFoundException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

/**
 * Raised when a module's shaded jar IS where it was expected but is not a usable archive.
 *
 * ### Why this is a separate type from [ModuleArtifactNotFoundException]
 *
 * They are different failures with different remedies, and conflating them cost real diagnostic
 * time. "Absent" means nothing has been published and the fix is to publish; "present but
 * unreadable" means something wrote the file badly -- a `publishToMavenLocal` still writing when
 * this JVM read, a truncated download, a bad-CRC entry that survived being copied out of an
 * uberjar -- and the fix is to republish that coordinate.
 *
 * Before this type existed the second case presented as
 * `"No metabase.compat.ModuleHandler provider claims route prefix ... the artifact declares no
 * provider at all"`, because a corrupt jar answers every resource lookup empty and `ServiceLoader`
 * has no way to distinguish "no descriptor" from "cannot read the archive". That message points at
 * the module's provider registration, which is exactly the wrong place to look.
 *
 * Every message names the coordinate, the location searched, the copy that was validated, the
 * failing entry where one is known, and the republish command. An `IllegalStateException` subclass
 * for the same reason as [ModuleArtifactNotFoundException]: an ordinary unchecked-exception handler
 * on the request path reports it without special-casing.
 */
class ModuleArtifactCorruptException(
    message: String,
    cause: Throwable? = null,
    /**
     * True when the damage is the shape a publication caught in flight produces -- a file whose zip
     * structure or entry data is incomplete -- rather than a fault that a second read cannot fix.
     *
     * `ModuleClassLoader` retries a bounded number of times only when this is set AND the artifact
     * came from the local Maven repository, which is the one location another process rewrites. A
     * missing provider descriptor, or damage in the uberjar this JVM is running out of, sets it
     * false: those will read exactly the same a second later, and retrying would only delay the
     * diagnosis.
     */
    val mayBeAPublishInFlight: Boolean = false,
) : IllegalStateException(message, cause)

// =================================================================================================
// Locating the artifact (AAP 0.6.3)
// =================================================================================================

/** A `groupId:artifactId:version` coordinate exactly as `modules.properties` states it. */
private class Coordinate(val group: String, val artifact: String, val version: String) {

    val gav: String get() = "$group:$artifact:$version"

    /** The Shadow plugin publishes with no classifier, so this is the shaded artifact's file name. */
    val jarFileName: String get() = "$artifact-$version.jar"

    /** Standard Maven layout: `group/with/slashes/artifact/version/artifact-version.jar`. */
    fun resolveIn(repositoryRoot: Path): Path {
        // Resolved segment by segment rather than by replacing '.' with '/', so the result is
        // correct on every filesystem without assuming a separator.
        var directory = repositoryRoot
        group.split('.').forEach { segment -> directory = directory.resolve(segment) }
        return directory.resolve(artifact).resolve(version).resolve(jarFileName)
    }
}

/**
 * One place the located artifact might be, with everything needed to decide whether the copy this
 * JVM already validated is still the same file.
 *
 * The three shapes are genuinely different in how exposed they are to a concurrent writer, which is
 * why they are modelled rather than collapsed:
 *
 *  - [EmbeddedFileCandidate] -- the embedded copy as an ordinary file on an exploded classpath. Used
 *    in place: it is a classpath entry the host's own build produced, and copying it would only add
 *    a copy.
 *  - [EmbeddedStreamCandidate] -- the embedded copy nested inside the release uberjar. A
 *    `URLClassLoader` cannot read a jar inside a jar, so it must be extracted; the extraction is
 *    private to this JVM by construction.
 *  - [RepositoryCandidate] -- the published coordinate in the local Maven repository. This is the
 *    only shape a concurrent `publishToMavenLocal` can rewrite underneath a reader, so it is copied
 *    privately BEFORE it is validated: validating the repository file itself would prove something
 *    about bytes that another process may replace a millisecond later.
 *
 * [identity] answers "is this the same file I validated?" -- path plus size plus modification time
 * for a real file. It deliberately does NOT hash the content: the point is to skip the expensive
 * validation when nothing has changed, and to redo it when anything has, so that republishing a
 * coordinate over a corrupt artifact repairs it inside a live JVM.
 */
private sealed interface ArtifactCandidate {

    /** Cache key: the same value means "the same bytes, as far as the filesystem reports". */
    val identity: String

    /** Where this was found, for diagnostics. */
    val location: String
}

/** The embedded copy, already a readable file on disk. */
private class EmbeddedFileCandidate(val path: Path, resource: URL) : ArtifactCandidate {
    override val identity: String = "embedded-file:${fileIdentity(path)}"
    override val location: String = "classpath resource $resource (an ordinary file, used in place)"
}

/** The embedded copy, nested inside another archive and therefore only readable as a stream. */
private class EmbeddedStreamCandidate(val resource: URL) : ArtifactCandidate {
    // The outer archive is the one this JVM is running from, so its bytes do not change under us;
    // the resource URL is a sufficient identity and stating it keeps the cache key cheap.
    override val identity: String = "embedded-nested:${resource.toExternalForm()}"
    override val location: String = "classpath resource $resource (nested in an archive, extracted)"
}

/** The published coordinate in the local Maven repository. */
private class RepositoryCandidate(val path: Path) : ArtifactCandidate {
    override val identity: String = "repository:${fileIdentity(path)}"
    override val location: String = "local Maven repository $path"
}

/**
 * `path:size:modified` for a real file, or a value that can never match a previous one when the
 * filesystem cannot say.
 *
 * The unknown case is deliberately unique per call: an identity that cannot be established must
 * cause revalidation, never a cache hit on a file whose state is unknown.
 */
private fun fileIdentity(path: Path): String =
    try {
        "$path:${Files.size(path)}:${Files.getLastModifiedTime(path).to(TimeUnit.MILLISECONDS)}"
    } catch (unreadable: IOException) {
        logger.log(
            System.Logger.Level.DEBUG,
            "Cannot stat $path for the artifact-validation cache key; it will be revalidated",
            unreadable,
        )
        "$path:unknown:${System.nanoTime()}"
    }

/** A copy of a module artifact this JVM has already opened and read end to end. */
private class ValidatedArtifact(val identity: String, val path: Path, val url: URL)

/**
 * Resolves a route prefix to the shaded jar that serves it, using the two mechanisms AAP 0.6.3
 * specifies and no others.
 *
 * Two mechanisms are rejected there and neither appears anywhere below: inspecting the protection
 * domain of this class (it "would only ever identify the compat jar") and parsing the JVM's
 * class-path system property. The two location legs are separate functions on purpose, so
 * `ModulePackagingTest` can exercise each independently and neither is discovered only in production.
 */
private object ModuleArtifactLocator {

    /**
     * The module manifest, generated INTO the compat jar by `generateModulesProperties` in
     * `backend/clojure-compat/build.gradle.kts`. One
     * `<route-prefix-without-leading-slash>=<groupId>:<artifactId>:<version>` line per module; the
     * directory nesting is part of the contract.
     */
    const val MODULES_PROPERTIES_RESOURCE: String = "metabase/compat/modules.properties"

    /** Where `bin/build.sh` copies the shaded jar inside the release uberjar. */
    const val EMBEDDED_MODULE_DIRECTORY: String = "META-INF/metabase-modules/"

    /** Honoured before `~/.m2/repository`; the verification test task forwards it into the test JVM. */
    const val MAVEN_REPO_LOCAL_PROPERTY: String = "maven.repo.local"

    /**
     * The provider descriptor every module artifact must declare, and the one entry whose absence
     * makes an otherwise-readable jar useless to `RingEntryPoint`.
     *
     * Derived from the interface rather than written as a literal, so a rename cannot leave this
     * pointing at a name nothing publishes. Reading it does not make this class a discoverer of
     * handlers -- it never loads a provider; it checks that the entry exists and can be read.
     */
    val PROVIDER_DESCRIPTOR_RESOURCE: String = "META-INF/services/" + ModuleHandler::class.java.name

    /** `groupId`, `artifactId`, `version`. */
    private const val COORDINATE_PART_COUNT: Int = 3

    /** Prefix of every private copy, shared by both legs so one glob finds them in diagnostics. */
    private const val PRIVATE_COPY_PREFIX: String = "metabase-module-"

    /** Drain buffer for the integrity pass. 64 KiB: large enough that 16k entries cost one pass. */
    private const val DRAIN_BUFFER_BYTES: Int = 64 * 1024

    /** Nanoseconds per millisecond, for the one duration this class logs. */
    private const val NANOS_PER_MILLISECOND: Long = 1_000_000L

    /**
     * How many times an artifact from the local Maven repository is read before it is declared
     * corrupt. Three: one read, and two chances for an in-flight publication to finish.
     */
    private const val RETRY_ATTEMPTS: Int = 3

    /**
     * Pause before each retry. 250 ms then 1 s -- long enough to outlast a 26 MB write (measured at
     * well under a second on this tree) and short enough that a genuinely broken artifact is reported
     * inside about a second and a half rather than held for a timeout.
     */
    private val RETRY_BACKOFF_MILLISECONDS: LongArray = longArrayOf(250L, 1_000L)

    /**
     * Guards both the candidate lookup and [validatedArtifacts], so an artifact is copied and read
     * end to end at most once per JVM even when two request threads reach a cold module together.
     *
     * `ModuleClassLoader.resolveArtifactUrl` already holds its own lock across this call; this one
     * exists because [locateModuleArtifact] is public and is called without that loader.
     */
    private val validationLock = Any()

    /** Coordinate -> the copy this JVM validated, keyed so a changed source revalidates. */
    private val validatedArtifacts = HashMap<String, ValidatedArtifact>()

    /**
     * Strips the leading slash from a route prefix to obtain its manifest key.
     *
     * `ModuleHandler.routePrefix` is `"/bookmark"` while the key is `bookmark`: a `.properties` key
     * may begin with a slash only if it is escaped, so the generator strips it and every lookup must
     * strip it too. This single character is the difference between a working manifest and a
     * "module not found" failure that looks nothing like its cause.
     */
    fun moduleKey(routePrefix: String): String {
        val key = routePrefix.trim().removePrefix("/")
        if (key.isEmpty()) {
            throw ModuleArtifactNotFoundException(
                "Route prefix \"$routePrefix\" yields an empty $MODULES_PROPERTIES_RESOURCE key. A " +
                    "module prefix must name a path segment, for example \"/bookmark\"."
            )
        }
        return key
    }

    /**
     * Reads the manifest from THIS class's own classloader -- the compat jar that carries it -- and
     * returns every registered key with its raw coordinate.
     *
     * Read on demand, never at class-initialisation time, which is what keeps this class loadable in
     * a JVM where no module artifact exists at all.
     */
    fun readCoordinates(): Map<String, String> {
        val resource = ModuleClassLoader.hostClassLoader().getResource(MODULES_PROPERTIES_RESOURCE)
            ?: throw ModuleArtifactNotFoundException(
                "Classpath resource $MODULES_PROPERTIES_RESOURCE is absent, so no module coordinate " +
                    "is known. It is generated into the clojure-compat jar by its " +
                    "`generateModulesProperties` task -- publish the backend artifacts first with " +
                    "`bb backend-publish` (./gradlew publishToMavenLocal)."
            )
        val properties = Properties()
        try {
            resource.openStream().use { stream -> properties.load(stream) }
        } catch (failure: IOException) {
            throw ModuleArtifactNotFoundException(
                "Cannot read the module manifest $MODULES_PROPERTIES_RESOURCE from $resource.",
                failure
            )
        }
        // Sorted so diagnostics list registered modules deterministically. Values are trimmed and
        // otherwise untouched: `Properties.load` ends the key at the first unescaped separator, so
        // the unescaped colons the generator writes arrive as literal characters, and an escaped
        // `\:` from any other writer arrives unescaped -- both parse identically below.
        return properties.stringPropertyNames()
            .sorted()
            .associateWith { name -> properties.getProperty(name).trim() }
    }

    /**
     * Resolves [routePrefix] to a jar this JVM has opened and read end to end: the uberjar-embedded
     * copy when present, otherwise the coordinate in the local Maven repository.
     *
     * ### Located means validated (QA findings #7 and #9)
     *
     * "Present and readable" was the whole of the previous contract, and it was not enough in either
     * leg. A nested embedded jar was copied out of the uberjar with no integrity check at all, so a
     * bad-CRC entry survived into the extracted file; and the repository leg handed back the local
     * Maven path after `isRegularFile && isReadable`, so a jar being rewritten right then by a
     * concurrent `publishToMavenLocal` -- or one left persistently truncated by a publish that died
     * mid-write -- went straight to a `URLClassLoader`. Either way the next thing to happen was
     * `ServiceLoader` finding nothing and `RingEntryPoint` reporting "the artifact declares no
     * provider at all", a diagnosis that points at the module's provider registration rather than at
     * the bytes on disk.
     *
     * So every located artifact is now, exactly once per JVM per artifact identity:
     *
     *  1. made private where it can be rewritten underneath us -- the repository leg is copied to a
     *     temporary file before anything is read from it, closing the window in which the file that
     *     was validated and the file that gets loaded are not the same file;
     *  2. opened as a zip so its central directory is parsed, which is what a `URLClassLoader`
     *     itself reads and what truncation destroys first;
     *  3. streamed entry by entry with every byte drained, because that -- not opening the archive --
     *     is what makes a CRC mismatch surface, and it surfaces here naming the entry;
     *  4. checked for [PROVIDER_DESCRIPTOR_RESOURCE], so a jar that is readable but declares no SPI
     *     descriptor is reported as such instead of as an empty `ServiceLoader`.
     *
     * A failure is a [ModuleArtifactCorruptException] naming the coordinate, the location searched,
     * the failing entry and the republish command. Only SUCCESS is cached, and the cache key includes
     * the source file's size and modification time, so republishing over a corrupt artifact repairs a
     * live JVM rather than being masked by a remembered verdict.
     *
     * ### One bounded retry chain, for the one failure that is genuinely transient
     *
     * The publication side is serialised and skips rewriting an artifact the repository already holds
     * byte for byte, so the only remaining write is the FIRST publication of a coordinate -- and that
     * one is Gradle's own in-place write, which no lock here can make atomic for a reader that knows
     * nothing about the lock. Measured on this tree: a raw reader looping over the artifact while a
     * publication wrote it saw an incomplete file 667 times in 151 817 reads. A reader that arrives in
     * that window is therefore given up to [RETRY_ATTEMPTS] reads with [RETRY_BACKOFF_MILLISECONDS]
     * between them, which outlasts the write; anything still unreadable afterwards is reported as
     * corruption with the attempt count in the message, so a real defect is never read as a blip.
     * Only structural or entry-level damage from the repository leg is retried -- see
     * [ModuleArtifactCorruptException.mayBeAPublishInFlight].
     *
     * The cost is one full pass over the artifact -- ~0.8 s for the 26 MB, 16 310-entry shaded
     * bookmarks jar, measured with `unzip -tq` -- paid once, on the first request that mounts the
     * module, and logged at DEBUG with its duration.
     *
     * @throws ModuleArtifactNotFoundException naming the coordinate, both locations searched and the
     *   manifest key.
     * @throws ModuleArtifactCorruptException if the artifact is present but cannot be read as a jar,
     *   or does not declare the provider descriptor.
     */
    fun locate(routePrefix: String): URL {
        val key = moduleKey(routePrefix)
        val coordinate = coordinateFor(key, routePrefix)
        synchronized(validationLock) {
            var attempt = 1
            val startedAt = System.nanoTime()
            while (true) {
                val repositoryRoot = localMavenRepository()
                val candidate = candidateFor(coordinate, repositoryRoot)
                    ?: throw ModuleArtifactNotFoundException(
                        "Cannot locate the jar for module \"$key\" (coordinate ${coordinate.gav}, named by " +
                            "classpath resource $MODULES_PROPERTIES_RESOURCE under that key). Searched, in " +
                            "order: (1) classpath resource " +
                            "$EMBEDDED_MODULE_DIRECTORY${coordinate.jarFileName} " +
                            "-- the copy bin/build.sh embeds in the release uberjar; (2) local Maven repository " +
                            "${describeRepositoryLocation(coordinate, repositoryRoot)}. Publish the module with " +
                            "`bb backend-publish` (./gradlew publishToMavenLocal), or point " +
                            "-D$MAVEN_REPO_LOCAL_PROPERTY at the repository that holds it."
                    )

                val remembered = validatedArtifacts[coordinate.gav]
                if (remembered != null &&
                    remembered.identity == candidate.identity &&
                    Files.isReadable(remembered.path)
                ) {
                    logger.log(
                        System.Logger.Level.DEBUG,
                        "Module \"$key\" resolved to the already-validated copy ${remembered.url}",
                    )
                    return remembered.url
                }

                val usable: Path = when (candidate) {
                    is EmbeddedFileCandidate -> candidate.path
                    is EmbeddedStreamCandidate -> privateCopyOfStream(candidate, coordinate)
                    is RepositoryCandidate -> privateCopyOfFile(candidate, coordinate)
                }
                val isPrivateCopy = candidate !is EmbeddedFileCandidate
                try {
                    validateArtifact(usable, coordinate, key, candidate.location)
                } catch (invalid: ModuleArtifactCorruptException) {
                    // A private copy of an unusable artifact is 26 MB of nothing; the source is left
                    // untouched either way, because repairing it is a publish and not this class's job.
                    if (isPrivateCopy) {
                        deleteQuietly(usable)
                    }
                    if (!shouldRetry(invalid, candidate, attempt)) {
                        throw describeExhaustedRetries(invalid, attempt, startedAt)
                    }
                    val pause = RETRY_BACKOFF_MILLISECONDS[attempt - 1]
                    logger.log(
                        System.Logger.Level.WARNING,
                        "Module \"$key\" (${coordinate.gav}) is unreadable in ${candidate.location} on " +
                            "attempt $attempt of ${RETRY_ATTEMPTS}; a publication may be writing it right " +
                            "now, so retrying in ${pause} ms. Cause: ${invalid.cause ?: invalid.message}",
                    )
                    sleepQuietly(pause)
                    attempt += 1
                    continue
                }
                val url = usable.toUri().toURL()
                validatedArtifacts[coordinate.gav] = ValidatedArtifact(candidate.identity, usable, url)
                if (attempt > 1) {
                    logger.log(
                        System.Logger.Level.INFO,
                        "Module \"$key\" (${coordinate.gav}) validated on attempt $attempt: the earlier " +
                            "failure was a publication in flight, not a corrupt artifact.",
                    )
                }
                logger.log(
                    System.Logger.Level.DEBUG,
                    "Module \"$key\" resolved to $url from ${candidate.location}",
                )
                return url
            }
        }
    }

    /**
     * Whether an unreadable artifact is worth reading again.
     *
     * Only one situation is genuinely transient, and it is the one QA measured: a reader arriving
     * while `publishToMavenLocal` is streaming 26 MB into the repository sees a file that is real,
     * shorter than its own central directory says, and complete a fraction of a second later. The
     * publication side is serialised and no longer rewrites an artifact it has already published
     * byte for byte, but the FIRST write of a coordinate is Gradle's own in-place write and no lock
     * this build holds can make it atomic for a reader that knows nothing about the lock. A bounded
     * retry is what turns that into a pause rather than a failed mount.
     *
     * Everything else is retried zero times, on purpose:
     *
     *  - an artifact that declares no provider descriptor is a packaging fault and will still
     *    declare none in a second;
     *  - the embedded legs read from the archive this JVM is running out of, which nothing rewrites
     *    while it runs, so a failure there is a bad uberjar and retrying only delays the diagnosis.
     */
    private fun shouldRetry(
        failure: ModuleArtifactCorruptException,
        candidate: ArtifactCandidate,
        attempt: Int,
    ): Boolean =
        failure.mayBeAPublishInFlight && candidate is RepositoryCandidate && attempt < RETRY_ATTEMPTS

    /** Restates the failure with the retry history, so a real corruption is not read as a blip. */
    private fun describeExhaustedRetries(
        failure: ModuleArtifactCorruptException,
        attempts: Int,
        startedAt: Long,
    ): ModuleArtifactCorruptException {
        if (attempts <= 1) {
            return failure
        }
        val elapsed = (System.nanoTime() - startedAt) / NANOS_PER_MILLISECOND
        return ModuleArtifactCorruptException(
            "${failure.message} This was attempted $attempts times over $elapsed ms, re-reading the " +
                "artifact each time, so it is not a publication caught in flight: the bytes on disk are " +
                "genuinely unusable.",
            failure.cause,
            mayBeAPublishInFlight = failure.mayBeAPublishInFlight,
        )
    }

    /** A retry pause is not a cancellation point; an interrupt is preserved rather than swallowed. */
    private fun sleepQuietly(milliseconds: Long) {
        try {
            Thread.sleep(milliseconds)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            logger.log(
                System.Logger.Level.DEBUG,
                "Interrupted while waiting to re-read a module artifact; the interrupt is restored",
                interrupted,
            )
        }
    }

    /**
     * The local Maven repository root: `maven.repo.local` when set, otherwise `~/.m2/repository`.
     * `null` when neither is determinable, which is reported rather than guessed.
     */
    fun localMavenRepository(): Path? {
        val configured = System.getProperty(MAVEN_REPO_LOCAL_PROPERTY)?.trim()?.takeIf(String::isNotEmpty)
        if (configured != null) {
            // An explicitly configured repository that is not a usable path is a mistake worth
            // reporting, not something to silently fall back from.
            return try {
                Paths.get(configured)
            } catch (invalid: InvalidPathException) {
                throw ModuleArtifactNotFoundException(
                    "System property $MAVEN_REPO_LOCAL_PROPERTY is \"$configured\", which is not a " +
                        "valid filesystem path.",
                    invalid
                )
            }
        }
        val userHome = System.getProperty("user.home")?.trim()?.takeIf(String::isNotEmpty)
        return userHome?.let { home ->
            try {
                Paths.get(home, ".m2", "repository")
            } catch (invalid: InvalidPathException) {
                // Nothing was configured, so an unusable `user.home` simply means this leg is
                // unavailable; the caller reports both locations either way.
                logger.log(
                    System.Logger.Level.WARNING,
                    "Cannot derive the local Maven repository from user.home=\"$home\"",
                    invalid
                )
                null
            }
        }
    }

    /** Human-readable form of the second location searched, for the failure message. */
    fun describeRepositoryLocation(coordinate: Coordinate, repositoryRoot: Path?): String =
        repositoryRoot?.let { root -> coordinate.resolveIn(root).toString() }
            ?: "unavailable -- neither $MAVEN_REPO_LOCAL_PROPERTY nor user.home names a directory"

    /** Looks [key] up in the manifest and parses its coordinate. */
    private fun coordinateFor(key: String, routePrefix: String): Coordinate {
        val registered = readCoordinates()
        val raw = registered[key]
            ?: throw ModuleArtifactNotFoundException(
                "No module is registered for route prefix \"$routePrefix\" (manifest key \"$key\") " +
                    "in $MODULES_PROPERTIES_RESOURCE. Registered keys: " +
                    "${registered.keys.joinToString().ifEmpty { "(none)" }}. Keys are route prefixes " +
                    "with the leading '/' stripped."
            )
        val parts = raw.split(':').map(String::trim)
        if (parts.size != COORDINATE_PART_COUNT || parts.any(String::isEmpty)) {
            throw ModuleArtifactNotFoundException(
                "Module \"$key\" is registered in $MODULES_PROPERTIES_RESOURCE as \"$raw\", which is " +
                    "not a `groupId:artifactId:version` coordinate."
            )
        }
        return Coordinate(group = parts[0], artifact = parts[1], version = parts[2])
    }

    /**
     * Which of AAP 0.6.3's two location legs holds this coordinate, and in which of the three shapes
     * a located artifact can take. `null` means neither leg has it, which the caller reports naming
     * both places searched.
     *
     * Nothing is copied, opened or validated here: this is the cheap half of resolution, and it is
     * cheap on purpose so the cache key it produces ([ArtifactCandidate.identity]) can be compared
     * against the last validated copy before the expensive half runs.
     */
    private fun candidateFor(coordinate: Coordinate, repositoryRoot: Path?): ArtifactCandidate? {
        val resourceName = EMBEDDED_MODULE_DIRECTORY + coordinate.jarFileName
        val resource = ModuleClassLoader.hostClassLoader().getResource(resourceName)
        if (resource != null) {
            // An ordinary file on disk -- an exploded classpath directory rather than a jar nested
            // inside the uberjar -- is read directly by a URLClassLoader, so copying it would only
            // add a copy. It is also the shape a test uses to exercise this leg without building an
            // uberjar. Anything else (a `jar:` URL, and every other protocol) is readable only as a
            // stream and is therefore extracted.
            if (resource.protocol.equals("file", ignoreCase = true)) {
                val path = pathOf(resource)
                if (path != null && Files.isRegularFile(path) && Files.isReadable(path)) {
                    return EmbeddedFileCandidate(path, resource)
                }
            }
            return EmbeddedStreamCandidate(resource)
        }
        val jar = repositoryRoot?.let(coordinate::resolveIn) ?: return null
        // Readability is now only the ENTRY condition, not the contract: this file is the one a
        // concurrent `publishToMavenLocal` can rewrite, so the caller copies it privately and reads
        // it end to end before a classloader ever sees it.
        return if (Files.isRegularFile(jar) && Files.isReadable(jar)) RepositoryCandidate(jar) else null
    }

    /** A `file:` URL as a filesystem path, or `null` when it does not name one here. */
    private fun pathOf(resource: URL): Path? =
        try {
            Paths.get(resource.toURI())
        } catch (malformed: URISyntaxException) {
            notAPath(resource, malformed)
        } catch (invalid: InvalidPathException) {
            notAPath(resource, invalid)
        } catch (foreign: IllegalArgumentException) {
            notAPath(resource, foreign)
        }

    /** A `file:` URL that is not a usable path is extracted instead, which is reported, not silent. */
    private fun notAPath(resource: URL, failure: Exception): Path? {
        logger.log(
            System.Logger.Level.DEBUG,
            "Embedded module resource $resource is not a filesystem path; it will be extracted instead",
            failure,
        )
        return null
    }

    /**
     * Copies a nested embedded jar out of the archive that carries it, because a `URLClassLoader`
     * cannot read a jar inside another jar.
     */
    private fun privateCopyOfStream(candidate: EmbeddedStreamCandidate, coordinate: Coordinate): Path =
        createPrivateCopy(coordinate, candidate.location) { candidate.resource.openStream() }

    /**
     * Copies the published artifact out of the local Maven repository BEFORE anything reads it.
     *
     * This is the half of QA finding #9 that a validation step alone cannot fix. Validating the
     * repository file in place proves something about bytes that a concurrent `publishToMavenLocal`
     * may replace immediately afterwards -- the classic time-of-check/time-of-use gap, and the QA run
     * hit it 20 times in 3 129 reads while two publishers raced. A private copy makes the file that
     * was validated and the file that gets loaded the same file, permanently, at the cost of one
     * 26 MB copy per JVM.
     */
    private fun privateCopyOfFile(candidate: RepositoryCandidate, coordinate: Coordinate): Path =
        createPrivateCopy(coordinate, candidate.location) { Files.newInputStream(candidate.path) }

    /**
     * A copy of the artifact that belongs to this JVM alone.
     *
     * Done once per artifact identity and remembered by [locate], so a live module copies at most
     * once however many classes it goes on to load. The copy is marked `deleteOnExit`: it is an
     * artefact of this JVM only, and no static registry keeps it alive beyond the loader that asked
     * for it.
     *
     * **The write opens the file this method just created, and refuses to create or follow
     * anything else.** `Files.createTempFile` has already created the path atomically, with
     * owner-only permissions and a name the caller cannot predict, so by the time the copy runs the
     * only correct outcome is "write into exactly that descriptor". The three open options say so:
     * [StandardOpenOption.WRITE] and [StandardOpenOption.TRUNCATE_EXISTING] without `CREATE`, so a
     * path that has vanished raises instead of being recreated; and [LinkOption.NOFOLLOW_LINKS], so
     * a path that has become a symbolic link raises instead of being followed to wherever it now
     * points. Either failure is reported as a [ModuleArtifactNotFoundException] naming the path.
     *
     * A `Files.copy(..., REPLACE_EXISTING)` is weaker on both counts: it would have recreated a
     * deleted path and followed a substituted link, silently, so the loader would go on to load
     * classes from a jar nobody here wrote. Nothing is known to make that reachable -- the name is
     * unpredictable and the file is created owner-only -- which is why this is hardening rather than
     * a vulnerability; but the strict form costs one line, needs no assumption about how the
     * platform's temporary directory is protected, and turns a substitution that should be impossible
     * into a loud failure rather than a followed one.
     *
     * A short read is NOT an error at this level -- a truncated source copies to a truncated
     * destination without complaint -- which is exactly why [validateArtifact] runs afterwards.
     */
    private fun createPrivateCopy(
        coordinate: Coordinate,
        sourceDescription: String,
        openSource: () -> InputStream,
    ): Path {
        val temporaryFile: Path = try {
            Files.createTempFile("$PRIVATE_COPY_PREFIX${coordinate.artifact}-${coordinate.version}-", ".jar")
        } catch (failure: IOException) {
            throw ModuleArtifactNotFoundException(
                "Cannot create a temporary file for the module jar of coordinate ${coordinate.gav}, " +
                    "found at $sourceDescription.",
                failure
            )
        }
        try {
            openSource().use { input ->
                Files.newOutputStream(
                    temporaryFile,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    LinkOption.NOFOLLOW_LINKS
                ).use { output -> input.copyTo(output) }
            }
        } catch (failure: IOException) {
            deleteQuietly(temporaryFile)
            throw ModuleArtifactNotFoundException(
                "Cannot copy the module jar of coordinate ${coordinate.gav} from $sourceDescription " +
                    "to $temporaryFile. The temporary file is opened for writing without CREATE and " +
                    "without following links, so this also reports the case where that path stopped " +
                    "being the regular file this method created.",
                failure
            )
        }
        temporaryFile.toFile().deleteOnExit()
        return temporaryFile
    }

    /**
     * Reads [jar] end to end and rejects it unless it is a usable module artifact.
     *
     * ### Two passes, because one of them cannot see what the other can
     *
     *  1. **`ZipFile`** parses the END record and the central directory. That is the structure a
     *     `URLClassLoader` itself uses to find an entry, and it is the first thing truncation
     *     destroys -- a file cut short reports "zip END header not found" here, before any entry is
     *     read. It is also the cheap way to ask whether [PROVIDER_DESCRIPTOR_RESOURCE] is present.
     *  2. **`ZipInputStream`**, draining every entry. This is the pass that matters for QA finding #7
     *     and it is not optional: `ZipFile.getInputStream` does not verify CRCs, whereas
     *     `ZipInputStream.closeEntry` does, so a bad-CRC entry -- precisely what survived being
     *     copied out of an uberjar -- is invisible to the first pass and fatal in the second. The
     *     entry being read is tracked so the failure names it.
     *
     * ### Why "declares no descriptor" is reported here rather than by `ServiceLoader`
     *
     * A jar with no `META-INF/services` entry and a jar whose bytes are rubbish look identical to
     * `ServiceLoader`: both yield no providers. Separating them here means the message names the one
     * that actually happened. A missing descriptor is a packaging fault in the module's own build
     * (its `src/main/resources/META-INF/services/...` file, AAP 0.4.1) rather than a bad write, and
     * the message says so.
     *
     * @throws ModuleArtifactCorruptException naming the coordinate, the location searched, the copy
     *   read, the failing entry where one is known, and the republish command.
     */
    private fun validateArtifact(jar: Path, coordinate: Coordinate, key: String, location: String) {
        val startedAt = System.nanoTime()

        val declaresDescriptor: Boolean
        val centralDirectoryEntries: Int
        try {
            ZipFile(jar.toFile()).use { archive ->
                declaresDescriptor = archive.getEntry(PROVIDER_DESCRIPTOR_RESOURCE) != null
                centralDirectoryEntries = archive.size()
            }
        } catch (unreadable: IOException) {
            throw corruptArtifact(
                coordinate = coordinate,
                key = key,
                location = location,
                copy = jar,
                detail = "its zip central directory cannot be read " +
                    "(${unreadable.javaClass.name}: ${unreadable.message}). A truncated or " +
                    "partially written file fails here first, because the central directory is " +
                    "written last",
                cause = unreadable,
                // Exactly what a reader sees mid-publish, so this is the one shape worth re-reading.
                mayBeAPublishInFlight = true,
            )
        }

        var currentEntry = "(none read yet)"
        var entriesRead = 0
        try {
            ZipInputStream(BufferedInputStream(Files.newInputStream(jar))).use { stream ->
                val buffer = ByteArray(DRAIN_BUFFER_BYTES)
                var entry = stream.nextEntry
                while (entry != null) {
                    currentEntry = entry.name
                    // Drained rather than skipped: `skip` does not inflate, so it does not compute a
                    // CRC, so it does not detect the corruption this pass exists to detect.
                    var read = stream.read(buffer)
                    while (read >= 0) {
                        read = stream.read(buffer)
                    }
                    // The CRC comparison happens here, and nowhere else in the JDK's zip API.
                    stream.closeEntry()
                    entriesRead += 1
                    entry = stream.nextEntry
                }
            }
        } catch (unreadable: IOException) {
            throw corruptArtifact(
                coordinate = coordinate,
                key = key,
                location = location,
                copy = jar,
                detail = "entry \"$currentEntry\" cannot be read " +
                    "(${unreadable.javaClass.name}: ${unreadable.message}) after $entriesRead of " +
                    "$centralDirectoryEntries entries. Every entry is inflated so a CRC mismatch " +
                    "surfaces here, naming the entry, instead of as a class that cannot be found",
                cause = unreadable,
                // A half-written entry reads exactly like a bad-CRC one, so this is retried too.
                mayBeAPublishInFlight = true,
            )
        }

        if (!declaresDescriptor) {
            throw corruptArtifact(
                coordinate = coordinate,
                key = key,
                location = location,
                copy = jar,
                detail = "it is a readable jar of $centralDirectoryEntries entries but declares no " +
                    "$PROVIDER_DESCRIPTOR_RESOURCE, so no module handler can be discovered from it. " +
                    "That is a packaging fault rather than a bad write: the module's own " +
                    "src/main/resources/$PROVIDER_DESCRIPTOR_RESOURCE must name its " +
                    "${ModuleHandler::class.java.simpleName} implementation, one class per line",
                cause = null,
                // A packaging fault, not a write in flight: it will declare none a second later too.
                mayBeAPublishInFlight = false,
            )
        }

        logger.log(
            System.Logger.Level.DEBUG,
            "Validated module \"$key\" (${coordinate.gav}): $entriesRead entries read from $jar in " +
                "${(System.nanoTime() - startedAt) / NANOS_PER_MILLISECOND} ms",
        )
    }

    /** The one corruption message, so every leg reports the same facts in the same order. */
    private fun corruptArtifact(
        coordinate: Coordinate,
        key: String,
        location: String,
        copy: Path,
        detail: String,
        cause: Throwable?,
        mayBeAPublishInFlight: Boolean,
    ): ModuleArtifactCorruptException =
        ModuleArtifactCorruptException(
            "The jar for module \"$key\" is present but unusable: $detail. Coordinate: " +
                "${coordinate.gav}. Location searched: $location. Copy read: $copy. THIS IS A CORRUPT " +
                "OR PARTIALLY WRITTEN ARTIFACT, NOT A MISSING PROVIDER -- the file was found where it " +
                "was expected, and reporting it as \"no provider\" would point at the module's " +
                "provider registration instead of at the bytes on disk. Republish the coordinate: " +
                "`./bin/mage backend-publish` (cd backend && ./gradlew publishToMavenLocal), then " +
                "retry. If a publish was running while this JVM read, the republish is also the fix: " +
                "the version is a content hash, so the coordinate is rewritten with identical bytes. " +
                "If the artifact came from a release uberjar the uberjar itself is bad and must be " +
                "rebuilt with bin/build.sh.",
            cause,
            mayBeAPublishInFlight,
        )

    /** A failed cleanup must not mask the failure that caused it, but must not be silent either. */
    private fun deleteQuietly(path: Path) {
        try {
            Files.deleteIfExists(path)
        } catch (failure: IOException) {
            logger.log(System.Logger.Level.DEBUG, "Could not remove the partial extraction $path", failure)
        }
    }
}

// =================================================================================================
// Where a loader's artifact comes from
// =================================================================================================

/**
 * How a [ModuleClassLoader] obtains its ONE artifact URL.
 *
 * The indirection exists for a single reason: a caller that already holds a jar (every unit test,
 * and any embedding that resolves the jar itself) must not pay for manifest lookup, while
 * [ModuleClassLoader.forRoutePrefix] must not perform ANY I/O until the module is first used.
 */
private sealed interface ArtifactSource {

    /** Human-readable identification, used in diagnostics. */
    val description: String

    /** `URLClassLoader` name; surfaces in JVM diagnostics such as `ClassNotFoundException`. */
    val loaderName: String

    /** The URL when it is known without I/O; `null` when locating it means reading the manifest. */
    val knownUrl: URL?

    /** Resolve the artifact, performing I/O if necessary. */
    fun locate(): URL
}

/** A jar the caller already has. Nothing is read, and nothing can fail later. */
private class FixedArtifactSource(private val url: URL) : ArtifactSource {
    override val description: String get() = "artifact $url"
    override val loaderName: String get() = "metabase-module:$url"
    override val knownUrl: URL get() = url
    override fun locate(): URL = url
}

/** A route prefix whose jar is looked up in the manifest, on first use and not before. */
private class RoutePrefixArtifactSource(private val routePrefix: String) : ArtifactSource {
    override val description: String get() = "route prefix \"$routePrefix\""
    override val loaderName: String get() = "metabase-module:$routePrefix"
    override val knownUrl: URL? get() = null
    override fun locate(): URL = ModuleArtifactLocator.locate(routePrefix)
}


// =================================================================================================
// The loader
// =================================================================================================

/**
 * A child-first classloader over exactly ONE ported-module artifact.
 *
 * ### One loader per artifact
 * AAP 0.9.1.3 is explicit: "one child loader per artifact -- never a shared loader over several jars,
 * which would merge two modules' private Spring graphs and let one module's Jackson or Exposed
 * version decide the other's behaviour". Both entry points therefore take a single artifact: a URL
 * the caller already holds, or a route prefix resolved through the module manifest. There is no
 * constructor taking a classpath, and no static registry mapping several prefixes onto one loader.
 *
 * ### Delegation
 * [loadClass] inverts the JDK's parent-first order for the child-first packages of AAP 0.4.4 and
 * keeps it for everything else, while the JDK's locking discipline is preserved: the lock from
 * `getClassLoadingLock` is held, `findLoadedClass` is consulted first, and `resolveClass` runs only
 * when the caller asks for it. Resources follow the same intent through [getResource] and
 * [getResources], narrowly, so that a Clojure namespace stays findable while this loader is the
 * thread context classloader.
 *
 * ### Lazy by construction
 * Construction stores a URL (or the means of finding one) and does nothing else: no jar is opened and
 * no manifest is read. That is a requirement rather than an optimisation -- `RingEntryPoint.ringHandler`
 * is evaluated while the route map is built, including at AOT-compile time before the uberjar's
 * embedded copy exists, and the rollback arm names this class without ever calling it. A missing
 * artifact therefore surfaces at first use, with a message naming the coordinate, both locations
 * searched and the manifest key.
 *
 * ### Thread confinement
 * [withContextClassLoader] swaps the thread context classloader synchronously and restores it in a
 * `finally`. Nothing here starts a thread or an executor: the facade reads Clojure dynamic bindings
 * that live on the request thread (AAP 0.7.3), so dispatch is single-threaded end to end by design.
 *
 * ### Lifetime
 * A loader is created once per module and lives as long as the module's Spring context. `close()` is
 * inherited from `URLClassLoader` and is for TESTS ONLY -- closing a live loader releases the jar
 * that every already-loaded class still needs, and the next class to load fails with an error that
 * points nowhere near the call that closed it.
 *
 * Not registered as parallel-capable: `ClassLoader.registerAsParallelCapable` must be called from the
 * subclass's own static initialiser, which Kotlin cannot emit (a companion-object initialiser runs in
 * the companion's class, so the JDK's caller check would reject it). `getClassLoadingLock` therefore
 * returns this loader, which serialises class loading through it. That is correct and deadlock-free
 * here because delegation is one-way: the parent knows nothing of this loader and never delegates
 * back to it.
 *
 * Usage:
 * ```
 * val loader = ModuleClassLoader.forRoutePrefix("/bookmark")
 * val handler = loader.withContextClassLoader {
 *     ServiceLoader.load(handlerInterface, loader).first { it.routePrefix == "/bookmark" }
 * }
 * ```
 */
class ModuleClassLoader private constructor(
    private val artifactSource: ArtifactSource,
    parent: ClassLoader,
) : URLClassLoader(
    artifactSource.loaderName,
    // Deliberately empty when the URL is not yet known: the artifact is added by
    // [resolveArtifactUrl] on first use. A caller that already has the jar passes it straight
    // through, so `getURLs()` is accurate from the start in that case.
    listOfNotNull(artifactSource.knownUrl).toTypedArray(),
    parent,
) {

    /**
     * Builds a loader over a jar the caller already holds -- ONE artifact, never a list.
     *
     * @param artifactUrl the shaded module jar.
     * @param parent the host classpath; defaults to the loader that loaded `clojure-compat`, which is
     *   the retained Metabase classpath in production and the Gradle test runtime in tests.
     */
    @JvmOverloads
    constructor(artifactUrl: URL, parent: ClassLoader = hostClassLoader()) :
        this(FixedArtifactSource(artifactUrl), parent)

    /**
     * The resolved artifact, published as `@Volatile` so the double-checked read in
     * [resolveArtifactUrl] is safe. Only a SUCCESSFUL resolution is remembered: a failure stays
     * retryable, which is what lets a caller publish the jar (or set `maven.repo.local`) and try
     * again without discarding the loader.
     */
    @Volatile
    private var resolvedArtifact: URL? = artifactSource.knownUrl

    /**
     * Guards artifact resolution. A dedicated object rather than `this`, so it can never be confused
     * with the class-loading lock; the only nesting is class-loading lock then this one, so no cycle
     * exists.
     */
    private val resolutionLock = Any()

    /** What this loader serves, for diagnostics: an artifact URL or a route prefix. */
    val artifactDescription: String
        get() = artifactSource.description

    /**
     * Resolves the module artifact, locating it on first call and reusing it thereafter.
     *
     * Public because it is also the way a caller can force resolution deliberately -- an eager
     * start-up check, or a test asserting one of the two location legs -- rather than discovering the
     * failure through a class that could not be found.
     *
     * @throws ModuleArtifactNotFoundException if no readable jar can be found; the message names the
     *   coordinate, both locations searched and the manifest key.
     */
    fun resolveArtifactUrl(): URL =
        // Double-checked on a `@Volatile` field: the fast path is a plain read, and the slow path is
        // re-checked under the lock because two request threads can reach a cold loader at once and
        // only one of them may extract the embedded jar and register it.
        resolvedArtifact ?: synchronized(resolutionLock) {
            resolvedArtifact ?: artifactSource.locate().also { located ->
                // `addURL` is how a URLClassLoader learns about a jar after construction. It is the
                // whole reason this class can be constructed without reading anything.
                addURL(located)
                resolvedArtifact = located
            }
        }

    /**
     * Runs [block] with this loader installed as the thread context classloader, restoring the
     * previous one afterwards.
     *
     * `RingEntryPoint` wraps `init` and EVERY dispatch in this. `loadClass` delegation alone does not
     * cover it: AAP 0.4.4 records that "Spring's resource loading and the Jakarta Validation provider
     * lookup both consult the thread context classloader, and the request thread arrives carrying the
     * *parent* -- so a child-only Hibernate Validator or a child-only `application.properties` would
     * be invisible". Get it wrong and the result is "the failure that otherwise appears only under
     * load, on a thread nobody tested".
     */
    fun <T> withContextClassLoader(block: () -> T): T = Companion.withContextClassLoader(this, block)

    /**
     * Child-first for the packages the module owns, parent-first for everything else, with the JDK's
     * locking discipline intact.
     */
    override fun loadClass(name: String, resolve: Boolean): Class<*> =
        // The lock this loader would use for `name` -- exactly what `ClassLoader.loadClass` locks, so
        // two threads racing on one name behave as they do for any other loader.
        synchronized(getClassLoadingLock(name)) {
            val alreadyLoaded: Class<*>? = findLoadedClass(name)
            val loaded: Class<*> = when {
                // Never define a class twice: a second definition of a type already visible here is
                // the linkage error the whole table exists to prevent.
                alreadyLoaded != null -> alreadyLoaded

                delegationForClass(name) == Delegation.CHILD_FIRST -> loadFromModuleFirst(name)

                // Parent-first rows and every unlisted package. Delegating to `super` rather than
                // calling `parent.loadClass` keeps the JDK's own handling of a null parent (the
                // bootstrap loader) and of classes it has already defined.
                else -> super.loadClass(name, false)
            }
            // Linking is the caller's decision, exactly as in `ClassLoader.loadClass`.
            if (resolve) {
                resolveClass(loaded)
            }
            loaded
        }

    /**
     * Resolves the artifact before searching it, so that a missing jar reports itself here -- at the
     * first class the module actually needs -- instead of as an unexplained `ClassNotFoundException`.
     */
    override fun findClass(name: String): Class<*> {
        resolveArtifactUrl()
        return super.findClass(name)
    }

    /**
     * The module's own resources, once the artifact is known.
     *
     * Resolution is SOFT here: a caller asking this loader directly for a resource that happens not
     * to exist must get `null`, not an exception, because that is how the retained Clojure runtime
     * probes for a namespace while this loader is the thread context classloader. The hard failure
     * belongs to [findClass] and to the child-first branch of [getResource].
     */
    override fun findResource(name: String): URL? {
        if (!artifactIsAvailable) {
            return null
        }
        return super.findResource(name)
    }

    /** Enumeration counterpart of [findResource], soft for the same reason. */
    @Throws(IOException::class)
    override fun findResources(name: String): Enumeration<URL> {
        if (!artifactIsAvailable) {
            return Collections.emptyEnumeration()
        }
        return super.findResources(name)
    }

    /**
     * Child-first for the module's own resources -- `application.properties`, the descriptors under
     * `META-INF/services`, the imports under `META-INF/spring` and the child-first packages -- and
     * the JDK's parent-first order for everything else, which is what keeps `.clj` resources
     * reachable through this loader.
     */
    override fun getResource(name: String): URL? {
        if (delegationForResource(name) != Delegation.CHILD_FIRST) {
            return super.getResource(name)
        }
        // A resource the module OWNS cannot be answered without its jar, so this branch resolves
        // hard: a missing artifact is a configuration error worth reporting, and reporting it here is
        // what stops it surfacing later as a Spring context that started with no configuration.
        resolveArtifactUrl()
        // `super.findResource` rather than the override above: the artifact is already resolved, and
        // this keeps the second lookup to the parent alone.
        return super.findResource(name) ?: super.getResource(name)
    }

    /**
     * Child-first ORDER, but never child-only: the module's entries come first and the parent's
     * follow, so a service lookup made through this loader sees the module's providers first while
     * the host's remain reachable.
     */
    @Throws(IOException::class)
    override fun getResources(name: String): Enumeration<URL> {
        if (delegationForResource(name) != Delegation.CHILD_FIRST) {
            return super.getResources(name)
        }
        resolveArtifactUrl()
        val ordered = LinkedHashMap<String, URL>()
        collectInto(ordered, super.findResources(name))
        collectInto(ordered, super.getResources(name))
        return Collections.enumeration(ordered.values)
    }

    override fun toString(): String =
        "ModuleClassLoader(${artifactSource.description}, parent=$parent)"

    /** Child-first for one class: this loader's jar, then the parent as a fallback. */
    private fun loadFromModuleFirst(name: String): Class<*> =
        try {
            findClass(name)
        } catch (notInModuleArtifact: ClassNotFoundException) {
            try {
                // The module does not actually carry this class -- for example a `jakarta.servlet`
                // type referenced only by the host. Falling back keeps the table a statement about
                // precedence rather than about visibility.
                super.loadClass(name, false)
            } catch (notOnParentEither: ClassNotFoundException) {
                notOnParentEither.addSuppressed(notInModuleArtifact)
                throw notOnParentEither
            }
        }

    /**
     * [resolveArtifactUrl] as a predicate, for the soft resource paths.
     *
     * A property rather than a function because it answers a question and has no other effect than
     * the caching [resolveArtifactUrl] already does: it never throws, and after the first successful
     * resolution it is a plain volatile read.
     */
    private val artifactIsAvailable: Boolean
        get() = try {
            resolveArtifactUrl()
            true
        } catch (unresolved: ModuleArtifactNotFoundException) {
            logger.log(
                System.Logger.Level.DEBUG,
                "No module artifact for ${artifactSource.description}; resource lookup answers empty",
                unresolved
            )
            false
        }

    companion object {

        /**
         * Builds a loader for the module registered under [routePrefix], WITHOUT locating its jar.
         *
         * The manifest is read, and the jar located, on first use. See the class documentation for
         * why that laziness is a requirement.
         *
         * @param routePrefix `ModuleHandler.routePrefix`, for example `"/bookmark"`. The leading
         *   slash is stripped internally to obtain the manifest key.
         * @param parent the host classpath; defaults to [hostClassLoader].
         */
        @JvmStatic
        @JvmOverloads
        fun forRoutePrefix(
            routePrefix: String,
            parent: ClassLoader = hostClassLoader(),
        ): ModuleClassLoader = ModuleClassLoader(RoutePrefixArtifactSource(routePrefix), parent)

        /**
         * The classloader that loaded `clojure-compat`: the retained Metabase classpath in production,
         * the Gradle test runtime in tests. It is the default parent, and the loader the module
         * manifest and any embedded artifact are read from.
         */
        @JvmStatic
        fun hostClassLoader(): ClassLoader =
            ModuleClassLoader::class.java.classLoader ?: ClassLoader.getSystemClassLoader()

        /**
         * Locates -- and validates -- the jar serving [routePrefix]: the uberjar-embedded copy first,
         * then the coordinate in the local Maven repository (`maven.repo.local`, else
         * `~/.m2/repository`).
         *
         * Exposed separately from the loader so each leg can be tested on its own. The returned URL
         * is a jar this JVM has opened and read end to end; for the nested-embedded and
         * local-repository legs it is a private copy rather than the source, so what was validated
         * and what gets loaded are the same file (QA findings #7 and #9).
         *
         * Repeated calls for one coordinate return the SAME copy: validation is cached on the source
         * file's path, size and modification time, so an unchanged artifact is copied and read once
         * per JVM while a republished one is revalidated. Before that cache existed each direct call
         * extracted the nested jar again.
         *
         * @throws ModuleArtifactNotFoundException naming the coordinate, both locations searched and
         *   the manifest key.
         * @throws ModuleArtifactCorruptException if the artifact is present but is not a readable jar
         *   declaring the module SPI descriptor.
         */
        @JvmStatic
        fun locateModuleArtifact(routePrefix: String): URL = ModuleArtifactLocator.locate(routePrefix)

        /**
         * Every module registered in `metabase/compat/modules.properties`, as
         * `<route-prefix-without-leading-slash>` to `<groupId>:<artifactId>:<version>`.
         *
         * @throws ModuleArtifactNotFoundException if the manifest is absent or unreadable.
         */
        @JvmStatic
        fun readModuleCoordinates(): Map<String, String> = ModuleArtifactLocator.readCoordinates()

        /**
         * Runs [block] with [loader] installed as the thread context classloader.
         *
         * Exception-safe and re-entrancy-safe: the loader that was present on entry is restored in a
         * `finally`, whatever [block] does, and `null` -- a legitimate value meaning the bootstrap
         * loader -- is restored as `null` rather than replaced with a default.
         */
        fun <T> withContextClassLoader(loader: ClassLoader, block: () -> T): T {
            val thread = Thread.currentThread()
            val previous: ClassLoader? = thread.contextClassLoader
            thread.contextClassLoader = loader
            try {
                return block()
            } finally {
                thread.contextClassLoader = previous
            }
        }
    }
}

